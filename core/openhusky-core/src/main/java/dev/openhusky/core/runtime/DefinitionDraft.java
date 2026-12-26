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
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime.SessionContext;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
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

final class DefinitionDraft {
    String id;
    ModelSpec modelSpec;
    String systemPrompt;
    Function<SessionContext, String> systemPromptSupplier;
    Double temperature;
    Integer maxOutputTokens;
    int maxStepsPerTurn;
    ReasoningEffort reasoningEffort;
    CacheRetention cacheRetention;
    String cacheKey;
    Duration toolTimeout;
    int maxTotalTokensPerRun;
    Duration maxRunDuration;
    final Map<String, AgentTool> tools;
    final List<ToolProvider> toolProviders;
    final List<ServerTool> serverTools;
    PermissionPolicy permissionPolicy;
    ContextStrategy contextStrategy;
    final List<InputGuardrail> inputGuardrails;
    final List<OutputStreamGuardrail> outputStreamGuardrails;
    boolean bufferOutputUntilParallelGuardrailsPass;
    final Map<String, AgentProfile> profiles;
    String defaultProfileId;
    int maxHandoffsPerRun;
    ToolDiscoveryConfig toolDiscovery;

    DefinitionDraft() {
        systemPrompt(null);
        maxStepsPerTurn = 32;
        reasoningEffort(null);
        cacheRetention(null);
        toolTimeout = Duration.ofMinutes(2);
        tools = new LinkedHashMap<>();
        toolProviders = new ArrayList<>();
        serverTools = new ArrayList<>();
        inputGuardrails = new ArrayList<>();
        outputStreamGuardrails = new ArrayList<>();
        bufferOutputUntilParallelGuardrailsPass = true;
        profiles = new LinkedHashMap<>();
        maxHandoffsPerRun = 5;
    }

    private DefinitionDraft(DefinitionDraft source, boolean snapshot) {
        id = source.id;
        modelSpec = source.modelSpec;
        systemPrompt = source.systemPrompt;
        systemPromptSupplier = source.systemPromptSupplier;
        temperature = source.temperature;
        maxOutputTokens = source.maxOutputTokens;
        maxStepsPerTurn = source.maxStepsPerTurn;
        reasoningEffort = source.reasoningEffort;
        cacheRetention = source.cacheRetention;
        cacheKey = source.cacheKey;
        toolTimeout = source.toolTimeout;
        maxTotalTokensPerRun = source.maxTotalTokensPerRun;
        maxRunDuration = source.maxRunDuration;
        tools = snapshot ? immutableMap(source.tools) : new LinkedHashMap<>(source.tools);
        toolProviders = snapshot ? List.copyOf(source.toolProviders) : new ArrayList<>(source.toolProviders);
        serverTools = snapshot ? List.copyOf(source.serverTools) : new ArrayList<>(source.serverTools);
        permissionPolicy = source.permissionPolicy;
        contextStrategy = source.contextStrategy;
        inputGuardrails = snapshot ? List.copyOf(source.inputGuardrails) : new ArrayList<>(source.inputGuardrails);
        outputStreamGuardrails = snapshot
                ? List.copyOf(source.outputStreamGuardrails) : new ArrayList<>(source.outputStreamGuardrails);
        bufferOutputUntilParallelGuardrailsPass = source.bufferOutputUntilParallelGuardrailsPass;
        profiles = snapshot ? immutableMap(source.profiles) : new LinkedHashMap<>(source.profiles);
        defaultProfileId = source.defaultProfileId;
        maxHandoffsPerRun = source.maxHandoffsPerRun;
        toolDiscovery = source.toolDiscovery;
    }

    DefinitionDraft copy() {
        return new DefinitionDraft(this, false);
    }

    DefinitionDraft snapshot() {
        validateStructure();
        DefinitionDraft result = new DefinitionDraft(this, true);
        if (result.permissionPolicy == null) {
            result.permissionPolicy = PermissionPolicy.failClosed().build();
        }
        if (result.contextStrategy == null) {
            result.contextStrategy = ContextPipeline.withDefaultCompactor();
        }
        return result;
    }

