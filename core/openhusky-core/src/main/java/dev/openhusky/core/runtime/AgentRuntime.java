package dev.openhusky.core.runtime;

import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Immutable, thread-safe Agent Runtime configuration with managed tool-executor lifecycle.
 * Create once per agent profile, open lightweight {@link AgentSession} instances per conversation,
 * and call {@link #close()} when disposing the runtime to reclaim any owned background tool executor.
 */
public final class AgentRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AgentRuntime.class);

    private static final ScheduledThreadPoolExecutor HEARTBEAT_SCHEDULER = createHeartbeatScheduler();
    private static final ExecutorService HEARTBEAT_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-lease-hb-");

    private static ScheduledThreadPoolExecutor createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-lease-timer");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    static final class ActiveRunHandle {
        final String sessionId;
        final AbortSignal.Controller abortController;
        final AtomicBoolean stopAtNextStepBoundary = new AtomicBoolean(false);
        final CountDownLatch finishedLatch = new CountDownLatch(1);

        ActiveRunHandle(String sessionId, AbortSignal.Controller abortController) {
            this.sessionId = sessionId;
            this.abortController = abortController;
        }
    }

    public record SessionContext(
            String sessionId,
            Principal principal,
            ModelSpec model,
            Map<String, Map<String, Object>> state
    ) {}

    private final String instanceId;
    private final LlmClient llmClient;
    private final ModelSpec modelSpec;
    private final String systemPrompt;
    private final Function<SessionContext, String> systemPromptSupplier;
    private final Double temperature;
    private final Integer maxOutputTokens;
    private final int maxStepsPerTurn;
    private final ReasoningEffort reasoningEffort;
    private final CacheRetention cacheRetention;
    private final String cacheKey;
    private final Duration toolTimeout;
    private final Duration approvalTimeout;
    private final int maxTotalTokensPerRun;
    private final Duration maxRunDuration;
    private final Map<String, AgentTool> tools;
    private final List<ToolProvider> toolProviders;
    private final List<ServerTool> serverTools;
    private final ResolvedToolCatalog staticToolCatalog;
    private final PermissionPolicy permissionPolicy;
    private final ApprovalDecision.Handler approvalHandler;
    private final SessionStore sessionStore;
    private final SessionAccessPolicy sessionAccessPolicy;
    private final ContextStrategy contextStrategy;
    private final List<StepInterceptor> stepInterceptors;
    private final List<ToolInterceptor> toolInterceptors;
    private final List<BiConsumer<EventContext, AgentEvent>> eventListeners;
    private final ExecutorService toolExecutor;
    private final boolean ownsToolExecutor;
    private final SessionLeaseManager leaseManager;
    private final boolean explicitLeaseManager;
    private final RunControlPlane controlPlane;
    private final boolean explicitControlPlane;
    private final Duration leaseTtl;
    private final ConcurrentRunPolicy concurrentRunPolicy;
    private final Duration interruptGracePeriod;
    private final ApprovalMode approvalMode;
    private final PendingApprovalPolicy pendingApprovalPolicy;
    private final ModelBindingResolver modelBindingResolver;
    private final WakeupRunOptionsResolver wakeupRunOptionsResolver;
    private final RunOptionsResolver runOptionsResolver;
    private final TurnStore turnStore;
    private final ToolExecutionJournal toolExecutionJournal;
    private final ApprovalStore approvalStore;
    private final boolean eagerToolExecution;
    private final List<InputGuardrail> inputGuardrails;
    private final List<OutputStreamGuardrail> outputStreamGuardrails;
    private final boolean bufferOutputUntilParallelGuardrailsPass;
    private final QuotaPolicy quotaPolicy;
    private final Map<String, AgentProfile> profiles;
    private final String defaultProfileId;
    private final int maxHandoffsPerRun;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final Set<ActiveRunHandle> activeRuns = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<BiConsumer<EventContext, AgentEvent>> dynamicEventListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<RunControlPlane.Command.Inject>> injectListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<String>> humanTurnListeners =
            new CopyOnWriteArrayList<>();

    private AgentRuntime(Builder builder) {
        this.instanceId = (builder.instanceId != null && !builder.instanceId.isBlank())
                ? builder.instanceId
                : UUID.randomUUID().toString();
        this.llmClient = builder.llmClient;
        this.modelSpec = builder.modelSpec;
        this.systemPrompt = builder.systemPrompt == null ? "" : builder.systemPrompt;
        this.systemPromptSupplier = builder.systemPromptSupplier;
        this.temperature = builder.temperature;
        this.maxOutputTokens = builder.maxOutputTokens;
        this.maxStepsPerTurn = builder.maxStepsPerTurn;
        this.reasoningEffort = builder.reasoningEffort != null ? builder.reasoningEffort : ReasoningEffort.NONE;
        this.cacheRetention = builder.cacheRetention != null ? builder.cacheRetention : CacheRetention.SHORT;
        this.cacheKey = builder.cacheKey;
        this.toolTimeout = builder.toolTimeout;
        this.approvalTimeout = builder.approvalTimeout;
        this.maxTotalTokensPerRun = builder.maxTotalTokensPerRun;
        this.maxRunDuration = builder.maxRunDuration;
        this.tools = builder.tools.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.tools));
        this.toolProviders = List.copyOf(builder.toolProviders);
        this.serverTools = List.copyOf(builder.serverTools);
        this.staticToolCatalog = ResolvedToolCatalog.staticOnly(this.tools);
        this.permissionPolicy = builder.permissionPolicy != null ? builder.permissionPolicy : PermissionPolicy.failClosed().build();
        this.approvalHandler = builder.approvalHandler;
        this.sessionStore = builder.sessionStore != null ? builder.sessionStore : new InMemorySessionStore();
        this.sessionAccessPolicy = builder.sessionAccessPolicy != null
                ? builder.sessionAccessPolicy
                : SessionAccessPolicy.TENANT_ISOLATED;
        this.contextStrategy = builder.contextStrategy != null
                ? builder.contextStrategy
                : ContextPipeline.withDefaultCompactor();
        this.stepInterceptors = List.copyOf(builder.stepInterceptors);
        this.toolInterceptors = List.copyOf(builder.toolInterceptors);
        this.eventListeners = List.copyOf(builder.eventListeners);
        if (builder.toolExecutor != null) {
            this.toolExecutor = builder.toolExecutor;
            this.ownsToolExecutor = false;
        } else {
            this.toolExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
            this.ownsToolExecutor = true;
        }
        if (builder.leaseManager != null) {
            this.leaseManager = builder.leaseManager;
            this.explicitLeaseManager = true;
        } else {
            this.leaseManager = SessionExecutionCoordinator.defaultLeaseManager(this.sessionStore);
            this.explicitLeaseManager = false;
        }
        if (builder.controlPlane != null) {
            this.controlPlane = builder.controlPlane;
            this.explicitControlPlane = true;
        } else {
            this.controlPlane = SessionExecutionCoordinator.defaultControlPlane(this.sessionStore);
            this.explicitControlPlane = false;
        }
        this.leaseTtl = builder.leaseTtl != null ? builder.leaseTtl : Duration.ofSeconds(30);
        this.concurrentRunPolicy = builder.concurrentRunPolicy != null
                ? builder.concurrentRunPolicy
                : ConcurrentRunPolicy.REJECT;
        this.interruptGracePeriod = builder.interruptGracePeriod != null
                ? builder.interruptGracePeriod
                : Duration.ofSeconds(5);
        this.approvalMode = builder.approvalMode != null ? builder.approvalMode : ApprovalMode.BLOCKING;
        this.pendingApprovalPolicy = builder.pendingApprovalPolicy != null
                ? builder.pendingApprovalPolicy
                : PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE;
        this.modelBindingResolver = builder.modelBindingResolver;
        this.wakeupRunOptionsResolver = builder.wakeupRunOptionsResolver;
        this.runOptionsResolver = builder.runOptionsResolver;
        this.turnStore = builder.turnStore;
        this.toolExecutionJournal = builder.toolExecutionJournal;
        this.approvalStore = builder.approvalStore;
        this.eagerToolExecution = builder.eagerToolExecution;
        this.inputGuardrails = List.copyOf(builder.inputGuardrails);
        this.outputStreamGuardrails = List.copyOf(builder.outputStreamGuardrails);
        this.bufferOutputUntilParallelGuardrailsPass = builder.bufferOutputUntilParallelGuardrailsPass;
        this.quotaPolicy = builder.quotaPolicy;
        this.profiles = builder.profiles.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.profiles));
        this.defaultProfileId = builder.defaultProfileId;
        this.maxHandoffsPerRun = builder.maxHandoffsPerRun;
        validateProfiles(this.profiles, this.defaultProfileId, this.tools, this.modelSpec, this.modelBindingResolver);
    }

    private static void validateProfiles(Map<String, AgentProfile> profiles,
                                         String defaultProfileId,
                                         Map<String, AgentTool> runtimeTools,
                                         ModelSpec runtimeModel,
                                         ModelBindingResolver resolver) {
        if (defaultProfileId != null && !profiles.containsKey(defaultProfileId)) {
            throw new IllegalStateException(
                    "defaultProfileId '" + defaultProfileId + "' is not registered in AgentRuntime.profiles()");
        }
        if (profiles.isEmpty()) {
            return;
        }
        for (AgentProfile profile : profiles.values()) {
            if (profile.inheritRuntimeTools()) {
                for (String toolName : profile.tools().keySet()) {
                    if (runtimeTools.containsKey(toolName)) {
                        throw new IllegalStateException(
                                "Profile '" + profile.id() + "' with inheritRuntimeTools=true defines duplicate tool '"
                                        + toolName + "' already present on AgentRuntime");
                    }
                }
            }
            for (String targetId : profile.handoffTargets()) {
                if (profile.id().equals(targetId)) {
                    throw new IllegalArgumentException(
                            "Profile '" + profile.id() + "' cannot declare self-handoff target '" + targetId + "'");
                }
                if (!profiles.containsKey(targetId)) {
                    throw new IllegalStateException(
                            "Profile '" + profile.id() + "' declares handoff target '" + targetId
                                    + "' which is not registered in AgentRuntime.profiles()");
                }
                String transferToolName = AgentProfile.TRANSFER_TOOL_PREFIX + targetId;
                if (profile.tools().containsKey(transferToolName)) {
                    throw new IllegalStateException(
                            "Profile '" + profile.id() + "' static tool '" + transferToolName
                                    + "' collides with generated handoff tool");
                }
                if (runtimeTools.containsKey(transferToolName)) {
                    throw new IllegalStateException(
                            "Runtime static tool '" + transferToolName
                                    + "' collides with generated handoff tool for target '" + targetId + "'");
                }
            }
            if (profile.modelSpec() != null && profile.llmClient() == null
                    && runtimeModel != null
                    && (!Objects.equals(profile.modelSpec().provider(), runtimeModel.provider())
                            || profile.modelSpec().protocol() != runtimeModel.protocol())
                    && resolver == null) {
                throw new IllegalStateException(
                        "Profile '" + profile.id() + "' specifies model '" + profile.modelSpec().id()
                                + "' (" + profile.modelSpec().provider() + "/" + profile.modelSpec().protocol()
                                + ") which differs from runtime model (" + runtimeModel.provider() + "/"
                                + runtimeModel.protocol()
                                + "); configure .model(spec, client) on the profile or runtime.modelBindingResolver(...)");
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        Builder builder = new Builder()
                .llmClient(llmClient)
                .model(modelSpec)
                .systemPrompt(systemPrompt)
                .systemPromptSupplier(systemPromptSupplier)
                .temperature(temperature)
                .maxOutputTokens(maxOutputTokens)
                .maxStepsPerTurn(maxStepsPerTurn)
                .reasoningEffort(reasoningEffort)
                .cacheRetention(cacheRetention)
                .cacheKey(cacheKey)
                .toolTimeout(toolTimeout)
                .approvalTimeout(approvalTimeout)
                .maxTotalTokensPerRun(maxTotalTokensPerRun)
                .maxRunDuration(maxRunDuration)
                .permissionPolicy(permissionPolicy)
                .approvalHandler(approvalHandler)
                .sessionStore(sessionStore)
                .sessionAccessPolicy(sessionAccessPolicy)
                .contextStrategy(contextStrategy)
                .leaseTtl(leaseTtl)
                .concurrentRunPolicy(concurrentRunPolicy)
                .interruptGracePeriod(interruptGracePeriod)
                .approvalMode(approvalMode)
                .pendingApprovalPolicy(pendingApprovalPolicy)
                .modelBindingResolver(modelBindingResolver)
                .wakeupRunOptionsResolver(wakeupRunOptionsResolver)
                .runOptionsResolver(runOptionsResolver)
                .turnStore(turnStore)
                .toolExecutionJournal(toolExecutionJournal)
                .approvalStore(approvalStore)
                .eagerToolExecution(eagerToolExecution)
                .bufferOutputUntilParallelGuardrailsPass(bufferOutputUntilParallelGuardrailsPass)
                .quotaPolicy(quotaPolicy);
        if (explicitLeaseManager) {
            builder.leaseManager(leaseManager);
        }
        if (explicitControlPlane) {
            builder.controlPlane(controlPlane);
        }
        if (!ownsToolExecutor) {
            builder.toolExecutor(toolExecutor);
        }
        tools.values().forEach(builder::tool);
        toolProviders.forEach(builder::toolProvider);
        serverTools.forEach(builder::serverTool);
        stepInterceptors.forEach(builder::stepInterceptor);
        toolInterceptors.forEach(builder::toolInterceptor);
        eventListeners.forEach(builder::eventListener);
        inputGuardrails.forEach(builder::inputGuardrail);
        outputStreamGuardrails.forEach(builder::outputStreamGuardrail);
        profiles.values().forEach(builder::profile);
        builder.defaultProfileId(defaultProfileId);
        builder.maxHandoffsPerRun(maxHandoffsPerRun);
        return builder;
    }

    public AgentSession openSession() {
        return openSession(UUID.randomUUID().toString(), Principal.anonymous());
    }

    public AgentSession openSession(String sessionId, Principal principal) {
        return new AgentSession(this, sessionId, principal);
    }

    /**
     * Returns a narrow public {@link DurableExecutionBridge} allowing {@code dev.openhusky.core.durable}
     * (or external durable orchestrators) to drive 11-phase durable turn continuation without exposing
     * package-private loop internals (RFC-028 §3.1, §3.3).
     */
    public DurableExecutionBridge durableExecutionBridge() {
        return new DurableExecutionBridge(this);
    }

    /**
     * Session-mode isolation guard (RFC-028 §3.2): zero-overhead no-op in Direct Mode
     * ({@code turnStore == null}); rejects with {@link DurableSessionConflictException} whenever
     * {@code sessionId} is in durable mode or quarantined.
     */
    void rejectIfDurableOrQuarantined(String sessionId) {
        if (turnStore == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (turnStore.isQuarantined(sessionId)) {
            String reason = turnStore.getQuarantineReason(sessionId).orElse("session quarantined");
            throw new DurableSessionConflictException(
                    sessionId,
                    "Session '" + sessionId + "' is quarantined (" + reason
                            + "); direct inline mutations are rejected");
        }
        if (turnStore.isDurableMode(sessionId)) {
            throw new DurableSessionConflictException(
                    sessionId,
                    "Session '" + sessionId + "' is in durable mode; direct inline mutations are rejected "
                            + "(submit turns via DurableTurnRuntime instead)");
        }
    }

    /**
     * Publishes a non-destructive {@link RunControlPlane.Command.Inject} command for {@code sessionId}
     * and optionally wakes an idle session on this pod if it is not currently leased and not suspended
     * on an active HITL approval checkpoint (RFC-018 / RFC-019).
     *
     * @return {@code true} if an asynchronous idle wakeup task was submitted, {@code false} otherwise
     *         (e.g., session deleted, duplicate {@code commandId}, {@code wakeOnIdle == false},
     *         runtime shutting down, session currently leased, or session suspended waiting for HITL approval).
     */
    public boolean deliverInject(String sessionId,
                                 Principal principal,
                                 RunControlPlane.Command.Inject inject,
                                 boolean wakeOnIdle) {
        return submitInject(sessionId, principal, inject, wakeOnIdle).wakeupSubmitted();
    }

    /**
     * Publishes a non-destructive {@link RunControlPlane.Command.Inject} command idempotently and
     * returns a {@link CompletableFuture} resolving to a structured {@link WakeupOutcome} (RFC-019 §5.1).
     *
     * <p>Pre-flight checks prevent resurrecting deleted sessions ({@link WakeupOutcome.Status#SKIPPED_SESSION_DELETED}),
     * skip duplicate {@code commandId}s ({@link WakeupOutcome.Status#DUPLICATE_IGNORED}), preserve HITL
     * approval checkpoints ({@link WakeupOutcome.Status#DEFERRED_SUSPENDED_HITL}), and classify permanent
     * vs transient idle-wakeup errors.</p>
     */
    public CompletableFuture<WakeupOutcome> deliverInjectAsync(String sessionId,
                                                               Principal principal,
                                                               RunControlPlane.Command.Inject inject,
                                                               boolean wakeOnIdle) {
        return submitInject(sessionId, principal, inject, wakeOnIdle).outcome();
    }

    private DeliverySubmission submitInject(String sessionId,
                                            Principal principal,
                                            RunControlPlane.Command.Inject inject,
                                            boolean wakeOnIdle) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(inject, "inject");
        if (!sessionId.equals(inject.sessionId())) {
            throw new IllegalArgumentException(
                    "Inject command sessionId '" + inject.sessionId() + "' does not match target '" + sessionId + "'");
        }
        // Pre-flight zombie-session protection: NEVER resurrect a deleted session.
        if (sessionStore.getHeader(sessionId).isEmpty()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.skippedSessionDeleted()));
        }
        // Session-mode isolation guard (RFC-028 §3.2): never trigger non-durable inline idle wakeup on durable/quarantined sessions.
        if (wakeOnIdle && turnStore != null) {
            rejectIfDurableOrQuarantined(sessionId);
        }
        // Fail fast before publishing an orphaned unclaimed command if this pod is shutting down.
        if (wakeOnIdle && isShuttingDown()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    WakeupOutcome.failedTransient("AgentRuntime is shutting down")));
        }

        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        boolean inserted;
        try {
            inserted = controlPlane.publishIdempotent(inject);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to publish inject command '{}' for session '{}': {}",
                    inject.commandId(), sessionId, ex.getMessage(), ex);
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    classifyWakeupFailure(ex, false)));
        }
        if (!inserted) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.duplicateIgnored()));
        }
        notifyInjectListeners(inject);

        if (!wakeOnIdle) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.deliveredToActive()));
        }
        if (isShuttingDown()) {
            releaseConsumedInjectQuietly(sessionId, inject.commandId());
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    WakeupOutcome.failedTransient("AgentRuntime is shutting down")));
        }
        if (leaseManager.isLeased(sessionId)) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.deliveredToActive()));
        }
        // CRITICAL HITL GUARD: Never wake a session suspended on ApprovalMode.SUSPEND;
        // leave the inject durably queued so resumeApproval() drains it cleanly.
        Optional<SessionHead> headOpt = sessionStore.loadHead(sessionId);
        if (headOpt.isPresent() && headOpt.get().snapshot().activePendingApproval().isPresent()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.deferredSuspendedHitl()));
        }

        CompletableFuture<WakeupOutcome> future = new CompletableFuture<>();
        try {
            toolExecutor.execute(() -> {
                try {
                    future.complete(executeIdleWakeup(sessionId, effectivePrincipal, inject, inject.commandId()));
                } catch (Throwable t) {
                    LOG.warn("Idle wakeup task threw unexpected error for session '{}': {}",
                            sessionId, t.getMessage(), t);
                    future.complete(classifyWakeupFailure(t, false));
                }
            });
            return new DeliverySubmission(true, future);
        } catch (RuntimeException ex) {
            releaseConsumedInjectQuietly(sessionId, inject.commandId());
            LOG.warn("Failed to submit idle wakeup task for session '{}': {}", sessionId, ex.getMessage(), ex);
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    WakeupOutcome.failedTransient(errorMessageOf(ex))));
        }
    }

    private WakeupOutcome executeIdleWakeup(String sessionId,
                                            Principal principal,
                                            RunControlPlane.Command.Inject triggeringInject,
                                            String triggerCommandId) {
        if (isShuttingDown()) {
            releaseConsumedInjectQuietly(sessionId, triggerCommandId);
            return WakeupOutcome.failedTransient("AgentRuntime is shutting down");
        }
        if (sessionStore.getHeader(sessionId).isEmpty()) {
            return WakeupOutcome.skippedSessionDeleted();
        }
        Optional<SessionLease> leaseOpt = leaseManager.tryAcquire(sessionId, instanceId, "wakeup", leaseTtl);
        if (leaseOpt.isEmpty()) {
            return WakeupOutcome.deliveredToActive();
        }
        SessionLease lease = leaseOpt.get();
        long leaseEpoch = Math.max(1L, lease.fencingToken());
        boolean leaseTransferred = false;
        boolean triggerDrained = false;
        List<RunControlPlane.Command.Inject> piggybackedInjects = List.of();
        List<String> claimedInjectIds = List.of();
        AtomicBoolean stepStarted = new AtomicBoolean(false);
        try {
            // Double-check session-mode isolation under the acquired session lease lock (RFC-028 §3.2).
            rejectIfDurableOrQuarantined(sessionId);
            if (sessionStore.getHeader(sessionId).isEmpty()) {
                return WakeupOutcome.skippedSessionDeleted();
            }
            // Double-check HITL suspend guard under the acquired lease to close concurrent suspend races.
            Optional<SessionHead> headOpt = sessionStore.loadHead(sessionId);
            if (headOpt.isPresent() && headOpt.get().snapshot().activePendingApproval().isPresent()) {
                return WakeupOutcome.deferredSuspendedHitl();
            }
            // P1-11: Release any stale IN_FLIGHT commands from crashed older inline leases before two-phase claim.
            Set<String> committedCmdIds = sessionStore.loadActiveWindow(sessionId)
                    .map(w -> ControlPlaneBridge.collectCommittedCommandIds(w.entries()))
                    .orElse(Set.of());
            controlPlane.releaseInFlightForStaleGeneration(sessionId, null, leaseEpoch, committedCmdIds);

            List<RunControlPlane.Command.Inject> drainedInjects =
                    controlPlane.claimInjectInFlight(sessionId, null, leaseEpoch);
            if (drainedInjects != null && !drainedInjects.isEmpty()) {
                List<RunControlPlane.Command.Inject> others = new ArrayList<>();
                List<String> ids = new ArrayList<>(drainedInjects.size());
                for (RunControlPlane.Command.Inject cmd : drainedInjects) {
                    if (cmd == null) {
                        continue;
                    }
                    if (cmd.commandId() != null) {
                        ids.add(cmd.commandId());
                    }
                    if (triggerCommandId != null && triggerCommandId.equals(cmd.commandId())) {
                        triggerDrained = true;
                    } else {
                        others.add(cmd);
                    }
                }
                piggybackedInjects = others;
                claimedInjectIds = List.copyOf(ids);
            }
            ControlPlaneBridge.InjectedBatch batch = ControlPlaneBridge.mergeInjects(drainedInjects);
            if (batch == null) {
                if (!claimedInjectIds.isEmpty()) {
                    controlPlane.commitInFlightCommands(sessionId, claimedInjectIds, leaseEpoch);
                }
                return WakeupOutcome.deliveredToActive();
            }
            RunOptions runOptions = RunOptions.empty();
            RunOptionsResolver effectiveResolver = effectiveRunOptionsResolver();
            if (effectiveResolver != null) {
                try {
                    RunOptions resolved = effectiveResolver.resolve(RunOptionsResolver.ResolveContext.forWakeup(
                            sessionId, principal, batch.primarySource(), batch.metadata()));
                    if (resolved != null) {
                        runOptions = resolved;
                    }
                } catch (Throwable ex) {
                    LOG.warn("RunOptionsResolver failed for session '{}': {}", sessionId, ex.getMessage(), ex);
                    WakeupOutcome resolverOutcome = classifyWakeupFailure(ex, true);
                    if (resolverOutcome.status() == WakeupOutcome.Status.FAILED_TRANSIENT) {
                        rollbackPreStep1WakeupInjects(sessionId, leaseEpoch, triggerCommandId, triggerDrained, piggybackedInjects);
                    } else {
                        if (triggerDrained && triggerCommandId != null) {
                            controlPlane.commitInFlightCommands(sessionId, List.of(triggerCommandId), leaseEpoch);
                        }
                        if (!piggybackedInjects.isEmpty()) {
                            releaseOrUnclaimPiggybackedInjects(sessionId, leaseEpoch, piggybackedInjects);
                        }
                    }
                    return resolverOutcome;
                }
            }
            AgentSession session = openSession(sessionId, principal);
            String triggerSource = ScheduleDispatcher.SOURCE_SCHEDULE.equals(batch.primarySource())
                    ? "SCHEDULE"
                    : "INJECT_WAKEUP";
            leaseTransferred = true;
            RunResult result = session.executeUnderAcquiredLease(
                    lease,
                    batch.toUserMessage(),
                    runOptions,
                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, triggerSource),
                    event -> {
                        if (event instanceof AgentEvent.StepStarted) {
                            stepStarted.set(true);
                        }
                    });
            if (result != null && result.stepsExecuted() == 0) {
                RunTerminationReason reason = result.terminationReason();
                if (reason == RunTerminationReason.QUOTA_EXCEEDED
                        || reason == RunTerminationReason.ABORTED
                        || reason == RunTerminationReason.DURATION_BUDGET_EXHAUSTED) {
                    rollbackPreStep1WakeupInjects(sessionId, leaseEpoch, triggerCommandId, triggerDrained, piggybackedInjects);
                    return WakeupOutcome.failedTransient(
                            "Idle wakeup terminated before step 1: " + reason);
                }
            } else if (result != null && result.terminationReason() == RunTerminationReason.QUOTA_EXCEEDED) {
                LOG.warn("Idle wakeup hit QUOTA_EXCEEDED after {} step(s) on session '{}'; "
                        + "skipping retry to avoid duplicate side effects",
                        result.stepsExecuted(), sessionId);
            }
            if (!claimedInjectIds.isEmpty()) {
                controlPlane.commitInFlightCommands(sessionId, claimedInjectIds, leaseEpoch);
            }
            boolean quietOnNoAction = Boolean.TRUE.equals(batch.metadata().get("quietOnNoAction"))
                    || Boolean.TRUE.equals(triggeringInject.metadata().get("quietOnNoAction"));
            boolean suppressed = quietOnNoAction && isNoActionSentinel(result != null ? result.finalText() : null);
            return WakeupOutcome.wokenAndCompleted(suppressed);
        } catch (Throwable ex) {
            LOG.warn("Idle wakeup execution failed for session '{}': {}", sessionId, ex.getMessage(), ex);
            WakeupOutcome outcome = classifyWakeupFailure(ex, false);
            if (!stepStarted.get()) {
                if (outcome.status() == WakeupOutcome.Status.FAILED_TRANSIENT) {
                    rollbackPreStep1WakeupInjects(sessionId, leaseEpoch, triggerCommandId, triggerDrained, piggybackedInjects);
                } else {
                    if (triggerDrained && triggerCommandId != null) {
                        controlPlane.commitInFlightCommands(sessionId, List.of(triggerCommandId), leaseEpoch);
                    }
                    if (!piggybackedInjects.isEmpty()) {
                        releaseOrUnclaimPiggybackedInjects(sessionId, leaseEpoch, piggybackedInjects);
                    }
                }
            }
            return outcome;
        } finally {
            if (!leaseTransferred) {
                lease.close();
            }
        }
    }

    private void rollbackPreStep1WakeupInjects(String sessionId,
                                               long leaseEpoch,
                                               String triggerCommandId,
                                               boolean triggerDrained,
                                               List<RunControlPlane.Command.Inject> piggybackedInjects) {
        if (triggerDrained && triggerCommandId != null) {
            releaseConsumedInjectQuietly(sessionId, triggerCommandId);
        }
        if (piggybackedInjects != null && !piggybackedInjects.isEmpty()) {
            releaseOrUnclaimPiggybackedInjects(sessionId, leaseEpoch, piggybackedInjects);
        }
    }

    private void releaseOrUnclaimPiggybackedInjects(String sessionId,
                                                    long leaseEpoch,
                                                    List<RunControlPlane.Command.Inject> piggybackedInjects) {
        try {
            int released = controlPlane.releaseInFlightForStaleGeneration(
                    sessionId, null, leaseEpoch + 1L, Set.of());
            if (released > 0) {
                return;
            }
        } catch (RuntimeException ex) {
            LOG.error("Failed to release IN_FLIGHT piggybacked inject(s) for session '{}': {}",
                    sessionId, DurableErrorSanitizer.sanitizeMessage(ex.getMessage()));
        }
        unclaimInjectsQuietly(sessionId, piggybackedInjects);
    }

    private void releaseConsumedInjectQuietly(String sessionId, String commandId) {
        try {
            controlPlane.releaseConsumedInject(sessionId, commandId);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to release consumed inject '{}' for session '{}': {}",
                    commandId, sessionId, ex.getMessage(), ex);
        }
    }

    private void unclaimInjectsQuietly(String sessionId, List<RunControlPlane.Command.Inject> injects) {
        try {
            controlPlane.unclaimInjects(sessionId, injects);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to unclaim {} piggybacked inject(s) for session '{}': {}",
                    injects.size(), sessionId, ex.getMessage(), ex);
        }
    }

    static WakeupOutcome classifyWakeupFailure(Throwable ex, boolean fromResolver) {
        String msg = errorMessageOf(ex);
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth++ < 16) {
            if (current instanceof TransientLlmException
                    || current instanceof RateLimitException
                    || current instanceof QuotaExceededException) {
                return WakeupOutcome.failedTransient(msg);
            }
            if (current instanceof SessionAccessDeniedException || current instanceof AuthException) {
                return WakeupOutcome.failedPermanent(msg);
            }
            if (current instanceof LlmException llmEx
                    && (llmEx.statusCode() == 401 || llmEx.statusCode() == 403)) {
                return WakeupOutcome.failedPermanent(msg);
            }
            current = current.getCause();
        }
        if (fromResolver) {
            return WakeupOutcome.failedPermanent(msg);
        }
        return WakeupOutcome.failedTransient(msg);
    }

    public static boolean isNoActionSentinel(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return endsWithSentinel(trimmed, "NO_ACTION") || endsWithSentinel(trimmed, "HEARTBEAT_OK");
    }

    private static boolean endsWithSentinel(String trimmed, String sentinel) {
        if (trimmed.equals(sentinel)) {
            return true;
        }
        if (trimmed.length() > sentinel.length() && trimmed.endsWith(sentinel)) {
            char prev = trimmed.charAt(trimmed.length() - sentinel.length() - 1);
            return Character.isWhitespace(prev) || prev == ':' || prev == '-' || prev == '.';
        }
        return false;
    }

    private static String errorMessageOf(Throwable ex) {
        if (ex == null) {
            return "Unknown wakeup error";
        }
        return (ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage()
                : ex.getClass().getSimpleName();
    }

    private record DeliverySubmission(boolean wakeupSubmitted, CompletableFuture<WakeupOutcome> outcome) {}

    /**
     * Dynamically registers an event listener on this runtime (for example, background subagent
     * abort-cascade monitoring). Close the returned handle to unregister.
     */
    public AutoCloseable addEventListener(BiConsumer<EventContext, AgentEvent> listener) {
        Objects.requireNonNull(listener, "listener");
        dynamicEventListeners.add(listener);
        return () -> dynamicEventListeners.remove(listener);
    }

    /**
     * Dynamically registers an observer notified synchronously right after a new
     * {@link RunControlPlane.Command.Inject} is published via {@link #deliverInject} or
     * {@link #deliverInjectAsync}.
     */
    public AutoCloseable addInjectListener(Consumer<RunControlPlane.Command.Inject> listener) {
        Objects.requireNonNull(listener, "listener");
        injectListeners.add(listener);
        return () -> injectListeners.remove(listener);
    }

    /**
     * Dynamically registers an observer notified whenever a genuine (non-injected) human user turn
     * runs for a session (RFC-019 §5.2).
     */
    public AutoCloseable addHumanTurnListener(Consumer<String> listener) {
        Objects.requireNonNull(listener, "listener");
        humanTurnListeners.add(listener);
        return () -> humanTurnListeners.remove(listener);
    }

    /**
     * Records a genuine human user turn for {@code sessionId}, notifying registered listeners
     * (such as {@code ScheduleDispatcher} to reset its autonomous wakeup counter).
     */
    public void recordHumanUserTurn(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        for (Consumer<String> listener : humanTurnListeners) {
            try {
                listener.accept(sessionId);
            } catch (RuntimeException ex) {
                LOG.warn("Human turn listener threw exception for session '{}': {}",
                        sessionId, ex.getMessage(), ex);
            }
        }
    }

    /**
     * Emits a runtime-level {@link AgentEvent} (such as {@link AgentEvent.BackgroundTaskUpdated}
     * or {@link AgentEvent.ScheduleUpdated}) to all registered runtime event listeners.
     */
    public void emitRuntimeEvent(String sessionId, Principal principal, AgentEvent event) {
        Objects.requireNonNull(event, "event");
        if (!hasEventListeners()) {
            return;
        }
        EventContext ctx = new EventContext(
                sessionId != null ? sessionId : event.sessionId(),
                principal != null ? principal : Principal.anonymous(),
                modelSpec
        );
        notifyEventListeners(ctx, event);
    }

    boolean hasEventListeners() {
        return !eventListeners.isEmpty() || !dynamicEventListeners.isEmpty();
    }

    void notifyEventListeners(EventContext context, AgentEvent event) {
        for (int i = 0, n = eventListeners.size(); i < n; i++) {
            notifySingleRuntimeListener(eventListeners.get(i), context, event);
        }
        for (BiConsumer<EventContext, AgentEvent> listener : dynamicEventListeners) {
            notifySingleRuntimeListener(listener, context, event);
        }
    }

    private void notifySingleRuntimeListener(BiConsumer<EventContext, AgentEvent> listener,
                                             EventContext context,
                                             AgentEvent event) {
        try {
            listener.accept(context, event);
        } catch (RuntimeException ex) {
            LOG.warn("Runtime event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), context.sessionId(), ex.getMessage(), ex);
        }
    }

    private void notifyInjectListeners(RunControlPlane.Command.Inject inject) {
        for (Consumer<RunControlPlane.Command.Inject> listener : injectListeners) {
            try {
                listener.accept(inject);
            } catch (RuntimeException ex) {
                LOG.warn("Inject listener threw exception for session '{}': {}",
                        inject.sessionId(), ex.getMessage(), ex);
            }
        }
    }

    public List<SessionSummary> listSessions(Principal principal) {
        return listSessions(principal, SessionQuery.builder().build());
    }

    public List<SessionSummary> listSessions(Principal principal, SessionQuery query) {
        Principal effective = principal == null ? Principal.anonymous() : principal;
        SessionQuery q = query == null ? SessionQuery.builder().build() : query;
        SessionQuery enforced = switch (sessionAccessPolicy) {
            case UNRESTRICTED -> q;
            case TENANT_ISOLATED -> {
                if (q.tenantId() != null && !q.tenantId().equals(effective.tenantId())) {
                    throw new SessionAccessDeniedException("*", sessionAccessPolicy);
                }
                yield copyQueryWithScope(q, effective.tenantId(), q.principalId());
            }
            case PRINCIPAL_ISOLATED -> {
                if (q.tenantId() != null && !q.tenantId().equals(effective.tenantId())) {
                    throw new SessionAccessDeniedException("*", sessionAccessPolicy);
                }
                if (q.principalId() != null && !q.principalId().equals(effective.id())) {
                    throw new SessionAccessDeniedException("*", sessionAccessPolicy);
                }
                yield copyQueryWithScope(q, effective.tenantId(), effective.id());
            }
        };
        return sessionStore.list(enforced);
    }

    private static SessionQuery copyQueryWithScope(SessionQuery q, String tenantId, String principalId) {
        return SessionQuery.builder()
                .tenantId(tenantId)
                .principalId(principalId)
                .agentId(q.agentId())
                .sessionKey(q.sessionKey())
                .textQuery(q.textQuery())
                .includeForkedChildren(q.includeForkedChildren())
                .limit(q.limit())
                .offset(q.offset())
                .build();
    }

    /**
     * Initiates graceful shutdown for rolling deployments ({@code SIGTERM}):
     * <ol>
     *   <li>Immediately rejects new runs with {@link RuntimeShuttingDownException};</li>
     *   <li>Signals all active runs to stop cleanly at their next step boundary;</li>
     *   <li>Waits up to {@code gracePeriod} for active runs to finish and persist state;</li>
     *   <li>Cooperatively aborts any remaining stragglers and releases all leases owned by this instance.</li>
     * </ol>
     *
     * @return {@code true} if all active runs drained cleanly within {@code gracePeriod}, {@code false} if
     *         stragglers had to be force-aborted.
     */
    public boolean shutdownGracefully(Duration gracePeriod) {
        shuttingDown.set(true);
        List<ActiveRunHandle> snapshot = new ArrayList<>(activeRuns);
        for (ActiveRunHandle handle : snapshot) {
            handle.stopAtNextStepBoundary.set(true);
        }
        Duration effectiveGrace = (gracePeriod == null || gracePeriod.isNegative()) ? Duration.ZERO : gracePeriod;
        long deadlineNanos = System.nanoTime() + effectiveGrace.toNanos();
        boolean allDrained = true;
        for (ActiveRunHandle handle : snapshot) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                if (handle.finishedLatch.getCount() > 0L) {
                    allDrained = false;
                }
                continue;
            }
            try {
                if (!handle.finishedLatch.await(remaining, TimeUnit.NANOSECONDS)) {
                    allDrained = false;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                allDrained = false;
                break;
            }
        }
        if (!allDrained) {
            for (ActiveRunHandle handle : activeRuns) {
                handle.abortController.abort("Runtime shutting down");
            }
            long abortDrainDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            for (ActiveRunHandle handle : snapshot) {
                long remaining = abortDrainDeadline - System.nanoTime();
                if (remaining > 0L) {
                    try {
                        handle.finishedLatch.await(remaining, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        leaseManager.releaseAllForOwner(instanceId);
        return allDrained;
    }

    public boolean isShuttingDown() {
        return shuttingDown.get();
    }

    ActiveRunHandle registerActiveRun(String sessionId, AbortSignal.Controller controller) {
        if (shuttingDown.get()) {
            throw new RuntimeShuttingDownException("AgentRuntime '" + instanceId + "' is shutting down");
        }
        ActiveRunHandle handle = new ActiveRunHandle(sessionId, controller);
        activeRuns.add(handle);
        if (shuttingDown.get()) {
            activeRuns.remove(handle);
            handle.finishedLatch.countDown();
            throw new RuntimeShuttingDownException("AgentRuntime '" + instanceId + "' is shutting down");
        }
        return handle;
    }

    void unregisterActiveRun(ActiveRunHandle handle) {
        if (handle != null) {
            activeRuns.remove(handle);
            handle.finishedLatch.countDown();
        }
    }

    static ScheduledFuture<?> scheduleHeartbeat(Runnable task, long periodMillis) {
        long safePeriod = Math.max(10L, periodMillis);
        AtomicBoolean inFlight = new AtomicBoolean(false);
        return HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
            if (!inFlight.compareAndSet(false, true)) {
                return;
            }
            try {
                HEARTBEAT_EXECUTOR.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        inFlight.set(false);
                    }
                });
            } catch (Throwable ex) {
                inFlight.set(false);
            }
        }, safePeriod, safePeriod, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        shuttingDown.set(true);
        for (ActiveRunHandle handle : activeRuns) {
            handle.stopAtNextStepBoundary.set(true);
            handle.abortController.abort("Runtime closed");
        }
        leaseManager.releaseAllForOwner(instanceId);
        if (ownsToolExecutor) {
            toolExecutor.shutdownNow();
        }
    }

    public String instanceId() { return instanceId; }
    public LlmClient llmClient() { return llmClient; }
    public ModelSpec modelSpec() { return modelSpec; }
    public String systemPrompt() { return systemPrompt; }
    public Function<SessionContext, String> systemPromptSupplier() { return systemPromptSupplier; }
    public Double temperature() { return temperature; }
    public Integer maxOutputTokens() { return maxOutputTokens; }
    public int maxStepsPerTurn() { return maxStepsPerTurn; }
    public ReasoningEffort reasoningEffort() { return reasoningEffort; }
    public CacheRetention cacheRetention() { return cacheRetention; }
    public String cacheKey() { return cacheKey; }
    public Duration toolTimeout() { return toolTimeout; }
    public Duration approvalTimeout() { return approvalTimeout; }
    public int maxTotalTokensPerRun() { return maxTotalTokensPerRun; }
    public Duration maxRunDuration() { return maxRunDuration; }
    public Map<String, AgentTool> tools() { return tools; }
    public List<ToolProvider> toolProviders() { return toolProviders; }
    public List<ServerTool> serverTools() { return serverTools; }
    ResolvedToolCatalog staticToolCatalog() { return staticToolCatalog; }
    public PermissionPolicy permissionPolicy() { return permissionPolicy; }
    public ApprovalDecision.Handler approvalHandler() { return approvalHandler; }
    public SessionStore sessionStore() { return sessionStore; }
    public SessionAccessPolicy sessionAccessPolicy() { return sessionAccessPolicy; }
    public ContextStrategy contextStrategy() { return contextStrategy; }
    public ContextPipeline contextPipeline() {
        return contextStrategy instanceof ContextPipeline cp ? cp : null;
    }
    public List<StepInterceptor> stepInterceptors() { return stepInterceptors; }
    public List<ToolInterceptor> toolInterceptors() { return toolInterceptors; }
    public List<BiConsumer<EventContext, AgentEvent>> eventListeners() { return eventListeners; }
    public ExecutorService toolExecutor() { return toolExecutor; }
    public SessionLeaseManager leaseManager() { return leaseManager; }
    public RunControlPlane controlPlane() { return controlPlane; }
    public Duration leaseTtl() { return leaseTtl; }
    public ConcurrentRunPolicy concurrentRunPolicy() { return concurrentRunPolicy; }
    public Duration interruptGracePeriod() { return interruptGracePeriod; }
    public ApprovalMode approvalMode() { return approvalMode; }
    public PendingApprovalPolicy pendingApprovalPolicy() { return pendingApprovalPolicy; }
    public ModelBindingResolver modelBindingResolver() { return modelBindingResolver; }
    public WakeupRunOptionsResolver wakeupRunOptionsResolver() { return wakeupRunOptionsResolver; }
    public RunOptionsResolver runOptionsResolver() { return effectiveRunOptionsResolver(); }
    public TurnStore turnStore() { return turnStore; }
    public ToolExecutionJournal toolExecutionJournal() { return toolExecutionJournal; }
    public ApprovalStore approvalStore() { return approvalStore; }

    RunOptionsResolver effectiveRunOptionsResolver() {
        if (runOptionsResolver != null) {
            return runOptionsResolver;
        }
        if (wakeupRunOptionsResolver != null) {
            return RunOptionsResolver.fromWakeupResolver(wakeupRunOptionsResolver);
        }
        return null;
    }
    public boolean eagerToolExecution() { return eagerToolExecution; }
    public List<InputGuardrail> inputGuardrails() { return inputGuardrails; }
    public List<OutputStreamGuardrail> outputStreamGuardrails() { return outputStreamGuardrails; }
    public boolean bufferOutputUntilParallelGuardrailsPass() { return bufferOutputUntilParallelGuardrailsPass; }
    public QuotaPolicy quotaPolicy() { return quotaPolicy; }
    public Map<String, AgentProfile> profiles() { return profiles; }
    public Optional<AgentProfile> profile(String id) {
        return id != null ? Optional.ofNullable(profiles.get(id)) : Optional.empty();
    }
    public String defaultProfileId() { return defaultProfileId; }
    public int maxHandoffsPerRun() { return maxHandoffsPerRun; }

    public static final class Builder {
        private String instanceId;
        private LlmClient llmClient;
        private ModelSpec modelSpec;
        private String systemPrompt = "";
        private Function<SessionContext, String> systemPromptSupplier;
        private Double temperature;
        private Integer maxOutputTokens;
        private int maxStepsPerTurn = 32;
        private ReasoningEffort reasoningEffort = ReasoningEffort.NONE;
        private CacheRetention cacheRetention = CacheRetention.SHORT;
        private String cacheKey;
        private Duration toolTimeout = Duration.ofMinutes(2);
        private Duration approvalTimeout;
        private int maxTotalTokensPerRun = 0;
        private Duration maxRunDuration;
        private final Map<String, AgentTool> tools = new LinkedHashMap<>();
        private final List<ToolProvider> toolProviders = new ArrayList<>();
        private final List<ServerTool> serverTools = new ArrayList<>();
        private PermissionPolicy permissionPolicy;
        private ApprovalDecision.Handler approvalHandler;
        private SessionStore sessionStore;
        private SessionAccessPolicy sessionAccessPolicy = SessionAccessPolicy.TENANT_ISOLATED;
        private ContextStrategy contextStrategy;
        private final List<StepInterceptor> stepInterceptors = new ArrayList<>();
        private final List<ToolInterceptor> toolInterceptors = new ArrayList<>();
        private final List<BiConsumer<EventContext, AgentEvent>> eventListeners = new ArrayList<>();
        private ExecutorService toolExecutor;
        private SessionLeaseManager leaseManager;
        private RunControlPlane controlPlane;
        private Duration leaseTtl = Duration.ofSeconds(30);
        private ConcurrentRunPolicy concurrentRunPolicy = ConcurrentRunPolicy.REJECT;
        private Duration interruptGracePeriod = Duration.ofSeconds(5);
        private ApprovalMode approvalMode = ApprovalMode.BLOCKING;
        private PendingApprovalPolicy pendingApprovalPolicy = PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE;
        private ModelBindingResolver modelBindingResolver;
        private WakeupRunOptionsResolver wakeupRunOptionsResolver;
        private RunOptionsResolver runOptionsResolver;
        private TurnStore turnStore;
        private ToolExecutionJournal toolExecutionJournal;
        private ApprovalStore approvalStore;
        private boolean eagerToolExecution = false;
        private final List<InputGuardrail> inputGuardrails = new ArrayList<>();
        private final List<OutputStreamGuardrail> outputStreamGuardrails = new ArrayList<>();
        private boolean bufferOutputUntilParallelGuardrailsPass = true;
        private QuotaPolicy quotaPolicy;
        private final Map<String, AgentProfile> profiles = new LinkedHashMap<>();
        private String defaultProfileId;
        private int maxHandoffsPerRun = 5;

        public Builder instanceId(String instanceId) {
            this.instanceId = instanceId;
            return this;
        }

        public Builder llmClient(LlmClient llmClient) {
            this.llmClient = llmClient;
            return this;
        }

        public Builder provider(LlmProvider provider) {
            this.llmClient = LlmClient.of(provider);
            return this;
        }

        public Builder model(ModelSpec modelSpec) {
            this.modelSpec = modelSpec;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder systemPromptSupplier(Function<SessionContext, String> systemPromptSupplier) {
            this.systemPromptSupplier = systemPromptSupplier;
            return this;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder maxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
            return this;
        }

        public Builder maxStepsPerTurn(int maxStepsPerTurn) {
            if (maxStepsPerTurn <= 0) {
                throw new IllegalArgumentException("maxStepsPerTurn must be positive");
            }
            this.maxStepsPerTurn = maxStepsPerTurn;
            return this;
        }

        public Builder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort != null ? reasoningEffort : ReasoningEffort.NONE;
            return this;
        }

        public Builder cacheRetention(CacheRetention cacheRetention) {
            this.cacheRetention = cacheRetention != null ? cacheRetention : CacheRetention.SHORT;
            return this;
        }

        public Builder cacheKey(String cacheKey) {
            this.cacheKey = cacheKey;
            return this;
        }

        public Builder toolTimeout(Duration toolTimeout) {
            this.toolTimeout = toolTimeout;
            return this;
        }

        /**
         * Configures the maximum time to wait for a pending HITL approval handler decision.
         * Defaults to {@code null}, which waits indefinitely until the handler resolves or the
         * run is aborted; host applications may configure a finite timeout suitable for their UX
         * or transport.
         */
        public Builder approvalTimeout(Duration approvalTimeout) {
            this.approvalTimeout = approvalTimeout;
            return this;
        }

        public Builder maxTotalTokensPerRun(int maxTotalTokensPerRun) {
            if (maxTotalTokensPerRun < 0) {
                throw new IllegalArgumentException("maxTotalTokensPerRun must be >= 0");
            }
            this.maxTotalTokensPerRun = maxTotalTokensPerRun;
            return this;
        }

        public Builder maxRunDuration(Duration maxRunDuration) {
            this.maxRunDuration = maxRunDuration;
            return this;
        }

        public Builder tool(AgentTool tool) {
            Objects.requireNonNull(tool, "tool");
            this.tools.put(tool.spec().name(), tool);
            return this;
        }

        public Builder tools(AgentTool... tools) {
            if (tools != null) {
                for (AgentTool tool : tools) {
                    tool(tool);
                }
            }
            return this;
        }

        public Builder tools(Collection<? extends AgentTool> tools) {
            if (tools != null) {
                for (AgentTool tool : tools) {
                    tool(tool);
                }
            }
            return this;
        }

        public Builder toolsFrom(Object... beans) {
            for (AgentTool tool : AnnotatedToolScanner.scan(beans)) {
                tool(tool);
            }
            return this;
        }

        public Builder removeTool(String toolName) {
            if (toolName != null) {
                this.tools.remove(toolName);
            }
            return this;
        }

        public Builder clearTools() {
            this.tools.clear();
            return this;
        }

        public Builder toolProvider(ToolProvider provider) {
            this.toolProviders.add(Objects.requireNonNull(provider, "provider"));
            return this;
        }

        public Builder toolProviders(Collection<? extends ToolProvider> providers) {
            if (providers != null) {
                for (ToolProvider provider : providers) {
                    toolProvider(provider);
                }
            }
            return this;
        }

        public Builder clearToolProviders() {
            this.toolProviders.clear();
            return this;
        }

        public Builder serverTool(ServerTool serverTool) {
            this.serverTools.add(Objects.requireNonNull(serverTool, "serverTool"));
            return this;
        }

        public Builder serverTools(ServerTool... serverTools) {
            if (serverTools != null) {
                for (ServerTool serverTool : serverTools) {
                    serverTool(serverTool);
                }
            }
            return this;
        }

        public Builder serverTools(Collection<? extends ServerTool> serverTools) {
            if (serverTools != null) {
                for (ServerTool serverTool : serverTools) {
                    serverTool(serverTool);
                }
            }
            return this;
        }

        public Builder clearServerTools() {
            this.serverTools.clear();
            return this;
        }

        public Builder permissionPolicy(PermissionPolicy permissionPolicy) {
            this.permissionPolicy = permissionPolicy;
            return this;
        }

        public Builder approvalHandler(ApprovalDecision.Handler approvalHandler) {
            this.approvalHandler = approvalHandler;
            return this;
        }

        public Builder sessionStore(SessionStore sessionStore) {
            this.sessionStore = sessionStore;
            return this;
        }

        public Builder sessionAccessPolicy(SessionAccessPolicy sessionAccessPolicy) {
            this.sessionAccessPolicy = sessionAccessPolicy != null
                    ? sessionAccessPolicy
                    : SessionAccessPolicy.TENANT_ISOLATED;
            return this;
        }

        public Builder contextStrategy(ContextStrategy contextStrategy) {
            this.contextStrategy = contextStrategy;
            return this;
        }

        public Builder contextPipeline(ContextPipeline contextPipeline) {
            return contextStrategy(contextPipeline);
        }

        public Builder stepInterceptor(StepInterceptor interceptor) {
            this.stepInterceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        public Builder toolInterceptor(ToolInterceptor interceptor) {
            this.toolInterceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        public Builder eventListener(Consumer<AgentEvent> listener) {
            Objects.requireNonNull(listener, "listener");
            this.eventListeners.add((ignoredCtx, event) -> listener.accept(event));
            return this;
        }

        public Builder eventListener(BiConsumer<EventContext, AgentEvent> listener) {
            this.eventListeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        /**
         * Supplies an externally managed {@link ExecutorService} for tool execution and timeouts.
         * Externally supplied executors are not shut down by {@link AgentRuntime#close()}.
         */
        public Builder toolExecutor(ExecutorService toolExecutor) {
            this.toolExecutor = toolExecutor;
            return this;
        }

        public Builder leaseManager(SessionLeaseManager leaseManager) {
            this.leaseManager = leaseManager;
            return this;
        }

        public Builder controlPlane(RunControlPlane controlPlane) {
            this.controlPlane = controlPlane;
            return this;
        }

        public Builder leaseTtl(Duration leaseTtl) {
            if (leaseTtl != null && (leaseTtl.isZero() || leaseTtl.isNegative())) {
                throw new IllegalArgumentException("leaseTtl must be positive: " + leaseTtl);
            }
            this.leaseTtl = leaseTtl;
            return this;
        }

        public Builder concurrentRunPolicy(ConcurrentRunPolicy concurrentRunPolicy) {
            this.concurrentRunPolicy = concurrentRunPolicy != null
                    ? concurrentRunPolicy
                    : ConcurrentRunPolicy.REJECT;
            return this;
        }

        public Builder interruptGracePeriod(Duration interruptGracePeriod) {
            if (interruptGracePeriod != null && interruptGracePeriod.isNegative()) {
                throw new IllegalArgumentException("interruptGracePeriod must not be negative: " + interruptGracePeriod);
            }
            this.interruptGracePeriod = interruptGracePeriod;
            return this;
        }

        public Builder approvalMode(ApprovalMode approvalMode) {
            this.approvalMode = approvalMode != null ? approvalMode : ApprovalMode.BLOCKING;
            return this;
        }

        public Builder pendingApprovalPolicy(PendingApprovalPolicy pendingApprovalPolicy) {
            this.pendingApprovalPolicy = pendingApprovalPolicy != null
                    ? pendingApprovalPolicy
                    : PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE;
            return this;
        }

        public Builder modelBindingResolver(ModelBindingResolver modelBindingResolver) {
            this.modelBindingResolver = modelBindingResolver;
            return this;
        }

        public Builder wakeupRunOptionsResolver(WakeupRunOptionsResolver wakeupRunOptionsResolver) {
            this.wakeupRunOptionsResolver = wakeupRunOptionsResolver;
            return this;
        }

        public Builder runOptionsResolver(RunOptionsResolver runOptionsResolver) {
            this.runOptionsResolver = runOptionsResolver;
            return this;
        }

        public Builder turnStore(TurnStore turnStore) {
            this.turnStore = turnStore;
            return this;
        }

        public Builder toolExecutionJournal(ToolExecutionJournal toolExecutionJournal) {
            this.toolExecutionJournal = toolExecutionJournal;
            return this;
        }

        public Builder approvalStore(ApprovalStore approvalStore) {
            this.approvalStore = approvalStore;
            return this;
        }

        /**
         * Opt-in toggle (default {@code false}) enabling streaming eager execution of
         * {@link dev.openhusky.core.tool.ToolExecutionMode#PARALLEL_SAFE} tools whose effective
         * permission decision is {@link PermissionPolicy.Decision#ALLOW} as soon as
         * {@link dev.openhusky.ai.model.StreamEvent.ToolCallEnd} arrives mid-stream.
         */
        public Builder eagerToolExecution(boolean eagerToolExecution) {
            this.eagerToolExecution = eagerToolExecution;
            return this;
        }

        public Builder inputGuardrail(InputGuardrail guardrail) {
            this.inputGuardrails.add(Objects.requireNonNull(guardrail, "guardrail"));
            return this;
        }

        public Builder inputGuardrails(Collection<? extends InputGuardrail> guardrails) {
            if (guardrails != null) {
                for (InputGuardrail guardrail : guardrails) {
                    inputGuardrail(guardrail);
                }
            }
            return this;
        }

        public Builder clearInputGuardrails() {
            this.inputGuardrails.clear();
            return this;
        }

        public Builder outputStreamGuardrail(OutputStreamGuardrail guardrail) {
            this.outputStreamGuardrails.add(Objects.requireNonNull(guardrail, "guardrail"));
            return this;
        }

        public Builder outputStreamGuardrails(Collection<? extends OutputStreamGuardrail> guardrails) {
            if (guardrails != null) {
                for (OutputStreamGuardrail guardrail : guardrails) {
                    outputStreamGuardrail(guardrail);
                }
            }
            return this;
        }

        public Builder clearOutputStreamGuardrails() {
            this.outputStreamGuardrails.clear();
            return this;
        }

        /**
         * Controls whether streaming output deltas are buffered until all {@code PARALLEL_TRIPWIRE}
         * input guardrails finish passing. Defaults to {@code true} (zero-leak default).
         */
        public Builder bufferOutputUntilParallelGuardrailsPass(boolean enabled) {
            this.bufferOutputUntilParallelGuardrailsPass = enabled;
            return this;
        }

        /**
         * Configures a cross-run tenant {@link QuotaPolicy}. Defaults to {@code null} (unlimited,
         * zero overhead).
         */
        public Builder quotaPolicy(QuotaPolicy quotaPolicy) {
            this.quotaPolicy = quotaPolicy;
            return this;
        }

        public Builder profile(AgentProfile profile) {
            Objects.requireNonNull(profile, "profile");
            if (this.profiles.containsKey(profile.id())) {
                throw new IllegalArgumentException("Duplicate AgentProfile id: " + profile.id());
            }
            this.profiles.put(profile.id(), profile);
            return this;
        }

        public Builder profiles(Collection<AgentProfile> profiles) {
            if (profiles != null) {
                for (AgentProfile profile : profiles) {
                    profile(profile);
                }
            }
            return this;
        }

        public Builder defaultProfileId(String profileId) {
            this.defaultProfileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
            return this;
        }

        public Builder clearProfiles() {
            this.profiles.clear();
            return this;
        }

        public Builder maxHandoffsPerRun(int maxHandoffsPerRun) {
            if (maxHandoffsPerRun <= 0) {
                throw new IllegalArgumentException("maxHandoffsPerRun must be positive: " + maxHandoffsPerRun);
            }
            this.maxHandoffsPerRun = maxHandoffsPerRun;
            return this;
        }

        public AgentRuntime build() {
            return new AgentRuntime(this);
        }
    }
}
