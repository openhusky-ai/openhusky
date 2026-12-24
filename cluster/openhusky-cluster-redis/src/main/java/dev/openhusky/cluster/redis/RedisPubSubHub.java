package dev.openhusky.cluster.redis;

import dev.openhusky.ai.util.HuskyExecutors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Shared multiplexed Pub/Sub hub per overlay (RFC-031 §2.2).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Reference-counted channels: first subscriber waits for Redis SUBSCRIBE ACK before running
 *       its catch-up hook; last unsubscriber issues UNSUBSCRIBE.</li>
 *   <li>Dedicated listener thread ONLY parses and enqueues bounded notifications — user/DB callbacks
 *       NEVER execute on the listener thread.</li>
 *   <li>Per-subscription serialized catch-up coalescing queue overflows into a single catch-up run.</li>
 *   <li>Jittered reconnect backoff ({@code 100ms → 2s}); re-subscribes all active channels and runs
 *       per-channel catch-up before transitioning back to {@link #isHealthy()}.</li>
 *   <li>Degrades cleanly on subscribe ACK timeout or incomplete subscriptions without stalling callers.</li>
 * </ul>
 */
public final class RedisPubSubHub implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RedisPubSubHub.class);

    public static final Duration DEFAULT_SUBSCRIBE_ACK_TIMEOUT = Duration.ofSeconds(2);
    public static final long MIN_RECONNECT_BACKOFF_MS = 100L;
    public static final long MAX_RECONNECT_BACKOFF_MS = 2_000L;
    private static final int DEFAULT_MAX_QUEUED_NOTIFICATIONS = 256;

    private final RedisConnectionProvider connectionProvider;
    private final RedisOverlayMetrics metrics;
    private final Duration subscribeAckTimeout;
    private final int maxQueuedNotifications;

    private final ReentrantLock stateLock = new ReentrantLock();
    private final ReentrantLock sendLock = new ReentrantLock();
    private final Map<String, ChannelEntry> channels = new HashMap<>();
    private final ExecutorService dispatchExecutor;
    private final ScheduledThreadPoolExecutor reconnectScheduler;

    private volatile boolean closed;
    private volatile boolean healthy;
    private volatile Jedis activeSubConnection;
    private volatile JedisPubSub activePubSub;
    private Thread listenerThread;
    private long reconnectAttempt;
    private final AtomicLong generationSeq = new AtomicLong();
    private final CopyOnWriteArrayList<Runnable> healthListeners = new CopyOnWriteArrayList<>();

    public RedisPubSubHub(RedisConnectionProvider connectionProvider, RedisOverlayMetrics metrics) {
        this(connectionProvider, metrics, DEFAULT_SUBSCRIBE_ACK_TIMEOUT, DEFAULT_MAX_QUEUED_NOTIFICATIONS);
    }

    public RedisPubSubHub(
            RedisConnectionProvider connectionProvider,
            RedisOverlayMetrics metrics,
            Duration subscribeAckTimeout,
            int maxQueuedNotifications
    ) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider");
        this.metrics = metrics != null ? metrics : new RedisOverlayMetrics();
        this.subscribeAckTimeout = (subscribeAckTimeout == null || subscribeAckTimeout.isZero()
                || subscribeAckTimeout.isNegative())
                ? DEFAULT_SUBSCRIBE_ACK_TIMEOUT
                : subscribeAckTimeout;
        this.maxQueuedNotifications = Math.max(16, maxQueuedNotifications);
        this.dispatchExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-redis-pubsub-dispatch-");
        ScheduledThreadPoolExecutor sched = new ScheduledThreadPoolExecutor(1,
                HuskyExecutors.newThreadFactory("openhusky-redis-pubsub-reconnect-", 0L));
        sched.setRemoveOnCancelPolicy(true);
        this.reconnectScheduler = sched;
    }

    /** Returns {@code true} iff the subscriber connection is live and all active channels are ACKed. */
    public boolean isHealthy() {
        return healthy && !closed;
    }

    /** 仅当未关闭且指定频道已完成 SUBSCRIBE ACK 时返回 {@code true}。 */
    boolean isChannelAcked(String channel) {
        stateLock.lock();
        try {
            if (closed) {
                return false;
            }
            ChannelEntry entry = channels.get(channel);
            return entry != null && entry.acked;
        } finally {
            stateLock.unlock();
        }
    }

    public int activeChannelCount() {
        stateLock.lock();
        try {
            return channels.size();
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Registers a listener invoked whenever the hub transitions between healthy and degraded states.
     */
    public AutoCloseable onHealthChange(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        healthListeners.add(listener);
        return () -> healthListeners.remove(listener);
    }

    /**
     * Subscribes to {@code channel} with an optional initial/reconnect catch-up hook.
     *
     * <p>The first subscriber on {@code channel} waits up to {@code subscribeAckTimeout} for Redis
     * SUBSCRIBE ACK. Even if ACK times out or Redis is temporarily down, returns a valid
     * {@link Subscription} so callers can attach fallback polling and cleanly unsubscribe later.</p>
     */
    public Subscription subscribe(String channel, Consumer<String> onMessage, Runnable onCatchUp) {
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(onMessage, "onMessage");

        SubHandle handle = new SubHandle(channel, onMessage, onCatchUp, maxQueuedNotifications);
        CompletableFuture<Boolean> ackFuture = null;
        boolean needSubscribeCommand = false;
        JedisPubSub pubSubToSend = null;

        stateLock.lock();
        try {
            if (closed) {
                return new Subscription(handle, false);
            }
            ChannelEntry entry = channels.get(channel);
            if (entry == null) {
                entry = new ChannelEntry(channel);
                channels.put(channel, entry);
                needSubscribeCommand = true;
            }
            entry.subscribers.add(handle);
            startListenerLocked();
            if (needSubscribeCommand) {
                entry.acked = false;
                if (activePubSub != null && activePubSub.isSubscribed()) {
                    entry.pendingAck = new CompletableFuture<>();
                    ackFuture = entry.pendingAck;
                    pubSubToSend = activePubSub;
                } else if (activePubSub != null) {
                    entry.pendingAck = new CompletableFuture<>();
                    ackFuture = entry.pendingAck;
                } else {
                    entry.pendingAck = new CompletableFuture<>();
                    ackFuture = entry.pendingAck;
                }
            }
        } finally {
            stateLock.unlock();
        }

        if (pubSubToSend != null) {
            sendLock.lock();
            try {
                if (pubSubToSend.isSubscribed()) {
                    pubSubToSend.subscribe(channel);
                }
            } catch (RuntimeException ex) {
                LOG.debug("SUBSCRIBE failed for channel; hub will reconnect: {}", ex.getMessage());
                markDegraded();
            } finally {
                sendLock.unlock();
            }
        }

        boolean acked = !needSubscribeCommand;
        if (ackFuture != null) {
            try {
                acked = Boolean.TRUE.equals(
                        ackFuture.get(subscribeAckTimeout.toMillis(), TimeUnit.MILLISECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                acked = false;
            } catch (Exception ex) {
                acked = false;
                markDegraded();
            }
        }

        // Run initial catch-up asynchronously (never on listener thread).
        if (onCatchUp != null) {
            scheduleCatchUp(handle);
        }

        return new Subscription(handle, acked);
    }

    /**
     * Triggers a coalesced catch-up run for {@code handle} outside the listener thread.
     */
    public void scheduleCatchUp(SubHandle handle) {
        if (closed || handle.closed.get() || handle.onCatchUp == null) {
            return;
        }
        handle.requestCatchUp();
    }

    /**
     * Explicitly forces a reconnect (useful for tests simulating connection drop).
     */
    public void forceDisconnectForTest() {
        Jedis conn;
        stateLock.lock();
        try {
            conn = activeSubConnection;
        } finally {
            stateLock.unlock();
        }
        if (conn != null) {
            closeQuietly(conn);
        }
    }

    @Override
    public void close() {
        Jedis connToClose;
        JedisPubSub pubSubToClose;
        Thread threadToJoin;
        stateLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            healthy = false;
            for (ChannelEntry entry : channels.values()) {
                if (entry.pendingAck != null) {
                    entry.pendingAck.complete(false);
                }
                for (SubHandle h : entry.subscribers) {
                    h.close();
                }
            }
            channels.clear();
            connToClose = activeSubConnection;
            pubSubToClose = activePubSub;
            activeSubConnection = null;
            activePubSub = null;
            threadToJoin = listenerThread;
            listenerThread = null;
        } finally {
            stateLock.unlock();
        }

        if (pubSubToClose != null) {
            try {
                if (pubSubToClose.isSubscribed()) {
                    pubSubToClose.unsubscribe();
                }
            } catch (RuntimeException ignored) {
                // Socket may already be broken
            }
        }
        if (connToClose != null) {
            closeQuietly(connToClose);
        }
        if (threadToJoin != null) {
            threadToJoin.interrupt();
            try {
                threadToJoin.join(1000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        reconnectScheduler.shutdownNow();
        HuskyExecutors.close(dispatchExecutor);
    }

    private void unsubscribeHandle(SubHandle handle) {
        if (!handle.closed.compareAndSet(false, true)) {
            return;
        }
        JedisPubSub pubSubToSend = null;
        boolean removeChannel = false;
        stateLock.lock();
        try {
            ChannelEntry entry = channels.get(handle.channel);
            if (entry != null) {
                entry.subscribers.remove(handle);
                if (entry.subscribers.isEmpty()) {
                    channels.remove(handle.channel);
                    removeChannel = true;
                    if (entry.pendingAck != null) {
                        entry.pendingAck.complete(false);
                    }
                    if (activePubSub != null && activePubSub.isSubscribed()) {
                        pubSubToSend = activePubSub;
                    }
                }
            }
        } finally {
            stateLock.unlock();
        }
        if (removeChannel && pubSubToSend != null) {
            sendLock.lock();
            try {
                if (pubSubToSend.isSubscribed()) {
                    pubSubToSend.unsubscribe(handle.channel);
                }
            } catch (RuntimeException ex) {
                LOG.debug("UNSUBSCRIBE failed: {}", ex.getMessage());
            } finally {
                sendLock.unlock();
            }
        }
    }

    private void startListenerLocked() {
        if (closed || listenerThread != null) {
            return;
        }
        long gen = generationSeq.incrementAndGet();
        listenerThread = HuskyExecutors.startThread("openhusky-redis-pubsub-listener-" + gen,
                () -> runListenerLoop(gen));
    }

    private void runListenerLoop(long generation) {
        while (!closed) {
            List<String> initialChannels;
            stateLock.lock();
            try {
                if (closed || channels.isEmpty()) {
                    listenerThread = null;
                    healthy = false;
                    return;
                }
                initialChannels = new ArrayList<>(channels.keySet());
            } finally {
                stateLock.unlock();
            }

            Jedis subConn = null;
            ScheduledFuture<?> masterWatch = null;
            JedisPubSub pubSub = new HubPubSub();
            try {
                var sentinel = connectionProvider.sentinelPool();
                var master = sentinel == null ? null : sentinel.getCurrentHostMaster();
                subConn = connectionProvider.openSubscriberConnection();
                if (sentinel != null) {
                    // 切主后旧主仍可能保持订阅连接，必须按命令池的新主重新订阅。
                    Jedis subscribed = subConn;
                    masterWatch = reconnectScheduler.scheduleWithFixedDelay(() -> {
                        if (!Objects.equals(master, sentinel.getCurrentHostMaster())) {
                            closeQuietly(subscribed);
                        }
                    }, 500, 500, TimeUnit.MILLISECONDS);
                }
                stateLock.lock();
                try {
                    if (closed) {
                        closeQuietly(subConn);
                        return;
                    }
                    activeSubConnection = subConn;
                    activePubSub = pubSub;
                } finally {
                    stateLock.unlock();
                }

                // Subscribe to all currently registered channels.
                String[] chArray = initialChannels.toArray(String[]::new);
                subConn.subscribe(pubSub, chArray);
            } catch (RuntimeException ex) {
                LOG.debug("Redis Pub/Sub listener disconnected: {}", ex.getMessage());
            } finally {
                if (masterWatch != null) masterWatch.cancel(false);
                markDegraded();
                stateLock.lock();
                try {
                    if (activePubSub == pubSub) {
                        activePubSub = null;
                    }
                    if (activeSubConnection == subConn) {
                        activeSubConnection = null;
                    }
                    for (ChannelEntry entry : channels.values()) {
                        entry.acked = false;
                    }
                } finally {
                    stateLock.unlock();
                }
                if (subConn != null) {
                    closeQuietly(subConn);
                }
            }

            stateLock.lock();
            try {
                if (closed || channels.isEmpty()) {
                    listenerThread = null;
                    return;
                }
            } finally {
                stateLock.unlock();
            }
            metrics.incPubSubReconnects();
            long delayMs = nextReconnectBackoffMs();
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (closed) {
                    return;
                }
            }
        }
    }

    private long nextReconnectBackoffMs() {
        long attempt;
        stateLock.lock();
        try {
            attempt = Math.min(reconnectAttempt++, 6);
        } finally {
            stateLock.unlock();
        }
        long base = Math.min(MAX_RECONNECT_BACKOFF_MS, MIN_RECONNECT_BACKOFF_MS << attempt);
        long jitter = ThreadLocalRandom.current().nextLong(Math.max(1L, base / 4));
        return Math.min(MAX_RECONNECT_BACKOFF_MS, base + jitter);
    }

    private void markDegraded() {
        boolean changed;
        stateLock.lock();
        try {
            changed = healthy;
            healthy = false;
        } finally {
            stateLock.unlock();
        }
        if (changed) {
            notifyHealthListeners();
        }
    }

    private void checkAllAckedAndMarkHealthy() {
        List<SubHandle> catchUpsToRun = null;
        boolean becameHealthy = false;
        stateLock.lock();
        try {
            if (closed || channels.isEmpty()) {
                return;
            }
            boolean allAcked = true;
            for (ChannelEntry entry : channels.values()) {
                if (!entry.acked) {
                    allAcked = false;
                    break;
                }
            }
            if (allAcked && !healthy) {
                reconnectAttempt = 0;
                catchUpsToRun = new ArrayList<>();
                for (ChannelEntry entry : channels.values()) {
                    for (SubHandle h : entry.subscribers) {
                        if (h.onCatchUp != null) {
                            catchUpsToRun.add(h);
                        }
                    }
                }
                // Run catch-up for all active channels before reporting healthy!
                if (catchUpsToRun.isEmpty()) {
                    healthy = true;
                    becameHealthy = true;
                }
            }
        } finally {
            stateLock.unlock();
        }

        if (catchUpsToRun != null && !catchUpsToRun.isEmpty()) {
            List<SubHandle> toRun = catchUpsToRun;
            try {
                dispatchExecutor.execute(() -> {
                    for (SubHandle h : toRun) {
                        h.runCatchUpNow();
                    }
                    boolean flipped = false;
                    stateLock.lock();
                    try {
                        if (!closed && !channels.isEmpty() && allChannelsAckedLocked()) {
                            healthy = true;
                            flipped = true;
                        }
                    } finally {
                        stateLock.unlock();
                    }
                    if (flipped) {
                        notifyHealthListeners();
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // Closing
            }
        } else if (becameHealthy) {
            notifyHealthListeners();
        }
    }

    private boolean allChannelsAckedLocked() {
        for (ChannelEntry entry : channels.values()) {
            if (!entry.acked) {
                return false;
            }
        }
        return true;
    }

    private void notifyHealthListeners() {
        for (Runnable listener : healthListeners) {
            try {
                dispatchExecutor.execute(listener);
            } catch (RejectedExecutionException ignored) {
                // Closing
            }
        }
    }

    private final class HubPubSub extends JedisPubSub {
        @Override
        public void onMessage(String channel, String message) {
            metrics.incPubSubNotifications();
            // Listener thread ONLY parses and enqueues bounded notifications — NEVER runs callbacks inline!
            List<SubHandle> targets;
            stateLock.lock();
            try {
                ChannelEntry entry = channels.get(channel);
                if (entry == null || entry.subscribers.isEmpty()) {
                    return;
                }
                targets = new ArrayList<>(entry.subscribers);
            } finally {
                stateLock.unlock();
            }
            for (SubHandle h : targets) {
                h.enqueue(message);
            }
        }

        @Override
        public void onSubscribe(String channel, int subscribedChannels) {
            CompletableFuture<Boolean> ackToComplete = null;
            List<String> lateChannels = null;
            stateLock.lock();
            try {
                ChannelEntry entry = channels.get(channel);
                if (entry != null) {
                    entry.acked = true;
                    ackToComplete = entry.pendingAck;
                    entry.pendingAck = null;
                }
                // Subscribe any channels added while connecting before this connection existed.
                for (Map.Entry<String, ChannelEntry> e : channels.entrySet()) {
                    if (!e.getValue().acked && e.getValue().pendingAck != null
                            && !e.getValue().pendingAck.isDone()
                            && !e.getKey().equals(channel)) {
                        if (lateChannels == null) {
                            lateChannels = new ArrayList<>();
                        }
                        lateChannels.add(e.getKey());
                    }
                }
            } finally {
                stateLock.unlock();
            }
            if (ackToComplete != null) {
                ackToComplete.complete(true);
            }
            if (lateChannels != null && !lateChannels.isEmpty()) {
                sendLock.lock();
                try {
                    if (this.isSubscribed()) {
                        this.subscribe(lateChannels.toArray(String[]::new));
                    }
                } catch (RuntimeException ex) {
                    LOG.debug("Failed to subscribe late channels: {}", ex.getMessage());
                    markDegraded();
                } finally {
                    sendLock.unlock();
                }
            }
            checkAllAckedAndMarkHealthy();
        }

        @Override
        public void onUnsubscribe(String channel, int subscribedChannels) {
            // No-op; cleanup already happened on stateLock.
        }
    }

    private static final class ChannelEntry {
        final String channel;
        final List<SubHandle> subscribers = new CopyOnWriteArrayList<>();
        boolean acked;
        CompletableFuture<Boolean> pendingAck;

        ChannelEntry(String channel) {
            this.channel = channel;
        }
    }

    public final class Subscription implements AutoCloseable {
        private final SubHandle handle;
        private final boolean initiallyAcked;

        Subscription(SubHandle handle, boolean initiallyAcked) {
            this.handle = handle;
            this.initiallyAcked = initiallyAcked;
        }

        public boolean initiallyAcked() {
            return initiallyAcked;
        }

        public void requestCatchUp() {
            scheduleCatchUp(handle);
        }

        @Override
        public void close() {
            unsubscribeHandle(handle);
        }
    }

    final class SubHandle {
        final String channel;
        final Consumer<String> onMessage;
        final Runnable onCatchUp;
        final int maxQueueSize;
        final AtomicBoolean closed = new AtomicBoolean(false);
        private final ReentrantLock queueLock = new ReentrantLock();
        private final java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        private boolean draining;
        private boolean catchUpPending;

        SubHandle(String channel, Consumer<String> onMessage, Runnable onCatchUp, int maxQueueSize) {
            this.channel = channel;
            this.onMessage = onMessage;
            this.onCatchUp = onCatchUp;
            this.maxQueueSize = maxQueueSize;
        }

        void enqueue(String message) {
            if (closed.get()) {
                return;
            }
            boolean startDrain = false;
            queueLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (queue.size() >= maxQueueSize) {
                    // Queue full: coalesce into a single catch-up!
                    queue.clear();
                    catchUpPending = true;
                    metrics.incCatchUpCoalesced();
                } else {
                    queue.addLast(message);
                }
                if (!draining) {
                    draining = true;
                    startDrain = true;
                }
            } finally {
                queueLock.unlock();
            }
            if (startDrain) {
                submitDrain();
            }
        }

        void requestCatchUp() {
            if (closed.get()) {
                return;
            }
            boolean startDrain = false;
            queueLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (catchUpPending) {
                    metrics.incCatchUpCoalesced();
                } else {
                    catchUpPending = true;
                }
                if (!draining) {
                    draining = true;
                    startDrain = true;
                }
            } finally {
                queueLock.unlock();
            }
            if (startDrain) {
                submitDrain();
            }
        }

        void runCatchUpNow() {
            if (closed.get() || onCatchUp == null) {
                return;
            }
            catchUpLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                metrics.incCatchUpRuns();
                onCatchUp.run();
            } catch (RuntimeException ex) {
                LOG.error("Pub/Sub catch-up callback failed on channel", ex);
            } finally {
                catchUpLock.unlock();
            }
        }

        private final ReentrantLock catchUpLock = new ReentrantLock();

        private void submitDrain() {
            try {
                dispatchExecutor.execute(this::drainLoop);
            } catch (RejectedExecutionException ignored) {
                queueLock.lock();
                try {
                    draining = false;
                } finally {
                    queueLock.unlock();
                }
            }
        }

        private void drainLoop() {
            while (true) {
                String nextMsg = null;
                boolean doCatchUp = false;
                queueLock.lock();
                try {
                    if (closed.get()) {
                        queue.clear();
                        catchUpPending = false;
                        draining = false;
                        return;
                    }
                    if (catchUpPending) {
                        catchUpPending = false;
                        doCatchUp = true;
                    } else if (!queue.isEmpty()) {
                        nextMsg = queue.pollFirst();
                    } else {
                        draining = false;
                        return;
                    }
                } finally {
                    queueLock.unlock();
                }

                if (doCatchUp && onCatchUp != null) {
                    catchUpLock.lock();
                    try {
                        if (!closed.get()) {
                            metrics.incCatchUpRuns();
                            onCatchUp.run();
                        }
                    } catch (RuntimeException ex) {
                        LOG.error("Pub/Sub subscriber callback failed on channel", ex);
                    } finally {
                        catchUpLock.unlock();
                    }
                } else if (nextMsg != null) {
                    try {
                        onMessage.accept(nextMsg);
                    } catch (RuntimeException ex) {
                        LOG.error("Pub/Sub subscriber callback failed on channel", ex);
                    }
                }
            }
        }

        void close() {
            queueLock.lock();
            try {
                closed.set(true);
                queue.clear();
                catchUpPending = false;
            } finally {
                queueLock.unlock();
            }
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
    }
}
