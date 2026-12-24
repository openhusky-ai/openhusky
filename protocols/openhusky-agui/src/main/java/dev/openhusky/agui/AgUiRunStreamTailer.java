package dev.openhusky.agui;

import dev.openhusky.agui.DurableStreamAccess.ReplayInspection;
import dev.openhusky.agui.DurableStreamAccess.ReplayStatus;
import dev.openhusky.agui.EventStreamLog.StreamIdentity;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.runtime.RunTerminationReason;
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
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Package-private RFC-014 §3.3.1 / RFC-031 §3.1.2 gap-free subscribe-before-replay stream tailer
 * backing {@link AgUiRunner#streamRun} and {@link AgUiRunner#streamTurn}.
 *
 * <p>Uses a bounded {@link BoundedTailBuffer} guarded by {@link ReentrantLock} + {@link Condition}
 * so slow consumers never cause unbounded heap growth, terminal/abort signals are never dropped,
 * and idle tailing wakes immediately on events or terminal notifications without busy polling.</p>
 */
final class AgUiRunStreamTailer {

    static final int DEFAULT_LIVE_QUEUE_CAPACITY = 512;
    static final Duration DEFAULT_LIVENESS_CHECK_INTERVAL = Duration.ofSeconds(30);

    private static final int REPLAY_BATCH_SIZE = 500;
    private static final String ERROR_STREAM_INCOMPLETE = "STREAM_INCOMPLETE";
    private static final String ERROR_STREAM_BACKEND_UNAVAILABLE = "STREAM_BACKEND_UNAVAILABLE";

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
        streamAuthorized(runId, runner.authorizeStream(runId, threadId, principal), principal,
                afterSequenceId, signal, sink);
    }

    void streamAuthorized(String runId, StreamIdentity expected, long afterSequenceId, AbortSignal signal,
                          Consumer<EventStreamLog.SequencedEvent> sink) {
        streamAuthorized(runId, expected, null, afterSequenceId, signal, sink);
    }

    void streamAuthorized(String runId, StreamIdentity expected, Principal principal,
                          long afterSequenceId, AbortSignal signal,
                          Consumer<EventStreamLog.SequencedEvent> sink) {
        Objects.requireNonNull(sink, "sink");
        long effectiveAfterSeq = Math.max(0L, afterSequenceId);
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        EventStreamLog eventStreamLog = runner.eventStreamLog();
        Optional<DurableStreamAccess> durableAccess = eventStreamLog.durableStreamAccess();
        if (durableAccess.isPresent()) {
            if (expected.incarnation() != null) {
                streamDurableWithAccess(runId, expected, principal, effectiveAfterSeq,
                        effectiveSignal, sink, eventStreamLog, durableAccess.get());
                return;
            }
            streamDirectWithAccess(runId, expected, effectiveAfterSeq, effectiveSignal, sink,
                    eventStreamLog, durableAccess.get());
            return;
        }

        String effectiveThreadId = expected.sessionId();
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

    /**
     * Direct (non-durable) stream tailing when backed by {@link DurableStreamAccess}:
     * never falls back to snapshots from another session if binding is missing or lost.
     */
    private void streamDirectWithAccess(
            String runId,
            StreamIdentity expected,
            long effectiveAfterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink,
            EventStreamLog eventStreamLog,
            DurableStreamAccess access
    ) {
        if (expected.sessionId() == null) {
            return;
        }
        BoundedTailBuffer buffer = new BoundedTailBuffer(liveQueueCapacity);
        try (AutoCloseable eventSub = eventStreamLog.subscribe(runId, expected, frame -> {
                 if (expected.equals(frame.identity())) {
                     buffer.offer(frame);
                 } else {
                     buffer.markAborted();
                 }
             });
             AutoCloseable termSub = eventStreamLog.onTerminal(runId, expected, () -> {
                 try {
                     var meta = eventStreamLog.streamMetadata(runId).orElse(null);
                     if (meta == null || !expected.equals(meta.identity())) {
                         buffer.markAborted();
                     } else if (meta.isTerminal()) {
                         buffer.markTerminal();
                     }
                 } catch (RuntimeException ex) {
                     buffer.markAborted();
                 }
             });
             AutoCloseable abortReg = effectiveSignal.onAbort(buffer::markAborted)) {

            if (effectiveSignal.isAborted()) {
                return;
            }
            ReplayInspection inspection = access.inspectReplay(runId, expected, effectiveAfterSeq, REPLAY_BATCH_SIZE);
            if (inspection.status() == ReplayStatus.MISSING
                    || inspection.status() == ReplayStatus.CONFLICT
                    || inspection.status() == ReplayStatus.UNAVAILABLE) {
                return;
            }
            long highWaterSeq = effectiveAfterSeq;
            if (inspection.status() == ReplayStatus.TRIMMED || inspection.status() == ReplayStatus.CORRUPTED) {
                return;
            }
            if (inspection.status() == ReplayStatus.REPLAYABLE) {
                ReplayBatchOutcome batch = deliverReplayBatch(
                        access, runId, expected, inspection, highWaterSeq, effectiveSignal, sink);
                if (batch.resyncReason != null || batch.aborted || batch.sawTerminalEvent) {
                    return;
                }
                highWaterSeq = batch.highWaterSeq;
                if (inspection.metadata() != null && inspection.metadata().isTerminal()) {
                    drainBuffer(buffer, highWaterSeq, sink);
                    return;
                }
            }
            tailDirectLiveWithAccess(eventStreamLog, access, runId, expected, buffer, highWaterSeq,
                    effectiveSignal, sink);
        } catch (AbortSignal.AbortedException ignored) {
            // Normal disconnect.
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed while streaming AG-UI direct run '" + runId + "'", ex);
        }
    }

    private void tailDirectLiveWithAccess(
            EventStreamLog eventStreamLog,
            DurableStreamAccess access,
            String runId,
            StreamIdentity expected,
            BoundedTailBuffer buffer,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        long timeoutNanos = livenessCheckInterval.toNanos();
        while (!effectiveSignal.isAborted()) {
            PollOutcome outcome;
            try {
                outcome = buffer.pollOrAwait(timeoutNanos);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.ABORTED) {
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.RESYNC_REQUIRED) {
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.TERMINAL
                    || outcome.kind() == PollOutcome.Kind.OVERFLOW
                    || outcome.kind() == PollOutcome.Kind.TIMEOUT) {
                ReplayInspection check = access.inspectReplay(runId, expected, highWaterSeq, REPLAY_BATCH_SIZE);
                if (check.status() == ReplayStatus.MISSING
                        || check.status() == ReplayStatus.CONFLICT
                        || check.status() == ReplayStatus.UNAVAILABLE
                        || check.status() == ReplayStatus.CORRUPTED
                        || check.status() == ReplayStatus.TRIMMED) {
                    return;
                }
                if (check.status() == ReplayStatus.REPLAYABLE) {
                    ReplayBatchOutcome batch = deliverReplayBatch(
                            access, runId, expected, check, highWaterSeq, effectiveSignal, sink);
                    if (batch.aborted || batch.resyncReason != null || batch.sawTerminalEvent) {
                        return;
                    }
                    highWaterSeq = batch.highWaterSeq;
                }
                if ((check.metadata() != null && check.metadata().isTerminal())
                        || (outcome.kind() == PollOutcome.Kind.TIMEOUT && !runner.isRunning(expected.sessionId()))) {
                    drainBuffer(buffer, highWaterSeq, sink);
                    return;
                }
                continue;
            }
            EventStreamLog.SequencedEvent se = outcome.event();
            if (se.sequenceId() <= highWaterSeq) {
                continue;
            }
            if (se.sequenceId() > highWaterSeq + 1L) {
                ReplayInspection catchUp = access.inspectReplay(runId, expected, highWaterSeq, REPLAY_BATCH_SIZE);
                if (catchUp.status() != ReplayStatus.REPLAYABLE) {
                    return;
                }
                ReplayBatchOutcome batch = deliverReplayBatch(
                        access, runId, expected, catchUp, highWaterSeq, effectiveSignal, sink);
                if (batch.aborted || batch.resyncReason != null || batch.sawTerminalEvent) {
                    return;
                }
                highWaterSeq = batch.highWaterSeq;
                continue;
            }
            sink.accept(se);
            highWaterSeq = se.sequenceId();
            if (se.event() instanceof AgUiEvent.RunFinished) {
                return;
            }
        }
    }

    /**
     * Durable stream tailing with {@link DurableStreamAccess}:
     * inspects stream existence, bounds, integrity, and flush proof atomically BEFORE any
     * terminal reconciliation that could touch the log, and distinguishes {@code ABORTED}
     * from {@code RESYNC_REQUIRED}.
     */
    private void streamDurableWithAccess(
            String runId,
            StreamIdentity expected,
            Principal principal,
            long effectiveAfterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink,
            EventStreamLog eventStreamLog,
            DurableStreamAccess access
    ) {
        BoundedTailBuffer buffer = new BoundedTailBuffer(liveQueueCapacity);
        try (AutoCloseable abortReg = effectiveSignal.onAbort(buffer::markAborted)) {
            if (effectiveSignal.isAborted()) {
                return;
            }

            // 1. Atomic inspection FIRST — before any reconciliation!
            ReplayInspection inspection = safeInspect(access, runId, expected, effectiveAfterSeq, REPLAY_BATCH_SIZE);
            Optional<TurnRecord> turnOpt = runner.durableTurn(runId, expected);
            if (turnOpt.isEmpty()) {
                return;
            }
            TurnRecord turn = turnOpt.get();

            if (inspection.status() == ReplayStatus.CONFLICT) {
                return;
            }
            if (inspection.status() == ReplayStatus.UNAVAILABLE) {
                emitDurableResync(runId, expected, principal, turn, ResyncReason.BACKEND_UNAVAILABLE, sink);
                return;
            }
            if (inspection.status() == ReplayStatus.MISSING) {
                if (turn.status() == TurnStatus.CANCELLED && turn.executionGeneration() == 0L) {
                    emitUnstartedCancelled(runId, expected, principal, turn, sink);
                    return;
                }
                boolean waitForInitialStream = effectiveAfterSeq == 0L
                        && !turn.status().isTerminal()
                        && (turn.isGenuinelyUnstarted() || turn.executionGeneration() == 1L);
                if (!waitForInitialStream) {
                    emitDurableResync(runId, expected, principal, turn, ResyncReason.INCOMPLETE, sink);
                    return;
                }
            }

            try (AutoCloseable eventSub = subscribeDurable(eventStreamLog, runId, expected, buffer);
                 AutoCloseable termSub = onTerminalDurable(eventStreamLog, runId, expected, buffer)) {

                if (effectiveSignal.isAborted()) {
                    return;
                }

                // 首次排队和已有日志共用回放校验，订阅期间任务可能已执行完毕。
                boolean waitedForWorker = false;
                while (true) {
                    turn = runner.durableTurn(runId, expected).orElse(null);
                    if (turn == null) return;
                    inspection = safeInspect(access, runId, expected, effectiveAfterSeq, REPLAY_BATCH_SIZE);
                    if (inspection.status() != ReplayStatus.MISSING || effectiveAfterSeq != 0) break;
                    if (turn.status() == TurnStatus.CANCELLED && turn.executionGeneration() == 0L) {
                        emitUnstartedCancelled(runId, expected, principal, turn, sink);
                        return;
                    }
                    if (!turn.isGenuinelyUnstarted()) {
                        if (waitedForWorker || turn.status() != TurnStatus.RUNNING || turn.executionGeneration() != 1L) break;
                        waitedForWorker = true;
                    }
                    PollOutcome wait = awaitQuietly(buffer, access.healthyCheckInterval().toNanos());
                    if (wait.kind() == PollOutcome.Kind.ABORTED || effectiveSignal.isAborted()) return;
                    if (wait.kind() == PollOutcome.Kind.RESYNC_REQUIRED) {
                        emitDurableResync(runId, expected, principal, turn, wait.resyncReason(), sink);
                        return;
                    }
                }
                if (inspection.status() == ReplayStatus.CONFLICT) {
                    return;
                }
                if (inspection.status() == ReplayStatus.UNAVAILABLE) {
                    emitDurableResync(runId, expected, principal, turn, ResyncReason.BACKEND_UNAVAILABLE, sink);
                    return;
                }
                if (inspection.status() == ReplayStatus.MISSING
                        || inspection.status() == ReplayStatus.TRIMMED
                        || inspection.status() == ReplayStatus.CORRUPTED) {
                    emitDurableResync(runId, expected, principal, turn, ResyncReason.INCOMPLETE, sink);
                    return;
                }

                long highWaterSeq = effectiveAfterSeq;
                if (inspection.status() == ReplayStatus.EMPTY) {
                    if (effectiveAfterSeq > 0L) {
                        emitDurableResync(runId, expected, principal, turn, ResyncReason.INCOMPLETE, sink);
                        return;
                    }
                    if (turn.status().isTerminal()) {
                        if (turn.status() == TurnStatus.CANCELLED && turn.executionGeneration() == 0L) {
                            emitUnstartedCancelled(runId, expected, principal, turn, sink);
                        } else {
                            emitDurableResync(runId, expected, principal, turn, ResyncReason.INCOMPLETE, sink);
                        }
                        return;
                    }
                    // Active non-terminal empty stream waiting for first frame.
                    highWaterSeq = 0L;
                } else {
                    // REPLAYABLE: verify flush proof & stream completeness for executed terminal turns
                    // (even if last frames are still present).
                    boolean executed = turn.executionGeneration() > 0L;
                    if (turn.status().isTerminal() && executed
                            && (!inspection.hasFlushProofFor(turn.executionGeneration())
                            || inspection.streamIncomplete())) {
                        emitDurableResync(runId, expected, principal, turn, ResyncReason.INCOMPLETE, sink);
                        return;
                    }
                    if (turn.status().isTerminal()
                            && (inspection.metadata() == null || !inspection.metadata().isTerminal())) {
                        // Reconcile terminal safely ONLY when stream exists (never recreates).
                        try {
                            runner.reconcileDurableStream(runId, expected);
                        } catch (DurableInfrastructureException ex) {
                            emitDurableResync(runId, expected, principal, turn, ResyncReason.BACKEND_UNAVAILABLE, sink);
                            return;
                        }
                        inspection = safeInspect(access, runId, expected, effectiveAfterSeq, REPLAY_BATCH_SIZE);
                        if (inspection.status() == ReplayStatus.UNAVAILABLE) {
                            emitDurableResync(runId, expected, principal, turn, ResyncReason.BACKEND_UNAVAILABLE, sink);
                            return;
                        }
                        if (inspection.status() == ReplayStatus.MISSING
                                || inspection.status() == ReplayStatus.TRIMMED
                                || inspection.status() == ReplayStatus.CORRUPTED
                                || (executed && (!inspection.hasFlushProofFor(turn.executionGeneration())
                                || inspection.streamIncomplete()))) {
                            emitDurableResync(runId, expected, principal, turn, ResyncReason.INCOMPLETE, sink);
                            return;
                        }
                    }

                    ReplayBatchOutcome batch = deliverReplayBatch(
                            access, runId, expected, inspection, highWaterSeq, effectiveSignal, sink);
                    if (batch.aborted) {
                        return;
                    }
                    if (batch.resyncReason != null) {
                        emitDurableResync(runId, expected, principal,
                                runner.durableTurn(runId, expected).orElse(turn),
                                batch.resyncReason, sink);
                        return;
                    }
                    highWaterSeq = batch.highWaterSeq;
                    if (batch.sawTerminalEvent) {
                        return;
                    }
                    if (inspection.metadata() != null && inspection.metadata().isTerminal()) {
                        drainBuffer(buffer, highWaterSeq, sink);
                        return;
                    }
                }

                tailDurableLiveWithAccess(eventStreamLog, access, runId, expected, principal, buffer,
                        highWaterSeq, effectiveSignal, sink);
            }
        } catch (AbortSignal.AbortedException ignored) {
            // Normal disconnect / cancellation.
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed while streaming AG-UI durable turn '" + runId + "'", ex);
        }
    }

    private AutoCloseable subscribeDurable(EventStreamLog eventStreamLog, String runId,
                                           StreamIdentity expected, BoundedTailBuffer buffer) {
        try {
            return eventStreamLog.subscribe(runId, expected, frame -> {
                if (expected.equals(frame.identity())) {
                    buffer.offer(frame);
                } else {
                    buffer.markAborted();
                }
            });
        } catch (DurableInfrastructureException ex) {
            buffer.markResyncRequired(ResyncReason.BACKEND_UNAVAILABLE);
            return () -> {};
        } catch (RuntimeException ex) {
            buffer.markResyncRequired(ResyncReason.INCOMPLETE);
            return () -> {};
        }
    }

    private AutoCloseable onTerminalDurable(EventStreamLog eventStreamLog, String runId,
                                            StreamIdentity expected, BoundedTailBuffer buffer) {
        try {
            return eventStreamLog.onTerminal(runId, expected, () -> {
                try {
                    var meta = eventStreamLog.streamMetadata(runId).orElse(null);
                    if (meta == null) {
                        buffer.markResyncRequired(ResyncReason.INCOMPLETE);
                    } else if (!expected.equals(meta.identity())) {
                        buffer.markAborted();
                    } else if (meta.isTerminal()) {
                        buffer.markTerminal();
                    }
                } catch (DurableInfrastructureException ex) {
                    buffer.markResyncRequired(ResyncReason.BACKEND_UNAVAILABLE);
                } catch (RuntimeException ex) {
                    buffer.markResyncRequired(ResyncReason.INCOMPLETE);
                }
            });
        } catch (DurableInfrastructureException ex) {
            buffer.markResyncRequired(ResyncReason.BACKEND_UNAVAILABLE);
            return () -> {};
        } catch (RuntimeException ex) {
            buffer.markResyncRequired(ResyncReason.INCOMPLETE);
            return () -> {};
        }
    }

    private void tailDurableLiveWithAccess(
            EventStreamLog eventStreamLog,
            DurableStreamAccess access,
            String runId,
            StreamIdentity expected,
            Principal principal,
            BoundedTailBuffer buffer,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        long checkIntervalNanos = Math.max(Duration.ofMillis(100).toNanos(),
                Math.min(livenessCheckInterval.toNanos(), access.healthyCheckInterval().toNanos()));

        while (!effectiveSignal.isAborted()) {
            PollOutcome outcome;
            try {
                outcome = buffer.pollOrAwait(checkIntervalNanos);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }

            if (outcome.kind() == PollOutcome.Kind.ABORTED) {
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.RESYNC_REQUIRED) {
                TurnRecord latest = runner.durableTurn(runId, expected).orElse(null);
                if (latest == null) {
                    return;
                }
                emitDurableResync(runId, expected, principal, latest, outcome.resyncReason(), sink);
                return;
            }
            if (outcome.kind() == PollOutcome.Kind.TERMINAL
                    || outcome.kind() == PollOutcome.Kind.OVERFLOW
                    || outcome.kind() == PollOutcome.Kind.TIMEOUT) {
                TurnRecord latest = runner.durableTurn(runId, expected).orElse(null);
                if (latest == null) {
                    return;
                }
                if (latest.status().isTerminal()) {
                    try {
                        runner.reconcileDurableStream(runId, expected);
                    } catch (DurableInfrastructureException ex) {
                        emitDurableResync(runId, expected, principal, latest, ResyncReason.BACKEND_UNAVAILABLE, sink);
                        return;
                    } catch (RuntimeException ex) {
                        emitDurableResync(runId, expected, principal, latest, ResyncReason.INCOMPLETE, sink);
                        return;
                    }
                }
                ReplayInspection check = safeInspect(access, runId, expected, highWaterSeq, REPLAY_BATCH_SIZE);
                if (check.status() == ReplayStatus.CONFLICT) {
                    return;
                }
                if (check.status() == ReplayStatus.UNAVAILABLE) {
                    emitDurableResync(runId, expected, principal, latest, ResyncReason.BACKEND_UNAVAILABLE, sink);
                    return;
                }
                if (check.status() == ReplayStatus.MISSING
                        || check.status() == ReplayStatus.TRIMMED
                        || check.status() == ReplayStatus.CORRUPTED) {
                    emitDurableResync(runId, expected, principal, latest, ResyncReason.INCOMPLETE, sink);
                    return;
                }
                if (check.status() == ReplayStatus.REPLAYABLE) {
                    boolean executed = latest.executionGeneration() > 0L;
                    if (latest.status().isTerminal() && executed
                            && (!check.hasFlushProofFor(latest.executionGeneration()) || check.streamIncomplete())) {
                        emitDurableResync(runId, expected, principal, latest, ResyncReason.INCOMPLETE, sink);
                        return;
                    }
                    ReplayBatchOutcome batch = deliverReplayBatch(
                            access, runId, expected, check, highWaterSeq, effectiveSignal, sink);
                    if (batch.aborted) {
                        return;
                    }
                    if (batch.resyncReason != null) {
                        emitDurableResync(runId, expected, principal,
                                runner.durableTurn(runId, expected).orElse(latest),
                                batch.resyncReason, sink);
                        return;
                    }
                    highWaterSeq = batch.highWaterSeq;
                    if (batch.sawTerminalEvent) {
                        return;
                    }
                } else if (latest.status().isTerminal()) {
                    if (latest.status() == TurnStatus.CANCELLED && latest.executionGeneration() == 0L) {
                        emitUnstartedCancelled(runId, expected, principal, latest, sink);
                    } else {
                        emitDurableResync(runId, expected, principal, latest, ResyncReason.INCOMPLETE, sink);
                    }
                    return;
                }
                if (check.metadata() != null && check.metadata().isTerminal()) {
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
            if (se.sequenceId() > highWaterSeq + 1L) {
                // Gap detected -> catch up atomically from highWaterSeq; never skip frames!
                ReplayInspection catchUp = safeInspect(access, runId, expected, highWaterSeq, REPLAY_BATCH_SIZE);
                TurnRecord latest = runner.durableTurn(runId, expected).orElse(null);
                if (latest == null || catchUp.status() == ReplayStatus.CONFLICT) {
                    return;
                }
                if (catchUp.status() == ReplayStatus.UNAVAILABLE) {
                    emitDurableResync(runId, expected, principal, latest, ResyncReason.BACKEND_UNAVAILABLE, sink);
                    return;
                }
                if (catchUp.status() != ReplayStatus.REPLAYABLE) {
                    emitDurableResync(runId, expected, principal, latest, ResyncReason.INCOMPLETE, sink);
                    return;
                }
                ReplayBatchOutcome batch = deliverReplayBatch(
                        access, runId, expected, catchUp, highWaterSeq, effectiveSignal, sink);
                if (batch.aborted) {
                    return;
                }
                if (batch.resyncReason != null) {
                    emitDurableResync(runId, expected, principal, latest, batch.resyncReason, sink);
                    return;
                }
                highWaterSeq = batch.highWaterSeq;
                if (batch.sawTerminalEvent) {
                    return;
                }
                if (catchUp.metadata() != null && catchUp.metadata().isTerminal()) {
                    drainBuffer(buffer, highWaterSeq, sink);
                    return;
                }
                continue;
            }
            sink.accept(se);
            highWaterSeq = se.sequenceId();
            if (se.event() instanceof AgUiEvent.RunFinished
                    || (se.event() instanceof AgUiEvent.RunError err
                    && ERROR_STREAM_INCOMPLETE.equals(err.code()))) {
                return;
            }
        }
    }

    private ReplayInspection safeInspect(DurableStreamAccess access, String runId, StreamIdentity expected,
                                         long afterSeq, int limit) {
        try {
            return access.inspectReplay(runId, expected, afterSeq, limit);
        } catch (DurableInfrastructureException ex) {
            return new ReplayInspection(ReplayStatus.UNAVAILABLE, null, 0L, false, 0L, 0L, List.of(),
                    ex.getMessage());
        } catch (RuntimeException ex) {
            return new ReplayInspection(ReplayStatus.UNAVAILABLE, null, 0L, false, 0L, 0L, List.of(),
                    ex.getMessage());
        }
    }

    private record ReplayBatchOutcome(long highWaterSeq, boolean sawTerminalEvent,
                                      boolean aborted, ResyncReason resyncReason) {}

    private ReplayBatchOutcome deliverReplayBatch(
            DurableStreamAccess access,
            String runId,
            StreamIdentity expected,
            ReplayInspection firstBatch,
            long initialHighWaterSeq,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long highWaterSeq = initialHighWaterSeq;
        boolean sawTerminalEvent = false;
        ReplayInspection current = firstBatch;

        while (true) {
            if (effectiveSignal.isAborted()) {
                return new ReplayBatchOutcome(highWaterSeq, false, true, null);
            }
            List<EventStreamLog.SequencedEvent> events = current.events();
            if (events.isEmpty()) {
                break;
            }
            for (EventStreamLog.SequencedEvent se : events) {
                if (effectiveSignal.isAborted()) {
                    return new ReplayBatchOutcome(highWaterSeq, false, true, null);
                }
                if (se.identity() != null && !expected.equals(se.identity())) {
                    return new ReplayBatchOutcome(highWaterSeq, false, true, null);
                }
                if (se.sequenceId() != highWaterSeq + 1L) {
                    return new ReplayBatchOutcome(highWaterSeq, false, false, ResyncReason.INCOMPLETE);
                }
                if (se.sequenceId() > highWaterSeq) {
                    sink.accept(se);
                    highWaterSeq = se.sequenceId();
                    if (se.event() instanceof AgUiEvent.RunFinished
                            || (se.event() instanceof AgUiEvent.RunError err
                            && ERROR_STREAM_INCOMPLETE.equals(err.code()))) {
                        sawTerminalEvent = true;
                    }
                }
            }
            if (sawTerminalEvent || events.size() < REPLAY_BATCH_SIZE) {
                break;
            }
            current = safeInspect(access, runId, expected, highWaterSeq, REPLAY_BATCH_SIZE);
            if (current.status() == ReplayStatus.CONFLICT) {
                return new ReplayBatchOutcome(highWaterSeq, false, true, null);
            }
            if (current.status() == ReplayStatus.UNAVAILABLE) {
                return new ReplayBatchOutcome(highWaterSeq, false, false, ResyncReason.BACKEND_UNAVAILABLE);
            }
            if (current.status() == ReplayStatus.MISSING
                    || current.status() == ReplayStatus.TRIMMED
                    || current.status() == ReplayStatus.CORRUPTED) {
                return new ReplayBatchOutcome(highWaterSeq, false, false, ResyncReason.INCOMPLETE);
            }
        }
        return new ReplayBatchOutcome(highWaterSeq, sawTerminalEvent, false, null);
    }

    private void emitDurableResync(
            String runId,
            StreamIdentity expected,
            Principal principal,
            TurnRecord turn,
            ResyncReason reason,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        // Re-verify JDBC identity & authorization immediately before sending ANY emergency snapshot!
        if (!runner.reverifyDurableStreamAccess(runId, expected, principal)) {
            return;
        }
        boolean hasSnapshot = emitReconstructedSnapshotsIfPresent(expected.sessionId(), sink);
        long now = System.currentTimeMillis();
        String code = reason == ResyncReason.BACKEND_UNAVAILABLE
                ? ERROR_STREAM_BACKEND_UNAVAILABLE
                : ERROR_STREAM_INCOMPLETE;
        String message = reason == ResyncReason.BACKEND_UNAVAILABLE
                ? (hasSnapshot
                        ? "Event stream backend temporarily unavailable; resync from session snapshot and retry"
                        : "Event stream backend temporarily unavailable and no session snapshot is available; retry")
                : (hasSnapshot
                        ? "Event stream history is incomplete or expired; resync from session snapshot"
                        : "Event stream history is incomplete or expired and no session snapshot is available");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("resyncFromSession", true);
        metadata.put("turnStatus", turn.status().name());
        metadata.put("hasSnapshot", hasSnapshot);
        if (reason == ResyncReason.BACKEND_UNAVAILABLE) {
            metadata.put("retryable", true);
        }
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, new AgUiEvent.RunError(message, code, now, metadata)));
    }

    private void emitUnstartedCancelled(
            String runId,
            StreamIdentity expected,
            Principal principal,
            TurnRecord turn,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (!runner.reverifyDurableStreamAccess(runId, expected, principal)) {
            return;
        }
        emitReconstructedSnapshotsIfPresent(expected.sessionId(), sink);
        AgUiEventMapper mapper = AgUiEventMapper.forDurableTurn(expected.sessionId(), runId, false);
        long now = System.currentTimeMillis();
        List<AgUiEvent> frames = mapper.finishTerminal(
                StopReason.ABORTED, RunTerminationReason.ABORTED, TokenUsage.ZERO, 0L, null, null, now);
        for (AgUiEvent frame : frames) {
            sink.accept(new EventStreamLog.SequencedEvent(0L, frame));
        }
    }

    private static PollOutcome awaitQuietly(BoundedTailBuffer buffer, long timeoutNanos) {
        try {
            return buffer.pollOrAwait(timeoutNanos);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return PollOutcome.ABORTED;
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
        emitReconstructedSnapshotsIfPresent(threadId, sink);
    }

    private boolean emitReconstructedSnapshotsIfPresent(
            String threadId,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        if (runner.runtime().sessionStore().getHeader(threadId).isEmpty()) {
            return false;
        }
        List<SessionEntry> branch = runner.runtime().sessionStore().getActiveBranch(threadId);
        SessionProjection projection = SessionProjector.project(branch);
        Map<String, Object> stateMap = new LinkedHashMap<>(projection.state());
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, new AgUiEvent.StateSnapshot(stateMap, System.currentTimeMillis(), Map.of())));
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, AgUiSessionProjector.toMessagesSnapshot(branch)));
        return true;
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

    private enum ResyncReason {
        INCOMPLETE,
        BACKEND_UNAVAILABLE
    }

    private record PollOutcome(Kind kind, EventStreamLog.SequencedEvent event, ResyncReason resyncReason) {
        enum Kind { EVENT, OVERFLOW, TERMINAL, ABORTED, RESYNC_REQUIRED, TIMEOUT }

        static final PollOutcome OVERFLOW = new PollOutcome(Kind.OVERFLOW, null, null);
        static final PollOutcome TERMINAL = new PollOutcome(Kind.TERMINAL, null, null);
        static final PollOutcome ABORTED = new PollOutcome(Kind.ABORTED, null, null);
        static final PollOutcome TIMEOUT = new PollOutcome(Kind.TIMEOUT, null, null);

        static PollOutcome event(EventStreamLog.SequencedEvent event) {
            return new PollOutcome(Kind.EVENT, event, null);
        }

        static PollOutcome resync(ResyncReason reason) {
            return new PollOutcome(Kind.RESYNC_REQUIRED, null, reason);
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
        private ResyncReason resyncReason;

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
                if (aborted || resyncReason != null || overflowed) {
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

        void markResyncRequired(ResyncReason reason) {
            lock.lock();
            try {
                if (resyncReason == null) {
                    resyncReason = reason != null ? reason : ResyncReason.INCOMPLETE;
                }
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
                    if (resyncReason != null) {
                        return PollOutcome.resync(resyncReason);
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
