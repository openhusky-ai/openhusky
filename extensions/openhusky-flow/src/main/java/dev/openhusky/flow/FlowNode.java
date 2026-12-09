package dev.openhusky.flow;

/**
 * Composable deterministic orchestration unit operating on a shared {@link FlowContext}.
 */
@FunctionalInterface
public interface FlowNode {

    /**
     * Stable human-readable node name used for observers, branch keys, and derived child session IDs.
     */
    default String name() {
        return getClass().getSimpleName();
    }

    FlowResult execute(FlowContext context);
}
