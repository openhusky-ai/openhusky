package dev.openhusky.eval;

/**
 * Policy applied by {@link ReplayToolInterceptor} when an invoked tool call does not match
 * any remaining stub in the loaded trajectory cassette(s) and is not explicitly whitelisted via
 * {@link ReplayToolInterceptor.Builder#allowPassthrough(String...)}.
 */
public enum ReplayMissPolicy {
    /** Fail-closed: throw {@link ReplayMissException} with expected-vs-actual diff without invoking the real tool. */
    FAIL_CLOSED_THROW,
    /** Fail-closed: return a deterministic error {@link dev.openhusky.core.tool.ToolResult} without invoking the real tool. */
    FAIL_CLOSED_ERROR
}
