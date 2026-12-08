package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

    private static final ScheduledThreadPoolExecutor HEARTBEAT_SCHEDULER = createHeartbeatScheduler();

    private static ScheduledThreadPoolExecutor createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-lease-heartbeat");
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
    private final boolean eagerToolExecution;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final Set<ActiveRunHandle> activeRuns = ConcurrentHashMap.newKeySet();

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
        this.tools = Map.copyOf(builder.tools);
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
        this.eagerToolExecution = builder.eagerToolExecution;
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
                .eagerToolExecution(eagerToolExecution);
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
        stepInterceptors.forEach(builder::stepInterceptor);
        toolInterceptors.forEach(builder::toolInterceptor);
        eventListeners.forEach(builder::eventListener);
        return builder;
    }

    public AgentSession openSession() {
        return openSession(UUID.randomUUID().toString(), Principal.anonymous());
    }

    public AgentSession openSession(String sessionId, Principal principal) {
        return new AgentSession(this, sessionId, principal);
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
        return HEARTBEAT_SCHEDULER.scheduleAtFixedRate(task, safePeriod, safePeriod, TimeUnit.MILLISECONDS);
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
    public boolean eagerToolExecution() { return eagerToolExecution; }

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
        private boolean eagerToolExecution = false;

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

        public AgentRuntime build() {
            return new AgentRuntime(this);
        }
    }
}
