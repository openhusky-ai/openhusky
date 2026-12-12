package dev.openhusky.core.durable;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AbortCause;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.DurableExecutionBridge;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunOptionsResolver;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Durable Turn Runtime orchestrating per-session FIFO turn submission, managed virtual-thread
 * worker execution, unified lease+turn heartbeats, stale-running crash reclamation, retention
 * cleanup, cooperative rolling-deploy shutdown, HITL approval resumption, and privileged
 * unknown-effect reconciliation (RFC-028 §3–§8).
 *
 * <p>Every public API takes an explicit {@link Principal} and enforces {@link SessionAccessPolicy}
 * (plus {@link TurnReconciliationPolicy}, default deny-all, on {@link #reconcileUnknownEffect}).</p>
 */
public final class DurableTurnRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DurableTurnRuntime.class);

    public static final int DEFAULT_MAX_CONCURRENT_TURNS = 8;
    public static final int DEFAULT_MAX_INPUT_BYTES = 1_048_576;
    public static final int DEFAULT_MAX_METADATA_BYTES = 65_536;
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(100);
    public static final Duration DEFAULT_REAPER_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_CLEANUP_INTERVAL = Duration.ofMinutes(5);
    public static final Duration DEFAULT_TURN_RETENTION = Duration.ofDays(7);
    public static final Duration DEFAULT_BASE_RETRY_BACKOFF = Duration.ofSeconds(1);
    public static final Duration DEFAULT_MAX_RETRY_BACKOFF = Duration.ofSeconds(60);

    private final AgentRuntime runtime;
    private final DurableExecutionBridge bridge;
    private final TurnStore turnStore;
    private final ToolExecutionJournal journal;
    private final ApprovalStore approvalStore;
    private final String instanceId;
    private final boolean workerEnabled;
    private final int maxConcurrentTurns;
    private final Duration pollInterval;
    private final Duration leaseTtl;
    private final Duration heartbeatInterval;
    private final Duration reaperInterval;
    private final Duration cleanupInterval;
    private final Duration turnRetention;
    private final Duration baseRetryBackoff;
    private final Duration maxRetryBackoff;
    private final int defaultMaxAttempts;
    private final int defaultMaxYields;
    private final TurnQuotas quotas;
    private final int maxInputBytes;
    private final int maxMetadataBytes;
    private final TurnReconciliationPolicy reconciliationPolicy;
    private final AdmissionInputSanitizer inputSanitizer;
    private final RunOptionsResolver runOptionsResolver;
    private final Clock clock;
    private final Consumer<AgentEvent> eventListener;
    private final CopyOnWriteArrayList<DurableTurnObserver> observers = new CopyOnWriteArrayList<>();

    private final Semaphore workerPermits;
    private final ExecutorService workerExecutor;
    private final ExecutorService maintenanceExecutor;
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean reaperInFlight = new AtomicBoolean(false);
    private final AtomicBoolean cleanupInFlight = new AtomicBoolean(false);
    private final Set<ActiveWorkerHandle> activeWorkers = ConcurrentHashMap.newKeySet();

    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final Condition workAvailable = lifecycleLock.newCondition();
    private final Condition turnStateChanged = lifecycleLock.newCondition();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Thread pollerThread;
    private volatile ScheduledFuture<?> reaperFuture;
    private volatile ScheduledFuture<?> cleanupFuture;

    private DurableTurnRuntime(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.bridge = this.runtime.durableExecutionBridge();
        this.turnStore = builder.turnStore != null ? builder.turnStore : this.runtime.turnStore();
        this.journal = builder.journal != null ? builder.journal : this.runtime.toolExecutionJournal();
        this.approvalStore = builder.approvalStore != null ? builder.approvalStore : this.runtime.approvalStore();
        Objects.requireNonNull(this.turnStore, "turnStore must be configured on DurableTurnRuntime or AgentRuntime");
        Objects.requireNonNull(this.journal, "toolExecutionJournal must be configured on DurableTurnRuntime or AgentRuntime");
        Objects.requireNonNull(this.approvalStore, "approvalStore must be configured on DurableTurnRuntime or AgentRuntime");

        this.instanceId = (builder.instanceId != null && !builder.instanceId.isBlank())
                ? builder.instanceId.trim()
                : this.runtime.instanceId();
        this.workerEnabled = builder.workerEnabled;
        this.maxConcurrentTurns = builder.maxConcurrentTurns;
        this.pollInterval = builder.pollInterval;
        this.leaseTtl = builder.leaseTtl != null ? builder.leaseTtl : this.runtime.leaseTtl();
        this.heartbeatInterval = builder.heartbeatInterval != null
                ? builder.heartbeatInterval
                : Duration.ofMillis(Math.max(20L, this.leaseTtl.toMillis() / 3L));
        this.reaperInterval = builder.reaperInterval;
        this.cleanupInterval = builder.cleanupInterval;
        this.turnRetention = builder.turnRetention;
        this.baseRetryBackoff = builder.baseRetryBackoff;
        this.maxRetryBackoff = builder.maxRetryBackoff;
        this.defaultMaxAttempts = builder.defaultMaxAttempts;
        this.defaultMaxYields = builder.defaultMaxYields;
        this.quotas = builder.quotas != null ? builder.quotas : TurnQuotas.unlimited();
        this.maxInputBytes = builder.maxInputBytes;
        this.maxMetadataBytes = builder.maxMetadataBytes;
        this.reconciliationPolicy = builder.reconciliationPolicy != null
                ? builder.reconciliationPolicy
                : TurnReconciliationPolicy.denyAll();
        this.inputSanitizer = builder.inputSanitizer != null
                ? builder.inputSanitizer
                : AdmissionInputSanitizer.noop();
        this.runOptionsResolver = builder.runOptionsResolver != null
                ? builder.runOptionsResolver
                : this.runtime.runOptionsResolver();
        this.clock = builder.clock;
        this.eventListener = builder.eventListener;
        this.observers.addAll(builder.observers);

        this.workerPermits = new Semaphore(this.maxConcurrentTurns);
        this.workerExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-durable-worker-");
        this.maintenanceExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-durable-maint-");
        this.scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-durable-timer-" + this.instanceId);
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);

        if (builder.autoStart && this.workerEnabled) {
            start();
        }
    }

    public static Builder builder(AgentRuntime runtime) {
        return new Builder(runtime);
    }

    /**
     * Starts the background worker poller, stale-running reaper, and retention cleanup loops
     * idempotently (no-op when {@code workerEnabled == false}).
     */
    public void start() {
        if (!workerEnabled || closed.get() || shuttingDown.get()) {
            return;
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        this.pollerThread = HuskyExecutors.startThread(
                "openhusky-durable-poller-" + instanceId,
                this::pollLoop
        );
        if (reaperInterval != null && !reaperInterval.isZero() && !reaperInterval.isNegative()) {
            long periodMs = Math.max(10L, reaperInterval.toMillis());
            this.reaperFuture = scheduler.scheduleWithFixedDelay(
                    this::reapStaleSafe, periodMs, periodMs, TimeUnit.MILLISECONDS);
        }
        if (cleanupInterval != null && !cleanupInterval.isZero() && !cleanupInterval.isNegative()
                && turnRetention != null && !turnRetention.isNegative()) {
            long periodMs = Math.max(50L, cleanupInterval.toMillis());
            this.cleanupFuture = scheduler.scheduleWithFixedDelay(
                    this::purgeExpiredSafe, periodMs, periodMs, TimeUnit.MILLISECONDS);
        }
    }

    // =========================================================================
    // Public API (Explicit Principal on Every Method — RFC-028 §8)
    // =========================================================================

    /**
     * Submits a new durable turn after authorizing {@code principal}, validating bounds and reserved
     * metadata keys, running {@link AdmissionInputSanitizer}, and enforcing session adoption /
     * idempotency / quotas in {@link TurnStore}.
     */
    public TurnRecord submit(Principal principal, TurnSubmission submission) {
        Principal effective = requirePrincipal(principal);
        Objects.requireNonNull(submission, "submission");
        if (shuttingDown.get() || closed.get()) {
            throw new RuntimeShuttingDownException("DurableTurnRuntime '" + instanceId + "' is shutting down");
        }
        authorizeSessionAccess(effective, submission.sessionId());

        // Validate turnId & reserved metadata keys (belt-and-suspenders beyond TurnSubmission compact ctor)
        if (submission.turnId().length() > TurnSubmission.MAX_TURN_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "turnId length exceeds " + TurnSubmission.MAX_TURN_ID_LENGTH + " characters");
        }
        DurableJsonCodec.rejectReservedMetadataKeys(submission.metadata());
        if (submission.metadata().containsKey("responseFormat")
                || submission.metadata().containsKey("structuredOutput")) {
            throw new DurableException("STRUCTURED_OUTPUT_NOT_SUPPORTED",
                    "Durable promptStructured is explicitly unsupported in RFC-028 v1");
        }

        // Run synchronous AdmissionInputSanitizer BEFORE persisting input_json (RFC-028 §4.2, §8)
        List<ContentBlock> sanitizedInput = inputSanitizer.sanitize(
                effective, submission.sessionId(), submission.inputContent());
        if (sanitizedInput == null || sanitizedInput.isEmpty()) {
            throw new IllegalArgumentException("Sanitized inputContent must not be empty");
        }

        TurnSubmission effectiveSubmission = new TurnSubmission(
                submission.turnId(),
                submission.sessionId(),
                submission.idempotencyKey(),
                sanitizedInput,
                submission.source(),
                submission.modelId(),
                submission.providerId(),
                submission.profileId(),
                submission.metadata(),
                submission.maxAttempts() > 0 ? submission.maxAttempts() : defaultMaxAttempts,
                submission.maxYields() >= 0 ? submission.maxYields() : defaultMaxYields,
                submission.nextAttemptAt()
        );

        // Enforce input_json and metadata_json byte bounds
        String encodedInput = effectiveSubmission.encodeInputJson();
        int inputBytes = encodedInput.getBytes(StandardCharsets.UTF_8).length;
        if (maxInputBytes > 0 && inputBytes > maxInputBytes) {
            throw new IllegalArgumentException(
                    "Turn input_json size (" + inputBytes + " bytes) exceeds maxInputBytes (" + maxInputBytes + ")");
        }
        String encodedMeta = DurableJsonCodec.encodeMetadata(effectiveSubmission.metadata());
        if (encodedMeta != null && maxMetadataBytes > 0) {
            int metaBytes = encodedMeta.getBytes(StandardCharsets.UTF_8).length;
            if (metaBytes > maxMetadataBytes) {
                throw new IllegalArgumentException(
                        "Turn metadata_json size (" + metaBytes + " bytes) exceeds maxMetadataBytes ("
                                + maxMetadataBytes + ")");
            }
        }

        TurnRecord submitted = turnStore.submit(effective, effectiveSubmission, quotas, nowOverride());
        notifyObservers(o -> o.onTurnSubmitted(submitted));
        signalWorkAvailable();
        return submitted;
    }

    /**
     * Explicitly rejects structured-output submission in RFC-028 v1 (RFC-028 §2 Non-Goals).
     */
    public <T> TurnRecord submitStructured(Principal principal, TurnSubmission submission, Class<T> responseType) {
        throw new UnsupportedOperationException(
                "Durable promptStructured is not supported in RFC-028 v1; use inline AgentSession.promptStructured() "
                        + "or submit a standard durable turn");
    }

    public Optional<TurnRecord> getTurn(Principal principal, String turnId) {
        Principal effective = requirePrincipal(principal);
        Optional<TurnRecord> found = turnStore.getTurn(turnId);
        found.ifPresent(turn -> authorizeTurnAccess(effective, turn));
        return found;
    }

    public Optional<TurnView> getTurnView(Principal principal, String turnId) {
        return getTurn(principal, turnId).map(TurnRecord::toView);
    }

    public List<TurnRecord> listTurns(Principal principal, String sessionId, int limit) {
        Principal effective = requirePrincipal(principal);
        Objects.requireNonNull(sessionId, "sessionId");
        authorizeSessionAccess(effective, sessionId);
        List<TurnRecord> turns = turnStore.listTurnsBySession(sessionId, limit);
        for (TurnRecord turn : turns) {
            authorizeTurnAccess(effective, turn);
        }
        return turns;
    }

    public TurnRecord cancelTurn(Principal principal, String turnId, String reason) {
        Principal effective = requirePrincipal(principal);
        TurnRecord existing = requireAuthorizedTurn(effective, turnId);
        TurnRecord cancelled = turnStore.requestCancel(turnId, effective.id(), reason, nowOverride());
        if (cancelled.status() == TurnStatus.CANCELLED && existing.status() != TurnStatus.CANCELLED) {
            notifyObservers(o -> o.onTurnCancelled(cancelled, null));
        }

        // Accelerate cancellation of any locally running or cross-pod worker
        for (ActiveWorkerHandle handle : activeWorkers) {
            if (turnId.equals(handle.turnId)) {
                handle.abortCause.compareAndSet(null, AbortCause.USER_CANCEL);
                handle.abortController.abort(reason != null ? reason : "Cancelled by user");
            }
        }
        runtime.controlPlane().publish(new RunControlPlane.Command.Abort(
                UUID.randomUUID().toString(),
                existing.sessionId(),
                turnId,
                reason != null ? reason : "Cancelled by user",
                effective.id(),
                effectiveNow()
        ));
        signalWorkAvailable();
        signalTurnStateChanged();
        return cancelled;
    }

    public void steerTurn(Principal principal, String turnId, String instruction) {
        Principal effective = requirePrincipal(principal);
        if (instruction == null || instruction.isBlank()) {
            throw new IllegalArgumentException("instruction must not be blank");
        }
        TurnRecord existing = requireAuthorizedTurn(effective, turnId);
        if (existing.status().isTerminal()) {
            throw new DurableSessionConflictException(existing.sessionId(),
                    "Cannot steer terminal turn '" + turnId + "' (status=" + existing.status() + ")");
        }
        runtime.controlPlane().publish(new RunControlPlane.Command.Steer(
                UUID.randomUUID().toString(),
                existing.sessionId(),
                instruction,
                effective.id(),
                effectiveNow(),
                turnId
        ));
    }

    public void injectTurn(Principal principal,
                           String turnId,
                           String text,
                           String source,
                           Map<String, Object> metadata,
                           boolean discardOnAbort) {
        Principal effective = requirePrincipal(principal);
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        TurnRecord existing = requireAuthorizedTurn(effective, turnId);
        if (existing.status().isTerminal()) {
            throw new DurableSessionConflictException(existing.sessionId(),
                    "Cannot inject into terminal turn '" + turnId + "' (status=" + existing.status() + ")");
        }
        DurableJsonCodec.rejectReservedMetadataKeys(metadata);
        runtime.controlPlane().publish(new RunControlPlane.Command.Inject(
                UUID.randomUUID().toString(),
                existing.sessionId(),
                text,
                source,
                metadata,
                discardOnAbort,
                effective.id(),
                effectiveNow(),
                turnId
        ));
    }

    public TurnRecord resumeApproval(Principal principal,
                                     String turnId,
                                     String approvalId,
                                     ApprovalDecision decision) {
        Principal effective = requirePrincipal(principal);
        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(decision, "decision");
        requireAuthorizedTurn(effective, turnId);
        String policyFp = runtime.permissionPolicy() != null ? runtime.permissionPolicy().fingerprint() : null;
        TurnRecord resumed = turnStore.recordApprovalAndResume(
                turnId, approvalId, decision, effective.id(), policyFp, nowOverride());
        signalWorkAvailable();
        signalTurnStateChanged();
        return resumed;
    }

    public List<UnknownEffectInfo> listUnknownEffects(Principal principal, String turnId) {
        Principal effective = requirePrincipal(principal);
        TurnRecord turn = requireAuthorizedTurn(effective, turnId);
        String asstId = turn.checkpoint().activeAssistantEntryId();
        List<JournalEntry> rows = asstId != null
                ? journal.listByAssistantEntry(turnId, asstId)
                : journal.listByTurn(turnId);
        List<UnknownEffectInfo> out = new ArrayList<>();
        for (JournalEntry row : rows) {
            if (row.status().isBlockingUnknown()) {
                out.add(UnknownEffectInfo.fromJournalEntry(turn.sessionId(), row));
            }
        }
        return List.copyOf(out);
    }

    /**
     * Privileged operator reconciliation of an uncertain external tool effect (RFC-028 §6.2, §8).
     * Enforces BOTH {@link SessionAccessPolicy} AND {@link TurnReconciliationPolicy} (default deny-all!).
     */
    public ReconciliationOutcome reconcileUnknownEffect(Principal operator,
                                                        String turnId,
                                                        ToolInvocationId invocationId,
                                                        ReconciliationResolution resolution) {
        Principal effective = requirePrincipal(operator);
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(resolution, "resolution");
        TurnRecord turn = requireAuthorizedTurn(effective, turnId);

        JournalEntry entry = journal.get(invocationId)
                .orElseThrow(() -> new DurableException("JOURNAL_ENTRY_NOT_FOUND",
                        "Journal entry not found: " + invocationId));
        UnknownEffectInfo info = UnknownEffectInfo.fromJournalEntry(turn.sessionId(), entry);
        if (!reconciliationPolicy.canReconcile(effective, turn, info, resolution)) {
            throw new ReconciliationDeniedException(turnId, invocationId);
        }
        ReconciliationOutcome outcome = journal.reconcile(
                turnId, invocationId, resolution, effective.id(), nowOverride());
        notifyObservers(o -> o.onTurnReconciled(outcome.turn(), resolution.type(), outcome.turnResumed()));
        if (outcome.turnResumed()) {
            signalWorkAvailable();
        }
        signalTurnStateChanged();
        return outcome;
    }

    /**
     * Waits up to {@code timeout} until {@code turnId} reaches a terminal {@link TurnStatus}
     * ({@code COMPLETED}, {@code FAILED}, or {@code CANCELLED}).
     */
    public TurnRecord awaitCompletion(Principal principal, String turnId, Duration timeout) {
        Principal effective = requirePrincipal(principal);
        Objects.requireNonNull(timeout, "timeout");
        TurnRecord current = requireAuthorizedTurn(effective, turnId);
        if (current.status().isTerminal()) {
            return current;
        }
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        while (true) {
            current = turnStore.getTurn(turnId)
                    .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
            if (current.status().isTerminal()) {
                return current;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                throw new DurableException("AWAIT_TIMEOUT",
                        "Timed out waiting for turn '" + turnId + "' to complete (last status=" + current.status() + ")");
            }
            long waitNanos = Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(50));
            lifecycleLock.lock();
            try {
                turnStateChanged.awaitNanos(waitNanos);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new DurableException("AWAIT_INTERRUPTED",
                        "Interrupted while awaiting completion of turn '" + turnId + "'", ie);
            } finally {
                lifecycleLock.unlock();
            }
        }
    }

    // =========================================================================
    // Synchronous / Deterministic Control Helpers (Ideal for Tests & Custom Loops)
    // =========================================================================

    /**
     * Claims and executes at most one runnable turn synchronously on the calling thread.
     *
     * @return {@code true} if a turn was claimed and executed, {@code false} if no runnable turn was due
     */
    public boolean processNextTurnOnce() {
        if (shuttingDown.get() || closed.get()) {
            return false;
        }
        Optional<ClaimedTurn> claimedOpt;
        try {
            claimedOpt = turnStore.claimNextRunnable(instanceId, leaseTtl, nowOverride());
        } catch (StaleTurnOwnershipException contention) {
            notifyObservers(DurableTurnObserver::onClaimContention);
            return false;
        }
        if (claimedOpt.isEmpty()) {
            return false;
        }
        executeClaimedTurn(claimedOpt.get());
        return true;
    }

    /**
     * Runs one stale-running crash-reclamation pass immediately.
     */
    public List<TurnRecord> reclaimStaleOnce() {
        List<TurnRecord> reclaimed = turnStore.reclaimStaleRunning(50, baseRetryBackoff, nowOverride());
        if (!reclaimed.isEmpty()) {
            for (TurnRecord rec : reclaimed) {
                notifyObservers(o -> o.onTurnRecovered(rec));
            }
            signalWorkAvailable();
            signalTurnStateChanged();
        }
        return reclaimed;
    }

    /**
     * Runs one safe terminal-turn retention cleanup pass immediately.
     */
    public int purgeExpiredOnce() {
        if (turnRetention == null || turnRetention.isNegative()) {
            return 0;
        }
        Instant cutoff = effectiveNow().minus(turnRetention);
        int deleted = turnStore.purgeTerminalBefore(cutoff, 500);
        if (deleted > 0) {
            notifyObservers(o -> o.onCleanupDeleted(deleted));
        }
        return deleted;
    }

    // =========================================================================
    // Graceful Shutdown & Close
    // =========================================================================

    /**
     * Cooperatively drains active durable workers during rolling deployments (RFC-028 §4.1, §4.3):
     * <ol>
     *   <li>Stops claiming new turns;</li>
     *   <li>Signals all active workers to cooperatively yield at their next step boundary
     *       ({@link AbortCause#COOPERATIVE_YIELD});</li>
     *   <li>Waits up to {@code drainTimeout} for clean yields;</li>
     *   <li>Forces abort ({@link AbortCause#FORCED_SHUTDOWN}) on any remaining stragglers,
     *       releases leases owned by this instance, and stops background threads.</li>
     * </ol>
     *
     * @return {@code true} if all active workers drained cleanly within {@code drainTimeout}
     */
    public boolean shutdownGracefully(Duration drainTimeout) {
        shuttingDown.set(true);
        signalWorkAvailable();

        List<ActiveWorkerHandle> snapshot = new ArrayList<>(activeWorkers);
        for (ActiveWorkerHandle handle : snapshot) {
            handle.yieldRequested.set(true);
            handle.abortCause.compareAndSet(null, AbortCause.COOPERATIVE_YIELD);
        }

        Duration effectiveDrain = (drainTimeout == null || drainTimeout.isNegative()) ? Duration.ZERO : drainTimeout;
        long deadlineNanos = System.nanoTime() + effectiveDrain.toNanos();
        boolean allDrained = true;
        for (ActiveWorkerHandle handle : snapshot) {
            long rem = deadlineNanos - System.nanoTime();
            if (rem <= 0L) {
                if (handle.finishedLatch.getCount() > 0L) {
                    allDrained = false;
                }
                continue;
            }
            try {
                if (!handle.finishedLatch.await(rem, TimeUnit.NANOSECONDS)) {
                    allDrained = false;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                allDrained = false;
                break;
            }
        }

        if (!allDrained) {
            for (ActiveWorkerHandle handle : activeWorkers) {
                handle.abortCause.set(AbortCause.FORCED_SHUTDOWN);
                handle.abortController.abort("DurableTurnRuntime forced shutdown");
            }
            long forcedDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            for (ActiveWorkerHandle handle : snapshot) {
                long rem = forcedDeadline - System.nanoTime();
                if (rem > 0L) {
                    try {
                        handle.finishedLatch.await(rem, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        stopBackgroundLoops();
        runtime.leaseManager().releaseAllForOwner(instanceId);
        return allDrained;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!shuttingDown.get()) {
                shutdownGracefully(Duration.ofSeconds(5));
            } else {
                stopBackgroundLoops();
                runtime.leaseManager().releaseAllForOwner(instanceId);
            }
        } finally {
            scheduler.shutdownNow();
            HuskyExecutors.close(maintenanceExecutor);
            HuskyExecutors.close(workerExecutor);
        }
    }

    public String instanceId() {
        return instanceId;
    }

    public boolean isWorkerEnabled() {
        return workerEnabled;
    }

    public TurnStore turnStore() {
        return turnStore;
    }

    public ToolExecutionJournal toolExecutionJournal() {
        return journal;
    }

    public ApprovalStore approvalStore() {
        return approvalStore;
    }

    public AgentRuntime agentRuntime() {
        return runtime;
    }

    /**
     * Registers a {@link DurableTurnObserver} dynamically and returns a handle to unregister it.
     */
    public AutoCloseable addObserver(DurableTurnObserver observer) {
        Objects.requireNonNull(observer, "observer");
        observers.add(observer);
        return () -> observers.remove(observer);
    }

    /**
     * Reports an external stale-writer rejection (e.g. from {@code DurableAgUiStreamBridge})
     * to all registered {@link DurableTurnObserver}s.
     */
    public void notifyStaleWriterRejected(String turnId) {
        notifyObservers(o -> o.onStaleWriterRejected(turnId));
    }

    // =========================================================================
    // Worker Loop & Claimed Turn Execution
    // =========================================================================

    private void pollLoop() {
        while (!shuttingDown.get() && !closed.get()) {
            try {
                if (!workerPermits.tryAcquire(pollInterval.toMillis(), TimeUnit.MILLISECONDS)) {
                    continue;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (shuttingDown.get() || closed.get()) {
                workerPermits.release();
                break;
            }

            Optional<ClaimedTurn> claimedOpt;
            try {
                claimedOpt = turnStore.claimNextRunnable(instanceId, leaseTtl, nowOverride());
            } catch (StaleTurnOwnershipException contention) {
                workerPermits.release();
                notifyObservers(DurableTurnObserver::onClaimContention);
                awaitPollInterval();
                continue;
            } catch (Throwable ex) {
                workerPermits.release();
                notifyObservers(DurableTurnObserver::onClaimContention);
                LOG.warn("Durable worker poll claimNextRunnable failed on '{}': {}", instanceId, ex.getMessage());
                awaitPollInterval();
                continue;
            }

            if (claimedOpt.isEmpty()) {
                workerPermits.release();
                awaitPollInterval();
                continue;
            }

            ClaimedTurn claimed = claimedOpt.get();
            try {
                workerExecutor.execute(() -> {
                    try {
                        executeClaimedTurn(claimed);
                    } finally {
                        workerPermits.release();
                    }
                });
            } catch (Throwable ex) {
                workerPermits.release();
                try {
                    claimed.lease().close();
                } catch (Exception ignored) {
                    // Best-effort release
                }
                LOG.warn("Failed to submit durable turn '{}' to workerExecutor: {}",
                        claimed.turn().turnId(), ex.getMessage(), ex);
            }
        }
    }

    private void executeClaimedTurn(ClaimedTurn claimed) {
        TurnRecord turn = claimed.turn();
        SessionLease lease = claimed.lease();
        String turnId = turn.turnId();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = claimed.ownership();

        AbortSignal.Controller abortController = AbortSignal.create();
        ActiveWorkerHandle handle = new ActiveWorkerHandle(turnId, sessionId, abortController);
        activeWorkers.add(handle);

        AtomicBoolean heartbeatStopped = new AtomicBoolean(false);
        ScheduledFuture<?> heartbeatFuture = startUnifiedHeartbeat(turnId, ownership, handle, heartbeatStopped);
        AutoCloseable nudgeSub = runtime.controlPlane().subscribeNudge(sessionId, () -> {
            if (heartbeatStopped.get() || abortController.signal().isAborted()) {
                return;
            }
            try {
                runtime.controlPlane().pollAbort(sessionId, turnId).ifPresent(cmd -> {
                    handle.abortCause.compareAndSet(null, AbortCause.USER_CANCEL);
                    abortController.abort(cmd.reason() != null ? cmd.reason() : "Cancelled");
                });
            } catch (RuntimeException ignored) {
                // Best-effort cross-pod cancel acceleration
            }
        });

        boolean ownershipHandedOffToStore = false;
        boolean lostLease = false;
        Instant claimNow = effectiveNow();
        long queueAgeMs = turn.createdAt() != null
                ? Math.max(0L, Duration.between(turn.createdAt(), claimNow).toMillis())
                : 0L;
        boolean recovered = turn.executionGeneration() > 1L || turn.recoveryAttempts() > 0;
        notifyObservers(o -> o.onTurnClaimed(turn, queueAgeMs, recovered));
        notifyObservers(o -> o.onTurnAttemptStarted(turn, ownership));

        Consumer<AgentEvent> compositeEventListener = (eventListener == null && observers.isEmpty())
                ? null
                : event -> {
                    if (eventListener != null) {
                        eventListener.accept(event);
                    }
                    if (!observers.isEmpty()) {
                        notifyObservers(o -> o.onTurnEvent(turn, ownership, event));
                    }
                };
        try {
            Principal turnPrincipal = Principal.of(turn.principalId(), turn.tenantId());
            RunOptions resolvedOptions = resolveRunOptions(turn, turnPrincipal);

            DurableExecutionBridge.ExecutionRequest req = new DurableExecutionBridge.ExecutionRequest(
                    turn,
                    ownership,
                    turnPrincipal,
                    resolvedOptions,
                    turnStore,
                    journal,
                    approvalStore,
                    abortController.signal(),
                    handle.abortCause::get,
                    handle.yieldRequested::get,
                    this::nowOverride,
                    compositeEventListener,
                    updated -> signalTurnStateChanged()
            );

            DurableExecutionBridge.ExecutionOutcome outcome = bridge.executeTurn(req);
            DurableExecutionBridge.OutcomeKind kind = outcome.kind();
            Instant now = nowOverride();

            if (kind == DurableExecutionBridge.OutcomeKind.COMPLETED) {
                TurnRecord committed = turnStore.markTerminal(turnId, ownership, TurnStatus.COMPLETED, outcome.checkpoint(),
                        outcome.terminationReason(), outcome.finalOutputText(), null, null, now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnCompleted(committed, ownership));
            } else if (kind == DurableExecutionBridge.OutcomeKind.SUSPENDED_WAITING_APPROVAL) {
                TurnRecord committed = turnStore.suspend(turnId, ownership, TurnStatus.SUSPENDED_WAITING_APPROVAL,
                        outcome.checkpoint(), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnSuspendedWaitingApproval(committed, ownership));
            } else if (kind == DurableExecutionBridge.OutcomeKind.SUSPENDED_UNKNOWN_EFFECT) {
                TurnRecord committed = turnStore.suspend(turnId, ownership, TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                        outcome.checkpoint(), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnSuspendedUnknownEffect(committed, ownership));
            } else if (kind == DurableExecutionBridge.OutcomeKind.YIELDED) {
                TurnRecord committed = turnStore.yieldForShutdown(turnId, ownership, outcome.checkpoint(),
                        baseRetryBackoff, now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnYielded(committed, ownership));
            } else if (kind == DurableExecutionBridge.OutcomeKind.CANCELLED) {
                TurnRecord committed = turnStore.markTerminal(turnId, ownership, TurnStatus.CANCELLED, outcome.checkpoint(),
                        RunTerminationReason.ABORTED, null, null, outcome.errorMessage(), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnCancelled(committed, ownership));
            } else if (kind == DurableExecutionBridge.OutcomeKind.FAILED_PERMANENT) {
                TurnRecord committed = turnStore.markTerminal(turnId, ownership, TurnStatus.FAILED, outcome.checkpoint(),
                        RunTerminationReason.ERROR, null, outcome.errorCode(), outcome.errorMessage(), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnFailed(committed, ownership, outcome.errorCode()));
            } else if (kind == DurableExecutionBridge.OutcomeKind.FAILED_TRANSIENT) {
                Duration backoff = computeRetryBackoff(turn.recoveryAttempts(), outcome.retryAfter());
                TurnRecord committed = turnStore.requeueForRetry(turnId, ownership, outcome.checkpoint(), backoff,
                        outcome.errorCode(), outcome.errorMessage(), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, outcome.errorCode()));
            } else if (kind == DurableExecutionBridge.OutcomeKind.SESSION_QUARANTINED) {
                TurnRecord committed = turnStore.quarantineSessionAndFailTurn(turnId, ownership,
                        outcome.quarantineReason(), outcome.errorCode(), outcome.errorMessage(), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnFailed(committed, ownership, outcome.errorCode()));
            } else if (kind == DurableExecutionBridge.OutcomeKind.LEASE_LOST) {
                lostLease = true;
                notifyObservers(o -> o.onStaleWriterRejected(turnId));
            } else if (kind == DurableExecutionBridge.OutcomeKind.FORCED_SHUTDOWN) {
                // Exit without writing terminal state; lease will be released in finally
            }
        } catch (StaleTurnOwnershipException stale) {
            lostLease = true;
            notifyObservers(o -> o.onStaleWriterRejected(turnId));
            LOG.info("Stale ownership committing outcome for durable turn '{}': {}", turnId, stale.getMessage());
        } catch (Throwable ex) {
            LOG.error("Unexpected worker error executing durable turn '{}': {}", turnId, ex.getMessage(), ex);
            if (!lostLease && !ownershipHandedOffToStore) {
                try {
                    Duration backoff = computeRetryBackoff(turn.recoveryAttempts(), null);
                    TurnRecord committed = turnStore.requeueForRetry(turnId, ownership, turn.checkpoint(), backoff,
                            "WORKER_ERROR", ex.getMessage(), nowOverride());
                    ownershipHandedOffToStore = true;
                    notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, "WORKER_ERROR"));
                } catch (Throwable ignored) {
                    // Lease expiry + reaper will recover cleanly
                }
            }
        } finally {
            heartbeatStopped.set(true);
            if (heartbeatFuture != null) {
                heartbeatFuture.cancel(false);
            }
            if (nudgeSub != null) {
                try {
                    nudgeSub.close();
                } catch (Exception ignored) {
                    // Best-effort cleanup
                }
            }
            if (!ownershipHandedOffToStore && !lostLease) {
                try {
                    lease.close();
                } catch (Exception ignored) {
                    // Best-effort cleanup
                }
            }
            abortController.close();
            activeWorkers.remove(handle);
            handle.finishedLatch.countDown();
            signalWorkAvailable();
            signalTurnStateChanged();
        }
    }

    private ScheduledFuture<?> startUnifiedHeartbeat(String turnId,
                                                     DurableOwnership ownership,
                                                     ActiveWorkerHandle handle,
                                                     AtomicBoolean stopped) {
        long periodMs = Math.max(20L, heartbeatInterval.toMillis());
        AtomicBoolean inFlight = new AtomicBoolean(false);
        return scheduler.scheduleAtFixedRate(() -> {
            if (stopped.get() || handle.abortController.signal().isAborted() || closed.get()) {
                return;
            }
            if (!inFlight.compareAndSet(false, true)) {
                return;
            }
            try {
                maintenanceExecutor.execute(() -> {
                    try {
                        if (stopped.get() || handle.abortController.signal().isAborted() || closed.get()) {
                            return;
                        }
                        boolean renewed = turnStore.renewHeartbeat(turnId, ownership, leaseTtl, nowOverride());
                        if (!renewed) {
                            handle.abortCause.set(AbortCause.LEASE_LOST);
                            handle.abortController.abort("Turn/session lease heartbeat rejected");
                        }
                    } catch (StaleTurnOwnershipException stale) {
                        handle.abortCause.set(AbortCause.LEASE_LOST);
                        handle.abortController.abort("Turn/session lease ownership lost: " + stale.getMessage());
                    } catch (Throwable ex) {
                        LOG.warn("Transient error renewing heartbeat for durable turn '{}': {}", turnId, ex.getMessage());
                    } finally {
                        inFlight.set(false);
                    }
                });
            } catch (Throwable rejected) {
                inFlight.set(false);
            }
        }, periodMs, periodMs, TimeUnit.MILLISECONDS);
    }

    private RunOptions resolveRunOptions(TurnRecord turn, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        ContinuationCheckpoint cp = turn.checkpoint();
        RunOptions resolved = runOptionsResolver.resolve(new RunOptionsResolver.ResolveContext(
                turn.sessionId(),
                principal,
                turn.source(),
                cp.effectiveModelId() != null ? cp.effectiveModelId() : turn.modelId(),
                cp.effectiveProviderId() != null ? cp.effectiveProviderId() : turn.providerId(),
                cp.activeProfileId() != null ? cp.activeProfileId() : turn.profileId(),
                turn.metadata()
        ));
        return resolved != null ? resolved : RunOptions.empty();
    }

    private Duration computeRetryBackoff(int recoveryAttempts, Duration explicitRetryAfter) {
        if (explicitRetryAfter != null && !explicitRetryAfter.isNegative()) {
            return explicitRetryAfter;
        }
        long baseMs = Math.max(0L, baseRetryBackoff.toMillis());
        long maxMs = Math.max(baseMs, maxRetryBackoff.toMillis());
        if (baseMs == 0L) {
            return Duration.ZERO;
        }
        int shift = Math.min(10, Math.max(0, recoveryAttempts));
        long expMs = Math.min(maxMs, baseMs * (1L << shift));
        long jitterBound = Math.max(1L, expMs / 4L);
        long jitter = ThreadLocalRandom.current().nextLong(jitterBound);
        return Duration.ofMillis(Math.min(maxMs, expMs + jitter));
    }

    private void reapStaleSafe() {
        if (shuttingDown.get() || closed.get() || !reaperInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            maintenanceExecutor.execute(() -> {
                try {
                    if (!shuttingDown.get() && !closed.get()) {
                        reclaimStaleOnce();
                    }
                } catch (Throwable ex) {
                    LOG.warn("Durable stale-running reaper pass failed: {}", ex.getMessage());
                } finally {
                    reaperInFlight.set(false);
                }
            });
        } catch (Throwable rejected) {
            reaperInFlight.set(false);
        }
    }

    private void purgeExpiredSafe() {
        if (shuttingDown.get() || closed.get() || !cleanupInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            maintenanceExecutor.execute(() -> {
                try {
                    if (!shuttingDown.get() && !closed.get()) {
                        purgeExpiredOnce();
                    }
                } catch (Throwable ex) {
                    LOG.warn("Durable retention cleanup pass failed: {}", ex.getMessage());
                } finally {
                    cleanupInFlight.set(false);
                }
            });
        } catch (Throwable rejected) {
            cleanupInFlight.set(false);
        }
    }

    private void stopBackgroundLoops() {
        if (reaperFuture != null) {
            reaperFuture.cancel(false);
        }
        if (cleanupFuture != null) {
            cleanupFuture.cancel(false);
        }
        Thread poller = pollerThread;
        if (poller != null) {
            poller.interrupt();
        }
    }

    private void awaitPollInterval() {
        long waitNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(5), pollInterval.toNanos());
        lifecycleLock.lock();
        try {
            if (!shuttingDown.get() && !closed.get()) {
                workAvailable.awaitNanos(waitNanos);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void signalWorkAvailable() {
        lifecycleLock.lock();
        try {
            workAvailable.signalAll();
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void signalTurnStateChanged() {
        lifecycleLock.lock();
        try {
            turnStateChanged.signalAll();
        } finally {
            lifecycleLock.unlock();
        }
    }

    // =========================================================================
    // Authorization Helpers
    // =========================================================================

    private static Principal requirePrincipal(Principal principal) {
        return Objects.requireNonNull(principal, "principal");
    }

    private void authorizeSessionAccess(Principal caller, String sessionId) {
        SessionAccessPolicy policy = runtime.sessionAccessPolicy();
        if (policy == SessionAccessPolicy.UNRESTRICTED) {
            return;
        }
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
        if (header.isPresent() && !policy.permits(header.get(), caller)) {
            throw new SessionAccessDeniedException(sessionId, policy);
        }
    }

    private void authorizeTurnAccess(Principal caller, TurnRecord turn) {
        SessionAccessPolicy policy = runtime.sessionAccessPolicy();
        if (policy == SessionAccessPolicy.UNRESTRICTED) {
            return;
        }
        Principal owner = Principal.of(turn.principalId(), turn.tenantId());
        if (!policy.permits(owner, caller)) {
            throw new SessionAccessDeniedException(turn.sessionId(), policy);
        }
        authorizeSessionAccess(caller, turn.sessionId());
    }

    private TurnRecord requireAuthorizedTurn(Principal caller, String turnId) {
        Objects.requireNonNull(turnId, "turnId");
        TurnRecord turn = turnStore.getTurn(turnId)
                .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
        authorizeTurnAccess(caller, turn);
        return turn;
    }

    private void notifyObservers(Consumer<DurableTurnObserver> action) {
        if (observers.isEmpty()) {
            return;
        }
        for (DurableTurnObserver observer : observers) {
            try {
                action.accept(observer);
            } catch (Throwable ex) {
                LOG.warn("DurableTurnObserver '{}' threw exception: {}",
                        observer.getClass().getSimpleName(), ex.getMessage(), ex);
            }
        }
    }

    private Instant nowOverride() {
        return clock != null ? clock.instant() : null;
    }

    private Instant effectiveNow() {
        return clock != null ? clock.instant() : Instant.now();
    }

    private static final class ActiveWorkerHandle {
        final String turnId;
        final String sessionId;
        final AbortSignal.Controller abortController;
        final AtomicBoolean yieldRequested = new AtomicBoolean(false);
        final AtomicReference<AbortCause> abortCause = new AtomicReference<>();
        final CountDownLatch finishedLatch = new CountDownLatch(1);

        ActiveWorkerHandle(String turnId, String sessionId, AbortSignal.Controller abortController) {
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.abortController = abortController;
        }
    }

    public static final class Builder {
        private final AgentRuntime runtime;
        private TurnStore turnStore;
        private ToolExecutionJournal journal;
        private ApprovalStore approvalStore;
        private String instanceId;
        private boolean workerEnabled = true;
        private boolean autoStart = true;
        private int maxConcurrentTurns = DEFAULT_MAX_CONCURRENT_TURNS;
        private Duration pollInterval = DEFAULT_POLL_INTERVAL;
        private Duration leaseTtl;
        private Duration heartbeatInterval;
        private Duration reaperInterval = DEFAULT_REAPER_INTERVAL;
        private Duration cleanupInterval = DEFAULT_CLEANUP_INTERVAL;
        private Duration turnRetention = DEFAULT_TURN_RETENTION;
        private Duration baseRetryBackoff = DEFAULT_BASE_RETRY_BACKOFF;
        private Duration maxRetryBackoff = DEFAULT_MAX_RETRY_BACKOFF;
        private int defaultMaxAttempts = TurnSubmission.DEFAULT_MAX_ATTEMPTS;
        private int defaultMaxYields = TurnSubmission.DEFAULT_MAX_YIELDS;
        private TurnQuotas quotas = TurnQuotas.unlimited();
        private int maxInputBytes = DEFAULT_MAX_INPUT_BYTES;
        private int maxMetadataBytes = DEFAULT_MAX_METADATA_BYTES;
        private TurnReconciliationPolicy reconciliationPolicy = TurnReconciliationPolicy.denyAll();
        private AdmissionInputSanitizer inputSanitizer = AdmissionInputSanitizer.noop();
        private RunOptionsResolver runOptionsResolver;
        private Clock clock;
        private Consumer<AgentEvent> eventListener;
        private final List<DurableTurnObserver> observers = new ArrayList<>();

        private Builder(AgentRuntime runtime) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
        }

        public Builder turnStore(TurnStore turnStore) {
            this.turnStore = turnStore;
            return this;
        }

        public Builder toolExecutionJournal(ToolExecutionJournal journal) {
            this.journal = journal;
            return this;
        }

        public Builder approvalStore(ApprovalStore approvalStore) {
            this.approvalStore = approvalStore;
            return this;
        }

        public Builder instanceId(String instanceId) {
            this.instanceId = instanceId;
            return this;
        }

        public Builder workerEnabled(boolean workerEnabled) {
            this.workerEnabled = workerEnabled;
            return this;
        }

        public Builder autoStart(boolean autoStart) {
            this.autoStart = autoStart;
            return this;
        }

        public Builder maxConcurrentTurns(int maxConcurrentTurns) {
            if (maxConcurrentTurns <= 0) {
                throw new IllegalArgumentException("maxConcurrentTurns must be positive");
            }
            this.maxConcurrentTurns = maxConcurrentTurns;
            return this;
        }

        public Builder pollInterval(Duration pollInterval) {
            Objects.requireNonNull(pollInterval, "pollInterval");
            if (pollInterval.isZero() || pollInterval.isNegative()) {
                throw new IllegalArgumentException("pollInterval must be positive");
            }
            this.pollInterval = pollInterval;
            return this;
        }

        public Builder leaseTtl(Duration leaseTtl) {
            if (leaseTtl != null && (leaseTtl.isZero() || leaseTtl.isNegative())) {
                throw new IllegalArgumentException("leaseTtl must be positive");
            }
            this.leaseTtl = leaseTtl;
            return this;
        }

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            if (heartbeatInterval != null && (heartbeatInterval.isZero() || heartbeatInterval.isNegative())) {
                throw new IllegalArgumentException("heartbeatInterval must be positive");
            }
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public Builder reaperInterval(Duration reaperInterval) {
            this.reaperInterval = reaperInterval;
            return this;
        }

        public Builder cleanupInterval(Duration cleanupInterval) {
            this.cleanupInterval = cleanupInterval;
            return this;
        }

        public Builder turnRetention(Duration turnRetention) {
            this.turnRetention = turnRetention;
            return this;
        }

        public Builder baseRetryBackoff(Duration baseRetryBackoff) {
            Objects.requireNonNull(baseRetryBackoff, "baseRetryBackoff");
            if (baseRetryBackoff.isNegative()) {
                throw new IllegalArgumentException("baseRetryBackoff must not be negative");
            }
            this.baseRetryBackoff = baseRetryBackoff;
            return this;
        }

        public Builder maxRetryBackoff(Duration maxRetryBackoff) {
            Objects.requireNonNull(maxRetryBackoff, "maxRetryBackoff");
            if (maxRetryBackoff.isNegative()) {
                throw new IllegalArgumentException("maxRetryBackoff must not be negative");
            }
            this.maxRetryBackoff = maxRetryBackoff;
            return this;
        }

        public Builder defaultMaxAttempts(int defaultMaxAttempts) {
            if (defaultMaxAttempts <= 0) {
                throw new IllegalArgumentException("defaultMaxAttempts must be positive");
            }
            this.defaultMaxAttempts = defaultMaxAttempts;
            return this;
        }

        public Builder defaultMaxYields(int defaultMaxYields) {
            if (defaultMaxYields < 0) {
                throw new IllegalArgumentException("defaultMaxYields must be >= 0");
            }
            this.defaultMaxYields = defaultMaxYields;
            return this;
        }

        public Builder quotas(TurnQuotas quotas) {
            this.quotas = quotas;
            return this;
        }

        public Builder maxInputBytes(int maxInputBytes) {
            this.maxInputBytes = maxInputBytes;
            return this;
        }

        public Builder maxMetadataBytes(int maxMetadataBytes) {
            this.maxMetadataBytes = maxMetadataBytes;
            return this;
        }

        public Builder reconciliationPolicy(TurnReconciliationPolicy reconciliationPolicy) {
            this.reconciliationPolicy = reconciliationPolicy;
            return this;
        }

        public Builder inputSanitizer(AdmissionInputSanitizer inputSanitizer) {
            this.inputSanitizer = inputSanitizer;
            return this;
        }

        public Builder runOptionsResolver(RunOptionsResolver runOptionsResolver) {
            this.runOptionsResolver = runOptionsResolver;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder eventListener(Consumer<AgentEvent> eventListener) {
            this.eventListener = eventListener;
            return this;
        }

        public Builder observer(DurableTurnObserver observer) {
            if (observer != null) {
                this.observers.add(observer);
            }
            return this;
        }

        public DurableTurnRuntime build() {
            return new DurableTurnRuntime(this);
        }
    }
}
