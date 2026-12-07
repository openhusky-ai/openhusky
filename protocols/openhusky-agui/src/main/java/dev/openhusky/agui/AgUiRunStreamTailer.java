package dev.openhusky.agui;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Package-private RFC-014 §3.3.1 gap-free subscribe-before-replay stream tailer
 * backing {@link AgUiRunner#streamRun}.
 */
final class AgUiRunStreamTailer {

    private static final int REPLAY_BATCH_SIZE = 500;
    private static final Object STREAM_TERMINAL_SENTINEL = new Object();
    private static final Object STREAM_ABORT_SENTINEL = new Object();

    private final AgUiRunner runner;

    AgUiRunStreamTailer(AgUiRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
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
        Objects.requireNonNull(sink, "sink");
        long effectiveAfterSeq = Math.max(0L, afterSequenceId);
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        String effectiveThreadId = runner.verifyStreamAccess(runId, threadId, principal);
        EventStreamLog eventStreamLog = runner.eventStreamLog();

        BlockingQueue<Object> liveQueue = new LinkedBlockingQueue<>();

        try (AutoCloseable eventSub = eventStreamLog.subscribe(runId, liveQueue::offer);
             AutoCloseable termSub = eventStreamLog.onTerminal(runId, () -> liveQueue.offer(STREAM_TERMINAL_SENTINEL));
             AutoCloseable abortReg = effectiveSignal.onAbort(() -> liveQueue.offer(STREAM_ABORT_SENTINEL))) {

            boolean cursorValid = eventStreamLog.hasCursor(runId, effectiveAfterSeq);
            long highWaterSeq = effectiveAfterSeq;

            if (!cursorValid) {
                emitReconstructedSnapshots(effectiveThreadId, sink);
                boolean hasLiveRun = !eventStreamLog.isTerminal(runId)
                        && (!eventStreamLog.readAfter(runId, 0L, 1).isEmpty()
                        || (effectiveThreadId != null && runner.isRunning(effectiveThreadId)));
                if (!hasLiveRun) {
                    return;
                }
                highWaterSeq = 0L;
            } else {
                ReplayResult replay = replayBufferedEvents(eventStreamLog, runId, highWaterSeq, effectiveSignal, sink);
                highWaterSeq = replay.highWaterSeq();
                if (replay.sawTerminalEvent()) {
                    return;
                }
                if (eventStreamLog.isTerminal(runId)) {
                    drainLiveQueue(liveQueue, highWaterSeq, sink);
                    return;
                }
            }

            tailLiveQueue(eventStreamLog, runId, liveQueue, highWaterSeq, effectiveSignal, sink);
        } catch (AbortSignal.AbortedException ignored) {
            // Normal tailer cancellation / client disconnect.
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed while streaming AG-UI run '" + runId + "'", ex);
        }
    }

    private record ReplayResult(long highWaterSeq, boolean sawTerminalEvent) {}

    private static ReplayResult replayBufferedEvents(
            EventStreamLog eventStreamLog,
            String runId,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        boolean sawTerminalEvent = false;
        while (true) {
            effectiveSignal.throwIfAborted();
            List<EventStreamLog.SequencedEvent> batch =
                    eventStreamLog.readAfter(runId, highWaterSeq, REPLAY_BATCH_SIZE);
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

    private static void tailLiveQueue(
            EventStreamLog eventStreamLog,
            String runId,
            BlockingQueue<Object> liveQueue,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        // Drain buffered live events deduplicating <= highWaterSeq, then tail live until terminal or abort.
        while (!effectiveSignal.isAborted()) {
            Object item;
            try {
                item = liveQueue.poll(100L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            if (item == null) {
                if (eventStreamLog.isTerminal(runId)) {
                    drainLiveQueue(liveQueue, highWaterSeq, sink);
                    return;
                }
                continue;
            }
            if (item == STREAM_ABORT_SENTINEL) {
                return;
            }
            if (item == STREAM_TERMINAL_SENTINEL) {
                drainLiveQueue(liveQueue, highWaterSeq, sink);
                return;
            }
            if (item instanceof EventStreamLog.SequencedEvent se) {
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

    private static long drainLiveQueue(
            BlockingQueue<Object> liveQueue,
            long highWaterSeq,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long current = highWaterSeq;
        Object tail;
        while ((tail = liveQueue.poll()) != null) {
            if (tail instanceof EventStreamLog.SequencedEvent se && se.sequenceId() > current) {
                sink.accept(se);
                current = se.sequenceId();
            }
        }
        return current;
    }
}
