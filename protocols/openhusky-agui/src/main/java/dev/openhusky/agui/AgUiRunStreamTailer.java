package dev.openhusky.agui;

import dev.openhusky.agui.EventStreamLog.StreamIdentity;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Package-private RFC-014 §3.3.1 gap-free subscribe-before-replay stream tailer
 * backing {@link AgUiRunner#streamRun}.
 *
 * <p>Uses a bounded {@link BoundedTailBuffer} guarded by {@link ReentrantLock} + {@link Condition}
 * so slow consumers never cause unbounded heap growth, terminal/abort signals are never dropped,
 * and idle tailing wakes immediately on events or terminal notifications without busy polling.</p>
 */
final class AgUiRunStreamTailer {

    static final int DEFAULT_LIVE_QUEUE_CAPACITY = 512;
    static final Duration DEFAULT_LIVENESS_CHECK_INTERVAL = Duration.ofSeconds(30);

    private static final int REPLAY_BATCH_SIZE = 500;

    private final AgUiRunner runner;
    private final int liveQueueCapacity;
    private final Duration livenessCheckInterval;

    AgUiRunStreamTailer(AgUiRunner runner) {
        this(runner, DEFAULT_LIVE_QUEUE_CAPACITY, DEFAULT_LIVENESS_CHECK_INTERVAL);
    }

    AgUiRunStreamTailer(AgUiRunner runner, int liveQueueCapacity, Duration livenessCheckInterval) {
        this.runner = Objects.requireNonNull(runner, "runner");
        if (liveQueueCapacity <= 0) {
            throw new IllegalArgumentException("liveQueueCapacity must be positive: " + liveQueueCapacity);
        }
        Objects.requireNonNull(livenessCheckInterval, "livenessCheckInterval");
        if (livenessCheckInterval.isZero() || livenessCheckInterval.isNegative()) {
            throw new IllegalArgumentException("livenessCheckInterval must be positive: " + livenessCheckInterval);
        }
        this.liveQueueCapacity = liveQueueCapacity;
        this.livenessCheckInterval = livenessCheckInterval;
    }

    void streamRun(
            String runId,
            String threadId,
            Principal principal,
            long afterSequenceId,
            AbortSignal signal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        streamAuthorized(runId, runner.authorizeStream(runId, threadId, principal), afterSequenceId, signal, sink);
    }

    void streamAuthorized(String runId, StreamIdentity expected, long afterSequenceId, AbortSignal signal,
                          Consumer<EventStreamLog.SequencedEvent> sink) {
        Objects.requireNonNull(sink, "sink");
        long effectiveAfterSeq = Math.max(0L, afterSequenceId);
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        String effectiveThreadId = expected.sessionId();
        EventStreamLog eventStreamLog = runner.eventStreamLog();

        boolean durableLive = runner.reconcileDurableStream(runId, expected);
        if (!isCurrent(eventStreamLog, runId, expected)) {
            if (expected.incarnation() == null && eventStreamLog.streamMetadata(runId).isEmpty()) {
                emitReconstructedSnapshots(effectiveThreadId, sink);
            }
            return;
        }
        BoundedTailBuffer buffer = new BoundedTailBuffer(liveQueueCapacity);

        try (AutoCloseable eventSub = eventStreamLog.subscribe(runId, expected, frame -> {
                 if (expected.equals(frame.identity())) {
                     buffer.offer(frame);
                 } else if (!isCurrent(eventStreamLog, runId, expected)) {
                     buffer.markAborted();
                 }
             });
             AutoCloseable termSub = eventStreamLog.onTerminal(runId, expected, () -> {
                 var meta = eventStreamLog.streamMetadata(runId).orElse(null);
                 if (meta == null || !expected.equals(meta.identity())) {
                     buffer.markAborted();
                 } else if (meta.isTerminal()) {
                     buffer.markTerminal();
                 }
             });
             AutoCloseable abortReg = effectiveSignal.onAbort(buffer::markAborted)) {

            if (effectiveSignal.isAborted() || !isCurrent(eventStreamLog, runId, expected)) {
                return;
            }

            boolean cursorValid = eventStreamLog.hasCursor(runId, effectiveAfterSeq);
            long highWaterSeq = effectiveAfterSeq;

            if (!cursorValid) {
                if (durableLive && effectiveAfterSeq == 0L) {
                    // Durable turn is queued/starting before its first event — wait cleanly without synthetic snapshot fallback.
                    highWaterSeq = 0L;
                } else {
                    emitReconstructedSnapshots(effectiveThreadId, sink);
                    boolean hasLiveRun = !isExpectedTerminal(eventStreamLog, runId, expected)
                            && (durableLive
                            || !eventStreamLog.readAfter(runId, expected, 0L, 1).isEmpty()
                            || (effectiveThreadId != null && runner.isRunning(effectiveThreadId)));
                    if (!hasLiveRun) {
                        return;
                    }
                    highWaterSeq = 0L;
                }
            } else {
                ReplayResult replay = replayBufferedEvents(eventStreamLog, runId, expected, highWaterSeq, effectiveSignal, sink);
                highWaterSeq = replay.highWaterSeq();
                if (replay.sawTerminalEvent() || !isCurrent(eventStreamLog, runId, expected)) {
                    return;
                }
                if (isExpectedTerminal(eventStreamLog, runId, expected)) {
                    ReplayResult finalReplay = replayBufferedEvents(
                            eventStreamLog, runId, expected, highWaterSeq, effectiveSignal, sink);
                    highWaterSeq = finalReplay.highWaterSeq();
                    drainBuffer(buffer, highWaterSeq, sink);
                    return;
                }
            }

            tailLiveBuffer(eventStreamLog, runId, expected, buffer, highWaterSeq, effectiveSignal, sink);
        } catch (AbortSignal.AbortedException ignored) {
            // Normal tailer cancellation / client disconnect.
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed while streaming AG-UI run '" + runId + "'", ex);
        }
    }

    private static boolean isCurrent(EventStreamLog log, String runId, StreamIdentity expected) {
        return log.streamMetadata(runId).map(metadata -> expected.equals(metadata.identity())).orElse(false);
    }

    private static boolean isExpectedTerminal(EventStreamLog log, String runId, StreamIdentity expected) {
        return log.streamMetadata(runId)
                .map(metadata -> expected.equals(metadata.identity()) && metadata.isTerminal())
                .orElse(false);
    }

    private record ReplayResult(long highWaterSeq, boolean sawTerminalEvent) {}

    private static ReplayResult replayBufferedEvents(
            EventStreamLog eventStreamLog,
            String runId,
            StreamIdentity expected,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        boolean sawTerminalEvent = false;
        while (true) {
            effectiveSignal.throwIfAborted();
            List<EventStreamLog.SequencedEvent> batch =
                    eventStreamLog.readAfter(runId, expected, highWaterSeq, REPLAY_BATCH_SIZE);
            if (batch.isEmpty()) {
                break;
            }
            for (EventStreamLog.SequencedEvent se : batch) {
                effectiveSignal.throwIfAborted();
                if (se.sequenceId() > highWaterSeq) {
                    sink.accept(se);
                    highWaterSeq = se.sequenceId();
                    if (se.event() instanceof AgUiEvent.RunFinished) {
                        sawTerminalEvent = true;
                    }
                }
            }
            if (batch.size() < REPLAY_BATCH_SIZE) {
                break;
            }
        }
        return new ReplayResult(highWaterSeq, sawTerminalEvent);
    }

    private void tailLiveBuffer(
            EventStreamLog eventStreamLog,
            String runId,
            StreamIdentity expected,
            BoundedTailBuffer buffer,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        long timeoutNanos = livenessCheckInterval.toNanos();
        String effectiveThreadId = expected.sessionId();

        while (!effectiveSignal.isAborted()) {
            PollOutcome outcome;
            try {
                outcome = buffer.pollOrAwait(timeoutNanos);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }

            if (outcome.kind() == PollOutcome.Kind.ABORTED || !isCurrent(eventStreamLog, runId, expected)) {
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.TERMINAL) {
                ReplayResult finalReplay = replayBufferedEvents(
                        eventStreamLog, runId, expected, highWaterSeq, effectiveSignal, sink);
                highWaterSeq = finalReplay.highWaterSeq();
                drainBuffer(buffer, highWaterSeq, sink);
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.OVERFLOW) {
                if (eventStreamLog.hasCursor(runId, highWaterSeq)) {
                    ReplayResult catchUp = replayBufferedEvents(
                            eventStreamLog, runId, expected, highWaterSeq, effectiveSignal, sink);
                    highWaterSeq = catchUp.highWaterSeq();
                    if (catchUp.sawTerminalEvent()) {
                        return;
                    }
                } else {
                    emitReconstructedSnapshots(effectiveThreadId, sink);
                    ReplayResult catchUp = replayBufferedEvents(
                            eventStreamLog, runId, expected, highWaterSeq, effectiveSignal, sink);
                    highWaterSeq = catchUp.highWaterSeq();
                    if (catchUp.sawTerminalEvent()) {
                        return;
                    }
                    if (isExpectedTerminal(eventStreamLog, runId, expected)) {
                        drainBuffer(buffer, highWaterSeq, sink);
                        return;
                    }
                }
                continue;
            }
            if (outcome.kind() == PollOutcome.Kind.TIMEOUT) {
                boolean durableLive = runner.reconcileDurableStream(runId, expected);
                boolean shouldExit = isExpectedTerminal(eventStreamLog, runId, expected)
                        || (!durableLive && effectiveThreadId != null && !runner.isRunning(effectiveThreadId));
                if (shouldExit) {
                    ReplayResult finalReplay = replayBufferedEvents(
                            eventStreamLog, runId, expected, highWaterSeq, effectiveSignal, sink);
                    highWaterSeq = finalReplay.highWaterSeq();
                    drainBuffer(buffer, highWaterSeq, sink);
                    return;
                }
                continue;
            }

            // PollOutcome.Kind.EVENT
            EventStreamLog.SequencedEvent se = outcome.event();
            if (se.sequenceId() <= highWaterSeq) {
                continue;
            }
            sink.accept(se);
            highWaterSeq = se.sequenceId();
            if (se.event() instanceof AgUiEvent.RunFinished) {
                return;
            }
        }
    }

    private void emitReconstructedSnapshots(
            String threadId,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (threadId == null || threadId.isBlank()) {
            return;
        }
        if (runner.runtime().sessionStore().getHeader(threadId).isEmpty()) {
            return;
        }
        List<SessionEntry> branch = runner.runtime().sessionStore().getActiveBranch(threadId);
        SessionProjection projection = SessionProjector.project(branch);
        Map<String, Object> stateMap = new LinkedHashMap<>(projection.state());
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, new AgUiEvent.StateSnapshot(stateMap, System.currentTimeMillis(), Map.of())));
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, AgUiSessionProjector.toMessagesSnapshot(branch)));
    }

    private static long drainBuffer(
            BoundedTailBuffer buffer,
            long highWaterSeq,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long current = highWaterSeq;
        EventStreamLog.SequencedEvent tail;
        while ((tail = buffer.pollImmediate()) != null) {
            if (tail.sequenceId() > current) {
                sink.accept(tail);
                current = tail.sequenceId();
            }
        }
        return current;
    }

    private record PollOutcome(Kind kind, EventStreamLog.SequencedEvent event) {
        enum Kind { EVENT, OVERFLOW, TERMINAL, ABORTED, TIMEOUT }

        static final PollOutcome OVERFLOW = new PollOutcome(Kind.OVERFLOW, null);
        static final PollOutcome TERMINAL = new PollOutcome(Kind.TERMINAL, null);
        static final PollOutcome ABORTED = new PollOutcome(Kind.ABORTED, null);
        static final PollOutcome TIMEOUT = new PollOutcome(Kind.TIMEOUT, null);

        static PollOutcome event(EventStreamLog.SequencedEvent event) {
            return new PollOutcome(Kind.EVENT, event);
        }
    }

    private static final class BoundedTailBuffer {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition signal = lock.newCondition();
        private final ArrayDeque<EventStreamLog.SequencedEvent> queue;
        private final int capacity;
        private boolean overflowed;
        private boolean terminal;
        private boolean aborted;

        BoundedTailBuffer(int capacity) {
            this.capacity = capacity;
            this.queue = new ArrayDeque<>(Math.min(capacity, 64));
        }

        void offer(EventStreamLog.SequencedEvent event) {
            if (event == null) {
                return;
            }
            lock.lock();
            try {
                if (aborted || overflowed) {
                    return;
                }
                if (queue.size() < capacity) {
                    queue.addLast(event);
                    signal.signal();
                } else {
                    queue.clear();
                    overflowed = true;
                    signal.signal();
                }
            } finally {
                lock.unlock();
            }
        }

        void markTerminal() {
            lock.lock();
            try {
                terminal = true;
                signal.signal();
            } finally {
                lock.unlock();
            }
        }

        void markAborted() {
            lock.lock();
            try {
                aborted = true;
                queue.clear();
                signal.signal();
            } finally {
                lock.unlock();
            }
        }

        EventStreamLog.SequencedEvent pollImmediate() {
            lock.lock();
            try {
                return queue.pollFirst();
            } finally {
                lock.unlock();
            }
        }

        PollOutcome pollOrAwait(long timeoutNanos) throws InterruptedException {
            lock.lock();
            try {
                long remaining = timeoutNanos;
                while (true) {
                    if (aborted) {
                        return PollOutcome.ABORTED;
                    }
                    if (overflowed) {
                        overflowed = false;
                        queue.clear();
                        return PollOutcome.OVERFLOW;
                    }
                    EventStreamLog.SequencedEvent next = queue.pollFirst();
                    if (next != null) {
                        return PollOutcome.event(next);
                    }
                    if (terminal) {
                        return PollOutcome.TERMINAL;
                    }
                    if (remaining <= 0L) {
                        return PollOutcome.TIMEOUT;
                    }
                    remaining = signal.awaitNanos(remaining);
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
