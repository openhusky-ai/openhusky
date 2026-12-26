package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.NativeToolDiscovery;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResolutionContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Step-scoped frozen immutable tool catalog combining static {@link AgentRuntime#tools()}
 * (preserving registration order as a Prompt-Cache-stable prefix) with dynamically resolved
 * tools from {@link ToolProvider}s and {@link RunOptions#extraTools()} (appended lexicographically).
 *
 * <p>Enforces Fail-Closed static protection (dynamic tools may never shadow static tools),
 * Fail-Closed duplicate dynamic tool detection (distinct instances with the same name throw),
 * and shrink-only {@link RunOptions#toolFilter()} semantics before freezing.</p>
 */
final class ResolvedToolCatalog {

    static final ResolvedToolCatalog EMPTY = new ResolvedToolCatalog(Map.of(), List.of());

    private static final Comparator<AgentTool> BY_NAME = Comparator.comparing(t -> t.spec().name());

    private final Map<String, AgentTool> toolsByName;
    private final List<AgentTool> orderedTools;
    private final ToolDiscoveryView discoveryView;

    private ResolvedToolCatalog(Map<String, AgentTool> toolsByName, List<AgentTool> orderedTools) {
        this(toolsByName, orderedTools, null);
    }

    private ResolvedToolCatalog(Map<String, AgentTool> toolsByName,
                                List<AgentTool> orderedTools,
                                ToolDiscoveryView discoveryView) {
        this.toolsByName = toolsByName;
        this.orderedTools = orderedTools;
        this.discoveryView = discoveryView;
    }

    static ResolvedToolCatalog staticOnly(Map<String, AgentTool> staticTools) {
        if (staticTools == null || staticTools.isEmpty()) {
            return EMPTY;
        }
        Map<String, AgentTool> immutableMap = Collections.unmodifiableMap(new LinkedHashMap<>(staticTools));
        return new ResolvedToolCatalog(immutableMap, List.copyOf(immutableMap.values()));
    }

    static ResolvedToolCatalog withoutInteractions(ResolvedToolCatalog source) {
        if (source == null || source.orderedTools.isEmpty()) {
            return EMPTY;
        }
        boolean hasInteraction = false;
        for (int i = 0, n = source.orderedTools.size(); i < n; i++) {
            if (source.orderedTools.get(i) instanceof InteractionTool) {
                hasInteraction = true;
                break;
            }
        }
        if (!hasInteraction) {
            return source;
        }
        Map<String, AgentTool> filtered = new LinkedHashMap<>();
        for (AgentTool tool : source.orderedTools) {
            if (!(tool instanceof InteractionTool)) {
                filtered.put(tool.spec().name(), tool);
            }
        }
        return staticOnly(filtered);
    }

    static ResolvedToolCatalog resolve(AgentRuntime runtime,
                                       EffectiveRunConfig runConfig,
                                       ToolResolutionContext context) {
        return resolve(runtime, null, runConfig, context, false);
    }

    static ResolvedToolCatalog resolve(AgentRuntime runtime,
                                       AgentProfile activeProfile,
                                       EffectiveRunConfig runConfig,
                                       ToolResolutionContext context) {
        return resolve(runtime, activeProfile, runConfig, context, false);
    }

    static ResolvedToolCatalog resolve(AgentRuntime runtime,
                                       AgentProfile activeProfile,
                                       EffectiveRunConfig runConfig,
                                       ToolResolutionContext context,
                                       boolean allowInteractions) {
        if (activeProfile == null) {
            return resolveRoot(runtime, runConfig, context, allowInteractions);
        }
        return resolveForProfile(runtime, activeProfile, runConfig, context, allowInteractions);
    }

    private static ResolvedToolCatalog resolveRoot(AgentRuntime runtime,
                                                   EffectiveRunConfig runConfig,
                                                   ToolResolutionContext context,
                                                   boolean allowInteractions) {
        List<ToolProvider> runtimeProviders = runtime.toolProviders();
        List<ToolProvider> runProviders = runConfig != null ? runConfig.toolProviders() : List.of();
        List<AgentTool> extraTools = runConfig != null ? runConfig.extraTools() : List.of();
        Predicate<AgentTool> filter = runConfig != null ? runConfig.toolFilter() : null;
        boolean reserveSearchTool = runtime.toolDiscovery() != null;

        // Zero-allocation fast path when no dynamic sources, filters, or discovery are active.
        if (runtimeProviders.isEmpty() && runProviders.isEmpty() && extraTools.isEmpty() && filter == null) {
            ResolvedToolCatalog base = runtime.staticToolCatalog(allowInteractions);
            return reserveSearchTool ? decorateForDiscovery(runtime, null, runConfig, context, base, null) : base;
        }

        Map<String, AgentTool> staticTools = runtime.tools();
        Map<String, AgentTool> dynamicByName = new LinkedHashMap<>();
        InteractionConfig interactionConfig = allowInteractions ? runtime.interactionConfig() : null;

        for (int i = 0, n = runtimeProviders.size(); i < n; i++) {
            collectDynamic(runtimeProviders.get(i).resolve(context), staticTools, dynamicByName,
                    reserveSearchTool, allowInteractions, interactionConfig);
        }
        for (int i = 0, n = runProviders.size(); i < n; i++) {
            collectDynamic(runProviders.get(i).resolve(context), staticTools, dynamicByName,
                    reserveSearchTool, allowInteractions, interactionConfig);
        }
        collectDynamic(extraTools, staticTools, dynamicByName, reserveSearchTool, allowInteractions, interactionConfig);

        ResolvedToolCatalog base = freezeCatalog(staticTools, dynamicByName, filter, allowInteractions);
        return reserveSearchTool ? decorateForDiscovery(runtime, null, runConfig, context, base, filter) : base;
    }

    private static ResolvedToolCatalog resolveForProfile(AgentRuntime runtime,
                                                         AgentProfile profile,
                                                         EffectiveRunConfig runConfig,
                                                         ToolResolutionContext context,
                                                         boolean allowInteractions) {
        Map<String, AgentTool> staticTools = new LinkedHashMap<>();
        if (profile.inheritRuntimeTools()) {
            staticTools.putAll(runtime.tools());
        }
        staticTools.putAll(profile.tools());
        for (String targetId : profile.handoffTargets()) {
            AgentProfile target = runtime.profile(targetId).orElseThrow(() ->
                    new IllegalStateException("Profile '" + profile.id() + "' declares unknown handoff target '" + targetId + "'"));
            HandoffTool handoffTool = HandoffTool.forTarget(target);
            staticTools.put(handoffTool.spec().name(), handoffTool);
        }

        List<ToolProvider> profileProviders = profile.toolProviders();
        List<ToolProvider> runtimeProviders = profile.inheritRuntimeTools() ? runtime.toolProviders() : List.of();
        List<ToolProvider> runProviders = runConfig != null ? runConfig.toolProviders() : List.of();
        List<AgentTool> extraTools = runConfig != null ? runConfig.extraTools() : List.of();
        Predicate<AgentTool> filter = runConfig != null ? runConfig.toolFilter() : null;
        boolean reserveSearchTool = runtime.toolDiscovery() != null;

        if (profileProviders.isEmpty()
                && runtimeProviders.isEmpty()
                && runProviders.isEmpty()
                && extraTools.isEmpty()
                && filter == null) {
            ResolvedToolCatalog base = allowInteractions
                    ? staticOnly(staticTools)
                    : withoutInteractions(staticOnly(staticTools));
            return reserveSearchTool ? decorateForDiscovery(runtime, profile, runConfig, context, base, null) : base;
        }

        Map<String, AgentTool> dynamicByName = new LinkedHashMap<>();
        InteractionConfig interactionConfig = allowInteractions ? runtime.interactionConfig() : null;
        for (int i = 0, n = profileProviders.size(); i < n; i++) {
            collectDynamic(profileProviders.get(i).resolve(context), staticTools, dynamicByName,
                    reserveSearchTool, allowInteractions, interactionConfig);
        }
        for (int i = 0, n = runtimeProviders.size(); i < n; i++) {
            collectDynamic(runtimeProviders.get(i).resolve(context), staticTools, dynamicByName,
                    reserveSearchTool, allowInteractions, interactionConfig);
        }
        for (int i = 0, n = runProviders.size(); i < n; i++) {
            collectDynamic(runProviders.get(i).resolve(context), staticTools, dynamicByName,
                    reserveSearchTool, allowInteractions, interactionConfig);
        }
        collectDynamic(extraTools, staticTools, dynamicByName, reserveSearchTool, allowInteractions, interactionConfig);

        ResolvedToolCatalog base = freezeCatalog(staticTools, dynamicByName, filter, allowInteractions);
        return reserveSearchTool ? decorateForDiscovery(runtime, profile, runConfig, context, base, filter) : base;
    }

    private static ResolvedToolCatalog decorateForDiscovery(AgentRuntime runtime,
                                                            AgentProfile activeProfile,
                                                            EffectiveRunConfig runConfig,
                                                            ToolResolutionContext context,
                                                            ResolvedToolCatalog base,
                                                            Predicate<AgentTool> filter) {
        ToolDiscoveryConfig config = runtime.toolDiscovery();
        if (config == null || base.orderedTools.isEmpty()) {
            return base;
        }

        List<ToolDiscoveryIndex.Candidate> directTools = new ArrayList<>();
        List<ToolDiscoveryIndex.Candidate> discoverableTools = new ArrayList<>();
        for (int i = 0, n = base.orderedTools.size(); i < n; i++) {
            AgentTool tool = base.orderedTools.get(i);
            ToolDiscoveryConfig.Exposure exposure = ToolDiscoveryView.classifyRespectingHandoff(config, tool);
            ToolDiscoveryIndex.Candidate candidate = new ToolDiscoveryIndex.Candidate(tool, exposure, i);
            if (exposure.isDiscoverable()) {
                discoverableTools.add(candidate);
            } else {
                directTools.add(candidate);
            }
        }

        String activeProfileId = activeProfile != null ? activeProfile.id() : null;
        String scopeFingerprint = ToolDiscoveryState.computeScopeFingerprint(
                context != null ? context.principal() : null,
                activeProfileId);

        Supplier<AgentSession.PolicyState> effectivePolicySupplier = runConfig != null
                ? ProfileResolver.resolvePolicyStateSupplier(activeProfile, runConfig)
                : null;
        PermissionPolicy activePolicy = effectivePolicySupplier != null
                ? AgentLoop.effectivePolicyState(runtime, effectivePolicySupplier).policy()
                : null;

        // Synthesize step-private search_tools only from currently non-DENY discoverable candidates.
        List<ToolDiscoveryIndex.Candidate> initialAllowedCandidates = new ArrayList<>(discoverableTools.size());
        for (int i = 0, n = discoverableTools.size(); i < n; i++) {
            ToolDiscoveryIndex.Candidate c = discoverableTools.get(i);
            if (activePolicy == null
                    || ToolInvocationRunner.evaluatePermission(activePolicy, c.tool()) != PermissionPolicy.Decision.DENY) {
                initialAllowedCandidates.add(c);
            }
        }

        ToolSearchTool searchTool = null;
        Map<String, AgentTool> catalogMap = base.toolsByName;
        if (!initialAllowedCandidates.isEmpty()) {
            ToolSearchTool candidateSearch = new ToolSearchTool(
                    runtime, config, initialAllowedCandidates, scopeFingerprint, effectivePolicySupplier);
            if (filter == null || filter.test(candidateSearch)) {
                searchTool = candidateSearch;
                Map<String, AgentTool> copy = new LinkedHashMap<>(base.toolsByName.size() + 1);
                copy.putAll(base.toolsByName);
                copy.put(ToolDiscoveryConfig.SEARCH_TOOL_NAME, searchTool);
                catalogMap = Collections.unmodifiableMap(copy);
            }
        }

        Map<String, Map<String, Object>> state = context != null ? context.state() : Map.of();
        ToolDiscoveryView view = new ToolDiscoveryView(
                config, directTools, discoverableTools, scopeFingerprint, state, searchTool);
        return new ResolvedToolCatalog(catalogMap, base.orderedTools, view);
    }

    private static ResolvedToolCatalog freezeCatalog(Map<String, AgentTool> staticTools,
                                                     Map<String, AgentTool> dynamicByName,
                                                     Predicate<AgentTool> filter,
                                                     boolean allowInteractions) {
        List<AgentTool> sortedDynamic = dynamicByName.isEmpty()
                ? List.of()
                : new ArrayList<>(dynamicByName.values());
        if (sortedDynamic.size() > 1) {
            sortedDynamic.sort(BY_NAME);
        }

        Map<String, AgentTool> combined = new LinkedHashMap<>(staticTools.size() + sortedDynamic.size());
        for (AgentTool tool : staticTools.values()) {
            if (!allowInteractions && tool instanceof InteractionTool) {
                continue;
            }
            if (filter == null || filter.test(tool)) {
                combined.put(tool.spec().name(), tool);
            }
        }
        for (AgentTool tool : sortedDynamic) {
            if (!allowInteractions && tool instanceof InteractionTool) {
                continue;
            }
            if (filter == null || filter.test(tool)) {
                combined.put(tool.spec().name(), tool);
            }
        }

        if (combined.isEmpty()) {
            return EMPTY;
        }
        return new ResolvedToolCatalog(
                Collections.unmodifiableMap(combined),
                List.copyOf(combined.values()));
    }

    private static void collectDynamic(List<AgentTool> candidates,
                                       Map<String, AgentTool> staticTools,
                                       Map<String, AgentTool> dynamicByName,
                                       boolean reserveSearchTool,
                                       boolean allowInteractions,
                                       InteractionConfig interactionConfig) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }
        for (int i = 0, n = candidates.size(); i < n; i++) {
            AgentTool candidate = candidates.get(i);
            if (candidate == null) {
                continue;
            }
            ToolSpec spec = candidate.spec();
            if (spec == null || spec.name() == null || spec.name().isBlank()) {
                throw new IllegalArgumentException(
                        "Dynamic AgentTool must provide a non-null, non-blank ToolSpec name: " + candidate);
            }
            if (candidate instanceof InteractionTool it) {
                DefinitionDraft.validateInteractionToolDeclaration(it);
                if (!allowInteractions) {
                    continue;
                }
                if (it.kind() == InteractionKind.EXTERNAL) {
                    if (interactionConfig == null || interactionConfig.adapter(it.adapterId().trim()) == null) {
                        throw new IllegalStateException(
                                "Dynamic EXTERNAL InteractionTool '" + spec.name()
                                        + "' requires adapter '" + it.adapterId()
                                        + "' to be registered in InteractionConfig");
                    }
                    if (!interactionConfig.hasExplicitCallbackPolicy()) {
                        throw new IllegalStateException(
                                "Dynamic EXTERNAL InteractionTool '" + spec.name()
                                        + "' requires an explicit callbackPolicy in InteractionConfig");
                    }
                }
            }
            String name = spec.name();
            if (reserveSearchTool && ToolDiscoveryConfig.SEARCH_TOOL_NAME.equals(name)) {
                throw new IllegalStateException(
                        "Dynamic tool '" + name + "' conflicts with reserved tool discovery entry (RFC-032)");
            }
            if (staticTools.containsKey(name)) {
                throw new IllegalStateException(
                        "Dynamic tool '" + name + "' conflicts with statically registered tool");
            }
            AgentTool existing = dynamicByName.get(name);
            if (existing != null) {
                if (existing != candidate) {
                    throw new IllegalStateException(
                            "Duplicate dynamic tool name '" + name + "' resolved across tool providers / extraTools");
                }
                continue;
            }
            dynamicByName.put(name, candidate);
        }
    }

    AgentTool get(String name) {
        return name != null ? toolsByName.get(name) : null;
    }

    List<AgentTool> allTools() {
        return orderedTools;
    }

    List<ToolSpec> visibleSpecs(PermissionPolicy policy) {
        if (discoveryView != null) {
            return discoveryView.visibleSpecs(policy);
        }
        if (orderedTools.isEmpty()) {
            return List.of();
        }
        List<ToolSpec> specs = new ArrayList<>(orderedTools.size());
        for (int i = 0, n = orderedTools.size(); i < n; i++) {
            AgentTool tool = orderedTools.get(i);
            if (policy == null || ToolInvocationRunner.evaluatePermission(policy, tool) != PermissionPolicy.Decision.DENY) {
                specs.add(tool.spec());
            }
        }
        return specs.isEmpty() ? List.of() : List.copyOf(specs);
    }

    String catalogAppendix(PermissionPolicy policy) {
        return discoveryView != null ? discoveryView.catalogAppendix(policy) : "";
    }

    NativeToolDiscovery nativeToolDiscovery(ModelSpec model, PermissionPolicy policy) {
        return discoveryView != null ? discoveryView.nativeToolDiscovery(model, policy) : null;
    }

    static String appendCatalogAppendix(String baseSystemPrompt, String appendix) {
        return ToolDiscoveryView.appendCatalogAppendix(baseSystemPrompt, appendix);
    }

    boolean isEmpty() {
        return orderedTools.isEmpty();
    }
}
