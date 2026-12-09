package dev.openhusky.eval;

/**
 * Execution and replay mode for an {@link EvalSetCase}.
 */
public enum ReplayMode {
    /** Execute live against the target AgentRuntime without cassette stubbing. */
    LIVE,
    /** Default when cassettePath is set: candidate AgentRuntime LLM + fail-closed ReplayToolInterceptor/ReplayToolProvider. */
    TOOL_REPLAY,
    /** 100% offline deterministic replay: ReplayLlmProvider + ReplayToolInterceptor + ReplayToolProvider from cassette. */
    FULL_OFFLINE
}
