package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Immutable, thread-safe Agent Runtime configuration with managed tool-executor lifecycle.
 * Create once per agent profile, open lightweight {@link AgentSession} instances per conversation,
 * and call {@link #close()} when disposing the runtime to reclaim any owned background tool executor.
 */
public final class AgentRuntime implements AutoCloseable {

    private static final ScheduledThreadPoolExecutor HEARTBEAT_SCHEDULER = createHeartbeatScheduler();
    private static final ExecutorService HEARTBEAT_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-lease-hb-");

    private static ScheduledThreadPoolExecutor createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(
                1, HuskyExecutors.newThreadFactory("openhusky-lease-timer-", 0));
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    public record SessionContext(
            String sessionId,
            Principal principal,
            ModelSpec model,
            Map<String, Map<String, Object>> state
    ) {}

    private final DefinitionDraft definition;
    private final String instanceId;
    private final LlmClient llmClient;
    private final Duration approvalTimeout;
    private final ResolvedToolCatalog staticToolCatalog;
    private final ResolvedToolCatalog staticToolCatalogNoInteractions;
    private final InteractionConfig interactionConfig;
    private final ApprovalDecision.Handler approvalHandler;
    private final SessionStore sessionStore;
    private final SessionAccessPolicy sessionAccessPolicy;
    private final List<StepInterceptor> stepInterceptors;
    private final List<ToolInterceptor> toolInterceptors;
    private final List<ToolArgumentPolicyObserver> argumentPolicyObservers;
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
    private final boolean bundledRuntimeInfra;
    private final boolean bundledDurableInfra;
    private final TurnStore turnStore;
    private final ToolExecutionJournal toolExecutionJournal;
    private final ApprovalStore approvalStore;
    private final boolean eagerToolExecution;
    private final QuotaPolicy quotaPolicy;
    private final RuntimeEvents events;
    private final RunRegistry runs;
    private final WakeupDispatcher wakeups;

    AgentRuntime(Builder builder, Supplier<ExecutorService> defaultToolExecutor) {
        this.definition = builder.draft.snapshot();
        validateProfileBindings(builder.modelBindingResolver);
        this.interactionConfig = builder.interactionConfig != null
                ? builder.interactionConfig
                : InteractionConfig.disabled();
        validateInteractionConfigBindings();
        this.staticToolCatalog = ResolvedToolCatalog.staticOnly(definition.tools);
        this.staticToolCatalogNoInteractions = ResolvedToolCatalog.withoutInteractions(this.staticToolCatalog);
        this.instanceId = (builder.instanceId != null && !builder.instanceId.isBlank())
                ? builder.instanceId
                : UUID.randomUUID().toString();
        this.llmClient = builder.llmClient;
        this.approvalTimeout = builder.approvalTimeout;
        this.approvalHandler = builder.approvalHandler;
        SessionStore sessions = builder.sessionStore.get("sessionStore");
        this.sessionStore = sessions != null ? sessions : new InMemorySessionStore();
        this.sessionAccessPolicy = builder.sessionAccessPolicy != null
                ? builder.sessionAccessPolicy
                : SessionAccessPolicy.TENANT_ISOLATED;
        this.stepInterceptors = List.copyOf(builder.stepInterceptors);
        this.toolInterceptors = List.copyOf(builder.toolInterceptors);
        this.argumentPolicyObservers = List.copyOf(builder.argumentPolicyObservers);
        this.events = new RuntimeEvents(builder.eventListeners, definition.modelSpec);
        SessionLeaseManager configuredLeases = builder.leaseManager.get("leaseManager");
        if (configuredLeases != null) {
            this.leaseManager = configuredLeases;
            this.explicitLeaseManager = true;
        } else {
            this.leaseManager = SessionExecutionCoordinator.defaultLeaseManager(this.sessionStore);
            this.explicitLeaseManager = false;
        }
        RunControlPlane configuredControl = builder.controlPlane.get("controlPlane");
        if (configuredControl != null) {
            this.controlPlane = configuredControl;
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
        this.bundledRuntimeInfra = builder.sessionStore.bundleSet;
        this.bundledDurableInfra = builder.turnStore.bundleSet;
        this.turnStore = builder.turnStore.get("turnStore");
        this.toolExecutionJournal = builder.toolExecutionJournal.get("toolExecutionJournal");
        this.approvalStore = builder.approvalStore.get("approvalStore");
        this.eagerToolExecution = builder.eagerToolExecution;
        this.quotaPolicy = builder.quotaPolicy;
        this.runs = new RunRegistry(instanceId, leaseManager);
        this.wakeups = new WakeupDispatcher(this, events);
        this.ownsToolExecutor = builder.toolExecutor == null;
        this.toolExecutor = ownsToolExecutor ? defaultToolExecutor.get() : builder.toolExecutor;
    }

    private void validateInteractionConfigBindings() {
        if (!interactionConfig.enabled()) {
            return;
        }
        boolean hasExternalTool = false;
        for (AgentTool tool : definition.tools.values()) {
            if (tool instanceof InteractionTool it && it.kind() == InteractionKind.EXTERNAL) {
                hasExternalTool = true;
                validateExternalBinding(it);
            }
        }
        for (AgentProfile profile : definition.profiles.values()) {
            for (AgentTool tool : profile.tools().values()) {
                if (tool instanceof InteractionTool it && it.kind() == InteractionKind.EXTERNAL) {
                    hasExternalTool = true;
                    validateExternalBinding(it);
                }
            }
        }
        if ((hasExternalTool || !interactionConfig.adapters().isEmpty())
                && !interactionConfig.hasExplicitCallbackPolicy()) {
            throw new IllegalStateException(
                    "InteractionConfig enables external interaction tools/adapters without an explicit callbackPolicy");
        }
    }

    private void validateExternalBinding(InteractionTool tool) {
        String adapterId = tool.adapterId().trim();
        if (interactionConfig.adapter(adapterId) == null) {
            throw new IllegalStateException(
                    "EXTERNAL InteractionTool '" + tool.spec().name()
                            + "' requires adapter '" + adapterId
                            + "' to be registered in InteractionConfig");
        }
    }

    private void validateProfileBindings(ModelBindingResolver resolver) {
        ModelSpec runtimeModel = definition.modelSpec;
        for (AgentProfile profile : definition.profiles.values()) {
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

    public static Builder builder(AgentDefinition definition) {
        return new Builder(Objects.requireNonNull(definition, "definition").copyDraft());
    }

    /** Copies this configuration, preserving identity constraints on bundled components. */
    public Builder toBuilder() {
        Builder builder = new Builder(definition.copy())
                .llmClient(llmClient)
                .approvalTimeout(approvalTimeout)
                .approvalHandler(approvalHandler)
                .sessionAccessPolicy(sessionAccessPolicy)
                .leaseTtl(leaseTtl)
                .concurrentRunPolicy(concurrentRunPolicy)
                .interruptGracePeriod(interruptGracePeriod)
                .approvalMode(approvalMode)
                .pendingApprovalPolicy(pendingApprovalPolicy)
                .modelBindingResolver(modelBindingResolver)
                .wakeupRunOptionsResolver(wakeupRunOptionsResolver)
                .runOptionsResolver(runOptionsResolver)
                .eagerToolExecution(eagerToolExecution)
                .quotaPolicy(quotaPolicy);
        builder.sessionStore.restore(sessionStore, bundledRuntimeInfra);
        if (approvalStore != null) {
            builder.approvalStore.restore(approvalStore, bundledRuntimeInfra);
        }
        if (turnStore != null) {
            builder.turnStore.restore(turnStore, bundledDurableInfra);
        }
        if (toolExecutionJournal != null) {
            builder.toolExecutionJournal.restore(toolExecutionJournal, bundledDurableInfra);
        }
        if (explicitLeaseManager) {
            builder.leaseManager.restore(leaseManager, bundledRuntimeInfra);
        }
        if (explicitControlPlane) {
            builder.controlPlane.restore(controlPlane, bundledRuntimeInfra);
        }
        if (!ownsToolExecutor) {
            builder.toolExecutor(toolExecutor);
        }
        stepInterceptors.forEach(builder::stepInterceptor);
        toolInterceptors.forEach(builder::toolInterceptor);
        argumentPolicyObservers.forEach(builder::argumentPolicyObserver);
        eventListeners().forEach(builder::eventListener);
        return builder;
    }

    public AgentSession openSession() {
        return openSession(UUID.randomUUID().toString(), Principal.anonymous());
    }

    public AgentSession openSession(String sessionId, Principal principal) {
        return new AgentSession(this, sessionId, principal);
    }

    /**
     * Creates a bridge for durable orchestrators that claim work, maintain leases and commit results.
     * Applications should normally use
     * {@link dev.openhusky.core.durable.DurableTurnRuntime}.
     *
     * @see DurableExecutionBridge#forRuntime(AgentRuntime)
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
        return wakeups.submitInject(sessionId, principal, inject, wakeOnIdle).wakeupSubmitted();
    }

    /**
     * Publishes a non-destructive {@link RunControlPlane.Command.Inject} command idempotently and
     * returns a {@link CompletableFuture} resolving to a structured {@link WakeupOutcome} (RFC-019 §5.1).
     *
     * <p>Pre-flight checks prevent resurrecting deleted sessions ({@link WakeupOutcome.Status#SKIPPED_SESSION_DELETED}),
     * skip duplicate {@code commandId}s ({@link WakeupOutcome.Status#DUPLICATE_IGNORED}), preserve HITL
     * approval checkpoints ({@link WakeupOutcome.Status#DEFERRED_SUSPENDED_HITL}), and classify permanent
     * vs transient idle-wakeup errors.</p>
     *
     * <p>Shutdown rejects new wakeups but permits queue-only delivery ({@code wakeOnIdle == false}).
     * Successful queue-only delivery also returns {@link WakeupOutcome.Status#DELIVERED_TO_ACTIVE}.</p>
     */
    public CompletableFuture<WakeupOutcome> deliverInjectAsync(String sessionId,
                                                               Principal principal,
                                                               RunControlPlane.Command.Inject inject,
                                                               boolean wakeOnIdle) {
        return wakeups.submitInject(sessionId, principal, inject, wakeOnIdle).outcome();
    }

    /**
     * Recognizes a standalone trailing {@code NO_ACTION} or {@code HEARTBEAT_OK} marker.
     * See {@link WakeupOutcome#suppressedNoAction()} for the actual wakeup outcome.
     */
    public static boolean isNoActionSentinel(String text) {
        return WakeupDispatcher.isNoActionSentinel(text);
    }

    /**
     * Registers a listener after the build-time listeners, in registration order. Close the handle
     * to unsubscribe. A listener throwing {@link RuntimeException} does not prevent later notifications.
     */
    public AutoCloseable addEventListener(BiConsumer<EventContext, AgentEvent> listener) {
        return events.addEventListener(listener);
    }

    /**
     * Dynamically registers an observer notified synchronously right after a new
     * {@link RunControlPlane.Command.Inject} is published via {@link #deliverInject} or
     * {@link #deliverInjectAsync}.
     */
    public AutoCloseable addInjectListener(Consumer<RunControlPlane.Command.Inject> listener) {
        return events.addInjectListener(listener);
    }

    /**
     * Dynamically registers an observer notified whenever a genuine (non-injected) human user turn
     * runs for a session (RFC-019 §5.2).
     */
    public AutoCloseable addHumanTurnListener(Consumer<String> listener) {
        return events.addHumanTurnListener(listener);
    }

    /**
     * Synchronously notifies schedulers of human input so they can reset autonomous wakeup counts.
     * Sessions already do this. External hosts should report each unreported human turn once and
     * exclude injected messages. This call does not write session history.
     */
    public void recordHumanUserTurn(String sessionId) {
        events.recordHumanUserTurn(sessionId);
    }

    /**
     * Publishes background or schedule events synchronously to runtime listeners only. Session and
     * run subscribers are excluded. Defaults to the event session ID and an anonymous principal.
     */
    public void emitRuntimeEvent(String sessionId, Principal principal, AgentEvent event) {
        events.emitRuntimeEvent(sessionId, principal, event);
    }

    boolean hasEventListeners() {
        return events.hasEventListeners();
    }

    void notifyEventListeners(EventContext context, AgentEvent event) {
        events.notifyEventListeners(context, event);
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
        return runs.shutdownGracefully(gracePeriod);
    }

    public boolean isShuttingDown() {
        return runs.isShuttingDown();
    }

    RunRegistry runRegistry() {
        return runs;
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

    /** Aborts active runs, releases leases and closes the owned executor. Use {@link #shutdownGracefully} to drain first. */
    @Override
    public void close() {
        try {
            runs.close();
        } finally {
            if (ownsToolExecutor) {
                toolExecutor.shutdownNow();
            }
        }
    }

    /** Returns the optional logical agent ID. It does not govern leases or access control. */
    public String agentId() { return definition.id; }
    public String instanceId() { return instanceId; }
    public LlmClient llmClient() { return llmClient; }
    public ModelSpec modelSpec() { return definition.modelSpec; }
    public String systemPrompt() { return definition.systemPrompt; }
    public Function<SessionContext, String> systemPromptSupplier() { return definition.systemPromptSupplier; }
    public Double temperature() { return definition.temperature; }
    public Integer maxOutputTokens() { return definition.maxOutputTokens; }
    public int maxStepsPerTurn() { return definition.maxStepsPerTurn; }
    public ReasoningEffort reasoningEffort() { return definition.reasoningEffort; }
    public CacheRetention cacheRetention() { return definition.cacheRetention; }
    public String cacheKey() { return definition.cacheKey; }
    public Duration toolTimeout() { return definition.toolTimeout; }
    public Duration approvalTimeout() { return approvalTimeout; }
    public int maxTotalTokensPerRun() { return definition.maxTotalTokensPerRun; }
    public Duration maxRunDuration() { return definition.maxRunDuration; }
    public Map<String, AgentTool> tools() { return definition.tools; }
    public List<ToolProvider> toolProviders() { return definition.toolProviders; }
    public List<ServerTool> serverTools() { return definition.serverTools; }
    ResolvedToolCatalog staticToolCatalog() { return staticToolCatalog; }
    ResolvedToolCatalog staticToolCatalog(boolean allowInteractions) {
        return allowInteractions ? staticToolCatalog : staticToolCatalogNoInteractions;
    }
    public InteractionConfig interactionConfig() { return interactionConfig; }
    public PermissionPolicy permissionPolicy() { return definition.permissionPolicy; }
    public ApprovalDecision.Handler approvalHandler() { return approvalHandler; }
    public SessionStore sessionStore() { return sessionStore; }
    public SessionAccessPolicy sessionAccessPolicy() { return sessionAccessPolicy; }
    public ContextStrategy contextStrategy() { return definition.contextStrategy; }

    /** Returns the pipeline or {@code null} for custom strategies. Prefer {@link #contextStrategy()}. */
    public ContextPipeline contextPipeline() {
        return definition.contextStrategy instanceof ContextPipeline cp ? cp : null;
    }
    public List<StepInterceptor> stepInterceptors() { return stepInterceptors; }
    public List<ToolInterceptor> toolInterceptors() { return toolInterceptors; }
    public List<ToolArgumentPolicyObserver> argumentPolicyObservers() { return argumentPolicyObservers; }

    void observeArgumentPolicy(PermissionPolicy.Decision decision,
                               ToolArgumentPolicyObserver.Stage stage,
                               ToolArgumentPolicyObserver.Reason reason,
                               String ruleId,
                               long durationNanos) {
        if (argumentPolicyObservers.isEmpty()) {
            return;
        }
        ToolArgumentPolicyObserver.Observation obs = new ToolArgumentPolicyObserver.Observation(
                decision, stage, reason, ruleId, Math.max(0L, durationNanos));
        for (ToolArgumentPolicyObserver observer : argumentPolicyObservers) {
            try {
                observer.onDecision(obs);
            } catch (RuntimeException ignored) {
                // Telemetry failures never disrupt policy enforcement.
            }
        }
    }

    /** Returns the immutable build-time listeners copied by {@link #toBuilder()}. */
    public List<BiConsumer<EventContext, AgentEvent>> eventListeners() { return events.staticListeners(); }
    public ExecutorService toolExecutor() { return toolExecutor; }
    public SessionLeaseManager leaseManager() { return leaseManager; }
    public RunControlPlane controlPlane() { return controlPlane; }
    public Duration leaseTtl() { return leaseTtl; }
    public ConcurrentRunPolicy concurrentRunPolicy() { return concurrentRunPolicy; }
    public Duration interruptGracePeriod() { return interruptGracePeriod; }
    public ApprovalMode approvalMode() { return approvalMode; }
    public PendingApprovalPolicy pendingApprovalPolicy() { return pendingApprovalPolicy; }
    public ModelBindingResolver modelBindingResolver() { return modelBindingResolver; }

    /** Returns the explicitly configured legacy resolver. See {@link #runOptionsResolver()} for the effective one. */
    public WakeupRunOptionsResolver wakeupRunOptionsResolver() { return wakeupRunOptionsResolver; }

    /**
     * Returns the unified resolver, adapting a legacy resolver via {@link RunOptionsResolver#fromWakeupResolver}
     * when needed. Returns {@code null} if neither is configured.
     */
    public RunOptionsResolver runOptionsResolver() {
        if (runOptionsResolver != null) {
            return runOptionsResolver;
        }
        if (wakeupRunOptionsResolver != null) {
            return RunOptionsResolver.fromWakeupResolver(wakeupRunOptionsResolver);
        }
        return null;
    }

    public TurnStore turnStore() { return turnStore; }
    public ToolExecutionJournal toolExecutionJournal() { return toolExecutionJournal; }
    public ApprovalStore approvalStore() { return approvalStore; }
    public boolean eagerToolExecution() { return eagerToolExecution; }
    public List<InputGuardrail> inputGuardrails() { return definition.inputGuardrails; }
    public List<OutputStreamGuardrail> outputStreamGuardrails() { return definition.outputStreamGuardrails; }
    public boolean bufferOutputUntilParallelGuardrailsPass() { return definition.bufferOutputUntilParallelGuardrailsPass; }
    public QuotaPolicy quotaPolicy() { return quotaPolicy; }
    public Map<String, AgentProfile> profiles() { return definition.profiles; }
    public Optional<AgentProfile> profile(String id) {
        return id != null ? Optional.ofNullable(definition.profiles.get(id)) : Optional.empty();
    }
    public String defaultProfileId() { return definition.defaultProfileId; }
    public int maxHandoffsPerRun() { return definition.maxHandoffsPerRun; }
    public ToolDiscoveryConfig toolDiscovery() { return definition.toolDiscovery; }

    public static final class Builder {
        private final DefinitionDraft draft;
        private String instanceId;
        private LlmClient llmClient;
        private Duration approvalTimeout;
        private ApprovalDecision.Handler approvalHandler;
        private final Binding<SessionStore> sessionStore = new Binding<>();
        private SessionAccessPolicy sessionAccessPolicy = SessionAccessPolicy.TENANT_ISOLATED;
        private final List<StepInterceptor> stepInterceptors = new ArrayList<>();
        private final List<ToolInterceptor> toolInterceptors = new ArrayList<>();
        private final List<ToolArgumentPolicyObserver> argumentPolicyObservers = new ArrayList<>();
        private final List<BiConsumer<EventContext, AgentEvent>> eventListeners = new ArrayList<>();
        private ExecutorService toolExecutor;
        private final Binding<SessionLeaseManager> leaseManager = new Binding<>();
        private final Binding<RunControlPlane> controlPlane = new Binding<>();
        private Duration leaseTtl = Duration.ofSeconds(30);
        private ConcurrentRunPolicy concurrentRunPolicy = ConcurrentRunPolicy.REJECT;
        private Duration interruptGracePeriod = Duration.ofSeconds(5);
        private ApprovalMode approvalMode = ApprovalMode.BLOCKING;
        private PendingApprovalPolicy pendingApprovalPolicy = PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE;
        private ModelBindingResolver modelBindingResolver;
        private WakeupRunOptionsResolver wakeupRunOptionsResolver;
        private RunOptionsResolver runOptionsResolver;
        private final Binding<TurnStore> turnStore = new Binding<>();
        private final Binding<ToolExecutionJournal> toolExecutionJournal = new Binding<>();
        private final Binding<ApprovalStore> approvalStore = new Binding<>();
        private boolean eagerToolExecution = false;
        private QuotaPolicy quotaPolicy;
        private InteractionConfig interactionConfig;

        public Builder() {
            this(new DefinitionDraft());
        }

        private Builder(DefinitionDraft draft) {
            this.draft = draft;
        }

        /** Sets the logical agent ID, limited to 128 characters after trimming. */
        public Builder agentId(String agentId) {
            draft.agentId(agentId);
            return this;
        }

        /** Returns the current logical agent ID for instrumentation during assembly. */
        public String agentId() { return draft.id; }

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
            draft.modelSpec = modelSpec;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            draft.systemPrompt(systemPrompt);
            return this;
        }

        public Builder systemPromptSupplier(Function<SessionContext, String> systemPromptSupplier) {
            draft.systemPromptSupplier = systemPromptSupplier;
            return this;
        }

        public Builder temperature(Double temperature) {
            draft.temperature = temperature;
            return this;
        }

        public Builder maxOutputTokens(Integer maxOutputTokens) {
            draft.maxOutputTokens = maxOutputTokens;
            return this;
        }

        public Builder maxStepsPerTurn(int maxStepsPerTurn) {
            draft.maxStepsPerTurn(maxStepsPerTurn);
            return this;
        }

        public Builder reasoningEffort(ReasoningEffort reasoningEffort) {
            draft.reasoningEffort(reasoningEffort);
            return this;
        }

        public Builder cacheRetention(CacheRetention cacheRetention) {
            draft.cacheRetention(cacheRetention);
            return this;
        }

        public Builder cacheKey(String cacheKey) {
            draft.cacheKey = cacheKey;
            return this;
        }

        public Builder toolTimeout(Duration toolTimeout) {
            draft.toolTimeout = toolTimeout;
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
            draft.maxTotalTokensPerRun(maxTotalTokensPerRun);
            return this;
        }

        public Builder maxRunDuration(Duration maxRunDuration) {
            draft.maxRunDuration = maxRunDuration;
            return this;
        }

        public Builder tool(AgentTool tool) {
            draft.tool(tool);
            return this;
        }

        public Builder tools(AgentTool... tools) {
            draft.tools(tools);
            return this;
        }

        public Builder tools(Collection<? extends AgentTool> tools) {
            draft.tools(tools);
            return this;
        }

        public Builder toolsFrom(Object... beans) {
            draft.toolsFrom(beans);
            return this;
        }

        public Builder removeTool(String toolName) {
            draft.removeTool(toolName);
            return this;
        }

        public Builder clearTools() {
            draft.tools.clear();
            return this;
        }

        public Builder toolProvider(ToolProvider provider) {
            draft.toolProvider(provider);
            return this;
        }

        public Builder toolProviders(Collection<? extends ToolProvider> providers) {
            draft.toolProviders(providers);
            return this;
        }

        public Builder clearToolProviders() {
            draft.toolProviders.clear();
            return this;
        }

        /** Filters current root tools and applies the same predicate whenever their providers resolve. */
        public Builder filterTools(Predicate<String> keep) {
            draft.filterTools(keep);
            return this;
        }

        public Builder serverTool(ServerTool serverTool) {
            draft.serverTool(serverTool);
            return this;
        }

        public Builder serverTools(ServerTool... serverTools) {
            draft.serverTools(serverTools);
            return this;
        }

        public Builder serverTools(Collection<? extends ServerTool> serverTools) {
            draft.serverTools(serverTools);
            return this;
        }

        public Builder clearServerTools() {
            draft.serverTools.clear();
            return this;
        }

        public Builder permissionPolicy(PermissionPolicy permissionPolicy) {
            draft.permissionPolicy = permissionPolicy;
            return this;
        }

        public Builder approvalHandler(ApprovalDecision.Handler approvalHandler) {
            this.approvalHandler = approvalHandler;
            return this;
        }

        /** Binds all four components. Conflicting references fail at build time in either order. */
        public Builder infrastructure(RuntimeInfrastructure infrastructure) {
            Objects.requireNonNull(infrastructure, "infrastructure");
            sessionStore.bind(infrastructure.sessionStore());
            leaseManager.bind(infrastructure.leaseManager());
            controlPlane.bind(infrastructure.controlPlane());
            approvalStore.bind(infrastructure.approvalStore());
            return this;
        }

        /** Also binds the queue and journal so direct writes respect durable session ownership. */
        public Builder infrastructure(DurableInfrastructure infrastructure) {
            infrastructure(Objects.requireNonNull(infrastructure, "infrastructure").runtime());
            turnStore.bind(infrastructure.turnStore());
            toolExecutionJournal.bind(infrastructure.toolExecutionJournal());
            return this;
        }

        private static final class Binding<T> {
            private boolean individualSet;
            private T individualValue;
            private boolean bundleSet;
            private T bundledValue;
            private boolean bundleConflict;

            void set(T next) {
                individualSet = true;
                individualValue = next;
            }

            void bind(T next) {
                bundleConflict |= bundleSet && bundledValue != next;
                bundleSet = true;
                bundledValue = next;
            }

            void restore(T value, boolean bundled) {
                if (bundled) {
                    bind(value);
                } else {
                    set(value);
                }
            }

            T get(String name) {
                if (bundleConflict || (bundleSet && individualSet && bundledValue != individualValue)) {
                    throw new IllegalStateException("Conflicting infrastructure component: " + name);
                }
                return bundleSet ? bundledValue : individualValue;
            }
        }

        public Builder sessionStore(SessionStore sessionStore) {
            this.sessionStore.set(sessionStore);
            return this;
        }

        public Builder sessionAccessPolicy(SessionAccessPolicy sessionAccessPolicy) {
            this.sessionAccessPolicy = sessionAccessPolicy != null
                    ? sessionAccessPolicy
                    : SessionAccessPolicy.TENANT_ISOLATED;
            return this;
        }

        public Builder contextStrategy(ContextStrategy contextStrategy) {
            draft.contextStrategy = contextStrategy;
            return this;
        }

        /** Legacy pipeline setter. Prefer {@link #contextStrategy(ContextStrategy)}. */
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

        public Builder argumentPolicyObserver(ToolArgumentPolicyObserver observer) {
            this.argumentPolicyObservers.add(Objects.requireNonNull(observer, "observer"));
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
            this.leaseManager.set(leaseManager);
            return this;
        }

        public Builder controlPlane(RunControlPlane controlPlane) {
            this.controlPlane.set(controlPlane);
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

        /**
         * Configures the legacy wakeup resolver. Prefer {@link #runOptionsResolver(RunOptionsResolver)},
         * which takes precedence regardless of configuration order.
         */
        public Builder wakeupRunOptionsResolver(WakeupRunOptionsResolver wakeupRunOptionsResolver) {
            this.wakeupRunOptionsResolver = wakeupRunOptionsResolver;
            return this;
        }

        /** Sets the resolver for idle wakeups and durable execution. A durable worker can override it. */
        public Builder runOptionsResolver(RunOptionsResolver runOptionsResolver) {
            this.runOptionsResolver = runOptionsResolver;
            return this;
        }

        public Builder turnStore(TurnStore turnStore) {
            this.turnStore.set(turnStore);
            return this;
        }

        public Builder toolExecutionJournal(ToolExecutionJournal toolExecutionJournal) {
            this.toolExecutionJournal.set(toolExecutionJournal);
            return this;
        }

        public Builder approvalStore(ApprovalStore approvalStore) {
            this.approvalStore.set(approvalStore);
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
            draft.inputGuardrail(guardrail);
            return this;
        }

        public Builder inputGuardrails(Collection<? extends InputGuardrail> guardrails) {
            draft.inputGuardrails(guardrails);
            return this;
        }

        public Builder clearInputGuardrails() {
            draft.inputGuardrails.clear();
            return this;
        }

        public Builder outputStreamGuardrail(OutputStreamGuardrail guardrail) {
            draft.outputStreamGuardrail(guardrail);
            return this;
        }

        public Builder outputStreamGuardrails(Collection<? extends OutputStreamGuardrail> guardrails) {
            draft.outputStreamGuardrails(guardrails);
            return this;
        }

        public Builder clearOutputStreamGuardrails() {
            draft.outputStreamGuardrails.clear();
            return this;
        }

        /**
         * Controls whether streaming output deltas are buffered until all {@code PARALLEL_TRIPWIRE}
         * input guardrails finish passing. Defaults to {@code true} (zero-leak default).
         */
        public Builder bufferOutputUntilParallelGuardrailsPass(boolean enabled) {
            draft.bufferOutputUntilParallelGuardrailsPass = enabled;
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
            draft.profile(profile);
            return this;
        }

        public Builder profiles(Collection<AgentProfile> profiles) {
            draft.profiles(profiles);
            return this;
        }

        public Builder defaultProfileId(String profileId) {
            draft.defaultProfileId(profileId);
            return this;
        }

        public Builder clearProfiles() {
            draft.profiles.clear();
            return this;
        }

        public Builder maxHandoffsPerRun(int maxHandoffsPerRun) {
            draft.maxHandoffsPerRun(maxHandoffsPerRun);
            return this;
        }

        /** Configures progressive tool discovery (RFC-032). Pass {@code null} to disable. */
        public Builder toolDiscovery(ToolDiscoveryConfig toolDiscovery) {
            draft.toolDiscovery = toolDiscovery;
            return this;
        }

        /**
         * Configures runtime-scoped resumable interactions and external job adapters (RFC-033 §3.1).
         * Never stored on {@link AgentDefinition} or copied by {@link AgentRuntime#toBuilder()}.
         */
        public Builder interactionConfig(InteractionConfig interactionConfig) {
            this.interactionConfig = interactionConfig != null ? interactionConfig : InteractionConfig.disabled();
            return this;
        }

        public AgentRuntime build() {
            return new AgentRuntime(this, HuskyExecutors::newVirtualOrCachedExecutor);
        }
    }
}
