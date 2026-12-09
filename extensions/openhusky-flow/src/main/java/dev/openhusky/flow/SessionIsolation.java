package dev.openhusky.flow;

/**
 * Session-sharing mode for {@link AgentFlowNode}.
 */
public enum SessionIsolation {
    /** Reuse the current {@link FlowContext#sessionId()} (default for sequential top-level nodes). */
    SHARED,
    /** Always spawn a derived child session ID isolated from the parent session. */
    ISOLATED
}
