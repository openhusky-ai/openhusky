package dev.openhusky.ai.model;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable typed metadata attached to {@link ChatRequest} when native client-executed tool
 * search/loading is enabled for the target {@link ModelSpec} (RFC-032 §4.1–§4.2).
 *
 * <p>{@link ChatRequest#tools()} always retains the generic view for context-budget estimation and
 * protocol fallback. This metadata is cleared automatically by {@link ChatRequest#withModel(ModelSpec)}
 * whenever the routed model differs from {@link #boundModel()}.</p>
 */
public record NativeToolDiscovery(
        ModelSpec boundModel,
        ToolSpec searchTool,
        List<ToolSpec> deferredTools,
        List<String> activeToolNames,
        Map<String, String> activeOrigins
) {
    public NativeToolDiscovery {
        boundModel = Objects.requireNonNull(boundModel, "boundModel");
        searchTool = Objects.requireNonNull(searchTool, "searchTool");
        deferredTools = deferredTools == null ? List.of() : List.copyOf(deferredTools);
        activeToolNames = activeToolNames == null ? List.of() : List.copyOf(activeToolNames);
        activeOrigins = activeOrigins == null ? Map.of() : Map.copyOf(activeOrigins);
    }

    /**
     * Returns {@code true} only when {@code model} uses {@code requiredProtocol} and equals
     * the {@link #boundModel()} this native view was constructed for.
     */
    public boolean appliesTo(ModelSpec model, ModelSpec.Protocol requiredProtocol) {
        return model != null
                && model.protocol() == requiredProtocol
                && Objects.equals(boundModel, model);
    }
}
