package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.context.ContextPipeline;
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
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Immutable, thread-safe Agent Runtime configuration with managed tool-executor lifecycle.
 * Create once per agent profile, open lightweight {@link AgentSession} instances per conversation,
 * and call {@link #close()} when disposing the runtime to reclaim any owned background tool executor.
 */
public final class AgentRuntime implements AutoCloseable {

    public record SessionContext(
            String sessionId,
            Principal principal,
            ModelSpec model,
            Map<String, Map<String, Object>> state
    ) {}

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
    private final ContextPipeline contextPipeline;
    private final List<StepInterceptor> stepInterceptors;
    private final List<ToolInterceptor> toolInterceptors;
    private final List<BiConsumer<EventContext, AgentEvent>> eventListeners;
    private final ExecutorService toolExecutor;
    private final boolean ownsToolExecutor;

    private AgentRuntime(Builder builder) {
        this.llmClient = Objects.requireNonNull(builder.llmClient, "llmClient is required");
        this.modelSpec = Objects.requireNonNull(builder.modelSpec, "modelSpec is required");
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
        this.contextPipeline = builder.contextPipeline != null
                ? builder.contextPipeline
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
                .contextPipeline(contextPipeline);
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

    @Override
    public void close() {
        if (ownsToolExecutor) {
            toolExecutor.shutdownNow();
        }
    }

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
    public ContextPipeline contextPipeline() { return contextPipeline; }
    public List<StepInterceptor> stepInterceptors() { return stepInterceptors; }
    public List<ToolInterceptor> toolInterceptors() { return toolInterceptors; }
    public List<BiConsumer<EventContext, AgentEvent>> eventListeners() { return eventListeners; }
    public ExecutorService toolExecutor() { return toolExecutor; }

    public static final class Builder {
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
        private ContextPipeline contextPipeline;
        private final List<StepInterceptor> stepInterceptors = new ArrayList<>();
        private final List<ToolInterceptor> toolInterceptors = new ArrayList<>();
        private final List<BiConsumer<EventContext, AgentEvent>> eventListeners = new ArrayList<>();
        private ExecutorService toolExecutor;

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

        public Builder contextPipeline(ContextPipeline contextPipeline) {
            this.contextPipeline = contextPipeline;
            return this;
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

        public AgentRuntime build() {
            return new AgentRuntime(this);
        }
    }
}
