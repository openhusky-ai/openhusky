package dev.openhusky.agui;

import dev.openhusky.agui.EventStreamLog.OpenSpansSnapshot;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnObserver;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnView;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Native logical single-stream bridge connecting {@link DurableTurnRuntime} to an
 * {@link EventStreamLog} (RFC-028 §7.2).
 *
 * <p>Guarantees across multi-attempt crash recovery, cooperative yields, retries, and HITL/unknown-effect
 * suspensions:</p>
 * <ul>
 *   <li>Single logical {@code RUN_STARTED} per turn (suppressed on recovery attempts);</li>
 *   <li>Every stream write is fenced by execution incarnation and writer generation;</li>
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

    private static final int MAX_BIND_ATTEMPTS = 4;

    private record AttemptKey(String turnId, String incarnation) {}

    private final EventStreamLog eventStreamLog;
    private final DurableTurnRuntime durableTurnRuntime;
    private final TurnStore turnStore;
    private final boolean emitInitialStateSnapshot;
    private final ConcurrentHashMap<AttemptKey, ActiveAttemptStream> activeStreams = new ConcurrentHashMap<>();
    private final Set<AttemptKey> ownedTurnIds = ConcurrentHashMap.newKeySet();
    private final AutoCloseable observerRegistration;

    private DurableAgUiStreamBridge(EventStreamLog eventStreamLog,
                                    DurableTurnRuntime durableTurnRuntime,
                                    TurnStore turnStore,
                                    boolean emitInitialStateSnapshot) {
        this.eventStreamLog = Objects.requireNonNull(eventStreamLog, "eventStreamLog");
        this.durableTurnRuntime = durableTurnRuntime;
        this.turnStore = turnStore;
        this.emitInitialStateSnapshot = emitInitialStateSnapshot;
        this.observerRegistration = durableTurnRuntime != null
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
        return new DurableAgUiStreamBridge(eventStreamLog, durableTurnRuntime, durableTurnRuntime.turnStore(),
                emitInitialStateSnapshot);
    }

    /**
     * Creates a standalone bridge without auto-registering (for manual registration on a
     * {@link DurableTurnRuntime.Builder#observer(DurableTurnObserver)} or unit testing).
     */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog, boolean emitInitialStateSnapshot) {
        return new DurableAgUiStreamBridge(eventStreamLog, null, null, emitInitialStateSnapshot);
    }

    /** Manually registered observer with authoritative retention and incarnation checks. */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog, TurnStore turnStore,
                                                 boolean emitInitialStateSnapshot) {
        return new DurableAgUiStreamBridge(eventStreamLog, null, Objects.requireNonNull(turnStore, "turnStore"),
                emitInitialStateSnapshot);
    }

    public EventStreamLog eventStreamLog() {
        return eventStreamLog;
    }

    /**
     * Returns {@code true} if this bridge owns the logical event stream for {@code runId}.
     */
    public boolean ownsRunId(String runId) {
        if (runId == null) {
            return false;
        }
        for (AttemptKey key : activeStreams.keySet()) {
            if (runId.equals(key.turnId())) {
                if (turnStore == null || isCurrentTurn(key.turnId(), key.incarnation())) {
                    return true;
                }
            }
        }
        for (AttemptKey key : ownedTurnIds) {
            if (runId.equals(key.turnId())) {
                if (turnStore == null || isCurrentTurn(key.turnId(), key.incarnation())) {
                    return true;
                }
                ownedTurnIds.remove(key);
            }
        }
        return false;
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
        if (registerCurrentTurn(turn)) {
            AttemptKey key = new AttemptKey(turn.turnId(), turn.executionIncarnation());
            ownedTurnIds.add(key);
            if (!isCurrentTurn(turn.turnId(), turn.executionIncarnation())) {
                ownedTurnIds.remove(key);
                return;
            }
            evictSupersededLocalAttempts(turn.turnId(), turn.executionIncarnation());
        }
    }

    @Override
    public void onTurnPurged(String turnId, String incarnation) {
        AttemptKey key = new AttemptKey(turnId, incarnation);
        ownedTurnIds.remove(key);
        ActiveAttemptStream attempt = activeStreams.remove(key);
        if (attempt != null) {
            attempt.fencedOut = true;
        }
        eventStreamLog.purgeIfIncarnationMatches(turnId, incarnation);
    }

    private boolean retainIfCurrent(TurnRecord turn) {
        if (isCurrentTurn(turn.turnId(), turn.executionIncarnation())) return true;
        onTurnPurged(turn.turnId(), turn.executionIncarnation());
        return false;
    }

    private boolean isCurrentTurn(String turnId, String incarnation) {
        return turnStore == null || turnStore.getTurn(turnId)
                .filter(current -> current.executionIncarnation().equals(incarnation)).isPresent();
    }

    private boolean isCurrentAttempt(String turnId, String incarnation, long generation) {
        if (turnStore == null) {
            return true;
        }
        return turnStore.getTurn(turnId)
                .filter(current -> current.executionIncarnation().equals(incarnation)
                        && !current.status().isTerminal()
                        && current.executionGeneration() <= generation)
                .isPresent();
    }

    private boolean isSupersededInStream(String turnId, String incarnation, long generation) {
        var meta = eventStreamLog.streamMetadata(turnId).orElse(null);
        return meta != null && incarnation.equals(meta.incarnation())
                && (meta.isTerminal() || meta.writerGeneration() > generation);
    }

    boolean registerCurrentTurn(TurnRecord turn) {
        if (!isCurrentTurn(turn.turnId(), turn.executionIncarnation())) return false;
        return registerStream(turn) && retainIfCurrent(turn);
    }

    private boolean registerStream(TurnRecord turn) {
        return Boolean.TRUE.equals(bindStream(turn, () -> {
            eventStreamLog.registerRunThread(turn.turnId(), turn.sessionId(), turn.executionIncarnation());
            return true;
        }));
    }

    private <T> T bindStream(TurnRecord turn, Supplier<T> bind) {
        String id = turn.turnId();
        for (int attempt = 1; ; attempt++) {
            try {
                return bind.get();
            } catch (SecurityException | IllegalStateException conflict) {
                // 先读取冲突实例，再确认当前回合，避免误删后来者。旧流可能已被并发清理。
                var previous = eventStreamLog.streamMetadata(id).orElse(null);
                if (!isCurrentTurn(id, turn.executionIncarnation())) return null;
                if (attempt == MAX_BIND_ATTEMPTS) throw conflict;
                if (previous == null && turnStore != null) continue;
                if (previous != null
                        && turn.sessionId().equals(previous.sessionId())
                        && turn.executionIncarnation().equals(previous.incarnation())) {
                    continue;
                }
                if (previous == null || previous.incarnation() == null
                        || turn.executionIncarnation().equals(previous.incarnation())) {
                    throw conflict;
                }
                if (turnStore == null) return null;
                onTurnPurged(id, previous.incarnation());
            }
        }
    }

    private EventStreamLog.WriterClaimResult claimWriter(TurnRecord turn, long generation) {
        return bindStream(turn, () -> eventStreamLog.claimWriterGeneration(
                turn.turnId(), turn.sessionId(), generation, turn.executionIncarnation()));
    }

    @Override
    public void onTurnAttemptStarted(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null || ownership == null || !turn.executionIncarnation().equals(ownership.executionIncarnation())) {
            return;
        }
        String turnId = turn.turnId();
        String sessionId = turn.sessionId();
        long generation = ownership.executionGeneration();
        if (!isCurrentTurn(turnId, turn.executionIncarnation())) return;
        final EventStreamLog.WriterClaimResult claim;
        try {
            claim = claimWriter(turn, generation);
        } catch (StaleStreamWriteException stale) {
            handleStaleWrite(turnId, stale);
            return;
        }
        if (claim == null || !retainIfCurrent(turn) || claim.terminal()) return;
        if (!isCurrentAttempt(turnId, turn.executionIncarnation(), generation)
                || isSupersededInStream(turnId, turn.executionIncarnation(), generation)) {
            return;
        }
        boolean runAlreadyStarted = claim.lastSequenceId() > 0L;
        AgUiEventMapper mapper = AgUiEventMapper.forDurableTurn(sessionId, turnId, runAlreadyStarted);
        AttemptKey key = new AttemptKey(turnId, turn.executionIncarnation());
        ActiveAttemptStream attempt = new ActiveAttemptStream(turnId, generation, turn.executionIncarnation(),
                ownership, mapper, claim.openSpans());
        ActiveAttemptStream installed = activeStreams.compute(key, (ignored, existing) -> {
            if (existing != null) {
                if (existing.generation > attempt.generation) {
                    return existing;
                }
                if (existing.generation == attempt.generation && !existing.fencedOut) {
                    return existing;
                }
                existing.fencedOut = true;
            }
            return attempt;
        });
        if (installed != attempt) {
            attempt.fencedOut = true;
            return;
        }
        if (!isCurrentAttempt(turnId, attempt.incarnation, generation)
                || isSupersededInStream(turnId, attempt.incarnation, generation)) {
            attempt.fencedOut = true;
            activeStreams.remove(key, attempt);
            return;
        }
        ownedTurnIds.add(key);
        if (!isCurrentAttempt(turnId, attempt.incarnation, generation)
                || isSupersededInStream(turnId, attempt.incarnation, generation)) {
            attempt.fencedOut = true;
            activeStreams.remove(key, attempt);
            ownedTurnIds.remove(key);
            return;
        }
        evictSupersededLocalAttempts(turnId, turn.executionIncarnation());

        if (turn.status() == TurnStatus.RUNNING && eventStreamLog instanceof InMemoryEventStreamLog memory
                && durableTurnRuntime != null
                && durableTurnRuntime.agentRuntime().leaseManager() instanceof InMemorySessionLeaseManager leases) {
            leases.onForcedRelease(sessionId, ownership.leaseFencingToken(), () -> memory.revokeWriter(turnId, generation, turn.executionIncarnation()));
        }

        attempt.lock.lock();
        try {
            for (AgUiEvent frame : mapper.closeAbandonedSpans(claim.openSpans(), System.currentTimeMillis())) {
                attempt.append(frame);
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
        ActiveAttemptStream attempt = activeStreams.get(new AttemptKey(turnId, turn.executionIncarnation()));
        if (attempt == null || !ownership.equals(attempt.ownership)) {
            return;
        }

        attempt.lock.lock();
        try {
            if (attempt.fencedOut) {
                return;
            }
            for (AgUiEvent agUiEvent : attempt.mapper.map(event)) {
                attempt.append(agUiEvent);
                if (emitInitialStateSnapshot
                        && agUiEvent instanceof AgUiEvent.RunStarted
                        && event instanceof AgentEvent.RunStarted rs
                        && !rs.initialState().isEmpty()) {
                    Map<String, Object> stateSnap = new LinkedHashMap<>(rs.initialState());
                    AgUiEvent.StateSnapshot snapEvent = new AgUiEvent.StateSnapshot(
                            stateSnap, agUiEvent.timestamp(), Map.of());
                    attempt.append(snapEvent);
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
        reconcileTerminal(turn);
    }

    @Override
    public void onTurnFailed(TurnRecord turn, DurableOwnership ownership, String errorCode) {
        reconcileTerminal(turn);
    }

    @Override
    public void onTurnCancelled(TurnRecord turn, DurableOwnership ownership) {
        reconcileTerminal(turn);
    }

    @Override
    public void onTurnAttemptEnded(String turnId, DurableOwnership ownership) {
        ActiveAttemptStream attempt = removeMatchingAttempt(turnId, ownership);
        if (attempt != null) {
            attempt.fencedOut = true;
            eventStreamLog.revokeWriter(turnId, ownership.executionGeneration(), ownership.executionIncarnation());
        }
    }

    @Override
    public void onTurnRecovered(TurnRecord turn) {
        if (turn.executionGeneration() > 0) {
            eventStreamLog.revokeWriter(turn.turnId(), turn.executionGeneration(), turn.executionIncarnation());
        }
    }

    @Override
    public void close() {
        if (observerRegistration != null) {
            try {
                observerRegistration.close();
            } catch (Exception ex) {
                log.error("Failed to unregister DurableAgUiStreamBridge observer", ex);
            }
        }
        for (ActiveAttemptStream attempt : activeStreams.values()) {
            attempt.fencedOut = true;
            try {
                eventStreamLog.revokeWriter(attempt.turnId, attempt.generation, attempt.incarnation);
            } catch (StaleStreamWriteException stale) {
                log.debug("Ignoring stale writer revocation on bridge close for turn '{}': {}",
                        attempt.turnId, stale.getMessage());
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
            for (AgUiEvent frame : attempt.mapper.closeOpenSpans(System.currentTimeMillis())) {
                attempt.append(frame);
            }
        } catch (StaleStreamWriteException stale) {
            handleStaleWrite(turnId, stale);
        } finally {
            attempt.fencedOut = true;
            attempt.lock.unlock();
            eventStreamLog.revokeWriter(turnId, attempt.generation, attempt.incarnation);
        }
    }

    void reconcileTerminal(TurnRecord turn) {
        if (turn == null || !turn.status().isTerminal()) {
            return;
        }
        if (!isCurrentTurn(turn.turnId(), turn.executionIncarnation())) return;
        try {
            finishTerminalStream(turn);
        } catch (StaleStreamWriteException stale) {
            handleStaleWrite(turn.turnId(), stale);
        } catch (SecurityException | IllegalStateException conflict) {
            if (isCurrentTurn(turn.turnId(), turn.executionIncarnation())) throw conflict;
        } finally {
            // 保留期清理可能恰好发生在校验和注册或接管之间，提前返回也必须复核。
            retainIfCurrent(turn);
        }
    }

    private void finishTerminalStream(TurnRecord turn) {
        String id = turn.turnId();
        if (!registerStream(turn)) return;
        AttemptKey key = new AttemptKey(id, turn.executionIncarnation());
        ActiveAttemptStream local = activeStreams.remove(key);
        if (local != null) {
            local.fencedOut = true;
        }
        ownedTurnIds.remove(key);
        evictSupersededLocalAttempts(id, turn.executionIncarnation());
        var metadata = eventStreamLog.streamMetadata(id);
        if (metadata.isPresent() && metadata.get().sessionId() != null
                && !turn.sessionId().equals(metadata.get().sessionId())) {
            throw new SecurityException("Run stream already belongs to a different session");
        }
        if (metadata.isPresent() && metadata.get().isTerminal()) {
            return;
        }
        long generation = metadata.map(EventStreamLog.StreamMetadata::writerGeneration).orElse(0L);
        if (generation == 0L || generation < turn.executionGeneration()) {
            if (!isCurrentTurn(id, turn.executionIncarnation())) return;
            generation = Math.max(1L, turn.executionGeneration());
            var initial = claimWriter(turn, generation);
            if (initial == null || initial.terminal()) return;
        }
        // 先原子撤销旧代，再读取快照，避免两个恢复者使用同一代重复写入终帧。
        if (!eventStreamLog.revokeWriter(id, generation, turn.executionIncarnation()) && eventStreamLog.streamMetadata(id).isPresent()) {
            return;
        }
        if (!isCurrentTurn(id, turn.executionIncarnation())) return;
        generation++;
        var claim = claimWriter(turn, generation);
        if (claim == null || claim.terminal()) {
            return;
        }
        // 仅检查已接管流的终帧类型，兼容接管前尚无实例标识的终帧，不向订阅者转发。
        AgUiEvent last = claim.lastSequenceId() == 0 ? null
                : eventStreamLog.readAfter(id, claim.lastSequenceId() - 1, 1).stream()
                        .findFirst().map(EventStreamLog.SequencedEvent::event).orElse(null);
        if (!(last instanceof AgUiEvent.RunFinished)) {
            boolean resumeLocal = local != null && claim.openSpans().equals(local.mapper.openSpansSnapshot());
            var mapper = resumeLocal ? local.mapper : AgUiEventMapper.forDurableTurn(turn.sessionId(), id, true);
            var writer = new ActiveAttemptStream(id, generation, turn.executionIncarnation(), null, mapper, claim.openSpans());
            long now = System.currentTimeMillis();
            if (!resumeLocal) {
                for (var frame : mapper.closeAbandonedSpans(claim.openSpans(), now)) {
                    writer.append(frame);
                }
            }
            for (var frame : terminalFrames(turn, mapper, now)) {
                if (!(last instanceof AgUiEvent.RunError && frame instanceof AgUiEvent.RunError)) {
                    writer.append(frame);
                }
            }
        }
        if (isCurrentTurn(id, turn.executionIncarnation())) {
            eventStreamLog.markTerminalFenced(id, generation, turn.executionIncarnation());
        }
    }

    private static List<AgUiEvent> terminalFrames(TurnRecord turn, AgUiEventMapper mapper, long now) {
        ContinuationCheckpoint cp = turn.checkpoint();
        TokenUsage totalUsage = new TokenUsage(
                (int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()), 0, 0);
        long durationMs = turn.startedAt() != null && turn.completedAt() != null
                ? Math.max(0L, Duration.between(turn.startedAt(), turn.completedAt()).toMillis()) : 0L;
        if (turn.status() == TurnStatus.FAILED) {
            TurnView view = turn.toView();
            return mapper.finishTerminal(StopReason.ERROR, RunTerminationReason.ERROR, totalUsage, durationMs,
                    view.errorMessage(), Objects.requireNonNullElse(view.errorCode(), "DURABLE_TURN_FAILED"), now);
        }
        if (turn.status() == TurnStatus.CANCELLED) {
            return mapper.finishTerminal(StopReason.ABORTED, RunTerminationReason.ABORTED,
                    totalUsage, durationMs, null, null, now);
        }
        RunTerminationReason reason = Objects.requireNonNullElse(turn.terminationReason(), RunTerminationReason.COMPLETED);
        StopReason stopReason = switch (reason) {
            case MODEL_MAX_TOKENS, MAX_STEPS, TOKEN_BUDGET_EXHAUSTED, DURATION_BUDGET_EXHAUSTED -> StopReason.MAX_TOKENS;
            default -> StopReason.END_TURN;
        };
        return mapper.finishTerminal(stopReason, reason, totalUsage, durationMs, null, null, now);
    }

    private ActiveAttemptStream removeMatchingAttempt(String turnId, DurableOwnership ownership) {
        if (turnId == null || ownership == null || ownership.executionIncarnation() == null) {
            return null;
        }
        AttemptKey key = new AttemptKey(turnId, ownership.executionIncarnation());
        ActiveAttemptStream existing = activeStreams.get(key);
        if (existing == null || !ownership.equals(existing.ownership)) {
            return null;
        }
        return activeStreams.remove(key, existing) ? existing : null;
    }

    private void evictSupersededLocalAttempts(String turnId, String activeIncarnation) {
        if (turnStore == null) {
            return;
        }
        for (Map.Entry<AttemptKey, ActiveAttemptStream> entry : activeStreams.entrySet()) {
            AttemptKey otherKey = entry.getKey();
            if (turnId.equals(otherKey.turnId()) && !activeIncarnation.equals(otherKey.incarnation())
                    && !isCurrentTurn(turnId, otherKey.incarnation())) {
                ActiveAttemptStream staleAttempt = entry.getValue();
                if (activeStreams.remove(otherKey, staleAttempt)) {
                    staleAttempt.fencedOut = true;
                }
                ownedTurnIds.remove(otherKey);
            }
        }
        for (AttemptKey otherKey : ownedTurnIds) {
            if (turnId.equals(otherKey.turnId()) && !activeIncarnation.equals(otherKey.incarnation())
                    && !isCurrentTurn(turnId, otherKey.incarnation())) {
                ownedTurnIds.remove(otherKey);
            }
        }
    }

    private void handleStaleWrite(String turnId, StaleStreamWriteException stale) {
        log.debug("Rejected stale AG-UI stream write for turn '{}': {}", turnId, stale.getMessage());
        if (durableTurnRuntime != null) {
            durableTurnRuntime.notifyStaleWriterRejected(turnId);
        }
    }

    private final class ActiveAttemptStream {
        final String turnId;
        final long generation;
        final String incarnation;
        final DurableOwnership ownership;
        final AgUiEventMapper mapper;
        final ReentrantLock lock = new ReentrantLock();
        volatile boolean fencedOut;
        OpenSpansSnapshot spans;

        ActiveAttemptStream(String turnId, long generation, String incarnation, DurableOwnership ownership,
                            AgUiEventMapper mapper, OpenSpansSnapshot spans) {
            this.turnId = turnId;
            this.generation = generation;
            this.incarnation = incarnation;
            this.ownership = ownership;
            this.mapper = mapper;
            this.spans = spans;
        }

        void append(AgUiEvent frame) {
            if (fencedOut || !isCurrentTurn(turnId, incarnation)) {
                fencedOut = true;
                return;
            }
            OpenSpansSnapshot next = afterFrame(frame);
            eventStreamLog.appendFenced(turnId, generation, incarnation, frame, next);
            spans = next;
        }

        private OpenSpansSnapshot afterFrame(AgUiEvent frame) {
            String text = spans.openTextMessageId();
            String reasoning = spans.openReasoningId();
            boolean envelopeOnly = spans.reasoningEnvelopeOnly();
            List<String> calls = spans.openToolCallIds();
            Integer step = spans.openStepIndex();
            if (frame instanceof AgUiEvent.TextMessageStart start) {
                text = start.messageId();
            } else if (frame instanceof AgUiEvent.TextMessageEnd) {
                text = null;
            } else if (frame instanceof AgUiEvent.ReasoningStart start) {
                reasoning = start.messageId();
                envelopeOnly = true;
            } else if (frame instanceof AgUiEvent.ReasoningMessageStart) {
                envelopeOnly = false;
            } else if (frame instanceof AgUiEvent.ReasoningMessageEnd) {
                envelopeOnly = true;
            } else if (frame instanceof AgUiEvent.ReasoningEnd) {
                reasoning = null;
                envelopeOnly = false;
            } else if (frame instanceof AgUiEvent.ToolCallStart start) {
                calls = new ArrayList<>(calls);
                calls.add(start.toolCallId());
            } else if (frame instanceof AgUiEvent.ToolCallEnd end) {
                calls = new ArrayList<>(calls);
                calls.remove(end.toolCallId());
            } else if (frame instanceof AgUiEvent.StepStarted) {
                step = mapper.openSpansSnapshot().openStepIndex();
            } else if (frame instanceof AgUiEvent.StepFinished) {
                step = null;
            } else {
                return spans;
            }
            return new OpenSpansSnapshot(text, reasoning, calls, step, envelopeOnly);
        }
    }
}
