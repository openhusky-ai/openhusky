package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.EventStreamLog.SequencedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Cross-pod background poller and ordered local subscriber dispatcher for {@link JdbcEventStreamLog}.
 *
 * <p>Exclusively owns {@code pollerLock}, the daemon polling scheduler, and all active event/terminal
 * subscription tables, ensuring strictly monotonic deduplicated delivery per subscriber.</p>
 */
final class JdbcEventStreamPoller implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcEventStreamLog.class);
    private static final int POLL_BATCH_SIZE = 500;

    @FunctionalInterface
    interface EventBatchReader {
        JdbcEventStreamLog.PollResult readAfterWithTerminal(String runId, long afterSequenceId, int limit);
    }

    private final Duration pollInterval;
    private final EventBatchReader batchReader;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<EventSubscription>> eventSubscriptions =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<TerminalSubscription>> terminalSubscriptions =
            new ConcurrentHashMap<>();
    private final Set<String> pendingImmediatePolls = ConcurrentHashMap.newKeySet();
    private final ReentrantLock pollerLock = new ReentrantLock();
    private volatile ScheduledExecutorService poller;
    private volatile boolean closed;
    private volatile boolean pollingPaused;

    JdbcEventStreamPoller(
            Duration pollInterval,
            EventBatchReader batchReader
    ) {
        this.pollInterval = pollInterval;
        this.batchReader = batchReader;
    }

    AutoCloseable subscribe(String runId, long initialSeq, Consumer<SequencedEvent> listener) {
        EventSubscription sub = new EventSubscription(listener, initialSeq);
        CopyOnWriteArrayList<EventSubscription> list = eventSubscriptions.computeIfAbsent(
                runId, ignored -> new CopyOnWriteArrayList<>());
        list.add(sub);
        ensurePollerRunning();
        return () -> {
            list.remove(sub);
            if (list.isEmpty()) {
                eventSubscriptions.remove(runId, list);
            }
        };
    }

    AutoCloseable onTerminal(String runId, Runnable listener) {
        TerminalSubscription sub = new TerminalSubscription(listener);
        CopyOnWriteArrayList<TerminalSubscription> list = terminalSubscriptions.computeIfAbsent(
                runId, ignored -> new CopyOnWriteArrayList<>());
        list.add(sub);
        ensurePollerRunning();
        return () -> {
            list.remove(sub);
            if (list.isEmpty()) {
                terminalSubscriptions.remove(runId, list);
            }
        };
    }

    void deliverToLocalSubscribers(String runId, SequencedEvent se) {
        CopyOnWriteArrayList<EventSubscription> subs = eventSubscriptions.get(runId);
        if (subs == null || subs.isEmpty()) {
            return;
        }
        boolean hasGap = false;
        for (EventSubscription sub : subs) {
            if (!sub.deliverLocalIfContiguous(runId, se)) {
                hasGap = true;
            }
        }
        if (hasGap) {
            requestPoll(runId);
        }
    }

    void onLocalTerminal(String runId, long finalLastSeq) {
        CopyOnWriteArrayList<TerminalSubscription> termSubs = terminalSubscriptions.get(runId);
        if (termSubs == null || termSubs.isEmpty()) {
            return;
        }
        CopyOnWriteArrayList<EventSubscription> eventSubs = eventSubscriptions.get(runId);
        if (eventSubs == null || eventSubs.isEmpty()) {
            notifyLocalTerminalSubscribers(runId);
            return;
        }
        boolean allCaughtUp = true;
        for (EventSubscription sub : eventSubs) {
            if (sub.lastDeliveredSeq < finalLastSeq) {
                allCaughtUp = false;
                break;
            }
        }
        if (allCaughtUp) {
            notifyLocalTerminalSubscribers(runId);
        } else {
            requestPoll(runId);
        }
    }

    void requestPoll(String runId) {
        if (closed || pollingPaused) {
            return;
        }
        ensurePollerRunning();
        ScheduledExecutorService exec = this.poller;
        if (exec == null || closed || pollingPaused) {
            return;
        }
        if (!pendingImmediatePolls.add(runId)) {
            return;
        }
        try {
            exec.execute(() -> {
                pendingImmediatePolls.remove(runId);
                if (closed || pollingPaused) {
                    return;
                }
                try {
                    pollSingleRun(runId);
                } catch (RuntimeException ex) {
                    if (!closed) {
                        LOG.debug("JDBC immediate event stream poll failed for runId={}: {}",
                                runId, ex.getMessage(), ex);
                    }
                }
            });
        } catch (RuntimeException ex) {
            pendingImmediatePolls.remove(runId);
            if (!closed) {
                LOG.debug("Failed to enqueue immediate event stream poll for runId={}: {}",
                        runId, ex.getMessage(), ex);
            }
        }
    }

    void pausePollingForTest() {
        pollingPaused = true;
        ScheduledExecutorService exec = this.poller;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // Best-effort barrier for any in-flight poll task
            }
        }
    }

    void resumePollingForTest() {
        pollingPaused = false;
        Set<String> runIds = new HashSet<>(eventSubscriptions.keySet());
        runIds.addAll(terminalSubscriptions.keySet());
        for (String runId : runIds) {
            requestPoll(runId);
        }
    }

    void notifyLocalTerminalSubscribers(String runId) {
        CopyOnWriteArrayList<TerminalSubscription> subs = terminalSubscriptions.get(runId);
        if (subs == null || subs.isEmpty()) {
            return;
        }
        for (TerminalSubscription sub : subs) {
            sub.fireOnce(runId);
        }
    }

    @Override
    public void close() {
        closed = true;
        pollerLock.lock();
        try {
            ScheduledExecutorService exec = this.poller;
            this.poller = null;
            if (exec != null) {
                exec.shutdownNow();
            }
        } finally {
            pollerLock.unlock();
        }
        pendingImmediatePolls.clear();
        eventSubscriptions.clear();
        terminalSubscriptions.clear();
    }

    private void ensurePollerRunning() {
        if (closed) {
            return;
        }
        if (poller == null) {
            pollerLock.lock();
            try {
                if (closed || poller != null) {
                    return;
                }
                ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "openhusky-jdbc-event-poller");
                    t.setDaemon(true);
                    return t;
                });
                long intervalMs = Math.max(1L, pollInterval.toMillis());
                exec.scheduleWithFixedDelay(this::pollSubscribedRunsSafe, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
                this.poller = exec;
            } finally {
                pollerLock.unlock();
            }
        }
    }

    private void pollSubscribedRunsSafe() {
        if (closed || pollingPaused) {
            return;
        }
        if (eventSubscriptions.isEmpty() && terminalSubscriptions.isEmpty()) {
            return;
        }
        Set<String> runIds = new HashSet<>(eventSubscriptions.keySet());
        runIds.addAll(terminalSubscriptions.keySet());
        for (String runId : runIds) {
            if (closed || pollingPaused) {
                return;
            }
            try {
                pollSingleRun(runId);
            } catch (RuntimeException ex) {
                if (!closed) {
                    LOG.debug("JDBC event stream poll failed for runId={}: {}", runId, ex.getMessage(), ex);
                }
            }
        }
    }

    private void pollSingleRun(String runId) {
        CopyOnWriteArrayList<EventSubscription> subs = eventSubscriptions.get(runId);
        CopyOnWriteArrayList<TerminalSubscription> termSubs = terminalSubscriptions.get(runId);
        boolean hasEventSubs = subs != null && !subs.isEmpty();
        boolean hasTermSubs = termSubs != null && !termSubs.isEmpty();
        if (!hasEventSubs && !hasTermSubs) {
            return;
        }

        boolean terminal = false;
        if (hasEventSubs) {
            long minSeq = Long.MAX_VALUE;
            for (EventSubscription sub : subs) {
                long s = sub.lastDeliveredSeq;
                if (s < minSeq) {
                    minSeq = s;
                }
            }
            if (minSeq != Long.MAX_VALUE) {
                long cursor = minSeq;
                while (!closed) {
                    JdbcEventStreamLog.PollResult pollResult =
                            batchReader.readAfterWithTerminal(runId, cursor, POLL_BATCH_SIZE);
                    terminal = pollResult.terminal();
                    List<SequencedEvent> batch = pollResult.events();
                    if (batch.isEmpty()) {
                        break;
                    }
                    for (SequencedEvent se : batch) {
                        for (EventSubscription sub : subs) {
                            sub.deliverFromPoller(runId, se);
                        }
                        cursor = se.sequenceId();
                    }
                    if (batch.size() < POLL_BATCH_SIZE) {
                        break;
                    }
                }
            } else if (hasTermSubs) {
                terminal = batchReader.readAfterWithTerminal(runId, Long.MAX_VALUE, 1).terminal();
            }
        } else {
            terminal = batchReader.readAfterWithTerminal(runId, Long.MAX_VALUE, 1).terminal();
        }

        if (terminal && hasTermSubs) {
            notifyLocalTerminalSubscribers(runId);
        }
    }

    private static final class EventSubscription {
        private final ReentrantLock deliveryLock = new ReentrantLock();
        private final Consumer<SequencedEvent> listener;
        private volatile long lastDeliveredSeq;

        EventSubscription(Consumer<SequencedEvent> listener, long initialSeq) {
            this.listener = listener;
            this.lastDeliveredSeq = initialSeq;
        }

        boolean deliverLocalIfContiguous(String runId, SequencedEvent se) {
            deliveryLock.lock();
            try {
                long seq = se.sequenceId();
                if (seq <= lastDeliveredSeq) {
                    return true;
                }
                if (seq != lastDeliveredSeq + 1L) {
                    return false;
                }
                lastDeliveredSeq = seq;
                try {
                    listener.accept(se);
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                }
                return true;
            } finally {
                deliveryLock.unlock();
            }
        }

        void deliverFromPoller(String runId, SequencedEvent se) {
            deliveryLock.lock();
            try {
                if (se.sequenceId() <= lastDeliveredSeq) {
                    return;
                }
                lastDeliveredSeq = se.sequenceId();
                try {
                    listener.accept(se);
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                }
            } finally {
                deliveryLock.unlock();
            }
        }
    }

    private static final class TerminalSubscription {
        private final Runnable listener;
        private final AtomicBoolean fired = new AtomicBoolean(false);

        TerminalSubscription(Runnable listener) {
            this.listener = listener;
        }

        void fireOnce(String runId) {
            if (fired.compareAndSet(false, true)) {
                try {
                    listener.run();
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog terminal listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                }
            }
        }
    }
}
