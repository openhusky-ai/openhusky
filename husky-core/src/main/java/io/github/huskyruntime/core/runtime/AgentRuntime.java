package io.github.huskyruntime.core.runtime;

import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.interceptor.StepInterceptor;
import io.github.huskyruntime.core.interceptor.ToolInterceptor;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.session.InMemorySessionStore;
import io.github.huskyruntime.session.SessionStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable, thread-safe Agent Runtime configuration.
 * Create once per agent profile and open lightweight {@link AgentSession} instances per conversation.
 */
public final class AgentRuntime {

    private final LlmClient llmClient;
    private final ModelSpec modelSpec;
    private final String systemPrompt;
    private final Double temperature;
    private final Integer maxOutputTokens;
    private final int maxStepsPerTurn;
    private final Map<String, AgentTool> tools;
    private final PermissionPolicy permissionPolicy;
    private final ApprovalDecision.Handler approvalHandler;
    private final SessionStore sessionStore;
    private final ContextPipeline contextPipeline;
    private final List<StepInterceptor> stepInterceptors;
    private final List<ToolInterceptor> toolInterceptors;

    private AgentRuntime(Builder builder) {
        this.llmClient = Objects.requireNonNull(builder.llmClient, "llmClient is required");
        this.modelSpec = Objects.requireNonNull(builder.modelSpec, "modelSpec is required");
        this.systemPrompt = builder.systemPrompt == null ? "" : builder.systemPrompt;
        this.temperature = builder.temperature;
        this.maxOutputTokens = builder.maxOutputTokens;
        this.maxStepsPerTurn = builder.maxStepsPerTurn;
        this.tools = Map.copyOf(builder.tools);
        this.permissionPolicy = builder.permissionPolicy != null ? builder.permissionPolicy : PermissionPolicy.failClosed().build();
        this.approvalHandler = builder.approvalHandler;
        this.sessionStore = builder.sessionStore != null ? builder.sessionStore : new InMemorySessionStore();
        this.contextPipeline = builder.contextPipeline != null ? builder.contextPipeline : ContextPipeline.defaults();
        this.stepInterceptors = List.copyOf(builder.stepInterceptors);
        this.toolInterceptors = List.copyOf(builder.toolInterceptors);
    }

    public static Builder builder() {
        return new Builder();
    }

    public AgentSession openSession() {
        return openSession(UUID.randomUUID().toString(), Principal.anonymous());
    }

    public AgentSession openSession(String sessionId, Principal principal) {
        return new AgentSession(this, sessionId, principal);
    }

    public LlmClient llmClient() { return llmClient; }
    public ModelSpec modelSpec() { return modelSpec; }
    public String systemPrompt() { return systemPrompt; }
    public Double temperature() { return temperature; }
    public Integer maxOutputTokens() { return maxOutputTokens; }
    public int maxStepsPerTurn() { return maxStepsPerTurn; }
    public Map<String, AgentTool> tools() { return tools; }
    public PermissionPolicy permissionPolicy() { return permissionPolicy; }
    public ApprovalDecision.Handler approvalHandler() { return approvalHandler; }
    public SessionStore sessionStore() { return sessionStore; }
    public ContextPipeline contextPipeline() { return contextPipeline; }
    public List<StepInterceptor> stepInterceptors() { return stepInterceptors; }
    public List<ToolInterceptor> toolInterceptors() { return toolInterceptors; }

    public static final class Builder {
        private LlmClient llmClient;
        private ModelSpec modelSpec;
        private String systemPrompt = "";
        private Double temperature;
        private Integer maxOutputTokens;
        private int maxStepsPerTurn = 32;
        private final Map<String, AgentTool> tools = new LinkedHashMap<>();
        private PermissionPolicy permissionPolicy;
        private ApprovalDecision.Handler approvalHandler;
        private SessionStore sessionStore;
        private ContextPipeline contextPipeline;
        private final List<StepInterceptor> stepInterceptors = new ArrayList<>();
        private final List<ToolInterceptor> toolInterceptors = new ArrayList<>();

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

        public AgentRuntime build() {
            return new AgentRuntime(this);
        }
    }
}
