package dev.openhusky.agui;

import dev.openhusky.agui.EventStreamLog.OpenSpansSnapshot;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.util.HuskyExecutors;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    public static final Duration DEFAULT_DELTA_COALESCE_WINDOW = Duration.ofMillis(30);
    private static final int DEFAULT_MAX_COALESCED_CHARS = 2048;
    private static final int DEFAULT_MAX_COALESCED_FRAMES = 16;
    private static final int DEFAULT_MAX_PENDING_FRAMES = 64;
    private static final int DEFAULT_MAX_PENDING_CHARS = 32_768;
    private static final long MIN_PRE_WRITE_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long MAX_PRE_WRITE_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long INCOMPLETE_MARKER_RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final int MAX_BIND_ATTEMPTS = 4;

    private record AttemptKey(String turnId, String incarnation) {}

    private enum DeltaKind {
        TEXT,
        REASONING
    }

    private final EventStreamLog eventStreamLog;
    private final DurableTurnRuntime durableTurnRuntime;
    private final TurnStore turnStore;
    private final boolean emitInitialStateSnapshot;
    private final Duration deltaCoalesceWindow;
    private final long deltaCoalesceWindowNanos;
    private final int maxCoalescedChars;
    private final int maxCoalescedFrames;
    private final ScheduledThreadPoolExecutor flushScheduler;
    private final ExecutorService flushExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<AttemptKey, ActiveAttemptStream> activeStreams = new ConcurrentHashMap<>();
    private final Set<AttemptKey> ownedTurnIds = ConcurrentHashMap.newKeySet();
    private final AutoCloseable observerRegistration;

    private DurableAgUiStreamBridge(EventStreamLog eventStreamLog,
                                    DurableTurnRuntime durableTurnRuntime,
                                    TurnStore turnStore,
                                    boolean emitInitialStateSnapshot,
                                    Duration deltaCoalesceWindow) {
        this.eventStreamLog = Objects.requireNonNull(eventStreamLog, "eventStreamLog");
        this.durableTurnRuntime = durableTurnRuntime;
        this.turnStore = turnStore;
        this.emitInitialStateSnapshot = emitInitialStateSnapshot;
        Objects.requireNonNull(deltaCoalesceWindow, "deltaCoalesceWindow");
        if (deltaCoalesceWindow.isNegative()) {
            throw new IllegalArgumentException("deltaCoalesceWindow must not be negative: " + deltaCoalesceWindow);
        }
        this.deltaCoalesceWindow = deltaCoalesceWindow;
        this.deltaCoalesceWindowNanos = deltaCoalesceWindow.toNanos();
        this.maxCoalescedChars = DEFAULT_MAX_COALESCED_CHARS;
        this.maxCoalescedFrames = DEFAULT_MAX_COALESCED_FRAMES;
        if (this.deltaCoalesceWindowNanos > 0L) {
            ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "openhusky-agui-delta-flush");
                t.setDaemon(true);
                return t;
            });
            exec.setRemoveOnCancelPolicy(true);
            this.flushScheduler = exec;
            this.flushExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-agui-coalesce-");
        } else {
            this.flushScheduler = null;
            this.flushExecutor = null;
        }
        this.observerRegistration = durableTurnRuntime != null
                ? durableTurnRuntime.addObserver(this)
                : null;
    }

    public static DurableAgUiStreamBridge attach(DurableTurnRuntime durableTurnRuntime,
                                                 EventStreamLog eventStreamLog) {
        return attach(durableTurnRuntime, eventStreamLog, true, DEFAULT_DELTA_COALESCE_WINDOW);
    }

    public static DurableAgUiStreamBridge attach(DurableTurnRuntime durableTurnRuntime,
                                                 EventStreamLog eventStreamLog,
                                                 boolean emitInitialStateSnapshot) {
        return attach(durableTurnRuntime, eventStreamLog, emitInitialStateSnapshot, DEFAULT_DELTA_COALESCE_WINDOW);
    }

    public static DurableAgUiStreamBridge attach(DurableTurnRuntime durableTurnRuntime,
                                                 EventStreamLog eventStreamLog,
                                                 boolean emitInitialStateSnapshot,
                                                 Duration deltaCoalesceWindow) {
        Objects.requireNonNull(durableTurnRuntime, "durableTurnRuntime");
        Objects.requireNonNull(eventStreamLog, "eventStreamLog");
        return new DurableAgUiStreamBridge(eventStreamLog, durableTurnRuntime, durableTurnRuntime.turnStore(),
                emitInitialStateSnapshot, deltaCoalesceWindow);
    }

    /**
     * Creates a standalone bridge without auto-registering (for manual registration on a
     * {@link DurableTurnRuntime.Builder#observer(DurableTurnObserver)} or unit testing).
     */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog, boolean emitInitialStateSnapshot) {
        return create(eventStreamLog, emitInitialStateSnapshot, DEFAULT_DELTA_COALESCE_WINDOW);
    }

    /**
     * Creates a standalone bridge without auto-registering using an explicit delta coalescing window
     * ({@link Duration#ZERO} disables write-side coalescing).
     */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog,
                                                 boolean emitInitialStateSnapshot,
                                                 Duration deltaCoalesceWindow) {
        return new DurableAgUiStreamBridge(eventStreamLog, null, null, emitInitialStateSnapshot, deltaCoalesceWindow);
    }

    /** Manually registered observer with authoritative retention and incarnation checks. */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog, TurnStore turnStore,
                                                 boolean emitInitialStateSnapshot) {
        return create(eventStreamLog, turnStore, emitInitialStateSnapshot, DEFAULT_DELTA_COALESCE_WINDOW);
    }

    /**
     * Manually registered observer with authoritative retention, incarnation checks, and an explicit
     * delta coalescing window ({@link Duration#ZERO} disables write-side coalescing).
     */
    public static DurableAgUiStreamBridge create(EventStreamLog eventStreamLog,
                                                 TurnStore turnStore,
                                                 boolean emitInitialStateSnapshot,
                                                 Duration deltaCoalesceWindow) {
        return new DurableAgUiStreamBridge(eventStreamLog, null, Objects.requireNonNull(turnStore, "turnStore"),
                emitInitialStateSnapshot, deltaCoalesceWindow);
    }

    public EventStreamLog eventStreamLog() {
        return eventStreamLog;
    }

    public Duration deltaCoalesceWindow() {
        return deltaCoalesceWindow;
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
        Optional<DurableStreamAccess> durableAccess = eventStreamLog.durableStreamAccess();
        if (durableAccess.isPresent()) {
            handleDurableSubmitted(turn, durableAccess.get());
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

    private void handleDurableSubmitted(TurnRecord turn, DurableStreamAccess access) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        TurnRecord authoritative = turnStore == null ? turn
                : turnStore.getTurn(turnId)
                        .filter(current -> current.executionIncarnation().equals(incarnation)
                                && current.sessionId().equals(turn.sessionId()))
                        .orElse(null);
        if (authoritative == null) {
            return;
        }
        boolean allowed;
        if (authoritative.isGenuinelyUnstarted()) {
            DurableStreamAccess.DurableClaimResult init = access.initializeIfAbsent(
                    turnId, authoritative.sessionId(), incarnation, 0L, 0L);
            allowed = init.outcome() == DurableStreamAccess.ClaimOutcome.CLAIMED
                    || init.outcome() == DurableStreamAccess.ClaimOutcome.TERMINAL;
        } else {
            DurableStreamAccess.AttachOutcome attached = access.attachExisting(
                    turnId, authoritative.sessionId(), incarnation);
            allowed = attached == DurableStreamAccess.AttachOutcome.ATTACHED
                    || attached == DurableStreamAccess.AttachOutcome.TERMINAL;
        }
        if (!allowed) {
            log.debug("Durable stream submit hook skipped for turn '{}' (gen={}): stream missing or conflicted",
                    turnId, authoritative.executionGeneration());
            return;
        }
        AttemptKey key = new AttemptKey(turnId, incarnation);
        ownedTurnIds.add(key);
        if (!isCurrentTurn(turnId, incarnation)) {
            ownedTurnIds.remove(key);
            return;
        }
        evictSupersededLocalAttempts(turnId, incarnation);
    }

    @Override
    public void onTurnPurged(String turnId, String incarnation) {
        AttemptKey key = new AttemptKey(turnId, incarnation);
        ownedTurnIds.remove(key);
        ActiveAttemptStream attempt = activeStreams.remove(key);
        if (attempt != null) {
            attempt.lock.lock();
            try {
                attempt.fencedOut = true;
                attempt.cancelAndDiscardPendingLocked();
            } finally {
                attempt.lock.unlock();
            }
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
        Optional<DurableStreamAccess> durableAccess = eventStreamLog.durableStreamAccess();
        if (durableAccess.isPresent()) {
            DurableStreamAccess.AttachOutcome outcome = durableAccess.get().attachExisting(
                    turn.turnId(), turn.sessionId(), turn.executionIncarnation());
            return (outcome == DurableStreamAccess.AttachOutcome.ATTACHED
                    || outcome == DurableStreamAccess.AttachOutcome.TERMINAL)
                    && retainIfCurrent(turn);
        }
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
        Optional<DurableStreamAccess> durableAccess = eventStreamLog.durableStreamAccess();
        final EventStreamLog.WriterClaimResult claim;
        if (durableAccess.isPresent()) {
            TurnRecord authoritative = turnStore == null ? turn
                    : turnStore.getTurn(turnId)
                            .filter(current -> current.executionIncarnation().equals(turn.executionIncarnation())
                                    && current.sessionId().equals(sessionId)
                                    && current.status() == TurnStatus.RUNNING
                                    && current.ownership().filter(ownership::equals).isPresent())
                            .orElse(null);
            if (authoritative == null) {
                return;
            }
            try {
                DurableStreamAccess.DurableClaimResult result = generation == 1L
                        ? durableAccess.get().initializeIfAbsent(turnId, sessionId, turn.executionIncarnation(), generation, generation)
                        : durableAccess.get().claimExistingWriter(turnId, sessionId, turn.executionIncarnation(), generation, generation);
                if (result.outcome() == DurableStreamAccess.ClaimOutcome.MISSING) {
                    log.warn("Durable stream missing for turn '{}' attempt generation {}; skipping stream writes",
                            turnId, generation);
                    return;
                }
                if (result.outcome() == DurableStreamAccess.ClaimOutcome.CONFLICT) {
                    log.warn("Durable stream identity conflict for turn '{}' attempt generation {}; skipping stream writes",
                            turnId, generation);
                    return;
                }
                if (result.outcome() == DurableStreamAccess.ClaimOutcome.TERMINAL) {
                    return;
                }
                claim = result.claim();
            } catch (StaleStreamWriteException stale) {
                handleStaleWrite(turnId, stale);
                return;
            }
        } else {
            if (!isCurrentTurn(turnId, turn.executionIncarnation())) return;
            try {
                claim = claimWriter(turn, generation);
            } catch (StaleStreamWriteException stale) {
                handleStaleWrite(turnId, stale);
                return;
            }
        }
        if (claim == null || !retainIfCurrent(turn) || claim.terminal()) return;
        if (!isCurrentAttempt(turnId, turn.executionIncarnation(), generation)
                || isSupersededInStream(turnId, turn.executionIncarnation(), generation)) {
            return;
        }
        boolean runAlreadyStarted = claim.lastSequenceId() > 0L;
        AgUiEventMapper mapper = AgUiEventMapper.forDurableTurn(sessionId, turnId, runAlreadyStarted);
        AttemptKey key = new AttemptKey(turnId, turn.executionIncarnation());
        ActiveAttemptStream attempt = new ActiveAttemptStream(turnId, sessionId, generation, turn.executionIncarnation(),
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
            List<AgUiEvent> closingFrames = mapper.closeAbandonedSpans(claim.openSpans(), System.currentTimeMillis());
            if (!closingFrames.isEmpty()) {
                attempt.appendAll(closingFrames);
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
                if (attempt.streamCorrupted && !attempt.incompleteMarkerPersisted) {
                    attempt.tryPersistStreamIncompleteLocked(false);
                }
                return;
            }
            List<AgUiEvent> mapped = attempt.mapper.map(event);
            if (mapped.isEmpty()) {
                return;
            }
            List<AgUiEvent> batch = null;
            for (AgUiEvent agUiEvent : mapped) {
                if (emitInitialStateSnapshot
                        && agUiEvent instanceof AgUiEvent.RunStarted
                        && event instanceof AgentEvent.RunStarted rs
                        && !rs.initialState().isEmpty()) {
                    if (batch == null) {
                        batch = new ArrayList<>(mapped.size() + 1);
                        for (AgUiEvent prior : mapped) {
                            if (prior == agUiEvent) {
                                break;
                            }
                            batch.add(prior);
                        }
                    }
                    batch.add(agUiEvent);
                    Map<String, Object> stateSnap = new LinkedHashMap<>(rs.initialState());
                    batch.add(new AgUiEvent.StateSnapshot(stateSnap, agUiEvent.timestamp(), Map.of()));
                } else if (batch != null) {
                    batch.add(agUiEvent);
                }
            }
            attempt.appendAll(batch != null ? batch : mapped);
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
    public void onTurnSuspendedWaitingInteraction(
            TurnRecord turn,
            DurableOwnership ownership,
            dev.openhusky.core.durable.InteractionRecord interaction
    ) {
        // RFC-033 §6.2: Best-effort hint BEFORE closing/revoking writer; failure MUST NOT revoke flush proof or corrupt stream!
        if (turn != null && interaction != null) {
            emitBestEffortInteractionHint(turn.turnId(), ownership, "openhusky.interaction.pending", Map.of(
                    "interactionId", interaction.interactionId(),
                    "turnId", turn.turnId(),
                    "kind", interaction.kind().name(),
                    "expiresAt", interaction.expiresAt().toString()));
        }
        pauseAttemptWithoutTerminal(turn, ownership);
    }

    @Override
    public void onInteractionResolved(
            TurnRecord turn,
            DurableOwnership ownership,
            String interactionId,
            String kind,
            String outcomeCode
    ) {
        if (turn == null || ownership == null || interactionId == null) {
            return;
        }
        emitBestEffortInteractionHint(turn.turnId(), ownership, "openhusky.interaction.resolved", Map.of(
                "interactionId", interactionId,
                "turnId", turn.turnId(),
                "kind", kind != null ? kind : "UNKNOWN",
                "outcomeCode", outcomeCode != null ? outcomeCode : "RESOLVED"));
    }

    private void emitBestEffortInteractionHint(
            String turnId,
            DurableOwnership ownership,
            String customName,
            Map<String, Object> value
    ) {
        if (turnId == null || ownership == null || ownership.executionIncarnation() == null) {
            return;
        }
        ActiveAttemptStream attempt = activeStreams.get(new AttemptKey(turnId, ownership.executionIncarnation()));
        if (attempt == null || !ownership.equals(attempt.ownership)) {
            return;
        }
        attempt.lock.lock();
        try {
            if (attempt.fencedOut || attempt.streamCorrupted) {
                return;
            }
            attempt.flushAllPendingLocked();
            if (attempt.fencedOut || attempt.streamCorrupted) {
                return;
            }
            eventStreamLog.appendFenced(
                    attempt.turnId,
                    attempt.generation,
                    attempt.incarnation,
                    new AgUiEvent.Custom(customName, value, System.currentTimeMillis(), Map.of()),
                    attempt.mapper.openSpansSnapshot());
        } catch (RuntimeException ex) {
            // Hint loss is explicitly tolerated (RFC-033 §6.2): never mark stream corrupted or revoke flush proof.
            log.debug("Dropping best-effort AG-UI hint '{}' for turn '{}': {}",
                    customName, turnId, ex.getMessage());
        } finally {
            attempt.lock.unlock();
        }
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
    public void onBeforeTurnOutcomeCommit(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null || ownership == null) {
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
                if (attempt.streamCorrupted && !attempt.incompleteMarkerPersisted) {
                    attempt.tryPersistStreamIncompleteLocked(true);
                }
                return;
            }
            attempt.cancelScheduledFlushLocked();
            attempt.resetPreWriteBackoffLocked();
            attempt.flushAllPendingLocked();
            if (!attempt.fencedOut && !attempt.streamCorrupted) {
                eventStreamLog.durableStreamAccess().ifPresent(access ->
                        access.confirmFlushed(turnId, attempt.sessionId, attempt.incarnation,
                                attempt.generation, ownership.executionGeneration()));
            }
        } catch (StaleStreamWriteException stale) {
            attempt.fencedOut = true;
            attempt.discardPendingLocked();
            handleStaleWrite(turnId, stale);
        } catch (RuntimeException ex) {
            if (attempt.hasPendingLocked() || attempt.streamCorrupted) {
                attempt.markStreamCorruptedLocked();
            }
            log.warn("Pre-commit AG-UI stream flush failed for turn '{}'; marking stream incomplete before outcome commit: {}",
                    turnId, ex.getMessage());
        } finally {
            attempt.lock.unlock();
        }
    }

    @Override
    public void onTurnAttemptEnded(String turnId, DurableOwnership ownership) {
        ActiveAttemptStream attempt = removeMatchingAttempt(turnId, ownership);
        if (attempt != null) {
            try {
                boolean corruptHandled = false;
                attempt.lock.lock();
                try {
                    attempt.cancelScheduledFlushLocked();
                    if (!attempt.fencedOut) {
                        attempt.flushAllPendingLocked();
                    }
                } catch (StaleStreamWriteException stale) {
                    handleStaleWrite(turnId, stale);
                } catch (RuntimeException ex) {
                    if (attempt.hasPendingLocked() || attempt.streamCorrupted) {
                        corruptHandled = true;
                        attempt.markStreamCorruptedLocked();
                    }
                    throw ex;
                } finally {
                    if (!corruptHandled && attempt.streamCorrupted && !attempt.incompleteMarkerPersisted) {
                        attempt.tryPersistStreamIncompleteLocked(true);
                    }
                    attempt.fencedOut = true;
                    attempt.discardPendingLocked();
                    attempt.lock.unlock();
                }
            } finally {
                try {
                    eventStreamLog.revokeWriter(turnId, ownership.executionGeneration(), ownership.executionIncarnation());
                } catch (StaleStreamWriteException stale) {
                    log.debug("Ignoring stale writer revocation on attempt end for turn '{}': {}",
                            turnId, stale.getMessage());
                } catch (RuntimeException ex) {
                    log.warn("Failed to revoke writer on attempt end for turn '{}': {}",
                            turnId, ex.getMessage(), ex);
                }
            }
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
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (observerRegistration != null) {
            try {
                observerRegistration.close();
            } catch (Exception ex) {
                log.error("Failed to unregister DurableAgUiStreamBridge observer", ex);
            }
        }
        try {
            for (ActiveAttemptStream attempt : activeStreams.values()) {
                try {
                    onTurnAttemptEnded(attempt.turnId, attempt.ownership);
                } catch (RuntimeException ex) {
                    log.error("Failed to flush AG-UI stream on bridge close for turn '" + attempt.turnId + "'", ex);
                }
            }
        } finally {
            activeStreams.clear();
            ownedTurnIds.clear();
            if (flushScheduler != null) {
                flushScheduler.shutdownNow();
            }
            if (flushExecutor != null) {
                HuskyExecutors.close(flushExecutor);
            }
        }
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
        boolean corruptHandled = false;
        attempt.lock.lock();
        try {
            attempt.cancelScheduledFlushLocked();
            if (attempt.fencedOut) {
                if (attempt.streamCorrupted && !attempt.incompleteMarkerPersisted) {
                    corruptHandled = true;
                    attempt.tryPersistStreamIncompleteLocked(true);
                }
                attempt.discardPendingLocked();
                return;
            }
            attempt.flushAllPendingLocked();
            List<AgUiEvent> closingFrames = attempt.mapper.closeOpenSpans(System.currentTimeMillis());
            if (!closingFrames.isEmpty()) {
                attempt.appendAll(closingFrames);
            }
        } catch (StaleStreamWriteException stale) {
            attempt.discardPendingLocked();
            handleStaleWrite(turnId, stale);
        } catch (RuntimeException ex) {
            if (attempt.hasPendingLocked() || attempt.streamCorrupted) {
                corruptHandled = true;
                attempt.markStreamCorruptedLocked();
            }
            throw ex;
        } finally {
            if (!corruptHandled && attempt.streamCorrupted && !attempt.incompleteMarkerPersisted) {
                attempt.tryPersistStreamIncompleteLocked(true);
            }
            attempt.fencedOut = true;
            attempt.discardPendingLocked();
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
        Optional<DurableStreamAccess> durableAccess = eventStreamLog.durableStreamAccess();
        if (durableAccess.isPresent()) {
            finishDurableTerminalStream(turn, durableAccess.get());
            return;
        }
        String id = turn.turnId();
        if (!registerStream(turn)) return;
        AttemptKey key = new AttemptKey(id, turn.executionIncarnation());
        ActiveAttemptStream local = activeStreams.get(key);
        boolean streamCorrupted = false;
        if (local != null) {
            local.lock.lock();
            try {
                local.cancelScheduledFlushLocked();
                if (!local.fencedOut) {
                    local.flushAllPendingLocked();
                }
                streamCorrupted = local.streamCorrupted;
                local.fencedOut = true;
                local.discardPendingLocked();
                activeStreams.remove(key, local);
            } catch (StaleStreamWriteException stale) {
                local.fencedOut = true;
                local.discardPendingLocked();
                activeStreams.remove(key, local);
                handleStaleWrite(id, stale);
            } catch (RuntimeException ex) {
                if (local.streamCorrupted) {
                    streamCorrupted = true;
                    local.fencedOut = true;
                    local.discardPendingLocked();
                    activeStreams.remove(key, local);
                    log.warn("Ambiguous stream write failure while flushing terminal turn '{}'; marking stream incomplete: {}",
                            id, ex.getMessage());
                } else if (!local.fencedOut) {
                    // Preserve pending buffered frames and keep the local attempt registered so a
                    // subsequent reconcileTerminal/onTurnCompleted call can flush cleanly.
                    throw ex;
                } else {
                    local.discardPendingLocked();
                    activeStreams.remove(key, local);
                    throw ex;
                }
            } finally {
                local.lock.unlock();
            }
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
        // Revoke the previous generation atomically before reading the snapshot so two reconcilers
        // cannot emit duplicate terminal frames under the same generation.
        if (!eventStreamLog.revokeWriter(id, generation, turn.executionIncarnation()) && eventStreamLog.streamMetadata(id).isPresent()) {
            return;
        }
        if (!isCurrentTurn(id, turn.executionIncarnation())) return;
        generation++;
        var claim = claimWriter(turn, generation);
        if (claim == null || claim.terminal()) {
            return;
        }
        // Inspect only the last event type of the claimed stream to avoid duplicating terminal frames.
        AgUiEvent last = claim.lastSequenceId() == 0 ? null
                : eventStreamLog.readAfter(id, claim.lastSequenceId() - 1, 1).stream()
                        .findFirst().map(EventStreamLog.SequencedEvent::event).orElse(null);
        boolean lastWasIncompleteCustom = last instanceof AgUiEvent.Custom c
                && "openhusky:stream_incomplete".equals(c.name());
        boolean alreadyFinished = last instanceof AgUiEvent.RunFinished
                || (last instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code()));
        boolean incomplete = streamCorrupted || claim.openSpans().streamIncomplete() || lastWasIncompleteCustom;
        if (!alreadyFinished) {
            long now = System.currentTimeMillis();
            if (incomplete) {
                var mapper = AgUiEventMapper.forDurableTurn(turn.sessionId(), id, true);
                var writer = new ActiveAttemptStream(id, generation, turn.executionIncarnation(), null, mapper,
                        claim.openSpans().withStreamIncomplete());
                List<AgUiEvent> incompleteFrames = new ArrayList<>();
                if (!lastWasIncompleteCustom) {
                    incompleteFrames.addAll(mapper.closeAbandonedSpans(claim.openSpans(), now));
                    incompleteFrames.add(new AgUiEvent.Custom(
                            "openhusky:stream_incomplete",
                            Map.of(
                                    "turnId", id,
                                    "reason", "STREAM_WRITE_FAILED",
                                    "resyncFromSession", true,
                                    "turnStatus", turn.status().name()),
                            now,
                            Map.of()));
                }
                if (!(last instanceof AgUiEvent.RunError)) {
                    incompleteFrames.add(new AgUiEvent.RunError(
                            "Stream incomplete due to event log write failure; resync from session snapshot",
                            "STREAM_INCOMPLETE",
                            now,
                            Map.of(
                                    "resyncFromSession", true,
                                    "turnStatus", turn.status().name())));
                }
                writer.appendAll(incompleteFrames);
            } else {
                boolean resumeLocal = local != null && claim.openSpans().equals(local.mapper.openSpansSnapshot());
                var mapper = resumeLocal ? local.mapper : AgUiEventMapper.forDurableTurn(turn.sessionId(), id, true);
                var writer = new ActiveAttemptStream(id, generation, turn.executionIncarnation(), null, mapper, claim.openSpans());
                List<AgUiEvent> frames = new ArrayList<>();
                if (!resumeLocal) {
                    frames.addAll(mapper.closeAbandonedSpans(claim.openSpans(), now));
                }
                for (var frame : terminalFrames(turn, mapper, now)) {
                    if (!(last instanceof AgUiEvent.RunError && frame instanceof AgUiEvent.RunError)) {
                        frames.add(frame);
                    }
                }
                writer.appendAll(frames);
            }
        }
        if (isCurrentTurn(id, turn.executionIncarnation())) {
            eventStreamLog.markTerminalFenced(id, generation, turn.executionIncarnation());
        }
    }

    private void finishDurableTerminalStream(TurnRecord turn, DurableStreamAccess access) {
        String id = turn.turnId();
        String sessionId = turn.sessionId();
        String incarnation = turn.executionIncarnation();
        AttemptKey key = new AttemptKey(id, incarnation);
        ActiveAttemptStream local = activeStreams.get(key);
        boolean streamCorrupted = false;
        if (local != null) {
            local.lock.lock();
            try {
                local.cancelScheduledFlushLocked();
                if (!local.fencedOut) {
                    local.flushAllPendingLocked();
                    if (!local.fencedOut && !local.streamCorrupted && local.ownership != null) {
                        access.confirmFlushed(id, sessionId, incarnation,
                                local.generation, local.ownership.executionGeneration());
                    }
                }
                streamCorrupted = local.streamCorrupted;
                local.fencedOut = true;
                local.discardPendingLocked();
                activeStreams.remove(key, local);
            } catch (StaleStreamWriteException stale) {
                local.fencedOut = true;
                local.discardPendingLocked();
                activeStreams.remove(key, local);
                handleStaleWrite(id, stale);
            } catch (RuntimeException ex) {
                if (local.streamCorrupted) {
                    streamCorrupted = true;
                    local.fencedOut = true;
                    local.discardPendingLocked();
                    activeStreams.remove(key, local);
                    log.warn("Ambiguous stream write failure while flushing terminal turn '{}'; marking stream incomplete: {}",
                            id, ex.getMessage());
                } else if (!local.fencedOut) {
                    throw ex;
                } else {
                    local.discardPendingLocked();
                    activeStreams.remove(key, local);
                    throw ex;
                }
            } finally {
                local.lock.unlock();
            }
        }
        ownedTurnIds.remove(key);
        evictSupersededLocalAttempts(id, incarnation);

        DurableStreamAccess.AttachOutcome attach = access.attachExisting(id, sessionId, incarnation);
        if (attach == DurableStreamAccess.AttachOutcome.MISSING
                || attach == DurableStreamAccess.AttachOutcome.TERMINAL) {
            return;
        }
        if (attach == DurableStreamAccess.AttachOutcome.CONFLICT) {
            throw new SecurityException("Run stream already belongs to a different session or incarnation");
        }

        var expected = new EventStreamLog.StreamIdentity(sessionId, incarnation);
        DurableStreamAccess.ReplayInspection inspection = access.inspectReplay(id, expected, 0L, 0);
        if (inspection.status() == DurableStreamAccess.ReplayStatus.MISSING) {
            return;
        }
        if (inspection.status() == DurableStreamAccess.ReplayStatus.CONFLICT) {
            throw new SecurityException("Run stream already belongs to a different session or incarnation");
        }
        var meta = inspection.metadata();
        if (meta != null && meta.isTerminal()) {
            return;
        }
        long generation = meta != null ? meta.writerGeneration() : 0L;
        if (generation == 0L || generation < turn.executionGeneration()) {
            if (!isCurrentTurn(id, incarnation)) {
                return;
            }
            generation = Math.max(1L, turn.executionGeneration());
            DurableStreamAccess.DurableClaimResult initial =
                    access.claimExistingWriter(id, sessionId, incarnation, generation, null);
            if (initial.outcome() != DurableStreamAccess.ClaimOutcome.CLAIMED) {
                return;
            }
        }
        if (!eventStreamLog.revokeWriter(id, generation, incarnation)) {
            var refreshed = eventStreamLog.streamMetadata(id);
            if (refreshed.isPresent()) {
                return;
            }
            return;
        }
        if (!isCurrentTurn(id, incarnation)) {
            return;
        }
        generation++;
        DurableStreamAccess.DurableClaimResult claimed =
                access.claimExistingWriter(id, sessionId, incarnation, generation, null);
        if (claimed.outcome() != DurableStreamAccess.ClaimOutcome.CLAIMED || claimed.claim() == null) {
            return;
        }
        EventStreamLog.WriterClaimResult claim = claimed.claim();
        if (claim.terminal()) {
            return;
        }

        // Re-check flush proof atomically after claim (never treat writer_gen takeover as flush proof).
        DurableStreamAccess.ReplayInspection postClaim = access.inspectReplay(id, expected, 0L, 0);
        if (postClaim.status() == DurableStreamAccess.ReplayStatus.MISSING) {
            return;
        }
        if (postClaim.metadata() != null && postClaim.metadata().isTerminal()) {
            return;
        }
        boolean executed = turn.executionGeneration() > 0L;
        boolean flushProofValid = !executed || (
                postClaim.status() != DurableStreamAccess.ReplayStatus.CORRUPTED
                        && postClaim.status() != DurableStreamAccess.ReplayStatus.UNAVAILABLE
                        && postClaim.hasFlushProofFor(turn.executionGeneration()));
        AgUiEvent last = claim.lastSequenceId() == 0L ? null
                : eventStreamLog.readAfter(id, expected, Math.max(0L, claim.lastSequenceId() - 1L), 1).stream()
                        .findFirst().map(EventStreamLog.SequencedEvent::event).orElse(null);
        boolean lastWasIncompleteCustom = last instanceof AgUiEvent.Custom c
                && "openhusky:stream_incomplete".equals(c.name());
        boolean alreadyFinished = last instanceof AgUiEvent.RunFinished
                || (last instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code()));
        boolean incomplete = streamCorrupted
                || !flushProofValid
                || claim.openSpans().streamIncomplete()
                || lastWasIncompleteCustom;

        if (!alreadyFinished) {
            long now = System.currentTimeMillis();
            if (incomplete) {
                var mapper = AgUiEventMapper.forDurableTurn(sessionId, id, true);
                var writer = new ActiveAttemptStream(id, sessionId, generation, incarnation, null, mapper,
                        claim.openSpans().withStreamIncomplete());
                List<AgUiEvent> incompleteFrames = new ArrayList<>();
                if (!lastWasIncompleteCustom) {
                    incompleteFrames.addAll(mapper.closeAbandonedSpans(claim.openSpans(), now));
                    incompleteFrames.add(new AgUiEvent.Custom(
                            "openhusky:stream_incomplete",
                            Map.of(
                                    "turnId", id,
                                    "reason", flushProofValid ? "STREAM_WRITE_FAILED" : "STREAM_FLUSH_UNCONFIRMED",
                                    "resyncFromSession", true,
                                    "turnStatus", turn.status().name()),
                            now,
                            Map.of()));
                }
                if (!(last instanceof AgUiEvent.RunError)) {
                    incompleteFrames.add(new AgUiEvent.RunError(
                            "Stream incomplete due to event log write failure; resync from session snapshot",
                            "STREAM_INCOMPLETE",
                            now,
                            Map.of(
                                    "resyncFromSession", true,
                                    "turnStatus", turn.status().name())));
                }
                writer.appendAll(incompleteFrames);
            } else {
                boolean resumeLocal = local != null && claim.openSpans().equals(local.mapper.openSpansSnapshot());
                var mapper = resumeLocal ? local.mapper : AgUiEventMapper.forDurableTurn(sessionId, id, true);
                var writer = new ActiveAttemptStream(id, sessionId, generation, incarnation, null, mapper, claim.openSpans());
                List<AgUiEvent> frames = new ArrayList<>();
                if (!resumeLocal) {
                    frames.addAll(mapper.closeAbandonedSpans(claim.openSpans(), now));
                }
                for (var frame : terminalFrames(turn, mapper, now)) {
                    if (!(last instanceof AgUiEvent.RunError && frame instanceof AgUiEvent.RunError)) {
                        frames.add(frame);
                    }
                }
                writer.appendAll(frames);
            }
        }
        if (isCurrentTurn(id, incarnation)) {
            eventStreamLog.markTerminalFenced(id, generation, incarnation);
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
        notifyStaleWriterRejected(turnId);
    }

    private void notifyStaleWriterRejected(String turnId) {
        if (durableTurnRuntime != null) {
            durableTurnRuntime.notifyStaleWriterRejected(turnId);
        }
    }

    private static final class PendingDelta {
        final DeltaKind kind;
        final String messageId;
        final StringBuilder delta;
        final long firstTimestamp;
        final long firstBufferedNanos;
        int frames;

        PendingDelta(DeltaKind kind, String messageId, String firstChunk,
                     long firstTimestamp, long firstBufferedNanos) {
            this.kind = kind;
            this.messageId = messageId;
            this.delta = new StringBuilder(firstChunk);
            this.firstTimestamp = firstTimestamp;
            this.firstBufferedNanos = firstBufferedNanos;
            this.frames = 1;
        }

        AgUiEvent toEvent() {
            String text = delta.toString();
            return kind == DeltaKind.TEXT
                    ? new AgUiEvent.TextMessageContent(messageId, text, firstTimestamp, Map.of())
                    : new AgUiEvent.ReasoningMessageContent(messageId, text, firstTimestamp, Map.of());
        }
    }

    private static int estimateFrameChars(AgUiEvent frame) {
        if (frame instanceof AgUiEvent.TextMessageContent tmc) {
            return tmc.delta().length();
        }
        if (frame instanceof AgUiEvent.ReasoningMessageContent rmc) {
            return rmc.delta().length();
        }
        if (frame instanceof AgUiEvent.ToolCallArgs tca) {
            return tca.delta().length();
        }
        if (frame instanceof AgUiEvent.ToolCallResult tcr) {
            return tcr.content().length();
        }
        return 0;
    }

    private final class ActiveAttemptStream {
        final String turnId;
        final String sessionId;
        final long generation;
        final String incarnation;
        final DurableOwnership ownership;
        final AgUiEventMapper mapper;
        final ReentrantLock lock = new ReentrantLock();
        volatile boolean fencedOut;
        volatile boolean streamCorrupted;
        volatile boolean incompleteMarkerPersisted;
        long nextIncompletePersistAfterNanos;
        OpenSpansSnapshot spans;
        final ArrayDeque<AgUiEvent> pendingFrames = new ArrayDeque<>();
        PendingDelta trailingDelta;
        int pendingChars;
        int consecutivePreWriteFailures;
        long nextPreWriteRetryAfterNanos;
        ScheduledFuture<?> pendingFlushFuture;
        long flushScheduleToken;

        ActiveAttemptStream(String turnId, long generation, String incarnation, DurableOwnership ownership,
                            AgUiEventMapper mapper, OpenSpansSnapshot spans) {
            this(turnId, null, generation, incarnation, ownership, mapper, spans);
        }

        ActiveAttemptStream(String turnId, String sessionId, long generation, String incarnation,
                            DurableOwnership ownership, AgUiEventMapper mapper, OpenSpansSnapshot spans) {
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.generation = generation;
            this.incarnation = incarnation;
            this.ownership = ownership;
            this.mapper = mapper;
            this.spans = spans != null ? spans : OpenSpansSnapshot.EMPTY;
            if (this.spans.streamIncomplete()) {
                this.streamCorrupted = true;
                this.incompleteMarkerPersisted = true;
            }
        }

        void appendAll(List<AgUiEvent> frames) {
            if (fencedOut) {
                cancelAndDiscardPendingLocked();
                return;
            }
            for (AgUiEvent frame : frames) {
                if (fencedOut) {
                    cancelAndDiscardPendingLocked();
                    return;
                }
                enqueueFrameLocked(frame);
            }
            if (!fencedOut) {
                drainReadyLocked();
            }
        }

        private void enqueueFrameLocked(AgUiEvent frame) {
            if (deltaCoalesceWindowNanos > 0L) {
                if (frame instanceof AgUiEvent.TextMessageContent tmc && tmc.metadata().isEmpty()) {
                    enqueueDeltaLocked(DeltaKind.TEXT, tmc.messageId(), tmc.delta(), tmc.timestamp());
                    return;
                }
                if (frame instanceof AgUiEvent.ReasoningMessageContent rmc && rmc.metadata().isEmpty()) {
                    enqueueDeltaLocked(DeltaKind.REASONING, rmc.messageId(), rmc.delta(), rmc.timestamp());
                    return;
                }
            }
            promoteTrailingDeltaLocked();
            pendingFrames.addLast(frame);
            pendingChars += estimateFrameChars(frame);
            checkPendingBufferOverflowLocked();
        }

        private void enqueueDeltaLocked(DeltaKind kind, String messageId, String chunk, long timestamp) {
            if (trailingDelta != null && trailingDelta.kind == kind && trailingDelta.messageId.equals(messageId)) {
                trailingDelta.delta.append(chunk);
                trailingDelta.frames++;
                pendingChars += chunk.length();
                checkPendingBufferOverflowLocked();
                return;
            }
            promoteTrailingDeltaLocked();
            trailingDelta = new PendingDelta(kind, messageId, chunk, timestamp, System.nanoTime());
            pendingChars += chunk.length();
            checkPendingBufferOverflowLocked();
        }

        private boolean checkPendingBufferOverflowLocked() {
            if (consecutivePreWriteFailures <= 0) {
                return false;
            }
            boolean frameOverflow = pendingFrames.size() > DEFAULT_MAX_PENDING_FRAMES;
            boolean charOverflow = pendingChars > DEFAULT_MAX_PENDING_CHARS;
            if (frameOverflow || charOverflow) {
                log.warn("AG-UI pending buffer exceeded bounds during pre-write failures for turn '{}' (frames={}, chars={}); marking stream incomplete",
                        turnId, pendingFrames.size(), pendingChars);
                markStreamCorruptedLocked();
                return true;
            }
            return false;
        }

        private void markStreamCorruptedLocked() {
            streamCorrupted = true;
            fencedOut = true;
            spans = spans.withStreamIncomplete();
            cancelAndDiscardPendingLocked();
            tryPersistStreamIncompleteLocked(true);
        }

        void tryPersistStreamIncompleteLocked(boolean force) {
            if (!streamCorrupted || incompleteMarkerPersisted) {
                return;
            }
            long nowNanos = System.nanoTime();
            if (!force && nowNanos < nextIncompletePersistAfterNanos) {
                return;
            }
            try {
                OpenSpansSnapshot authoritative = eventStreamLog.loadOpenSpans(turnId);
                OpenSpansSnapshot merged = (authoritative != null ? authoritative : spans).withStreamIncomplete();
                eventStreamLog.updateOpenSpans(turnId, generation, incarnation, merged);
                spans = merged;
                incompleteMarkerPersisted = true;
            } catch (StaleStreamWriteException stale) {
                incompleteMarkerPersisted = true;
                handleStaleWrite(turnId, stale);
            } catch (RuntimeException ex) {
                nextIncompletePersistAfterNanos = nowNanos + INCOMPLETE_MARKER_RETRY_NANOS;
                log.debug("Failed to persist streamIncomplete marker for turn '{}': {}", turnId, ex.getMessage());
            }
        }

        private boolean isPreWriteBackoffActiveLocked() {
            return consecutivePreWriteFailures > 0 && System.nanoTime() < nextPreWriteRetryAfterNanos;
        }

        private long recordPreWriteFailureLocked() {
            consecutivePreWriteFailures++;
            long base = Math.max(deltaCoalesceWindowNanos, MIN_PRE_WRITE_BACKOFF_NANOS);
            long shift = Math.min(5, consecutivePreWriteFailures - 1);
            long backoff = Math.min(MAX_PRE_WRITE_BACKOFF_NANOS, base << shift);
            nextPreWriteRetryAfterNanos = System.nanoTime() + backoff;
            return backoff;
        }

        private void resetPreWriteBackoffLocked() {
            consecutivePreWriteFailures = 0;
            nextPreWriteRetryAfterNanos = 0L;
        }

        private boolean checkCurrentTurnForWriteLocked() {
            try {
                if (!isCurrentTurn(turnId, incarnation)) {
                    fencedOut = true;
                    cancelAndDiscardPendingLocked();
                    notifyStaleWriterRejected(turnId);
                    return false;
                }
                return true;
            } catch (RuntimeException ex) {
                long backoffNanos = recordPreWriteFailureLocked();
                if (!checkPendingBufferOverflowLocked()) {
                    scheduleFlushLocked(backoffNanos);
                }
                throw ex;
            }
        }

        private void promoteTrailingDeltaLocked() {
            if (trailingDelta != null) {
                pendingFrames.addLast(trailingDelta.toEvent());
                trailingDelta = null;
            }
        }

        private boolean hasPendingLocked() {
            return !pendingFrames.isEmpty() || trailingDelta != null;
        }

        private boolean isTrailingDeltaReadyLocked() {
            return trailingDelta != null && (
                    deltaCoalesceWindowNanos == 0L
                            || trailingDelta.delta.length() >= maxCoalescedChars
                            || trailingDelta.frames >= maxCoalescedFrames
                            || (System.nanoTime() - trailingDelta.firstBufferedNanos) >= deltaCoalesceWindowNanos
            );
        }

        private void drainReadyLocked() {
            if (isPreWriteBackoffActiveLocked()) {
                scheduleFlushLocked(Math.max(1L, nextPreWriteRetryAfterNanos - System.nanoTime()));
                return;
            }
            try {
                drainPendingFramesLocked();
                if (trailingDelta != null) {
                    if (isTrailingDeltaReadyLocked()) {
                        flushTrailingDeltaLocked();
                    } else if (!fencedOut) {
                        scheduleFlushLocked(deltaCoalesceWindowNanos);
                        return;
                    }
                }
                cancelScheduledFlushLocked();
            } catch (RuntimeException ex) {
                if (!fencedOut && !streamCorrupted && hasPendingLocked()) {
                    if (consecutivePreWriteFailures > 0) {
                        checkPendingBufferOverflowLocked();
                    }
                    if (!fencedOut && !streamCorrupted && hasPendingLocked()) {
                        long delay = consecutivePreWriteFailures > 0
                                ? Math.max(1L, nextPreWriteRetryAfterNanos - System.nanoTime())
                                : deltaCoalesceWindowNanos;
                        scheduleFlushLocked(delay);
                    }
                }
                throw ex;
            }
        }

        void flushAllPendingLocked() {
            cancelScheduledFlushLocked();
            if (fencedOut) {
                discardPendingLocked();
                return;
            }
            drainPendingFramesLocked();
            if (trailingDelta != null) {
                flushTrailingDeltaLocked();
            }
        }

        private void drainPendingFramesLocked() {
            while (!pendingFrames.isEmpty()) {
                if (fencedOut) {
                    cancelAndDiscardPendingLocked();
                    return;
                }
                if (!checkCurrentTurnForWriteLocked()) {
                    return;
                }
                AgUiEvent head = pendingFrames.peekFirst();
                OpenSpansSnapshot next = afterFrame(head);
                try {
                    eventStreamLog.appendFenced(turnId, generation, incarnation, head, next);
                    pendingFrames.pollFirst();
                    pendingChars = Math.max(0, pendingChars - estimateFrameChars(head));
                    spans = next;
                    resetPreWriteBackoffLocked();
                } catch (StaleStreamWriteException stale) {
                    fencedOut = true;
                    cancelAndDiscardPendingLocked();
                    throw stale;
                } catch (RuntimeException ex) {
                    markStreamCorruptedLocked();
                    throw ex;
                }
            }
        }

        private void flushTrailingDeltaLocked() {
            if (trailingDelta == null) {
                return;
            }
            if (fencedOut) {
                cancelAndDiscardPendingLocked();
                return;
            }
            if (!checkCurrentTurnForWriteLocked()) {
                return;
            }
            AgUiEvent event = trailingDelta.toEvent();
            int flushedChars = trailingDelta.delta.length();
            OpenSpansSnapshot next = afterFrame(event);
            try {
                eventStreamLog.appendFenced(turnId, generation, incarnation, event, next);
                trailingDelta = null;
                pendingChars = Math.max(0, pendingChars - flushedChars);
                spans = next;
                resetPreWriteBackoffLocked();
            } catch (StaleStreamWriteException stale) {
                fencedOut = true;
                cancelAndDiscardPendingLocked();
                throw stale;
            } catch (RuntimeException ex) {
                markStreamCorruptedLocked();
                throw ex;
            }
        }

        void cancelScheduledFlushLocked() {
            flushScheduleToken++;
            ScheduledFuture<?> future = pendingFlushFuture;
            pendingFlushFuture = null;
            if (future != null) {
                future.cancel(false);
            }
        }

        void discardPendingLocked() {
            pendingFrames.clear();
            trailingDelta = null;
            pendingChars = 0;
        }

        void cancelAndDiscardPendingLocked() {
            cancelScheduledFlushLocked();
            discardPendingLocked();
        }

        private void scheduleFlushLocked(long delayNanos) {
            if (pendingFlushFuture != null || flushScheduler == null || closed.get()) {
                return;
            }
            long effectiveDelay = Math.max(0L, delayNanos);
            long token = ++flushScheduleToken;
            try {
                pendingFlushFuture = flushScheduler.schedule(() -> {
                    if (closed.get() || fencedOut) {
                        return;
                    }
                    try {
                        flushExecutor.execute(() -> flushFromTimer(token));
                    } catch (Throwable rejected) {
                        // Ignore during bridge shutdown
                    }
                }, effectiveDelay, TimeUnit.NANOSECONDS);
            } catch (Throwable rejected) {
                // Ignore if scheduler is shutting down
            }
        }

        private void flushFromTimer(long expectedToken) {
            lock.lock();
            try {
                if (fencedOut || expectedToken != flushScheduleToken || !hasPendingLocked()) {
                    return;
                }
                pendingFlushFuture = null;
                flushAllPendingLocked();
            } catch (StaleStreamWriteException stale) {
                fencedOut = true;
                discardPendingLocked();
                handleStaleWrite(turnId, stale);
            } catch (RuntimeException ex) {
                log.warn("Failed to flush buffered AG-UI delta for turn '{}': {}", turnId, ex.getMessage());
                if (!fencedOut && !streamCorrupted && hasPendingLocked()) {
                    long delay = consecutivePreWriteFailures > 0
                            ? Math.max(1L, nextPreWriteRetryAfterNanos - System.nanoTime())
                            : deltaCoalesceWindowNanos;
                    scheduleFlushLocked(delay);
                }
            } finally {
                lock.unlock();
            }
        }

        private OpenSpansSnapshot afterFrame(AgUiEvent frame) {
            boolean incomplete = spans.streamIncomplete() || streamCorrupted;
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
                return incomplete ? spans.withStreamIncomplete() : spans;
            }
            return new OpenSpansSnapshot(text, reasoning, calls, step, envelopeOnly, incomplete);
        }
    }
}