    private static <T> Map<String, T> immutableMap(Map<String, T> source) {
        return source.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    void agentId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("agentId must not be blank");
        }
        String trimmed = id.trim();
        if (trimmed.length() > 128) {
            throw new IllegalArgumentException("agentId must be at most 128 characters");
        }
        this.id = trimmed;
    }

    void filterTools(Predicate<String> keep) {
        Objects.requireNonNull(keep, "keep");
        tools.keySet().removeIf(keep.negate());
        toolProviders.replaceAll(provider -> context -> {
            List<AgentTool> resolved = provider.resolve(context);
            if (resolved == null || resolved.isEmpty()) {
                return List.of();
            }
            return resolved.stream().filter(Objects::nonNull)
                    .filter(tool -> keep.test(tool.spec().name())).toList();
        });
    }

    void systemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
    }

    void maxStepsPerTurn(int maxStepsPerTurn) {
        if (maxStepsPerTurn <= 0) {
            throw new IllegalArgumentException("maxStepsPerTurn must be positive");
        }
        this.maxStepsPerTurn = maxStepsPerTurn;
    }

    void reasoningEffort(ReasoningEffort reasoningEffort) {
        this.reasoningEffort = reasoningEffort != null ? reasoningEffort : ReasoningEffort.NONE;
    }

    void cacheRetention(CacheRetention cacheRetention) {
        this.cacheRetention = cacheRetention != null ? cacheRetention : CacheRetention.SHORT;
    }

    void maxTotalTokensPerRun(int maxTotalTokensPerRun) {
        if (maxTotalTokensPerRun < 0) {
            throw new IllegalArgumentException("maxTotalTokensPerRun must be >= 0");
        }
        this.maxTotalTokensPerRun = maxTotalTokensPerRun;
    }

    void tool(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        if (tool.spec() == null || tool.spec().name() == null || tool.spec().name().isBlank()) {
            throw new IllegalArgumentException("AgentTool must declare a non-blank ToolSpec name");
        }
        String name = tool.spec().name();
        if (tool instanceof InteractionTool it) {
            validateInteractionToolDeclaration(it);
        }
        AgentTool existing = this.tools.get(name);
        if (existing != null && (existing instanceof InteractionTool || tool instanceof InteractionTool)) {
            throw new IllegalStateException("Duplicate tool registration involving InteractionTool '" + name + "'");
        }
        this.tools.put(name, tool);
    }

    static void validateInteractionToolDeclaration(InteractionTool tool) {
        String name = tool.spec() != null ? tool.spec().name() : tool.getClass().getSimpleName();
        InteractionKind kind = tool.kind();
        if (kind == null) {
            throw new IllegalArgumentException("InteractionTool '" + name + "' must return a non-null InteractionKind");
        }
        if (tool.endsTurnOnSuccess()) {
            throw new IllegalArgumentException("InteractionTool must continue after receiving the result");
        }
        if (tool.executionMode() != dev.openhusky.core.tool.ToolExecutionMode.SEQUENTIAL) {
            throw new IllegalArgumentException(
                    "InteractionTool '" + name + "' must use SEQUENTIAL executionMode (got " + tool.executionMode() + ")");
        }
        if (kind == InteractionKind.EXTERNAL) {
            if (tool.adapterId() == null || tool.adapterId().isBlank()) {
                throw new IllegalArgumentException(
                        "EXTERNAL InteractionTool '" + name + "' must declare a non-blank adapterId()");
            }
            if (tool.readOnly()) {
                throw new IllegalArgumentException(
                        "EXTERNAL InteractionTool '" + name + "' must not be declared readOnly");
            }
        } else if (tool.adapterId() != null) {
            throw new IllegalArgumentException(
                    "USER InteractionTool '" + name + "' must return null from adapterId()");
        }
    }

    void tools(AgentTool... tools) {
        if (tools != null) {
            for (AgentTool tool : tools) {
                tool(tool);
            }
        }
    }

    void tools(Collection<? extends AgentTool> tools) {
        if (tools != null) {
            tools.forEach(this::tool);
        }
    }

    void toolsFrom(Object... beans) {
        tools(AnnotatedToolScanner.scan(beans));
    }

    void removeTool(String name) {
        if (name != null) {
            tools.remove(name);
        }
    }

    void toolProvider(ToolProvider provider) {
        this.toolProviders.add(Objects.requireNonNull(provider, "provider"));
    }

    void toolProviders(Collection<? extends ToolProvider> providers) {
        if (providers != null) {
            providers.forEach(this::toolProvider);
        }
    }

    void serverTool(ServerTool serverTool) {
        this.serverTools.add(Objects.requireNonNull(serverTool, "serverTool"));
    }

    void serverTools(ServerTool... serverTools) {
        if (serverTools != null) {
            for (ServerTool serverTool : serverTools) {
                serverTool(serverTool);
            }
        }
    }

    void serverTools(Collection<? extends ServerTool> serverTools) {
        if (serverTools != null) {
            serverTools.forEach(this::serverTool);
        }
    }

    void inputGuardrail(InputGuardrail guardrail) {
        this.inputGuardrails.add(Objects.requireNonNull(guardrail, "guardrail"));
    }

    void inputGuardrails(Collection<? extends InputGuardrail> guardrails) {
        if (guardrails != null) {
            guardrails.forEach(this::inputGuardrail);
        }
    }

    void outputStreamGuardrail(OutputStreamGuardrail guardrail) {
        this.outputStreamGuardrails.add(Objects.requireNonNull(guardrail, "guardrail"));
    }

    void outputStreamGuardrails(Collection<? extends OutputStreamGuardrail> guardrails) {
        if (guardrails != null) {
            guardrails.forEach(this::outputStreamGuardrail);
        }
    }

    void profile(AgentProfile profile) {
        Objects.requireNonNull(profile, "profile");
        if (this.profiles.containsKey(profile.id())) {
            throw new IllegalArgumentException("Duplicate AgentProfile id: " + profile.id());
        }
        this.profiles.put(profile.id(), profile);
    }

    void profiles(Collection<AgentProfile> profiles) {
        if (profiles != null) {
            profiles.forEach(this::profile);
        }
    }

    void defaultProfileId(String profileId) {
        this.defaultProfileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
    }

    void maxHandoffsPerRun(int maxHandoffsPerRun) {
        if (maxHandoffsPerRun <= 0) {
            throw new IllegalArgumentException("maxHandoffsPerRun must be positive: " + maxHandoffsPerRun);
        }
        this.maxHandoffsPerRun = maxHandoffsPerRun;
    }

    private void validateStructure() {
        if (toolDiscovery != null) {
            if (tools.containsKey(ToolDiscoveryConfig.SEARCH_TOOL_NAME)) {
                throw new IllegalStateException(
                        "Static tool '" + ToolDiscoveryConfig.SEARCH_TOOL_NAME
                                + "' conflicts with reserved tool discovery entry (RFC-032)");
            }
            for (AgentProfile profile : profiles.values()) {
                if (profile.tools().containsKey(ToolDiscoveryConfig.SEARCH_TOOL_NAME)) {
                    throw new IllegalStateException(
                            "Profile '" + profile.id() + "' static tool '" + ToolDiscoveryConfig.SEARCH_TOOL_NAME
                                    + "' conflicts with reserved tool discovery entry (RFC-032)");
                }
            }
        }
        if (defaultProfileId != null && !profiles.containsKey(defaultProfileId)) {
            throw new IllegalStateException(
                    "defaultProfileId '" + defaultProfileId + "' is not registered in AgentRuntime.profiles()");
        }
        for (AgentProfile profile : profiles.values()) {
            for (AgentTool pTool : profile.tools().values()) {
                if (pTool instanceof InteractionTool it) {
                    validateInteractionToolDeclaration(it);
                }
            }
            if (profile.inheritRuntimeTools()) {
                for (String toolName : profile.tools().keySet()) {
                    if (tools.containsKey(toolName)) {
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
                if (tools.containsKey(transferToolName)) {
                    throw new IllegalStateException(
                            "Runtime static tool '" + transferToolName
                                    + "' collides with generated handoff tool for target '" + targetId + "'");
                }
            }
        }
    }
}
