package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime.SessionContext;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolProvider;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Reusable agent configuration with immutable collections and shared tools, policies and callbacks.
 * Profiles must omit explicit clients. Supply environment-specific bindings through
 * {@link AgentRuntime.Builder#modelBindingResolver}.
 */
public final class AgentDefinition {
    private final DefinitionDraft definition;

    private AgentDefinition(DefinitionDraft draft) {
        for (AgentProfile profile : draft.profiles.values()) {
            if (profile.llmClient() != null) {
                throw new IllegalStateException("Profile '" + profile.id()
                        + "' has an explicit LlmClient. Use AgentRuntime.Builder.modelBindingResolver(...) instead.");
            }
        }
        definition = draft.snapshot();
    }

    public static Builder builder(String id) {
        DefinitionDraft draft = new DefinitionDraft();
        draft.agentId(id);
        return new Builder(draft);
    }

    DefinitionDraft copyDraft() {
        return definition.copy();
    }

    public Builder toBuilder() {
        return new Builder(copyDraft());
    }

    /** Returns a filtered copy, leaving this definition and its dynamic providers unchanged. */
    public AgentDefinition filterTools(Predicate<String> keep) {
        return toBuilder().filterTools(keep).build();
    }

    public String id() { return definition.id; }
    public ModelSpec model() { return definition.modelSpec; }
    public ModelSpec modelSpec() { return model(); }
    public String systemPrompt() { return definition.systemPrompt; }
    public Function<SessionContext, String> systemPromptSupplier() { return definition.systemPromptSupplier; }
    public Double temperature() { return definition.temperature; }
    public Integer maxOutputTokens() { return definition.maxOutputTokens; }
    public int maxStepsPerTurn() { return definition.maxStepsPerTurn; }
    public ReasoningEffort reasoningEffort() { return definition.reasoningEffort; }
    public CacheRetention cacheRetention() { return definition.cacheRetention; }
    public String cacheKey() { return definition.cacheKey; }
    public Duration toolTimeout() { return definition.toolTimeout; }
    public int maxTotalTokensPerRun() { return definition.maxTotalTokensPerRun; }
    public Duration maxRunDuration() { return definition.maxRunDuration; }
    public Map<String, AgentTool> tools() { return definition.tools; }
    public List<ToolProvider> toolProviders() { return definition.toolProviders; }
    public List<ServerTool> serverTools() { return definition.serverTools; }
    public PermissionPolicy permissionPolicy() { return definition.permissionPolicy; }
    public ContextStrategy contextStrategy() { return definition.contextStrategy; }
    public ContextPipeline contextPipeline() {
        return definition.contextStrategy instanceof ContextPipeline cp ? cp : null;
    }
    public List<InputGuardrail> inputGuardrails() { return definition.inputGuardrails; }
    public List<OutputStreamGuardrail> outputStreamGuardrails() { return definition.outputStreamGuardrails; }
    public boolean bufferOutputUntilParallelGuardrailsPass() { return definition.bufferOutputUntilParallelGuardrailsPass; }
    public Map<String, AgentProfile> profiles() { return definition.profiles; }
    public String defaultProfileId() { return definition.defaultProfileId; }
    public int maxHandoffsPerRun() { return definition.maxHandoffsPerRun; }
    public ToolDiscoveryConfig toolDiscovery() { return definition.toolDiscovery; }

    public static final class Builder {
        private final DefinitionDraft draft;

        private Builder(DefinitionDraft draft) {
            this.draft = draft;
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

        /** Filters currently registered root tools, applying the predicate on each dynamic resolution. */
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

        public Builder contextStrategy(ContextStrategy contextStrategy) {
            draft.contextStrategy = contextStrategy;
            return this;
        }

        public Builder contextPipeline(ContextPipeline contextPipeline) {
            return contextStrategy(contextPipeline);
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

        public Builder bufferOutputUntilParallelGuardrailsPass(boolean enabled) {
            draft.bufferOutputUntilParallelGuardrailsPass = enabled;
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

        public AgentDefinition build() {
            return new AgentDefinition(draft);
        }
    }
}
