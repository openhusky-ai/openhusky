package dev.openhusky.core.durable;

import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interaction.ExternalCallbackPolicy;
import dev.openhusky.core.interaction.ExternalJobAdapter;
import dev.openhusky.core.interaction.InteractionCodec;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver.Stage;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.core.quota.QuotaExceededException;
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
    public static final Duration DEFAULT_MAX_POLL_INTERVAL = Duration.ofSeconds(1);
    public static final Duration DEFAULT_REAPER_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_CLEANUP_INTERVAL = Duration.ofMinutes(5);
    public static final Duration DEFAULT_TURN_RETENTION = Duration.ofDays(7);
    public static final Duration DEFAULT_BASE_RETRY_BACKOFF = Duration.ofSeconds(1);
    public static final Duration DEFAULT_MAX_RETRY_BACKOFF = Duration.ofSeconds(60);
    public static final int DEFAULT_MAX_CLEANUP_ATTEMPTS = DurableExecutionBridge.ExecutionRequest.DEFAULT_MAX_CLEANUP_ATTEMPTS;

    private final AgentRuntime runtime;
    private final DurableExecutionBridge bridge;
    private final TurnStore turnStore;
    private final ToolExecutionJournal journal;
    private final ApprovalStore approvalStore;
    private final String instanceId;
    private final boolean workerEnabled;
    private final int maxConcurrentTurns;
    private final Duration pollInterval;
    private final Duration maxPollInterval;
    private final TurnWakeupChannel wakeupChannel;
    private final Duration leaseTtl;
    private final Duration heartbeatInterval;
    private final Duration reaperInterval;
    private final Duration cleanupInterval;
    private final Duration turnRetention;
    private final Duration baseRetryBackoff;
    private final Duration maxRetryBackoff;
    private final int defaultMaxAttempts;
    private final int defaultMaxYields;
    private final int maxCleanupAttempts;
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
    private final Semaphore dispatchPermits;
    private final ExecutorService workerExecutor;
    private final ExecutorService dispatchExecutor;
    private final ExecutorService maintenanceExecutor;
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean reaperInFlight = new AtomicBoolean(false);
    private final AtomicBoolean cleanupInFlight = new AtomicBoolean(false);
    private final AtomicBoolean interactionMaintInFlight = new AtomicBoolean(false);
    private final Set<AbortSignal.Controller> activeDispatchAborts = ConcurrentHashMap.newKeySet();
    private final Set<ActiveWorkerHandle> activeWorkers = ConcurrentHashMap.newKeySet();

    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final Condition workAvailable = lifecycleLock.newCondition();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<TurnWaiter>> turnWaiters = new ConcurrentHashMap<>();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean resetBackoff = false;
    private volatile AutoCloseable workWakeupSubscription;
    private volatile Thread pollerThread;
    private volatile ScheduledFuture<?> reaperFuture;
    private volatile ScheduledFuture<?> cleanupFuture;

    private DurableTurnRuntime(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.bridge = this.runtime.durableExecutionBridge();
        this.turnStore = resolveComponent("turnStore", runtime.turnStore(), builder.turnStore);
        this.journal = resolveComponent("toolExecutionJournal", runtime.toolExecutionJournal(), builder.journal);
        this.approvalStore = resolveComponent("approvalStore", runtime.approvalStore(), builder.approvalStore);
        if (turnStore instanceof InMemoryTurnStore memory && runtime.controlPlane() instanceof InMemoryRunControlPlane plane) {
            memory.attachControlPlane(plane);
        }

        this.instanceId = (builder.instanceId != null && !builder.instanceId.isBlank())
                ? builder.instanceId.trim()
                : this.runtime.instanceId();
        this.workerEnabled = builder.workerEnabled;
        this.maxConcurrentTurns = builder.maxConcurrentTurns;
        this.pollInterval = builder.pollInterval;
        this.maxPollInterval = resolveMaxPollInterval(
                this.pollInterval, builder.maxPollInterval, builder.pollIntervalExplicit);
        TurnWakeupChannel resolvedChannel = builder.wakeupChannel != null
                ? builder.wakeupChannel
                : this.turnStore.wakeupChannel().orElse(null);
        this.wakeupChannel = resolvedChannel != null ? resolvedChannel : TurnWakeupChannel.noop();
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
        this.maxCleanupAttempts = builder.maxCleanupAttempts;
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
        this.clock = builder.clock == null && turnStore instanceof InMemoryTurnStore memory
                ? memory.clock() : builder.clock;
        this.eventListener = builder.eventListener;
        this.observers.addAll(builder.observers);

        InteractionConfig ic = this.runtime.interactionConfig();
        if (ic.enabled()) {
            if (turnStore instanceof InMemoryTurnStore memory) memory.bindInteractionJournal(journal);
            if (workerEnabled && (reaperInterval == null || reaperInterval.isZero() || reaperInterval.isNegative())) {
                throw new IllegalArgumentException("Automatic interaction workers require a positive reaperInterval");
            }
            if (!this.turnStore.supportsInteractions()) {
                throw new IllegalStateException(
                        "InteractionConfig is enabled but TurnStore (" + this.turnStore.getClass().getName()
                                + ") does not support RFC-033 interactions");
            }
            if (!this.journal.supportsInteractions()) {
                throw new IllegalStateException(
                        "InteractionConfig is enabled but ToolExecutionJournal (" + this.journal.getClass().getName()
                                + ") does not support RFC-033 interactions");
            }
        }

        this.workerPermits = new Semaphore(this.maxConcurrentTurns);
        this.dispatchPermits = new Semaphore(Math.max(1, ic.maxConcurrentDispatches()));
        this.workerExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-durable-worker-");
        this.dispatchExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-interaction-dispatch-");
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

    private static Duration resolveMaxPollInterval(
            Duration pollInterval, Duration explicitMax, boolean pollIntervalExplicit) {
        if (explicitMax != null) {
            if (explicitMax.compareTo(pollInterval) < 0) {
                throw new IllegalArgumentException(
                        "maxPollInterval (" + explicitMax + ") must be >= pollInterval (" + pollInterval + ")");
            }
            return explicitMax;
        }
        if (pollIntervalExplicit && pollInterval.compareTo(Duration.ofMillis(100)) < 0) {
            return pollInterval;
        }
        return pollInterval.compareTo(DEFAULT_MAX_POLL_INTERVAL) > 0 ? pollInterval : DEFAULT_MAX_POLL_INTERVAL;
    }

    private static <T> T resolveComponent(String name, T bound, T supplied) {
        if (bound != null && supplied != null && bound != supplied) {
            throw new IllegalStateException("Conflicting infrastructure component: " + name);
        }
        return Objects.requireNonNull(supplied != null ? supplied : bound,
                name + " must be configured on DurableTurnRuntime or AgentRuntime");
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
        this.workWakeupSubscription = subscribeWorkWakeupSafe();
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
                submission.effectiveMaxAttempts(defaultMaxAttempts),
                submission.effectiveMaxYields(defaultMaxYields),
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

        TurnRecord submitted = turnStore.submit(
                effective, runtime.sessionAccessPolicy(), effectiveSubmission, quotas, nowOverride());
        notifyObservers(o -> o.onTurnSubmitted(submitted));
        signalWorkAvailable();
        publishWorkAvailableBestEffort();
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
        TurnRecord cancelled = turnStore.requestCancel(turnId, existing.executionIncarnation(), effective.id(), reason, nowOverride());
        if (cancelled.status() == TurnStatus.CANCELLED && existing.status() != TurnStatus.CANCELLED) {
            notifyObservers(o -> o.onTurnCancelled(cancelled, null));
        }

        if (cancelled.status().isTerminal()) {
            signalWorkAvailable();
            signalTurnTerminal(turnId);
            publishTurnTerminalBestEffort(turnId);
            return cancelled;
        }

        // Accelerate cancellation of any locally running or cross-pod worker
        for (ActiveWorkerHandle handle : activeWorkers) {
            if (turnId.equals(handle.turnId) && existing.executionIncarnation().equals(handle.incarnation)) {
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
                effectiveNow(), existing.executionIncarnation()
        ));
        signalWorkAvailable();
        if (cancelled.status() == TurnStatus.QUEUED) {
            publishWorkAvailableBestEffort();
        }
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
                turnId, existing.executionIncarnation()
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
                turnId, existing.executionIncarnation()
        ));
    }

    public TurnRecord resumeApproval(Principal principal,
                                     String turnId,
                                     String approvalId,
                                     ApprovalDecision decision) {
        Principal effective = requirePrincipal(principal);
        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(decision, "decision");
        TurnRecord turn = requireAuthorizedTurn(effective, turnId);
        // RFC-034 §3.4: Preserve the effective policy fingerprint recorded on PendingApprovalEntry
        // instead of overwriting it with the runtime default policy fingerprint.
        String policyFp = runtime.sessionStore().loadHead(turn.sessionId())
                .flatMap(head -> head.snapshot().activePendingApproval())
                .filter(pa -> approvalId.equals(pa.approvalId())
                        && turnId.equals(pa.metadata().get("openhusky.durable.turnId"))
                        && turn.executionIncarnation().equals(pa.metadata().get("openhusky.durable.executionIncarnation")))
                .map(dev.openhusky.session.SessionEntry.PendingApprovalEntry::policyFingerprint)
                .filter(fp -> fp != null && !fp.isBlank())
                .orElseGet(() -> runtime.permissionPolicy() != null ? runtime.permissionPolicy().fingerprint() : null);
        TurnRecord resumed = turnStore.recordApprovalAndResume(
                turnId, turn.executionIncarnation(), approvalId, decision, effective.id(), policyFp, nowOverride());
        signalWorkAvailable();
        publishWorkAvailableBestEffort();
        return resumed;
    }

    public List<UnknownEffectInfo> listUnknownEffects(Principal principal, String turnId) {
        Principal effective = requirePrincipal(principal);
        TurnRecord turn = requireAuthorizedTurn(effective, turnId);
        String asstId = turn.checkpoint().activeAssistantEntryId();
        List<JournalEntry> rows = asstId != null
                ? journal.listByAssistantEntry(turnId, asstId)
                : journal.listByTurn(turnId);
        requireSameTurn(turn);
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

        if (!turnId.equals(invocationId.turnId())) {
            throw new IllegalArgumentException("invocationId.turnId does not match turnId");
        }
        Optional<JournalEntry> found = journal.get(invocationId);
        requireSameTurn(turn);
        JournalEntry entry = found.orElseThrow(() -> new DurableException("JOURNAL_ENTRY_NOT_FOUND",
                "Journal entry not found: " + invocationId));
        UnknownEffectInfo info = UnknownEffectInfo.fromJournalEntry(turn.sessionId(), entry);
        if (!reconciliationPolicy.canReconcile(effective, turn, info, resolution)) {
            throw new ReconciliationDeniedException(turnId, invocationId);
        }
        ReconciliationOutcome outcome = journal.reconcile(
                turnId, turn.executionIncarnation(), invocationId, resolution, effective.id(), nowOverride());
        notifyObservers(o -> o.onTurnReconciled(outcome.turn(), resolution.type(), outcome.turnResumed()));
        if (outcome.turnResumed()) {
            signalWorkAvailable();
            publishWorkAvailableBestEffort();
        } else if (outcome.turn() != null && outcome.turn().status().isTerminal()) {
            signalTurnTerminal(turnId);
            publishTurnTerminalBestEffort(turnId);
        }
        return outcome;
    }

    // =========================================================================
    // RFC-033 Resumable Interactions Public API
    // =========================================================================

    /**
     * Returns the currently open interaction on {@code turnId} for the authenticated originating user
     * (RFC-033 §6.1, §6.2). Throws {@code INTERACTION_UNAUTHENTICATED} for anonymous callers and
     * {@code INTERACTION_NOT_FOUND} for missing/unauthorized/cross-user turns.
     */
    public Optional<PendingInteraction> pendingInteraction(Principal user, String turnId) {
        Principal effective = requireAuthenticatedInteractionUser(user);
        TurnRecord turn = requireInteractionOwnerTurn(effective, turnId);
        ensureInteractionsSupported();
        Optional<InteractionRecord> openOpt = turnStore.findOpenInteraction(turnId, turn.executionIncarnation());
        if (openOpt.isEmpty()) {
            return Optional.empty();
        }
        InteractionRecord row = openOpt.get();
        if (row.isExpired(turnStore.interactionNow(nowOverride()))) {
            return Optional.empty();
        }
        // RFC-033 §4.4: Re-verify tool binding & permission on read; hide on deny/revoke
        if (!isInteractionReadPermitted(turn, row, Stage.INTERACTION_READ)) {
            throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }
        if (row.kind() == InteractionKind.USER) {
            InteractionPlan.Question q = InteractionCodec.parseQuestionJson(row.planJson());
            return Optional.of(new PendingInteraction(
                    row.interactionId(), row.turnId(), InteractionKind.USER, q, row.expiresAt(), "WAITING_USER"));
        }
        return Optional.of(new PendingInteraction(
                row.interactionId(), row.turnId(), InteractionKind.EXTERNAL, null, row.expiresAt(), "WAITING_EXTERNAL"));
    }

    /**
     * Validates, sanitizes, and persists an authenticated user's structured answer to an open
     * {@link InteractionKind#USER} interaction (RFC-033 §3.2, §6.1).
     */
    public InteractionReceipt answer(
            Principal user,
            String turnId,
            String interactionId,
            String requestId,
            String answerJson
    ) {
        Principal effective = requireAuthenticatedInteractionUser(user);
        InteractionCodec.validateRequestId(requestId);
        Objects.requireNonNull(interactionId, "interactionId");
        ensureInteractionsSupported();
        com.fasterxml.jackson.databind.JsonNode node =
                InteractionCodec.parseStrictJson(answerJson, InteractionCodec.MAX_ANSWER_BYTES, "answer");
        return answer(effective, turnId, interactionId, requestId, node);
    }

    public InteractionReceipt answer(
            Principal user,
            String turnId,
            String interactionId,
            String requestId,
            com.fasterxml.jackson.databind.JsonNode answerNode
    ) {
        Principal effective = requireAuthenticatedInteractionUser(user);
        InteractionCodec.validateRequestId(requestId);
        Objects.requireNonNull(interactionId, "interactionId");
        ensureInteractionsSupported();
        TurnRecord turn = requireInteractionOwnerTurn(effective, turnId);
        InteractionRecord row = turnStore.getInteraction(interactionId)
                .filter(r -> turnId.equals(r.turnId())
                        && turn.executionIncarnation().equals(r.executionIncarnation())
                        && r.kind() == InteractionKind.USER)
                .orElseThrow(() -> new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found"));

        InteractionPlan.Question question = InteractionCodec.parseQuestionJson(row.planJson());
        // Check structural validity & compute pre-sanitization canonical digest FIRST (no sanitizer on replay!)
        java.util.Map<String, Object> rawValidated = InteractionCodec.validateAnswerStructure(question, answerNode);
        String rawDigest = InteractionCodec.computePayloadDigest(rawValidated);

        // RFC-033 §6.1: Retry with identical (actor, requestId, rawDigest) returns original receipt without re-running sanitizers!
        if (row.state() == InteractionState.ANSWERED && row.requestId() != null) {
            if (effective.id().equals(row.actorId())
                    && requestId.equals(row.requestId())
                    && rawDigest.equals(row.payloadDigest())) {
                notifyObservers(o -> o.onInteractionIdempotentHit(row.interactionId(), row.kind().name()));
                return row.toReceipt();
            }
            throw new DurableException(InteractionErrorCodes.CONFLICT,
                    "Interaction already answered with a different request");
        }
        if (row.state() == InteractionState.EXPIRED || row.isExpired(turnStore.interactionNow(nowOverride()))) {
            throw new DurableException(InteractionErrorCodes.EXPIRED, "Interaction has expired");
        }
        if (!row.state().isOpen()) {
            throw new DurableException(InteractionErrorCodes.CONFLICT,
                    "Interaction is no longer open (state=" + row.state() + ")");
        }
        // RFC-033 §4.4: Re-verify tool binding & permission on answer acceptance
        if (!isInteractionReadPermitted(turn, row, Stage.INTERACTION_ANSWER)) {
            throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }

        // Synchronous sanitization + input guardrails (INTERACTION_ANSWER) on text fields in form order
        BranchSnapshot proj = runtime.sessionStore().loadHead(turn.sessionId())
                .map(dev.openhusky.session.SessionHead::snapshot)
                .orElse(null);
        java.util.Map<String, java.util.Map<String, Object>> stateSnap =
                proj != null ? proj.state() : java.util.Map.of();
        dev.openhusky.core.durable.AdmissionInputSanitizer answerSanitizer =
                runtime.interactionConfig().answerSanitizer();
        InteractionCodec.ValidatedAnswer validated = InteractionCodec.validateAndSanitizeAnswer(
                question, answerNode, effective, turn.sessionId(), turnId, turn.checkpoint().turnIndex(),
                answerSanitizer, runtime.inputGuardrails(), stateSnap);

        InteractionSubmitResult res = turnStore.submitInteractionResultAndResume(
                turnId, turn.executionIncarnation(), interactionId, InteractionKind.USER,
                effective.id(), requestId, validated.canonicalPayloadDigest(),
                validated.sanitizedCompactJson(), nowOverride());
        if (res.idempotentHit()) {
            notifyObservers(o -> o.onInteractionIdempotentHit(interactionId, InteractionKind.USER.name()));
        } else {
            signalWorkAvailable();
            publishWorkAvailableBestEffort();
        }
        return res.receipt();
    }

    /**
     * Completes an external interaction job using a host-verified service identity authorized by
     * {@link ExternalCallbackPolicy} (RFC-033 §3.1, §5.1, §6.1).
     */
    public InteractionReceipt completeExternal(
            Principal service,
            String turnId,
            String interactionId,
            String requestId,
            ExternalJobResult result
    ) {
        if (InteractionCodec.isAnonymous(service)) {
            throw new DurableException(InteractionErrorCodes.UNAUTHENTICATED,
                    "Authenticated service principal is required");
        }
        InteractionCodec.validateRequestId(requestId);
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(result, "result");
        ensureInteractionsSupported();

        TurnRecord turn = turnStore.getTurn(turnId)
                .orElseThrow(() -> new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found"));
        InteractionRecord row = turnStore.getInteraction(interactionId)
                .filter(r -> turnId.equals(r.turnId())
                        && turn.executionIncarnation().equals(r.executionIncarnation())
                        && r.kind() == InteractionKind.EXTERNAL)
                .orElseThrow(() -> new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found"));

        ExternalCallbackPolicy policy = runtime.interactionConfig().callbackPolicy();
        ExternalCallbackPolicy.ExternalCallbackRequest req = new ExternalCallbackPolicy.ExternalCallbackRequest(
                turn.tenantId(), row.adapterId(), turnId, interactionId, turn.executionIncarnation());
        if (!policy.canComplete(service, req)) {
            throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }

        String resultJson = result.toJson();
        String digest = InteractionCodec.computePayloadDigest(
                java.util.Map.of("isError", result.isError(), "content", result.content()));
        InteractionSubmitResult res = turnStore.submitInteractionResultAndResume(
                turnId, turn.executionIncarnation(), interactionId, InteractionKind.EXTERNAL,
                service.id(), requestId, digest, resultJson, nowOverride());
        if (res.idempotentHit()) {
            notifyObservers(o -> o.onInteractionIdempotentHit(interactionId, InteractionKind.EXTERNAL.name()));
        } else {
            signalWorkAvailable();
            publishWorkAvailableBestEffort();
        }
        return res.receipt();
    }

    /**
     * Runs one deterministic interaction maintenance pass: expires overdue interactions and
     * dispatches eligible external jobs up to available concurrency permits (RFC-033 §5.1, §5.2).
     */
    public InteractionMaintenanceSummary runInteractionMaintenanceOnce() {
        if (!runtime.interactionConfig().enabled() || !turnStore.supportsInteractions()
                || shuttingDown.get() || closed.get()) {
            return InteractionMaintenanceSummary.EMPTY;
        }
        int expiredCount = 0;
        int uncertainCount = 0;
        List<InteractionRecord> expired = turnStore.expireDueInteractions(32, nowOverride());
        if (!expired.isEmpty()) {
            for (InteractionRecord rec : expired) {
                boolean uncertain = rec.state() == InteractionState.UNCERTAIN;
                if (uncertain) {
                    uncertainCount++;
                } else {
                    expiredCount++;
                }
                TurnRecord t = turnStore.getTurn(rec.turnId()).orElse(null);
                notifyObservers(o -> o.onInteractionExpired(t, rec.interactionId(), rec.kind().name(), uncertain));
            }
            signalWorkAvailable();
            publishWorkAvailableBestEffort();
        }
        int dispatchedCount = dispatchDueInteractions(32);
        return new InteractionMaintenanceSummary(expiredCount, uncertainCount, dispatchedCount);
    }

    private int dispatchDueInteractions(int maxBatch) {
        int available = dispatchPermits.availablePermits();
        if (available <= 0) {
            return 0;
        }
        int maxAttempts = runtime.interactionConfig().maxDispatchAttempts();
        List<String> candidateIds = turnStore.listDueDispatchCandidateIds(
                Math.min(maxBatch, available), maxAttempts, nowOverride());
        int dispatched = 0;
        for (String interactionId : candidateIds) {
            if (shuttingDown.get() || closed.get()) {
                break;
            }
            if (!dispatchPermits.tryAcquire()) {
                break;
            }
            boolean handedOff = false;
            try {
                handedOff = tryDispatchSingleInteraction(interactionId, maxAttempts);
                if (handedOff) {
                    dispatched++;
                }
            } finally {
                if (!handedOff) {
                    dispatchPermits.release();
                }
            }
        }
        return dispatched;
    }

    private boolean tryDispatchSingleInteraction(String interactionId, int maxAttempts) {
        InteractionRecord pre = turnStore.getInteraction(interactionId).orElse(null);
        if (pre == null || pre.state() != InteractionState.OPEN || pre.kind() != InteractionKind.EXTERNAL) {
            return false;
        }
        TurnRecord turn = turnStore.getTurn(pre.turnId()).orElse(null);
        if (turn == null || !pre.executionIncarnation().equals(turn.executionIncarnation())
                || turn.status() != TurnStatus.SUSPENDED_WAITING_INTERACTION
                || turn.cancelRequested()) {
            return false;
        }
        // RFC-033 §4.4: Re-verify authorization outside the DB transaction BEFORE claiming/dispatching!
        PermissionCheckResult permCheck = recheckInteractionPermission(turn, pre, Stage.INTERACTION_DISPATCH);
        if (permCheck == PermissionCheckResult.DENIED) {
            String errJson = ExternalJobResult.error(
                    InteractionErrorCodes.PERMISSION_REVOKED + ": Dispatch permission revoked").toJson();
            boolean revoked = turnStore.revokeInteractionDispatch(
                    interactionId, InteractionErrorCodes.PERMISSION_REVOKED, errJson, nowOverride());
            if (revoked) {
                signalWorkAvailable();
                publishWorkAvailableBestEffort();
            }
            notifyObservers(o -> o.onInteractionDispatchAttempt(interactionId, pre.adapterId(), "PERMISSION_REVOKED"));
            return false;
        }
        if (permCheck == PermissionCheckResult.TRANSIENT_ERROR) {
            turnStore.deferInteractionDispatch(interactionId, nowOverride());
            notifyObservers(o -> o.onInteractionDispatchAttempt(interactionId, pre.adapterId(), "RESOLVER_TRANSIENT_ERROR"));
            return false;
        }

        ExternalJobAdapter adapter = runtime.interactionConfig().adapter(pre.adapterId());
        if (adapter == null) {
            String errJson = ExternalJobResult.error(
                    InteractionErrorCodes.PERMISSION_REVOKED + ": External adapter is no longer registered").toJson();
            if (turnStore.revokeInteractionDispatch(
                    interactionId, "ADAPTER_MISSING", errJson, nowOverride())) {
                signalWorkAvailable();
                publishWorkAvailableBestEffort();
            }
            return false;
        }

        Optional<InteractionDispatchClaim> claimOpt = turnStore.claimInteractionDispatch(
                interactionId, maxAttempts, runtime.interactionConfig().dispatchClaimTtl(), nowOverride());
        if (claimOpt.isEmpty()) {
            return false;
        }
        InteractionDispatchClaim claim = claimOpt.get();
        dispatchExecutor.execute(() -> {
            AbortSignal.Controller abort = AbortSignal.create();
            activeDispatchAborts.add(abort);
            try {
                executeClaimedDispatch(claim, adapter, abort);
            } finally {
                activeDispatchAborts.remove(abort);
                abort.close();
                dispatchPermits.release();
            }
        });
        return true;
    }

    private void executeClaimedDispatch(InteractionDispatchClaim claim,
                                        ExternalJobAdapter adapter,
                                        AbortSignal.Controller abort) {
        AbortSignal signal = abort.signal();
        InteractionRecord row = claim.interaction();
        TurnRecord turn = turnStore.getTurn(row.turnId()).orElse(null);
        if (turn == null || turn.cancelRequested() || turn.status() != TurnStatus.SUSPENDED_WAITING_INTERACTION
                || !row.executionIncarnation().equals(turn.executionIncarnation())) return;
        PermissionCheckResult check = recheckInteractionPermission(turn, row, Stage.INTERACTION_DISPATCH);
        if (check != PermissionCheckResult.ALLOWED) {
            if (check == PermissionCheckResult.DENIED && claim.attemptNumber() == 1) {
                if (turnStore.recordDispatchRejected(row.interactionId(), claim.claimToken(), "PERMISSION_REVOKED",
                        ExternalJobResult.error("Permission revoked").toJson(), nowOverride())) {
                    signalWorkAvailable();
                    publishWorkAvailableBestEffort();
                }
            } else {
                turnStore.recordDispatchUncertain(row.interactionId(), claim.claimToken(), check.name(),
                        check == PermissionCheckResult.TRANSIENT_ERROR ? Duration.ofSeconds(5) : null, nowOverride());
            }
            return;
        }
        if (signal.isAborted() || turnStore.getInteraction(row.interactionId()).filter(current ->
                current.state().isOpen() && claim.claimToken().equals(current.claimToken())).isEmpty()) return;
        com.fasterxml.jackson.databind.JsonNode payload = InteractionCodec.parseExternalJobPayload(row.planJson());
        ExternalJobAdapter.DispatchRequest req = new ExternalJobAdapter.DispatchRequest(
                row.interactionId(), row.turnId(), row.executionIncarnation(),
                claim.sessionId(), row.toolCallId(), row.adapterId(),
                claim.durableIdempotencyKey(), row.expiresAt(),
                claim.tenantId(), claim.principalId(), payload);

        Duration effectiveTimeout = runtime.interactionConfig().dispatchTimeout();
        Instant now = turnStore.interactionNow(nowOverride());
        Duration remaining = Duration.between(now, row.expiresAt().isBefore(claim.claimUntil())
                ? row.expiresAt() : claim.claimUntil());
        if (remaining.isZero() || remaining.isNegative()) {
            turnStore.recordDispatchUncertain(
                    row.interactionId(), claim.claimToken(), "EXPIRED_BEFORE_DISPATCH", null, nowOverride());
            return;
        }
        if (remaining.compareTo(effectiveTimeout) < 0) {
            effectiveTimeout = remaining;
        }

        // 仅中断当前适配器调用，避免超时回调误伤线程池复用后的下一次派发。
        var submission = new java.util.concurrent.FutureTask<>(() -> adapter.submit(req, signal));
        ScheduledFuture<?> timeoutTask = scheduler.schedule(() -> {
            if (submission.cancel(true)) abort.abort("Interaction dispatch timeout");
        }, Math.max(1L, effectiveTimeout.toMillis()), TimeUnit.MILLISECONDS);
        ExternalJobAdapter.DispatchOutcome outcome;
        try {
            submission.run();
            outcome = submission.get();
            if (outcome == null) {
                outcome = ExternalJobAdapter.DispatchOutcome.uncertain("NULL_OUTCOME", "Adapter returned null");
            }
        } catch (java.util.concurrent.CancellationException cancelled) {
            outcome = ExternalJobAdapter.DispatchOutcome.uncertain("DISPATCH_TIMEOUT", "Dispatch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } catch (java.util.concurrent.ExecutionException failed) {
            outcome = ExternalJobAdapter.DispatchOutcome.uncertain("DISPATCH_EXCEPTION", "Dispatch failed");
        } finally {
            timeoutTask.cancel(false);
        }

        if (outcome instanceof ExternalJobAdapter.DispatchOutcome.Accepted) {
            turnStore.recordDispatchAccepted(row.interactionId(), claim.claimToken(), nowOverride());
            notifyObservers(o -> o.onInteractionDispatchAttempt(row.interactionId(), row.adapterId(), "ACCEPTED"));
        } else if (outcome instanceof ExternalJobAdapter.DispatchOutcome.Rejected rej) {
            String errJson = ExternalJobResult.error(rej.code() + ": " + rej.message()).toJson();
            boolean recorded = turnStore.recordDispatchRejected(
                    row.interactionId(), claim.claimToken(), rej.code(), errJson, nowOverride());
            if (recorded) {
                signalWorkAvailable();
                publishWorkAvailableBestEffort();
            }
            notifyObservers(o -> o.onInteractionDispatchAttempt(row.interactionId(), row.adapterId(), "REJECTED"));
        } else if (outcome instanceof ExternalJobAdapter.DispatchOutcome.Uncertain unc) {
            Duration retryDelay = claim.attemptNumber() == 1
                    ? Duration.ofSeconds(1)
                    : (claim.attemptNumber() == 2 ? Duration.ofSeconds(5) : null);
            turnStore.recordDispatchUncertain(
                    row.interactionId(), claim.claimToken(), unc.code(), retryDelay, nowOverride());
            notifyObservers(o -> o.onInteractionDispatchAttempt(row.interactionId(), row.adapterId(), "UNCERTAIN"));
        }
    }

    private enum PermissionCheckResult { ALLOWED, DENIED, TRANSIENT_ERROR }

    private PermissionCheckResult recheckInteractionPermission(TurnRecord turn, InteractionRecord row, Stage stage) {
        Principal owner = Principal.of(turn.principalId(), turn.tenantId());
        if (InteractionCodec.isAnonymous(owner)) {
            return PermissionCheckResult.DENIED;
        }
        try {
            JournalEntry entry = journal.get(row.invocationId()).orElse(null);
            return entry != null && bridge.permitsInteraction(turn, owner, resolveRunOptions(turn, owner),
                    row, entry, approvalStore, stage) ? PermissionCheckResult.ALLOWED : PermissionCheckResult.DENIED;
        } catch (RuntimeException ex) {
            LOG.debug("Interaction authorization unavailable ({})", ex.getClass().getSimpleName());
            return PermissionCheckResult.TRANSIENT_ERROR;
        }
    }

    private boolean isInteractionReadPermitted(TurnRecord turn, InteractionRecord row, Stage stage) {
        PermissionCheckResult result = recheckInteractionPermission(turn, row, stage);
        if (result == PermissionCheckResult.TRANSIENT_ERROR) {
            throw new DurableException(InteractionErrorCodes.UNAVAILABLE,
                    "Temporary error verifying interaction authorization");
        }
        return result == PermissionCheckResult.ALLOWED;
    }

    private void ensureInteractionsSupported() {
        if (!runtime.interactionConfig().enabled() || !turnStore.supportsInteractions()
                || !journal.supportsInteractions()) {
            throw new DurableException(InteractionErrorCodes.UNSUPPORTED,
                    "Resumable interactions are not enabled on this runtime");
        }
    }

    private Principal requireAuthenticatedInteractionUser(Principal user) {
        if (InteractionCodec.isAnonymous(user)) {
            throw new DurableException(InteractionErrorCodes.UNAUTHENTICATED,
                    "Authenticated principal is required for interaction operations");
        }
        return user;
    }

    private TurnRecord requireInteractionOwnerTurn(Principal user, String turnId) {
        if (turnId == null || turnId.isBlank()) {
            throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }
        TurnRecord turn = turnStore.getTurn(turnId)
                .orElseThrow(() -> new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found"));
        // RFC-033 §6.1: Require BOTH session access policy AND exact tenant + originating user identity
        if (!Objects.equals(turn.tenantId(), user.tenantId())
                || !Objects.equals(turn.principalId(), user.id())) {
            throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }
        try {
            authorizeTurnAccess(user, turn);
        } catch (SessionAccessDeniedException denied) {
            throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }
        return turn;
    }

    /**
     * Waits up to {@code timeout} until {@code turnId} reaches a terminal {@link TurnStatus}
     * ({@code COMPLETED}, {@code FAILED}, or {@code CANCELLED}).
     */
    public TurnRecord awaitCompletion(Principal principal, String turnId, Duration timeout) {
        Principal effective = requirePrincipal(principal);
        Objects.requireNonNull(timeout, "timeout");
        TurnRecord initial = requireAuthorizedTurn(effective, turnId);
        if (initial.status().isTerminal()) {
            return initial;
        }
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        long waitMillis = 50L;
        TurnWaiter waiter = new TurnWaiter();
        turnWaiters.compute(turnId, (ignored, existing) -> {
            CopyOnWriteArrayList<TurnWaiter> list = existing != null ? existing : new CopyOnWriteArrayList<>();
            list.add(waiter);
            return list;
        });
        AutoCloseable termSub = subscribeTurnTerminalSafe(turnId, waiter::signal);
        try {
            while (true) {
                long observedEpoch = waiter.currentEpoch();
                TurnRecord current = requireSameTurn(initial);
                if (current.status().isTerminal()) {
                    return current;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new DurableException("AWAIT_TIMEOUT",
                            "Timed out waiting for turn '" + turnId + "' to complete (last status=" + current.status() + ")");
                }
                long waitNanos = Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(waitMillis));
                waitMillis = Math.min(500L, waitMillis * 2L);
                try {
                    waiter.awaitUntil(observedEpoch, waitNanos);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new DurableException("AWAIT_INTERRUPTED",
                            "Interrupted while awaiting completion of turn '" + turnId + "'", ie);
                }
            }
        } finally {
            turnWaiters.computeIfPresent(turnId, (ignored, existing) -> {
                existing.remove(waiter);
                return existing.isEmpty() ? null : existing;
            });
            try {
                termSub.close();
            } catch (Throwable ex) {
                LOG.debug("Best-effort unsubscribe from TurnWakeupChannel.subscribeTurnTerminal('{}') failed: {}",
                        turnId, ex.getMessage(), ex);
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
        List<TurnRecord> reclaimed = turnStore.reclaimStaleRunning(50, baseRetryBackoff, maxCleanupAttempts, nowOverride());
        if (!reclaimed.isEmpty()) {
            boolean hasQueued = false;
            for (TurnRecord rec : reclaimed) {
                notifyObservers(o -> o.onTurnRecovered(rec));
                if (rec.status() == TurnStatus.FAILED) {
                    notifyObservers(o -> o.onTurnFailed(rec, null, rec.errorCode()));
                }
                if (rec.status().isTerminal()) {
                    signalTurnTerminal(rec.turnId());
                    publishTurnTerminalBestEffort(rec.turnId());
                } else if (rec.status() == TurnStatus.QUEUED) {
                    hasQueued = true;
                }
            }
            signalWorkAvailable();
            if (hasQueued) {
                publishWorkAvailableBestEffort();
            }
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
        var purged = turnStore.purgeTerminalTurns(cutoff, 500);
        for (var turn : purged) {
            notifyObservers(o -> o.onTurnPurged(turn.turnId(), turn.executionIncarnation()));
        }
        int deleted = purged.size();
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
                notifyObservers(o -> o.onTurnAttemptEnded(handle.turnId, handle.ownership));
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

        for (AbortSignal.Controller dispatchAbort : activeDispatchAborts) {
            dispatchAbort.abort("DurableTurnRuntime closing");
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
            HuskyExecutors.close(dispatchExecutor);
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

    public Duration pollInterval() {
        return pollInterval;
    }

    public Duration maxPollInterval() {
        return maxPollInterval;
    }

    public TurnWakeupChannel wakeupChannel() {
        return wakeupChannel;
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
        final long basePollNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1), pollInterval.toNanos());
        final long maxPollNanos = Math.max(basePollNanos, maxPollInterval.toNanos());
        long currentWaitNanos = basePollNanos;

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

            clearWorkWakeupFlag();
            Optional<ClaimedTurn> claimedOpt;
            try {
                claimedOpt = turnStore.claimNextRunnable(instanceId, leaseTtl, nowOverride());
            } catch (StaleTurnOwnershipException contention) {
                workerPermits.release();
                notifyObservers(DurableTurnObserver::onClaimContention);
                currentWaitNanos = nextWaitNanosAfterPoll(currentWaitNanos, basePollNanos, maxPollNanos);
                continue;
            } catch (Throwable ex) {
                workerPermits.release();
                notifyObservers(DurableTurnObserver::onClaimContention);
                LOG.warn("Durable worker poll claimNextRunnable failed on '{}': {}", instanceId, ex.getMessage());
                currentWaitNanos = nextWaitNanosAfterPoll(currentWaitNanos, basePollNanos, maxPollNanos);
                continue;
            }

            if (claimedOpt.isEmpty()) {
                workerPermits.release();
                currentWaitNanos = nextWaitNanosAfterPoll(currentWaitNanos, basePollNanos, maxPollNanos);
                continue;
            }

            currentWaitNanos = basePollNanos;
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

    private long nextWaitNanosAfterPoll(long currentWaitNanos, long basePollNanos, long maxPollNanos) {
        boolean woken = awaitPollInterval(currentWaitNanos);
        if (woken) {
            return basePollNanos;
        }
        long doubled = currentWaitNanos > (Long.MAX_VALUE / 2L) ? maxPollNanos : currentWaitNanos * 2L;
        return Math.min(maxPollNanos, Math.max(basePollNanos, doubled));
    }

    private void executeClaimedTurn(ClaimedTurn claimed) {
        TurnRecord turn = claimed.turn();
        SessionLease lease = claimed.lease();
        String turnId = turn.turnId();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = claimed.ownership();

        AbortSignal.Controller abortController = AbortSignal.create();
        ActiveWorkerHandle handle = new ActiveWorkerHandle(turn, ownership, abortController);
        activeWorkers.add(handle);

        AtomicReference<ContinuationCheckpoint> latestCheckpoint = new AtomicReference<>(turn.checkpoint());
        AtomicReference<TurnRecord> latestTurnRecord = new AtomicReference<>(turn);
        AtomicBoolean heartbeatStopped = new AtomicBoolean(false);
        ScheduledFuture<?> heartbeatFuture = startUnifiedHeartbeat(
                turnId, ownership, handle, latestCheckpoint, heartbeatStopped);
        AutoCloseable nudgeSub = runtime.controlPlane().subscribeNudge(sessionId, () -> {
            if (heartbeatStopped.get() || abortController.signal().isAborted()) {
                return;
            }
            try {
                runtime.controlPlane().pollAbort(sessionId, turnId, turn.executionIncarnation()).ifPresent(cmd -> {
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
            ContinuationPhase entryPhase = turn.checkpoint().phase();
            boolean skipResolverForCleanupOrTerminal = entryPhase == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || entryPhase == ContinuationPhase.FAILURE_CLEANUP_PENDING
                    || entryPhase == ContinuationPhase.FINALIZATION_PENDING
                    || entryPhase == ContinuationPhase.TERMINAL;

            RunOptions resolvedOptions = RunOptions.empty();
            TurnRecord turnToExecute = turn;
            if (!skipResolverForCleanupOrTerminal) {
                try {
                    resolvedOptions = resolveRunOptions(turn, turnPrincipal);
                } catch (Throwable resolverEx) {
                    DurableErrorSanitizer.SanitizedError sanitized =
                            DurableErrorSanitizer.sanitizeResolverFailure(resolverEx);
                    LOG.warn("RunOptionsResolver failed for durable turn '{}' (session '{}'): {} ({})",
                            turnId, sessionId, sanitized.errorCode(), sanitized.errorMessage());
                    if (isTransientBootstrapFailure(resolverEx)
                            && (turn.recoveryAttempts() + 1) < turn.maxAttempts()) {
                        Duration backoff = computeRetryBackoff(turn.recoveryAttempts(), null);
                        TurnRecord committed = turnStore.requeueForRetry(
                                turnId, ownership, latestCheckpoint.get(), backoff,
                                sanitized.errorCode(), sanitized.errorMessage(), nowOverride());
                        ownershipHandedOffToStore = true;
                        notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, sanitized.errorCode()));
                        return;
                    }
                    // Permanent resolver error or maxAttempts exhausted -> transition directly into
                    // FAILURE_CLEANUP_PENDING and run cleanup immediately WITHOUT calling resolver again!
                    ContinuationCheckpoint cleanupCp = latestCheckpoint.get().toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode(sanitized.errorCode())
                            .pendingErrorMessage(sanitized.errorMessage())
                            .build();
                    TurnRecord updatedForCleanup = turnStore.updateCheckpoint(
                            turnId, ownership, cleanupCp, nowOverride());
                    latestCheckpoint.set(updatedForCleanup.checkpoint());
                    latestTurnRecord.set(updatedForCleanup);
                    turnToExecute = updatedForCleanup;
                    resolvedOptions = RunOptions.empty();
                }
            }

            DurableExecutionBridge.ExecutionRequest req = new DurableExecutionBridge.ExecutionRequest(
                    turnToExecute,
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
                    updated -> {
                        if (updated != null) {
                            latestTurnRecord.set(updated);
                            if (updated.checkpoint() != null) {
                                latestCheckpoint.set(updated.checkpoint());
                            }
                        }
                    },
                    maxCleanupAttempts,
                    row -> notifyObservers(o -> o.onInteractionResolved(latestTurnRecord.get(), ownership,
                            row.interactionId(), row.kind().name(), row.state().name())),
                    () -> resolveRunOptions(turn, turnPrincipal)
            );

            DurableExecutionBridge.ExecutionOutcome outcome = bridge.executeTurn(req);
            DurableExecutionBridge.OutcomeKind kind = outcome.kind();
            Instant now = nowOverride();

            if (kind != DurableExecutionBridge.OutcomeKind.LEASE_LOST
                    && kind != DurableExecutionBridge.OutcomeKind.FORCED_SHUTDOWN) {
                notifyObservers(o -> o.onBeforeTurnOutcomeCommit(latestTurnRecord.get(), ownership));
            }

            if (kind == DurableExecutionBridge.OutcomeKind.COMPLETED) {
                TurnRecord committed = turnStore.markTerminal(turnId, ownership, TurnStatus.COMPLETED, outcome.checkpoint(),
                        outcome.terminationReason(), outcome.finalOutputText(), null, null, now);
                ownershipHandedOffToStore = true;
                notifyCommittedOutcome(committed, ownership, o -> o.onTurnCompleted(committed, ownership));
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.SUSPENDED_WAITING_APPROVAL) {
                TurnRecord committed = turnStore.suspend(turnId, ownership, TurnStatus.SUSPENDED_WAITING_APPROVAL,
                        outcome.checkpoint(), now);
                ownershipHandedOffToStore = true;
                notifyCommittedOutcome(committed, ownership, o -> o.onTurnSuspendedWaitingApproval(committed, ownership));
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.SUSPENDED_WAITING_INTERACTION) {
                InteractionParkSpec spec = outcome.pendingInteraction();
                TurnRecord committed = turnStore.parkInteraction(turnId, ownership, outcome.checkpoint(), spec, now);
                ownershipHandedOffToStore = true;
                if (committed.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION) {
                    InteractionRecord parked = turnStore.getInteraction(spec.interactionId()).orElse(null);
                    notifyObservers(o -> o.onTurnSuspendedWaitingInteraction(committed, ownership, parked));
                    // RFC-033 §5.1: Trigger one bounded immediate local dispatch post-commit for EXTERNAL jobs
                    if (parked != null && parked.kind() == InteractionKind.EXTERNAL) {
                        maintenanceExecutor.execute(() -> {
                            try {
                                dispatchDueInteractions(4);
                            } catch (Throwable ex) {
                                LOG.debug("交互提交后立即派发失败", ex);
                            }
                        });
                    }
                } else {
                    notifyCommittedOutcome(committed, ownership,
                            o -> o.onTurnRequeuedForRetry(committed, ownership, "CANCEL_CLEANUP_PENDING"));
                }
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.SUSPENDED_UNKNOWN_EFFECT) {
                TurnRecord committed = turnStore.suspend(turnId, ownership, TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                        outcome.checkpoint(), now);
                ownershipHandedOffToStore = true;
                notifyCommittedOutcome(committed, ownership, o -> o.onTurnSuspendedUnknownEffect(committed, ownership));
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.YIELDED) {
                TurnRecord committed = turnStore.yieldForShutdown(turnId, ownership, outcome.checkpoint(),
                        baseRetryBackoff, now);
                ownershipHandedOffToStore = true;
                notifyCommittedOutcome(committed, ownership, o -> o.onTurnYielded(committed, ownership));
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.CANCELLED) {
                TurnRecord committed = turnStore.markTerminal(turnId, ownership, TurnStatus.CANCELLED, outcome.checkpoint(),
                        RunTerminationReason.ABORTED, null, null,
                        DurableErrorSanitizer.sanitizeMessage(outcome.errorMessage()), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnCancelled(committed, ownership));
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.FAILED_PERMANENT) {
                TurnRecord committed = turnStore.markTerminal(turnId, ownership, TurnStatus.FAILED, outcome.checkpoint(),
                        RunTerminationReason.ERROR, null, outcome.errorCode(),
                        DurableErrorSanitizer.sanitizeMessage(outcome.errorMessage()), now);
                ownershipHandedOffToStore = true;
                notifyCommittedOutcome(committed, ownership, o -> o.onTurnFailed(committed, ownership, outcome.errorCode()));
                publishCommittedHint(committed);
            } else if (kind == DurableExecutionBridge.OutcomeKind.FAILED_TRANSIENT) {
                Duration backoff = computeRetryBackoff(turn.recoveryAttempts(), outcome.retryAfter());
                TurnRecord committed = turnStore.requeueForRetry(turnId, ownership, outcome.checkpoint(), backoff,
                        outcome.errorCode(), DurableErrorSanitizer.sanitizeMessage(outcome.errorMessage()), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, outcome.errorCode()));
                if (committed.continuationPhase() == ContinuationPhase.FAILURE_CLEANUP_PENDING
                        || committed.continuationPhase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                        || backoff.isZero()) {
                    publishWorkAvailableBestEffort();
                }
            } else if (kind == DurableExecutionBridge.OutcomeKind.SESSION_QUARANTINED) {
                TurnRecord committed = turnStore.quarantineSessionAndFailTurn(turnId, ownership,
                        outcome.checkpoint(),
                        DurableErrorSanitizer.sanitizeMessage(outcome.quarantineReason()),
                        outcome.errorCode(),
                        DurableErrorSanitizer.sanitizeMessage(outcome.errorMessage()), now);
                ownershipHandedOffToStore = true;
                notifyObservers(o -> o.onTurnFailed(committed, ownership, outcome.errorCode()));
                publishCommittedHint(committed);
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
            DurableErrorSanitizer.SanitizedError sanitized = DurableErrorSanitizer.sanitizeWorkerFailure(ex);
            LOG.error("Unexpected worker error executing durable turn '{}': {} ({})",
                    turnId, sanitized.errorCode(), sanitized.errorMessage());
            if (!lostLease && !ownershipHandedOffToStore) {
                try {
                    ContinuationCheckpoint authoritativeCp = turnStore.getTurn(turnId)
                            .filter(current -> current.executionIncarnation().equals(turn.executionIncarnation()))
                            .map(TurnRecord::checkpoint).orElse(latestCheckpoint.get());
                    boolean inCleanup = authoritativeCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                            || authoritativeCp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
                    if (inCleanup) {
                        int nextCleanupAttempt = authoritativeCp.cleanupAttempts() + 1;
                        if (nextCleanupAttempt >= maxCleanupAttempts) {
                            String qReason = "Durable turn '" + turnId + "' failed cleanup ("
                                    + authoritativeCp.phase() + ") after " + nextCleanupAttempt
                                    + " attempt(s): " + sanitized.errorCode();
                            ContinuationCheckpoint exhaustedCp = authoritativeCp.toBuilder()
                                    .cleanupAttempts(nextCleanupAttempt)
                                    .build();
                            TurnRecord committed = turnStore.quarantineSessionAndFailTurn(
                                    turnId, ownership, exhaustedCp, qReason, "CLEANUP_FAILED_QUARANTINED",
                                    sanitized.errorMessage(), nowOverride());
                            ownershipHandedOffToStore = true;
                            notifyObservers(o -> o.onTurnFailed(committed, ownership, "CLEANUP_FAILED_QUARANTINED"));
                            signalTurnTerminal(turnId);
                            publishTurnTerminalBestEffort(turnId);
                        } else {
                            ContinuationCheckpoint retryCleanupCp = authoritativeCp.toBuilder()
                                    .cleanupAttempts(nextCleanupAttempt)
                                    .build();
                            Duration backoff = computeRetryBackoff(nextCleanupAttempt, null);
                            TurnRecord committed = turnStore.requeueForRetry(
                                    turnId, ownership, retryCleanupCp, backoff,
                                    sanitized.errorCode(), sanitized.errorMessage(), nowOverride());
                            ownershipHandedOffToStore = true;
                            notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, sanitized.errorCode()));
                        }
                    } else {
                        Duration backoff = computeRetryBackoff(turn.recoveryAttempts(), null);
                        TurnRecord committed = turnStore.requeueForRetry(turnId, ownership, authoritativeCp, backoff,
                                sanitized.errorCode(), sanitized.errorMessage(), nowOverride());
                        ownershipHandedOffToStore = true;
                        notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, sanitized.errorCode()));
                    }
                } catch (Throwable ignored) {
                    // Lease expiry + reaper will recover cleanly
                }
            }
        } finally {
            heartbeatStopped.set(true);
            notifyObservers(o -> o.onTurnAttemptEnded(turnId, ownership));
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
        }
    }

    private boolean shouldStopHeartbeat(
            ActiveWorkerHandle handle,
            AtomicReference<ContinuationCheckpoint> latestCheckpoint,
            AtomicBoolean stopped) {
        if (stopped.get() || closed.get()) {
            return true;
        }
        AbortCause cause = handle.abortCause.get();
        if (cause == AbortCause.LEASE_LOST || cause == AbortCause.FORCED_SHUTDOWN) {
            return true;
        }
        if (handle.abortController.signal().isAborted()) {
            ContinuationCheckpoint cp = latestCheckpoint.get();
            ContinuationPhase phase = cp != null ? cp.phase() : null;
            return phase != ContinuationPhase.CANCEL_CLEANUP_PENDING
                    && phase != ContinuationPhase.FAILURE_CLEANUP_PENDING;
        }
        return false;
    }

    private ScheduledFuture<?> startUnifiedHeartbeat(String turnId,
                                                     DurableOwnership ownership,
                                                     ActiveWorkerHandle handle,
                                                     AtomicReference<ContinuationCheckpoint> latestCheckpoint,
                                                     AtomicBoolean stopped) {
        long periodMs = Math.max(20L, heartbeatInterval.toMillis());
        AtomicBoolean inFlight = new AtomicBoolean(false);
        return scheduler.scheduleAtFixedRate(() -> {
            if (shouldStopHeartbeat(handle, latestCheckpoint, stopped)) {
                return;
            }
            if (!inFlight.compareAndSet(false, true)) {
                return;
            }
            try {
                maintenanceExecutor.execute(() -> {
                    try {
                        if (shouldStopHeartbeat(handle, latestCheckpoint, stopped)) {
                            return;
                        }
                        boolean renewed = turnStore.renewHeartbeat(turnId, ownership, leaseTtl, nowOverride());
                        if (!renewed) {
                            notifyObservers(o -> o.onTurnAttemptEnded(turnId, ownership));
                            handle.abortCause.set(AbortCause.LEASE_LOST);
                            handle.abortController.abort("Turn/session lease heartbeat rejected");
                        }
                    } catch (StaleTurnOwnershipException stale) {
                        notifyObservers(o -> o.onTurnAttemptEnded(turnId, ownership));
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
        // RFC-033 §5.1: Reuse the reaper cadence for interaction expiry & dispatch recovery
        if (runtime.interactionConfig().enabled()
                && !shuttingDown.get() && !closed.get()
                && interactionMaintInFlight.compareAndSet(false, true)) {
            try {
                maintenanceExecutor.execute(() -> {
                    try {
                        if (!shuttingDown.get() && !closed.get()) {
                            runInteractionMaintenanceOnce();
                        }
                    } catch (Throwable ex) {
                        LOG.error("交互维护失败", ex);
                    } finally {
                        interactionMaintInFlight.set(false);
                    }
                });
            } catch (Throwable rejected) {
                interactionMaintInFlight.set(false);
            }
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
        AutoCloseable workSub = this.workWakeupSubscription;
        this.workWakeupSubscription = null;
        if (workSub != null) {
            try {
                workSub.close();
            } catch (Exception ignored) {
                // Best-effort unsubscribe
            }
        }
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
        signalAllTurnWaiters();
    }

    private boolean awaitPollInterval(long waitNanos) {
        long clampedNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1), waitNanos);
        lifecycleLock.lock();
        try {
            if (!shuttingDown.get() && !closed.get()) {
                if (!resetBackoff) {
                    workAvailable.awaitNanos(clampedNanos);
                }
            }
            boolean woken = resetBackoff;
            resetBackoff = false;
            return woken;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void clearWorkWakeupFlag() {
        lifecycleLock.lock();
        try {
            resetBackoff = false;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void signalWorkAvailable() {
        lifecycleLock.lock();
        try {
            resetBackoff = true;
            workAvailable.signalAll();
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void signalTurnTerminal(String turnId) {
        if (turnId == null) {
            return;
        }
        CopyOnWriteArrayList<TurnWaiter> waiters = turnWaiters.get(turnId);
        if (waiters == null || waiters.isEmpty()) {
            return;
        }
        for (TurnWaiter waiter : waiters) {
            waiter.signal();
        }
    }

    private void signalAllTurnWaiters() {
        for (CopyOnWriteArrayList<TurnWaiter> waiters : turnWaiters.values()) {
            for (TurnWaiter waiter : waiters) {
                waiter.signal();
            }
        }
    }

    private AutoCloseable subscribeWorkWakeupSafe() {
        try {
            AutoCloseable sub = wakeupChannel.subscribeWorkAvailable(this::signalWorkAvailable);
            return sub != null ? sub : () -> {};
        } catch (Throwable ex) {
            LOG.debug("Best-effort TurnWakeupChannel.subscribeWorkAvailable() failed: {}", ex.getMessage(), ex);
            return () -> {};
        }
    }

    private AutoCloseable subscribeTurnTerminalSafe(String turnId, Runnable onTerminal) {
        try {
            AutoCloseable sub = wakeupChannel.subscribeTurnTerminal(turnId, onTerminal);
            return sub != null ? sub : () -> {};
        } catch (Throwable ex) {
            LOG.debug("Best-effort TurnWakeupChannel.subscribeTurnTerminal('{}') failed: {}",
                    turnId, ex.getMessage(), ex);
            return () -> {};
        }
    }

    private void publishWorkAvailableBestEffort() {
        try {
            wakeupChannel.publishWorkAvailable();
        } catch (Throwable ex) {
            LOG.debug("Best-effort TurnWakeupChannel.publishWorkAvailable() failed: {}", ex.getMessage(), ex);
        }
    }

    private void publishTurnTerminalBestEffort(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return;
        }
        try {
            wakeupChannel.publishTurnTerminal(turnId);
        } catch (Throwable ex) {
            LOG.debug("Best-effort TurnWakeupChannel.publishTurnTerminal('{}') failed: {}",
                    turnId, ex.getMessage(), ex);
        }
    }

    private void publishCommittedHint(TurnRecord committed) {
        if (committed == null) {
            return;
        }
        if (committed.status().isTerminal()) {
            signalTurnTerminal(committed.turnId());
            publishTurnTerminalBestEffort(committed.turnId());
        } else if (committed.status() == TurnStatus.QUEUED) {
            publishWorkAvailableBestEffort();
        }
    }

    // =========================================================================
    // Authorization Helpers
    // =========================================================================

    private static Principal requirePrincipal(Principal principal) {
        return Objects.requireNonNull(principal, "principal");
    }

    private static boolean isTransientBootstrapFailure(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (cur instanceof TransientLlmException
                    || cur instanceof RateLimitException
                    || cur instanceof DurableInfrastructureException) {
                return true;
            }
            if (cur instanceof QuotaExceededException qee) {
                return qee.retryAfter() != null;
            }
            if (cur instanceof LlmException llmEx) {
                int status = llmEx.statusCode();
                return status == 429 || status >= 500 || status == 408;
            }
            cur = cur.getCause();
        }
        return false;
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
        Optional<Principal> queueOwner = turnStore.getSessionOwner(sessionId);
        if (queueOwner.isPresent() && !policy.permits(queueOwner.get(), caller)) {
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

    private TurnRecord requireSameTurn(TurnRecord authorized) {
        return turnStore.getTurn(authorized.turnId())
                .filter(current -> authorized.sessionId().equals(current.sessionId())
                        && authorized.executionIncarnation().equals(current.executionIncarnation()))
                .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + authorized.turnId()));
    }

    private TurnRecord requireAuthorizedTurn(Principal caller, String turnId) {
        Objects.requireNonNull(turnId, "turnId");
        TurnRecord turn = turnStore.getTurn(turnId)
                .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
        authorizeTurnAccess(caller, turn);
        return turn;
    }

    private void notifyCommittedOutcome(TurnRecord committed, DurableOwnership ownership,
                                        Consumer<DurableTurnObserver> outcome) {
        if (committed.status() == TurnStatus.QUEUED
                && committed.continuationPhase() == ContinuationPhase.CANCEL_CLEANUP_PENDING) {
            notifyObservers(o -> o.onTurnRequeuedForRetry(committed, ownership, "CANCEL_CLEANUP_PENDING"));
            return;
        }
        notifyObservers(outcome);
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

    private static final class TurnWaiter {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private long epoch = 0L;

        long currentEpoch() {
            lock.lock();
            try {
                return epoch;
            } finally {
                lock.unlock();
            }
        }

        void awaitUntil(long observedEpoch, long waitNanos) throws InterruptedException {
            lock.lock();
            try {
                if (epoch == observedEpoch) {
                    changed.awaitNanos(waitNanos);
                }
            } finally {
                lock.unlock();
            }
        }

        void signal() {
            lock.lock();
            try {
                epoch++;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private static final class ActiveWorkerHandle {
        final String turnId;
        final String incarnation;
        final DurableOwnership ownership;
        final AbortSignal.Controller abortController;
        final AtomicBoolean yieldRequested = new AtomicBoolean(false);
        final AtomicReference<AbortCause> abortCause = new AtomicReference<>();
        final CountDownLatch finishedLatch = new CountDownLatch(1);

        ActiveWorkerHandle(TurnRecord turn, DurableOwnership ownership, AbortSignal.Controller abortController) {
            this.turnId = turn.turnId();
            this.incarnation = turn.executionIncarnation();
            this.ownership = ownership;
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
        private boolean pollIntervalExplicit = false;
        private Duration maxPollInterval;
        private TurnWakeupChannel wakeupChannel;
        private Duration leaseTtl;
        private Duration heartbeatInterval;
        private Duration reaperInterval = DEFAULT_REAPER_INTERVAL;
        private Duration cleanupInterval = DEFAULT_CLEANUP_INTERVAL;
        private Duration turnRetention = DEFAULT_TURN_RETENTION;
        private Duration baseRetryBackoff = DEFAULT_BASE_RETRY_BACKOFF;
        private Duration maxRetryBackoff = DEFAULT_MAX_RETRY_BACKOFF;
        private int defaultMaxAttempts = TurnSubmission.DEFAULT_MAX_ATTEMPTS;
        private int defaultMaxYields = TurnSubmission.DEFAULT_MAX_YIELDS;
        private int maxCleanupAttempts = DEFAULT_MAX_CLEANUP_ATTEMPTS;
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

        /** Returns the bound runtime’s logical agent ID for instrumentation during assembly. */
        public String agentId() { return runtime.agentId(); }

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
            this.pollIntervalExplicit = true;
            return this;
        }

        public Builder maxPollInterval(Duration maxPollInterval) {
            Objects.requireNonNull(maxPollInterval, "maxPollInterval");
            if (maxPollInterval.isZero() || maxPollInterval.isNegative()) {
                throw new IllegalArgumentException("maxPollInterval must be positive");
            }
            this.maxPollInterval = maxPollInterval;
            return this;
        }

        public Builder wakeupChannel(TurnWakeupChannel wakeupChannel) {
            this.wakeupChannel = wakeupChannel;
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

        public Builder maxCleanupAttempts(int maxCleanupAttempts) {
            if (maxCleanupAttempts <= 0) {
                throw new IllegalArgumentException("maxCleanupAttempts must be positive");
            }
            this.maxCleanupAttempts = maxCleanupAttempts;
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
