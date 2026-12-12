package dev.openhusky.agui;

import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnObserver;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnView;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Native logical single-stream bridge connecting {@link DurableTurnRuntime} to an
 * {@link EventStreamLog} (RFC-028 §7.2).
 *
 * <p>Guarantees across multi-attempt crash recovery, cooperative yields, retries, and HITL/unknown-effect
 * suspensions:</p>
 * <ul>
 *   <li>Single logical {@code RUN_STARTED} per turn (suppressed on recovery attempts);</li>
 *   <li>Every stream write is fenced by {@code executionGeneration} ({@code writer_generation});</li>
 *   <li>Persists {@link EventStreamLog.OpenSpansSnapshot} ({@code open_spans_json}) on every write and
 *       synthesizes exact {@code REASONING_END} / {@code TEXT_MESSAGE_END} / {@code TOOL_CALL_END} /
 *       {@code STEP_FINISHED} frames for abandoned spans upon takeover before subsequent events;</li>
 *   <li>Suppresses attempt-level {@code RUN_FINISHED} / {@code RUN_ERROR} on suspension, yield, retry,
 *       or lease loss so {@link AgUiRunStreamTailer} never exits prematurely;</li>
 *   <li>Emits the single authoritative {@code RUN_FINISHED} (and {@code RUN_ERROR} on failure) and calls
 *       {@link EventStreamLog#markTerminalFenced} strictly when {@link TurnStatus#isTerminal()} commits.</li>
 * </ul>
 */
public final class DurableAgUiStreamBridge implements DurableTurnObserver, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DurableAgUiStreamBridge.class);

    private final EventStreamLog eventStreamLog;
    private final DurableTurnRuntime durableTurnRuntime;
    private final boolean emitInitialStateSnapshot;
    private final ConcurrentHashMap<String, ActiveAttemptStream> activeStreams = new ConcurrentHashMap<>();
    private final Set<String> ownedTurnIds = ConcurrentHashMap.newKeySet();
    private final AutoCloseable observerRegistration;

    private DurableAgUiStreamBridge(EventStreamLog eventStreamLog,
                                    DurableTurnRuntime durableTurnRuntime,
                                    boolean emitInitialStateSnapshot,
                                    boolean autoRegister) {
        this.eventStreamLog = Objects.requireNonNull(eventStreamLog, "eventStreamLog");
        this.durableTurnRuntime = durableTurnRuntime;
        this.emitInitialStateSnapshot = emitInitialStateSnapshot;
        this.observerRegistration = (autoRegister && durableTurnRuntime != null)
                ? durableTurnRuntime.addObserver(this)
                : null;
    }

    public static DurableAgUiStreamBridge attach(DurableTurnRuntime durableTurnRuntime,
                                                 EventStreamLog eventStreamLog) {
        return attach(durableTurnRuntime, eventStreamLog, true);
    }

    public static DurableAgUiStreamBridge attach(DurableTurnRuntime durableTurnRuntime,
                                                 EventStreamLog eventStreamLog,
                                                 boolean emitInitialStateSnapshot) {
        Objects.requireNonNull(durableTurnRuntime, "durableTurnRuntime");
        Objects.requireNonNull(eventStreamLog, "eventStreamLog");
        return new DurableAgUiStreamBridge(eventStreamLog, durableTurnRuntime, emitInitialStateSnapshot, true);
    }

    /**
     * Creates a standalone bridge without auto-registering (for manual registration on a
     * {@link DurableTurnRuntime.Builder#observer(DurableTurnObserver)} or unit testing).
     */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog, boolean emitInitialStateSnapshot) {
        return new DurableAgUiStreamBridge(eventStreamLog, null, emitInitialStateSnapshot, false);
    }

    public EventStreamLog eventStreamLog() {
        return eventStreamLog;
    }

    /**
     * Returns {@code true} if this bridge owns the logical event stream for {@code runId}.
     */
    public boolean ownsRunId(String runId) {
        return runId != null && (ownedTurnIds.contains(runId) || activeStreams.containsKey(runId));
    }

    /**
     * Reaps stale abandoned non-terminal streams older than {@code maxIdleAge}.
     */
    public int purgeStaleUnterminated(Duration maxIdleAge) {
        Objects.requireNonNull(maxIdleAge, "maxIdleAge");
        return eventStreamLog.purgeStaleUnterminated(Instant.now().minus(maxIdleAge));
    }

    @Override
    public void onTurnSubmitted(TurnRecord turn) {
        if (turn == null) {
            return;
        }
        ownedTurnIds.add(turn.turnId());
        eventStreamLog.registerRunThread(turn.turnId(), turn.sessionId());
    }

    @Override
    public void onTurnAttemptStarted(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null || ownership == null) {
            return;
        }
        String turnId = turn.turnId();
        String sessionId = turn.sessionId();
        long generation = ownership.executionGeneration();
        ownedTurnIds.add(turnId);

        final EventStreamLog.WriterClaimResult claim;
        try {
            claim = eventStreamLog.claimWriterGeneration(turnId, sessionId, generation);
        } catch (StaleStreamWriteException stale) {
            handleStaleWrite(turnId, stale);
            return;
        }

        if (claim.terminal()) {
            return;
        }

        boolean runAlreadyStarted = claim.lastSequenceId() > 0L;
        AgUiEventMapper mapper = AgUiEventMapper.forDurableTurn(sessionId, turnId, runAlreadyStarted);
        ActiveAttemptStream attempt = new ActiveAttemptStream(turnId, sessionId, generation, mapper);
        activeStreams.put(turnId, attempt);

        attempt.lock.lock();
        try {
            if (claim.openSpans().hasOpenSpans()) {
                long nowMs = System.currentTimeMillis();
                List<AgUiEvent> closings = mapper.closeAbandonedSpans(claim.openSpans(), nowMs);
                for (int i = 0; i < closings.size(); i++) {
                    EventStreamLog.OpenSpansSnapshot nextSpans = (i == closings.size() - 1)
                            ? EventStreamLog.OpenSpansSnapshot.EMPTY
                            : null;
                    eventStreamLog.appendFenced(turnId, generation, closings.get(i), nextSpans);
                }
            }
        } catch (StaleStreamWriteException stale) {
            attempt.fencedOut = true;
            handleStaleWrite(turnId, stale);
        } finally {
            attempt.lock.unlock();
        }
    }

    @Override
    public void onTurnEvent(TurnRecord turn, DurableOwnership ownership, AgentEvent event) {
        if (turn == null || ownership == null || event == null) {
            return;
        }
        String turnId = turn.turnId();
        ActiveAttemptStream attempt = activeStreams.get(turnId);
        if (attempt == null || attempt.generation != ownership.executionGeneration()) {
            return;
        }

        attempt.lock.lock();
        try {
            if (attempt.fencedOut) {
                return;
            }
            List<AgUiEvent> mapped = attempt.mapper.map(event);
            EventStreamLog.OpenSpansSnapshot snapshot = attempt.mapper.openSpansSnapshot();
            for (int i = 0; i < mapped.size(); i++) {
                AgUiEvent agUiEvent = mapped.get(i);
                EventStreamLog.OpenSpansSnapshot toPersist = (i == mapped.size() - 1) ? snapshot : null;
                eventStreamLog.appendFenced(turnId, attempt.generation, agUiEvent, toPersist);
                if (emitInitialStateSnapshot
                        && agUiEvent instanceof AgUiEvent.RunStarted
                        && event instanceof AgentEvent.RunStarted rs
                        && !rs.initialState().isEmpty()) {
                    Map<String, Object> stateSnap = new LinkedHashMap<>(rs.initialState());
                    AgUiEvent.StateSnapshot snapEvent = new AgUiEvent.StateSnapshot(
                            stateSnap, agUiEvent.timestamp(), Map.of());
                    eventStreamLog.appendFenced(turnId, attempt.generation, snapEvent, snapshot);
                }
            }
        } catch (StaleStreamWriteException stale) {
            attempt.fencedOut = true;
            handleStaleWrite(turnId, stale);
        } finally {
            attempt.lock.unlock();
        }
    }

    @Override
    public void onTurnSuspendedWaitingApproval(TurnRecord turn, DurableOwnership ownership) {
        pauseAttemptWithoutTerminal(turn, ownership);
    }

    @Override
    public void onTurnSuspendedUnknownEffect(TurnRecord turn, DurableOwnership ownership) {
        pauseAttemptWithoutTerminal(turn, ownership);
    }

    @Override
    public void onTurnYielded(TurnRecord turn, DurableOwnership ownership) {
        pauseAttemptWithoutTerminal(turn, ownership);
    }

    @Override
    public void onTurnRequeuedForRetry(TurnRecord turn, DurableOwnership ownership, String errorCode) {
        pauseAttemptWithoutTerminal(turn, ownership);
    }

    @Override
    public void onTurnCompleted(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null || !turn.status().isTerminal()) {
            return;
        }
        RunTerminationReason termReason = turn.terminationReason() != null
                ? turn.terminationReason()
                : RunTerminationReason.COMPLETED;
        StopReason stopReason = (termReason == RunTerminationReason.MODEL_MAX_TOKENS
                || termReason == RunTerminationReason.MAX_STEPS
                || termReason == RunTerminationReason.TOKEN_BUDGET_EXHAUSTED
                || termReason == RunTerminationReason.DURATION_BUDGET_EXHAUSTED)
                ? StopReason.MAX_TOKENS
                : StopReason.END_TURN;
        finalizeTerminalStream(turn, ownership, stopReason, termReason, null, null);
    }

    @Override
    public void onTurnFailed(TurnRecord turn, DurableOwnership ownership, String errorCode) {
        if (turn == null || !turn.status().isTerminal()) {
            return;
        }
        TurnView sanitized = turn.toView();
        String effectiveCode = (errorCode != null && !errorCode.isBlank())
                ? errorCode
                : (sanitized.errorCode() != null ? sanitized.errorCode() : "DURABLE_TURN_FAILED");
        String effectiveMsg = sanitized.errorMessage() != null ? sanitized.errorMessage() : "Durable turn failed";
        finalizeTerminalStream(turn, ownership, StopReason.ERROR, RunTerminationReason.ERROR, effectiveMsg, effectiveCode);
    }

    @Override
    public void onTurnCancelled(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null || !turn.status().isTerminal()) {
            return;
        }
        finalizeTerminalStream(turn, ownership, StopReason.ABORTED, RunTerminationReason.ABORTED, null, null);
    }

    @Override
    public void onStaleWriterRejected(String turnId) {
        if (turnId != null) {
            ActiveAttemptStream attempt = activeStreams.remove(turnId);
            if (attempt != null) {
                attempt.fencedOut = true;
            }
        }
    }

    @Override
    public void close() {
        if (observerRegistration != null) {
            try {
                observerRegistration.close();
            } catch (Exception ex) {
                log.warn("Failed to unregister DurableAgUiStreamBridge observer: {}", ex.getMessage(), ex);
            }
        }
        activeStreams.clear();
        ownedTurnIds.clear();
    }

    private void pauseAttemptWithoutTerminal(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null) {
            return;
        }
        String turnId = turn.turnId();
        ActiveAttemptStream attempt = removeMatchingAttempt(turnId, ownership);
        if (attempt == null) {
            return;
        }
        attempt.lock.lock();
        try {
            if (attempt.fencedOut) {
                return;
            }
            List<AgUiEvent> closings = attempt.mapper.closeOpenSpans(System.currentTimeMillis());
            for (int i = 0; i < closings.size(); i++) {
                EventStreamLog.OpenSpansSnapshot nextSpans = (i == closings.size() - 1)
                        ? EventStreamLog.OpenSpansSnapshot.EMPTY
                        : null;
                eventStreamLog.appendFenced(turnId, attempt.generation, closings.get(i), nextSpans);
            }
            if (closings.isEmpty()) {
                eventStreamLog.updateOpenSpans(turnId, attempt.generation, EventStreamLog.OpenSpansSnapshot.EMPTY);
            }
        } catch (StaleStreamWriteException stale) {
            attempt.fencedOut = true;
            handleStaleWrite(turnId, stale);
        } finally {
            attempt.lock.unlock();
        }
    }

    private void finalizeTerminalStream(TurnRecord turn,
                                        DurableOwnership ownership,
                                        StopReason stopReason,
                                        RunTerminationReason terminationReason,
                                        String errorMessage,
                                        String errorCode) {
        String turnId = turn.turnId();
        String sessionId = turn.sessionId();
        ActiveAttemptStream attempt = removeMatchingAttempt(turnId, ownership);

        long nowMs = System.currentTimeMillis();
        ContinuationCheckpoint cp = turn.checkpoint();
        TokenUsage totalUsage = new TokenUsage(
                (int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()),
                0,
                0
        );
        long durationMs = (turn.startedAt() != null && turn.completedAt() != null)
                ? Math.max(0L, Duration.between(turn.startedAt(), turn.completedAt()).toMillis())
                : 0L;

        if (attempt != null) {
            attempt.lock.lock();
            try {
                if (attempt.fencedOut) {
                    return;
                }
                List<AgUiEvent> terminalEvents = attempt.mapper.finishTerminal(
                        stopReason, terminationReason, totalUsage, durationMs, errorMessage, errorCode, nowMs);
                for (AgUiEvent ev : terminalEvents) {
                    eventStreamLog.appendFenced(turnId, attempt.generation, ev, EventStreamLog.OpenSpansSnapshot.EMPTY);
                }
                eventStreamLog.markTerminalFenced(turnId, attempt.generation);
            } catch (StaleStreamWriteException stale) {
                attempt.fencedOut = true;
                handleStaleWrite(turnId, stale);
            } finally {
                attempt.lock.unlock();
                ownedTurnIds.remove(turnId);
            }
            return;
        }

        // Direct unstarted cancellation or terminal transition without an active local attempt stream
        if (!eventStreamLog.isTerminal(turnId)) {
            AgUiEventMapper mapper = AgUiEventMapper.forDurableTurn(sessionId, turnId, true);
            List<AgUiEvent> terminalEvents = mapper.finishTerminal(
                    stopReason, terminationReason, totalUsage, durationMs, errorMessage, errorCode, nowMs);
            if (ownership != null && ownership.executionGeneration() > 0L) {
                try {
                    for (AgUiEvent ev : terminalEvents) {
                        eventStreamLog.appendFenced(
                                turnId, ownership.executionGeneration(), ev, EventStreamLog.OpenSpansSnapshot.EMPTY);
                    }
                    eventStreamLog.markTerminalFenced(turnId, ownership.executionGeneration());
                } catch (StaleStreamWriteException stale) {
                    handleStaleWrite(turnId, stale);
                }
            } else {
                eventStreamLog.registerRunThread(turnId, sessionId);
                for (AgUiEvent ev : terminalEvents) {
                    eventStreamLog.append(turnId, ev);
                }
                eventStreamLog.markTerminal(turnId);
            }
        }
        ownedTurnIds.remove(turnId);
    }

    private ActiveAttemptStream removeMatchingAttempt(String turnId, DurableOwnership ownership) {
        ActiveAttemptStream existing = activeStreams.get(turnId);
        if (existing == null) {
            return null;
        }
        if (ownership == null || existing.generation == ownership.executionGeneration()) {
            return activeStreams.remove(turnId, existing) ? existing : null;
        }
        return null;
    }

    private void handleStaleWrite(String turnId, StaleStreamWriteException stale) {
        log.debug("Rejected stale AG-UI stream write for turn '{}': {}", turnId, stale.getMessage());
        if (durableTurnRuntime != null) {
            durableTurnRuntime.notifyStaleWriterRejected(turnId);
        }
    }

    private static final class ActiveAttemptStream {
        final String turnId;
        final String sessionId;
        final long generation;
        final AgUiEventMapper mapper;
        final ReentrantLock lock = new ReentrantLock();
        volatile boolean fencedOut;

        ActiveAttemptStream(String turnId, String sessionId, long generation, AgUiEventMapper mapper) {
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.generation = generation;
            this.mapper = mapper;
        }
    }
}
