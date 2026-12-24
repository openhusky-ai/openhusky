package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.EventStreamLog.SequencedEvent;
import dev.openhusky.agui.EventStreamLog.StreamIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

/**
 * Cross-pod background poller and ordered local subscriber dispatcher for {@link JdbcEventStreamLog}.
 *
 * <p>Exclusively owns {@code pollerLock}, the daemon polling scheduler, and all active event/terminal
 * subscription tables, ensuring strictly monotonic deduplicated delivery per subscriber.</p>
 */
final class JdbcEventStreamPoller implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcEventStreamLog.class);
    private static final int META_CHUNK_SIZE = 100;
    private static final int EVENT_CHUNK_SIZE = 32;
    private static final int POLL_BATCH_SIZE = 500;
    private static final int READINESS_CAUGHT_UP = 0;
    private static final int READINESS_IN_FLIGHT = 1;
    private static final int READINESS_NEEDS_POLL = 2;

    @FunctionalInterface
    interface EventBatchReader {
        JdbcEventStreamLog.PollResult readAfterWithTerminal(
                String runId,
                long afterSequenceId,
                int limit,
                ToLongFunction<StreamIdentity> cursorResolver
        );
    }

    @FunctionalInterface
    interface StreamMetaBatchReader {
        Map<String, JdbcEventStreamLog.RunStreamMetaRow> readStreamMetaBatch(List<String> runIds);
    }

    @FunctionalInterface
    interface EventMultiBatchReader {
        JdbcEventStreamLog.BatchedEventBatch readEventsBatch(
                List<JdbcEventStreamLog.DirtyRunCursor> dirtyRuns,
                int limit
        );
    }

    private final Duration pollInterval;
    private final EventBatchReader batchReader;
    private final StreamMetaBatchReader metaBatchReader;
    private final EventMultiBatchReader multiBatchReader;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<EventSubscription>> eventSubscriptions =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<TerminalSubscription>> terminalSubscriptions =
            new ConcurrentHashMap<>();
    private final Set<String> pendingImmediatePolls = ConcurrentHashMap.newKeySet();
    private final Set<String> deferredTerminalRuns = ConcurrentHashMap.newKeySet();
    private final ReentrantLock pollerLock = new ReentrantLock();
    private volatile ScheduledExecutorService poller;
    private volatile boolean closed;
    private volatile boolean pollingPaused;

    JdbcEventStreamPoller(
            Duration pollInterval,
            EventBatchReader batchReader,
            StreamMetaBatchReader metaBatchReader,
            EventMultiBatchReader multiBatchReader
    ) {
        this.pollInterval = pollInterval;
        this.batchReader = batchReader;
        this.metaBatchReader = metaBatchReader;
        this.multiBatchReader = multiBatchReader;
    }

    AutoCloseable subscribe(String runId, long initialSeq, Consumer<SequencedEvent> listener) {
        return subscribe(runId, null, initialSeq, listener);
    }

    AutoCloseable subscribe(String runId, StreamIdentity expected, long initialSeq, Consumer<SequencedEvent> listener) {
        EventSubscription sub = new EventSubscription(expected, listener, initialSeq);
        eventSubscriptions.compute(runId, (ignored, existing) -> {
            CopyOnWriteArrayList<EventSubscription> list =
                    existing != null ? existing : new CopyOnWriteArrayList<>();
            list.add(sub);
            return list;
        });
        ensurePollerRunning();
        return () -> {
            eventSubscriptions.computeIfPresent(runId, (ignored, existing) -> {
                existing.remove(sub);
                return existing.isEmpty() ? null : existing;
            });
            if (deferredTerminalRuns.remove(runId)) {
                requestPoll(runId);
            }
        };
    }

    AutoCloseable onTerminal(String runId, Runnable listener) {
        return onTerminal(runId, null, listener);
    }

    AutoCloseable onTerminal(String runId, StreamIdentity expected, Runnable listener) {
        TerminalSubscription sub = new TerminalSubscription(expected, listener);
        terminalSubscriptions.compute(runId, (ignored, existing) -> {
            CopyOnWriteArrayList<TerminalSubscription> list =
                    existing != null ? existing : new CopyOnWriteArrayList<>();
            list.add(sub);
            return list;
        });
        ensurePollerRunning();
        return () -> terminalSubscriptions.computeIfPresent(runId, (ignored, existing) -> {
            existing.remove(sub);
            return existing.isEmpty() ? null : existing;
        });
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

    void onLocalTerminal(String runId, long finalLastSeq, StreamIdentity terminalIdentity) {
        tryNotifyTerminalOrDefer(runId, terminalIdentity, finalLastSeq);
    }

    private void tryNotifyTerminalOrDefer(String runId, StreamIdentity terminalIdentity, long finalLastSeq) {
        CopyOnWriteArrayList<TerminalSubscription> termSubs = terminalSubscriptions.get(runId);
        if (termSubs == null || termSubs.isEmpty()) {
            return;
        }
        boolean hasMatchingTermSub = false;
        for (TerminalSubscription sub : termSubs) {
            if (sub.matches(terminalIdentity)) {
                hasMatchingTermSub = true;
                break;
            }
        }
        if (!hasMatchingTermSub) {
            return;
        }
        CopyOnWriteArrayList<EventSubscription> eventSubs = eventSubscriptions.get(runId);
        if (eventSubs == null || eventSubs.isEmpty()) {
            notifyLocalTerminalSubscribers(runId, terminalIdentity);
            return;
        }
        int readiness = checkEventSubscribersReadiness(eventSubs, terminalIdentity, finalLastSeq);
        if (readiness == READINESS_NEEDS_POLL) {
            requestPoll(runId);
            return;
        }
        if (readiness == READINESS_IN_FLIGHT) {
            deferredTerminalRuns.add(runId);
            int recheck = checkEventSubscribersReadiness(eventSubscriptions.get(runId), terminalIdentity, finalLastSeq);
            if (recheck == READINESS_NEEDS_POLL) {
                deferredTerminalRuns.remove(runId);
                requestPoll(runId);
                return;
            }
            if (recheck == READINESS_IN_FLIGHT) {
                return;
            }
            deferredTerminalRuns.remove(runId);
        }
        notifyLocalTerminalSubscribers(runId, terminalIdentity);
    }

    private static int checkEventSubscribersReadiness(
            CopyOnWriteArrayList<EventSubscription> eventSubs,
            StreamIdentity terminalIdentity,
            long finalLastSeq
    ) {
        if (eventSubs == null || eventSubs.isEmpty()) {
            return READINESS_CAUGHT_UP;
        }
        boolean inFlight = false;
        for (EventSubscription sub : eventSubs) {
            if (!sub.matches(terminalIdentity)) {
                continue;
            }
            if (sub.lastDeliveredSeq < finalLastSeq) {
                return READINESS_NEEDS_POLL;
            }
            if (!sub.isCaughtUp(finalLastSeq)) {
                inFlight = true;
            }
        }
        return inFlight ? READINESS_IN_FLIGHT : READINESS_CAUGHT_UP;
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

    void notifyLocalTerminalSubscribers(String runId, StreamIdentity terminalIdentity) {
        CopyOnWriteArrayList<TerminalSubscription> subs = terminalSubscriptions.get(runId);
        if (subs == null || subs.isEmpty()) {
            return;
        }
        for (TerminalSubscription sub : subs) {
            if (sub.matches(terminalIdentity)) {
                sub.fireOnce(runId);
            }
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
        deferredTerminalRuns.clear();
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
        Set<String> runIdSet = new HashSet<>(eventSubscriptions.keySet());
        runIdSet.addAll(terminalSubscriptions.keySet());
        if (runIdSet.isEmpty()) {
            return;
        }
        List<String> runIds = new ArrayList<>(runIdSet);
        List<JdbcEventStreamLog.DirtyRunCursor> dirtyRuns = new ArrayList<>();

        // Stage 1: chunked metadata probe (100 runs per IN (...) query)
        for (int start = 0; start < runIds.size(); start += META_CHUNK_SIZE) {
            if (closed || pollingPaused) {
                return;
            }
            int end = Math.min(runIds.size(), start + META_CHUNK_SIZE);
            List<String> metaChunk = runIds.subList(start, end);
            Map<String, JdbcEventStreamLog.RunStreamMetaRow> metaMap;
            try {
                metaMap = metaBatchReader.readStreamMetaBatch(metaChunk);
            } catch (RuntimeException ex) {
                if (!closed) {
                    LOG.debug("JDBC batched stream metadata poll failed: {}", ex.getMessage(), ex);
                }
                continue;
            }
            for (String runId : metaChunk) {
                JdbcEventStreamLog.RunStreamMetaRow meta = metaMap.get(runId);
                if (meta == null) {
                    continue;
                }
                CopyOnWriteArrayList<EventSubscription> subs = eventSubscriptions.get(runId);
                boolean hasEventSubs = subs != null && !subs.isEmpty();
                if (!hasEventSubs) {
                    if (meta.terminal()) {
                        tryNotifyTerminalOrDefer(runId, meta.identity(), meta.lastSeq());
                    }
                    continue;
                }
                long minSeq = minSeqForIdentity(subs, meta.identity());
                if (minSeq == Long.MAX_VALUE || meta.lastSeq() <= minSeq) {
                    if (meta.terminal()) {
                        tryNotifyTerminalOrDefer(runId, meta.identity(), meta.lastSeq());
                    }
                    continue;
                }
                dirtyRuns.add(new JdbcEventStreamLog.DirtyRunCursor(
                        runId, meta.identity(), minSeq, meta.terminal(), meta.lastSeq(), meta.trimmedThroughSeq()));
            }
        }

        if (dirtyRuns.isEmpty() || closed || pollingPaused) {
            return;
        }
        dirtyRuns.sort(Comparator.comparing(JdbcEventStreamLog.DirtyRunCursor::runId));

        // Stage 2: chunked dirty-run event batch fetch (32 runs, LIMIT 500 per query)
        for (int start = 0; start < dirtyRuns.size(); start += EVENT_CHUNK_SIZE) {
            if (closed || pollingPaused) {
                return;
            }
            int end = Math.min(dirtyRuns.size(), start + EVENT_CHUNK_SIZE);
            List<JdbcEventStreamLog.DirtyRunCursor> eventChunk = dirtyRuns.subList(start, end);
            JdbcEventStreamLog.BatchedEventBatch batch;
            try {
                batch = multiBatchReader.readEventsBatch(eventChunk, POLL_BATCH_SIZE);
            } catch (RuntimeException ex) {
                if (!closed) {
                    LOG.debug("JDBC batched stream event poll failed: {}", ex.getMessage(), ex);
                }
                for (JdbcEventStreamLog.DirtyRunCursor cursor : eventChunk) {
                    requestPoll(cursor.runId());
                }
                continue;
            }

            boolean truncated = batch.totalRows() >= POLL_BATCH_SIZE && batch.lastSeenRunId() != null;
            for (JdbcEventStreamLog.DirtyRunCursor cursor : eventChunk) {
                if (closed || pollingPaused) {
                    return;
                }
                String runId = cursor.runId();
                if (batch.identityMismatchedRunIds().contains(runId)) {
                    requestPoll(runId);
                    continue;
                }
                List<SequencedEvent> events = batch.eventsByRunId().getOrDefault(runId, List.of());
                long trimmedThrough = Math.max(
                        cursor.trimmedThroughSeq(),
                        batch.trimmedThroughByRunId().getOrDefault(runId, cursor.trimmedThroughSeq()));
                long lastSeq = Math.max(
                        cursor.lastSeq(),
                        batch.lastSeqByRunId().getOrDefault(runId, cursor.lastSeq()));
                boolean terminal = cursor.terminal() || batch.terminalRunIds().contains(runId);

                boolean hasGap = false;
                CopyOnWriteArrayList<EventSubscription> subs = eventSubscriptions.get(runId);
                if (subs != null && !subs.isEmpty()) {
                    for (SequencedEvent se : events) {
                        for (EventSubscription sub : subs) {
                            if (!sub.deliverFromPoller(runId, se, trimmedThrough)) {
                                hasGap = true;
                            }
                        }
                    }
                }

                long maxDeliveredSeq = events.isEmpty()
                        ? cursor.afterSeq()
                        : events.get(events.size() - 1).sequenceId();
                boolean maybeTruncated = truncated
                        && (runId.equals(batch.lastSeenRunId())
                        || events.isEmpty()
                        || maxDeliveredSeq < lastSeq);
                if (hasGap || maybeTruncated) {
                    requestPoll(runId);
                } else if (terminal) {
                    tryNotifyTerminalOrDefer(runId, cursor.expectedIdentity(), lastSeq);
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
        StreamIdentity terminalIdentity = null;
        long terminalLastSeq = 0L;
        boolean hasGap = false;
        if (hasEventSubs) {
            long cursor = 0L;
            StreamIdentity passIdentity = null;
            int identityRestarts = 0;
            while (!closed) {
                StreamIdentity expectedPass = passIdentity;
                long queryCursor = cursor;
                boolean[] skippedQuery = new boolean[1];
                ToLongFunction<StreamIdentity> cursorResolver = id -> {
                    long matchingMin = minSeqForIdentity(eventSubscriptions.get(runId), id);
                    if (matchingMin == Long.MAX_VALUE) {
                        skippedQuery[0] = true;
                        return Long.MAX_VALUE;
                    }
                    if (expectedPass != null && expectedPass.equals(id)) {
                        return queryCursor;
                    }
                    return matchingMin;
                };
                JdbcEventStreamLog.PollResult pollResult =
                        batchReader.readAfterWithTerminal(runId, queryCursor, POLL_BATCH_SIZE, cursorResolver);
                StreamIdentity resultIdentity = pollResult.identity();
                if (resultIdentity == null) {
                    terminal = false;
                    terminalIdentity = null;
                    terminalLastSeq = 0L;
                    break;
                }
                CopyOnWriteArrayList<EventSubscription> liveSubs = eventSubscriptions.get(runId);
                if (skippedQuery[0]) {
                    long matchingMin = minSeqForIdentity(liveSubs, resultIdentity);
                    if (matchingMin == Long.MAX_VALUE) {
                        terminal = pollResult.terminal();
                        terminalIdentity = resultIdentity;
                        terminalLastSeq = pollResult.lastSeq();
                        break;
                    }
                    if (++identityRestarts > 4) {
                        requestPoll(runId);
                        return;
                    }
                    passIdentity = resultIdentity;
                    cursor = matchingMin;
                    continue;
                }
                if (passIdentity == null) {
                    passIdentity = resultIdentity;
                } else if (!passIdentity.equals(resultIdentity)) {
                    if (++identityRestarts > 4) {
                        requestPoll(runId);
                        return;
                    }
                    passIdentity = resultIdentity;
                }
                terminal = pollResult.terminal();
                terminalIdentity = resultIdentity;
                terminalLastSeq = pollResult.lastSeq();
                List<SequencedEvent> batch = pollResult.events();
                if (batch.isEmpty()) {
                    break;
                }
                CopyOnWriteArrayList<EventSubscription> deliverySubs = liveSubs != null ? liveSubs : subs;
                long trimmedThrough = pollResult.trimmedThroughSeq();
                for (SequencedEvent se : batch) {
                    for (EventSubscription sub : deliverySubs) {
                        if (!sub.deliverFromPoller(runId, se, trimmedThrough)) {
                            hasGap = true;
                        }
                    }
                    cursor = se.sequenceId();
                }
                if (batch.size() < POLL_BATCH_SIZE) {
                    break;
                }
            }
        } else {
            JdbcEventStreamLog.PollResult pollResult =
                    batchReader.readAfterWithTerminal(runId, Long.MAX_VALUE, 1, null);
            terminal = pollResult.terminal();
            terminalIdentity = pollResult.identity();
            terminalLastSeq = pollResult.lastSeq();
        }

        if (hasGap) {
            requestPoll(runId);
        } else if (terminal && terminalIdentity != null) {
            tryNotifyTerminalOrDefer(runId, terminalIdentity, terminalLastSeq);
        }
    }

    private static long minSeqForIdentity(CopyOnWriteArrayList<EventSubscription> subs, StreamIdentity identity) {
        if (subs == null || subs.isEmpty()) {
            return Long.MAX_VALUE;
        }
        long minSeq = Long.MAX_VALUE;
        for (EventSubscription sub : subs) {
            if (sub.matches(identity)) {
                long s = sub.lastDeliveredSeq;
                if (s < minSeq) {
                    minSeq = s;
                }
            }
        }
        return minSeq;
    }

    private final class EventSubscription {
        private final ReentrantLock deliveryLock = new ReentrantLock();
        private final StreamIdentity expected;
        private final Consumer<SequencedEvent> listener;
        private volatile long lastDeliveredSeq;
        private volatile long completedDeliveredSeq;
        private volatile int activeDeliveries;

        EventSubscription(StreamIdentity expected, Consumer<SequencedEvent> listener, long initialSeq) {
            this.expected = expected;
            this.listener = listener;
            this.lastDeliveredSeq = initialSeq;
            this.completedDeliveredSeq = initialSeq;
        }

        boolean matches(StreamIdentity identity) {
            return expected == null || expected.equals(identity);
        }

        boolean isCaughtUp(long requiredLastSeq) {
            return activeDeliveries == 0 && completedDeliveredSeq >= requiredLastSeq;
        }

        boolean deliverLocalIfContiguous(String runId, SequencedEvent se) {
            if (!matches(se.identity())) {
                return true;
            }
            boolean finishedTopLevel = false;
            deliveryLock.lock();
            try {
                long seq = se.sequenceId();
                if (seq <= lastDeliveredSeq) {
                    return true;
                }
                if (seq != lastDeliveredSeq + 1L) {
                    return false;
                }
                activeDeliveries = activeDeliveries + 1;
                lastDeliveredSeq = seq;
                try {
                    listener.accept(se);
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                } finally {
                    if (seq > completedDeliveredSeq) {
                        completedDeliveredSeq = seq;
                    }
                    int remaining = activeDeliveries - 1;
                    activeDeliveries = remaining;
                    finishedTopLevel = (remaining == 0);
                }
                return true;
            } finally {
                deliveryLock.unlock();
                if (finishedTopLevel && deferredTerminalRuns.remove(runId)) {
                    requestPoll(runId);
                }
            }
        }

        boolean deliverFromPoller(String runId, SequencedEvent se, long trimmedThroughSeq) {
            if (!matches(se.identity())) {
                return true;
            }
            boolean finishedTopLevel = false;
            deliveryLock.lock();
            try {
                long seq = se.sequenceId();
                if (seq <= lastDeliveredSeq) {
                    return true;
                }
                long expectedNextSeq = Math.max(lastDeliveredSeq, trimmedThroughSeq) + 1L;
                if (seq != expectedNextSeq) {
                    return false;
                }
                activeDeliveries = activeDeliveries + 1;
                lastDeliveredSeq = seq;
                try {
                    listener.accept(se);
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                } finally {
                    if (seq > completedDeliveredSeq) {
                        completedDeliveredSeq = seq;
                    }
                    int remaining = activeDeliveries - 1;
                    activeDeliveries = remaining;
                    finishedTopLevel = (remaining == 0);
                }
                return true;
            } finally {
                deliveryLock.unlock();
                if (finishedTopLevel && deferredTerminalRuns.remove(runId)) {
                    requestPoll(runId);
                }
            }
        }
    }

    private static final class TerminalSubscription {
        private final StreamIdentity expected;
        private final Runnable listener;
        private final AtomicBoolean fired = new AtomicBoolean(false);

        TerminalSubscription(StreamIdentity expected, Runnable listener) {
            this.expected = expected;
            this.listener = listener;
        }

        boolean matches(StreamIdentity terminalIdentity) {
            return expected == null || expected.equals(terminalIdentity);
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
