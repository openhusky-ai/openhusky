package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContextKey;
import dev.openhusky.core.tool.ToolProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Immutable per-run configuration overrides passed to {@link AgentSession#prompt} without
 * mutating the shared {@link AgentRuntime} or persisting {@code ModelChangeEntry} records.
 *
 * <p>Designed for multi-tenant, BYOK (Bring-Your-Own-Key), and per-request policy/budget tuning.</p>
 */
public final class RunOptions {

    private static final RunOptions EMPTY = builder().build();

    private final LlmClient llmClient;
    private final ModelSpec model;
    private final ReasoningEffort reasoningEffort;
    private final Double temperature;
    private final Integer maxOutputTokens;
    private final PermissionPolicy permissionPolicy;
    private final String systemPrompt;
    private final Function<AgentRuntime.SessionContext, String> systemPromptSupplier;
    private final ContextStrategy contextStrategy;
    private final Integer maxRecentTurns;
    private final Integer maxStepsPerTurn;
    private final Integer maxTotalTokensPerRun;
    private final Duration maxRunDuration;
    private final Duration toolTimeout;
    private final Duration approvalTimeout;
    private final ConcurrentRunPolicy concurrentRunPolicy;
    private final ApprovalMode approvalMode;
    private final PendingApprovalPolicy pendingApprovalPolicy;
    private final Boolean eagerToolExecution;
    private final Map<String, Object> toolAttributes;
    private final List<AgentTool> extraTools;
    private final List<ToolProvider> toolProviders;
    private final Predicate<AgentTool> toolFilter;
    private final List<ServerTool> serverTools;
    private final List<InputGuardrail> inputGuardrails;
    private final List<OutputStreamGuardrail> outputStreamGuardrails;

    private RunOptions(Builder builder) {
        this.llmClient = builder.llmClient;
        this.model = builder.model;
        this.reasoningEffort = builder.reasoningEffort;
        this.temperature = builder.temperature;
        this.maxOutputTokens = builder.maxOutputTokens;
        this.permissionPolicy = builder.permissionPolicy;
        this.systemPrompt = builder.systemPrompt;
        this.systemPromptSupplier = builder.systemPromptSupplier;
        this.contextStrategy = builder.contextStrategy;
        this.maxRecentTurns = builder.maxRecentTurns;
        this.maxStepsPerTurn = builder.maxStepsPerTurn;
        this.maxTotalTokensPerRun = builder.maxTotalTokensPerRun;
        this.maxRunDuration = builder.maxRunDuration;
        this.toolTimeout = builder.toolTimeout;
        this.approvalTimeout = builder.approvalTimeout;
        this.concurrentRunPolicy = builder.concurrentRunPolicy;
        this.approvalMode = builder.approvalMode;
        this.pendingApprovalPolicy = builder.pendingApprovalPolicy;
        this.eagerToolExecution = builder.eagerToolExecution;
        this.toolAttributes = builder.toolAttributes.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.toolAttributes));
        this.extraTools = List.copyOf(builder.extraTools);
        this.toolProviders = List.copyOf(builder.toolProviders);
        this.toolFilter = builder.toolFilter;
        this.serverTools = builder.serverTools;
        this.inputGuardrails = List.copyOf(builder.inputGuardrails);
        this.outputStreamGuardrails = List.copyOf(builder.outputStreamGuardrails);
    }

    public static RunOptions empty() {
        return EMPTY;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder()
                .llmClient(llmClient)
                .model(model)
                .reasoningEffort(reasoningEffort)
                .temperature(temperature)
                .maxOutputTokens(maxOutputTokens)
                .permissionPolicy(permissionPolicy)
                .systemPrompt(systemPrompt)
                .systemPromptSupplier(systemPromptSupplier)
                .contextStrategy(contextStrategy)
                .maxRecentTurns(maxRecentTurns)
                .maxStepsPerTurn(maxStepsPerTurn)
                .maxTotalTokensPerRun(maxTotalTokensPerRun)
                .maxRunDuration(maxRunDuration)
                .toolTimeout(toolTimeout)
                .approvalTimeout(approvalTimeout)
                .concurrentRunPolicy(concurrentRunPolicy)
                .approvalMode(approvalMode)
                .pendingApprovalPolicy(pendingApprovalPolicy)
                .eagerToolExecution(eagerToolExecution)
                .toolAttributes(toolAttributes)
                .extraTools(extraTools)
                .toolProviders(toolProviders)
                .toolFilter(toolFilter)
                .serverTools(serverTools)
                .inputGuardrails(inputGuardrails)
                .outputStreamGuardrails(outputStreamGuardrails);
    }

    public LlmClient llmClient() { return llmClient; }
    public ModelSpec model() { return model; }
    public ReasoningEffort reasoningEffort() { return reasoningEffort; }
    public Double temperature() { return temperature; }
    public Integer maxOutputTokens() { return maxOutputTokens; }
    public PermissionPolicy permissionPolicy() { return permissionPolicy; }
    public String systemPrompt() { return systemPrompt; }
    public Function<AgentRuntime.SessionContext, String> systemPromptSupplier() { return systemPromptSupplier; }
    public ContextStrategy contextStrategy() { return contextStrategy; }

    /** Returns the pipeline override or {@code null} for custom strategies. Prefer {@link #contextStrategy()}. */
    public ContextPipeline contextPipeline() {
        return contextStrategy instanceof ContextPipeline cp ? cp : null;
    }
    public Integer maxRecentTurns() { return maxRecentTurns; }
    public Integer maxStepsPerTurn() { return maxStepsPerTurn; }
    public Integer maxTotalTokensPerRun() { return maxTotalTokensPerRun; }
    public Duration maxRunDuration() { return maxRunDuration; }
    public Duration toolTimeout() { return toolTimeout; }
    public Duration approvalTimeout() { return approvalTimeout; }
    public ConcurrentRunPolicy concurrentRunPolicy() { return concurrentRunPolicy; }
    public ApprovalMode approvalMode() { return approvalMode; }
    public PendingApprovalPolicy pendingApprovalPolicy() { return pendingApprovalPolicy; }
    public Boolean eagerToolExecution() { return eagerToolExecution; }
    public Map<String, Object> toolAttributes() { return toolAttributes; }
    public List<AgentTool> extraTools() { return extraTools; }
    public List<ToolProvider> toolProviders() { return toolProviders; }
    public Predicate<AgentTool> toolFilter() { return toolFilter; }
    public List<ServerTool> serverTools() { return serverTools; }
    public List<InputGuardrail> inputGuardrails() { return inputGuardrails; }
    public List<OutputStreamGuardrail> outputStreamGuardrails() { return outputStreamGuardrails; }

    public static final class Builder {
        private LlmClient llmClient;
        private ModelSpec model;
        private ReasoningEffort reasoningEffort;
        private Double temperature;
        private Integer maxOutputTokens;
        private PermissionPolicy permissionPolicy;
        private String systemPrompt;
        private Function<AgentRuntime.SessionContext, String> systemPromptSupplier;
        private ContextStrategy contextStrategy;
        private Integer maxRecentTurns;
        private Integer maxStepsPerTurn;
        private Integer maxTotalTokensPerRun;
        private Duration maxRunDuration;
        private Duration toolTimeout;
        private Duration approvalTimeout;
        private ConcurrentRunPolicy concurrentRunPolicy;
        private ApprovalMode approvalMode;
        private PendingApprovalPolicy pendingApprovalPolicy;
        private Boolean eagerToolExecution;
        private final Map<String, Object> toolAttributes = new LinkedHashMap<>();
        private final List<AgentTool> extraTools = new ArrayList<>();
        private final List<ToolProvider> toolProviders = new ArrayList<>();
        private Predicate<AgentTool> toolFilter;
        private List<ServerTool> serverTools;
        private final List<InputGuardrail> inputGuardrails = new ArrayList<>();
        private final List<OutputStreamGuardrail> outputStreamGuardrails = new ArrayList<>();

        private Builder() {}

        public Builder llmClient(LlmClient llmClient) {
            this.llmClient = llmClient;
            return this;
        }

        public Builder model(ModelSpec model) {
            this.model = model;
            return this;
        }

        public Builder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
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

        public Builder permissionPolicy(PermissionPolicy permissionPolicy) {
            this.permissionPolicy = permissionPolicy;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder systemPromptSupplier(Function<AgentRuntime.SessionContext, String> systemPromptSupplier) {
            this.systemPromptSupplier = systemPromptSupplier;
            return this;
        }

        public Builder contextStrategy(ContextStrategy contextStrategy) {
            this.contextStrategy = contextStrategy;
            return this;
        }

        /** Legacy pipeline setter. Prefer {@link #contextStrategy(ContextStrategy)}. */
        public Builder contextPipeline(ContextPipeline contextPipeline) {
            return contextStrategy(contextPipeline);
        }

        public Builder maxRecentTurns(Integer maxRecentTurns) {
            if (maxRecentTurns != null && maxRecentTurns < 0) {
                throw new IllegalArgumentException("maxRecentTurns must be >= 0: " + maxRecentTurns);
            }
            this.maxRecentTurns = maxRecentTurns;
            return this;
        }

        public Builder maxStepsPerTurn(Integer maxStepsPerTurn) {
            if (maxStepsPerTurn != null && maxStepsPerTurn <= 0) {
                throw new IllegalArgumentException("maxStepsPerTurn must be positive: " + maxStepsPerTurn);
            }
            this.maxStepsPerTurn = maxStepsPerTurn;
            return this;
        }

        public Builder maxTotalTokensPerRun(Integer maxTotalTokensPerRun) {
            if (maxTotalTokensPerRun != null && maxTotalTokensPerRun < 0) {
                throw new IllegalArgumentException("maxTotalTokensPerRun must be >= 0: " + maxTotalTokensPerRun);
            }
            this.maxTotalTokensPerRun = maxTotalTokensPerRun;
            return this;
        }

        public Builder maxRunDuration(Duration maxRunDuration) {
            this.maxRunDuration = maxRunDuration;
            return this;
        }

        public Builder toolTimeout(Duration toolTimeout) {
            this.toolTimeout = toolTimeout;
            return this;
        }

        public Builder approvalTimeout(Duration approvalTimeout) {
            this.approvalTimeout = approvalTimeout;
            return this;
        }

        public Builder concurrentRunPolicy(ConcurrentRunPolicy concurrentRunPolicy) {
            this.concurrentRunPolicy = concurrentRunPolicy;
            return this;
        }

        public Builder approvalMode(ApprovalMode approvalMode) {
            this.approvalMode = approvalMode;
            return this;
        }

        public Builder pendingApprovalPolicy(PendingApprovalPolicy pendingApprovalPolicy) {
            this.pendingApprovalPolicy = pendingApprovalPolicy;
            return this;
        }

        public Builder eagerToolExecution(Boolean eagerToolExecution) {
            this.eagerToolExecution = eagerToolExecution;
            return this;
        }

        public <T> Builder toolAttribute(ToolContextKey<T> key, T value) {
            Objects.requireNonNull(key, "key");
            if (value == null) {
                this.toolAttributes.remove(key.name());
            } else {
                if (!key.type().isInstance(value)) {
                    throw new IllegalArgumentException(
                            "Value for ToolContextKey '" + key.name() + "' must be an instance of "
                                    + key.type().getName() + ", got " + value.getClass().getName());
                }
                this.toolAttributes.put(key.name(), value);
            }
            return this;
        }

        public Builder toolAttribute(String key, Object value) {
            Objects.requireNonNull(key, "key");
            if (value == null) {
                this.toolAttributes.remove(key);
            } else {
                this.toolAttributes.put(key, value);
            }
            return this;
        }

        public Builder toolAttributes(Map<String, Object> attributes) {
            this.toolAttributes.clear();
            if (attributes != null) {
                for (Map.Entry<String, Object> entry : attributes.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        this.toolAttributes.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            return this;
        }

        public Builder extraTool(AgentTool tool) {
            this.extraTools.add(Objects.requireNonNull(tool, "tool"));
            return this;
        }

        public Builder extraTools(AgentTool... tools) {
            if (tools != null) {
                for (AgentTool tool : tools) {
                    extraTool(tool);
                }
            }
            return this;
        }

        public Builder extraTools(Collection<? extends AgentTool> tools) {
            if (tools != null) {
                for (AgentTool tool : tools) {
                    extraTool(tool);
                }
            }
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

        public Builder toolFilter(Predicate<AgentTool> toolFilter) {
            this.toolFilter = toolFilter;
            return this;
        }

        public Builder serverTools(Collection<? extends ServerTool> serverTools) {
            this.serverTools = serverTools == null ? null : List.copyOf(serverTools);
            return this;
        }

        public Builder serverTools(ServerTool... serverTools) {
            this.serverTools = serverTools == null ? null : List.of(serverTools);
            return this;
        }

        /**
         * Appends an additional per-run {@link InputGuardrail}. Strictly additive: executes after
         * all {@link AgentRuntime}-level input guardrails and can never skip or weaken them.
         */
        public Builder inputGuardrail(InputGuardrail guardrail) {
            this.inputGuardrails.add(Objects.requireNonNull(guardrail, "guardrail"));
            return this;
        }

        /**
         * Appends additional per-run {@link InputGuardrail}s. Strictly additive.
         */
        public Builder inputGuardrails(Collection<? extends InputGuardrail> guardrails) {
            if (guardrails != null) {
                for (InputGuardrail guardrail : guardrails) {
                    inputGuardrail(guardrail);
                }
            }
            return this;
        }

        /**
         * Appends an additional per-run {@link OutputStreamGuardrail}. Strictly additive: executes
         * after all {@link AgentRuntime}-level output stream guardrails and can never skip or weaken them.
         */
        public Builder outputStreamGuardrail(OutputStreamGuardrail guardrail) {
            this.outputStreamGuardrails.add(Objects.requireNonNull(guardrail, "guardrail"));
            return this;
        }

        /**
         * Appends additional per-run {@link OutputStreamGuardrail}s. Strictly additive.
         */
        public Builder outputStreamGuardrails(Collection<? extends OutputStreamGuardrail> guardrails) {
            if (guardrails != null) {
                for (OutputStreamGuardrail guardrail : guardrails) {
                    outputStreamGuardrail(guardrail);
                }
            }
            return this;
        }

        public RunOptions build() {
            return new RunOptions(this);
        }
    }
}
