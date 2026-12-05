package dev.openhusky.eval;

/**
 * Matching mode for {@link TrajectoryAssertions#assertToolTrajectory}.
 */
public enum ToolMatchMode {
    /** Actual tool sequence must match expected calls in exact order and count. */
    EXACT,
    /** Expected calls must appear in order as a subsequence of actual calls (extra calls allowed). */
    IN_ORDER,
    /** Expected calls must match actual calls as a multiset regardless of execution order. */
    ANY_ORDER
}
