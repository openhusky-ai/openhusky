package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResolutionContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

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

    private ResolvedToolCatalog(Map<String, AgentTool> toolsByName, List<AgentTool> orderedTools) {
        this.toolsByName = toolsByName;
        this.orderedTools = orderedTools;
    }

    static ResolvedToolCatalog staticOnly(Map<String, AgentTool> staticTools) {
        if (staticTools == null || staticTools.isEmpty()) {
            return EMPTY;
        }
        Map<String, AgentTool> immutableMap = Collections.unmodifiableMap(new LinkedHashMap<>(staticTools));
        return new ResolvedToolCatalog(immutableMap, List.copyOf(immutableMap.values()));
    }

    static ResolvedToolCatalog resolve(AgentRuntime runtime,
                                       EffectiveRunConfig runConfig,
                                       ToolResolutionContext context) {
        return resolve(runtime, null, runConfig, context);
    }

    static ResolvedToolCatalog resolve(AgentRuntime runtime,
                                       AgentProfile activeProfile,
                                       EffectiveRunConfig runConfig,
                                       ToolResolutionContext context) {
        if (activeProfile == null) {
            return resolveRoot(runtime, runConfig, context);
        }
        return resolveForProfile(runtime, activeProfile, runConfig, context);
    }

    private static ResolvedToolCatalog resolveRoot(AgentRuntime runtime,
                                                   EffectiveRunConfig runConfig,
                                                   ToolResolutionContext context) {
        List<ToolProvider> runtimeProviders = runtime.toolProviders();
        List<ToolProvider> runProviders = runConfig != null ? runConfig.toolProviders() : List.of();
        List<AgentTool> extraTools = runConfig != null ? runConfig.extraTools() : List.of();
        Predicate<AgentTool> filter = runConfig != null ? runConfig.toolFilter() : null;

        // Zero-allocation fast path when no dynamic sources or filters are active.
        if (runtimeProviders.isEmpty() && runProviders.isEmpty() && extraTools.isEmpty() && filter == null) {
            return runtime.staticToolCatalog();
        }

        Map<String, AgentTool> staticTools = runtime.tools();
        Map<String, AgentTool> dynamicByName = new LinkedHashMap<>();

        for (int i = 0, n = runtimeProviders.size(); i < n; i++) {
            collectDynamic(runtimeProviders.get(i).resolve(context), staticTools, dynamicByName);
        }
        for (int i = 0, n = runProviders.size(); i < n; i++) {
            collectDynamic(runProviders.get(i).resolve(context), staticTools, dynamicByName);
        }
        collectDynamic(extraTools, staticTools, dynamicByName);

        return freezeCatalog(staticTools, dynamicByName, filter);
    }

    private static ResolvedToolCatalog resolveForProfile(AgentRuntime runtime,
                                                         AgentProfile profile,
                                                         EffectiveRunConfig runConfig,
                                                         ToolResolutionContext context) {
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

        if (profileProviders.isEmpty()
                && runtimeProviders.isEmpty()
                && runProviders.isEmpty()
                && extraTools.isEmpty()
                && filter == null) {
            return staticOnly(staticTools);
        }

        Map<String, AgentTool> dynamicByName = new LinkedHashMap<>();
        for (int i = 0, n = profileProviders.size(); i < n; i++) {
            collectDynamic(profileProviders.get(i).resolve(context), staticTools, dynamicByName);
        }
        for (int i = 0, n = runtimeProviders.size(); i < n; i++) {
            collectDynamic(runtimeProviders.get(i).resolve(context), staticTools, dynamicByName);
        }
        for (int i = 0, n = runProviders.size(); i < n; i++) {
            collectDynamic(runProviders.get(i).resolve(context), staticTools, dynamicByName);
        }
        collectDynamic(extraTools, staticTools, dynamicByName);

        return freezeCatalog(staticTools, dynamicByName, filter);
    }

    private static ResolvedToolCatalog freezeCatalog(Map<String, AgentTool> staticTools,
                                                     Map<String, AgentTool> dynamicByName,
                                                     Predicate<AgentTool> filter) {
        List<AgentTool> sortedDynamic = dynamicByName.isEmpty()
                ? List.of()
                : new ArrayList<>(dynamicByName.values());
        if (sortedDynamic.size() > 1) {
            sortedDynamic.sort(BY_NAME);
        }

        Map<String, AgentTool> combined = new LinkedHashMap<>(staticTools.size() + sortedDynamic.size());
        for (AgentTool tool : staticTools.values()) {
            if (filter == null || filter.test(tool)) {
                combined.put(tool.spec().name(), tool);
            }
        }
        for (AgentTool tool : sortedDynamic) {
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
                                       Map<String, AgentTool> dynamicByName) {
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
            String name = spec.name();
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

    boolean isEmpty() {
        return orderedTools.isEmpty();
    }
}
