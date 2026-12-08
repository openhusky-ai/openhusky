package dev.openhusky.core.runtime;

import dev.openhusky.session.SessionProjection;

import java.util.Map;
import java.util.Set;

/**
 * Step-scoped immutable snapshot captured once from {@link SessionProjection} under an active
 * {@code SessionLease} to avoid redundant full-branch reads during tool batch execution and HITL approval checks.
 */
record StepProjectionSnapshot(
        Map<String, Map<String, Object>> state,
        Map<String, Set<String>> approvedToolsByPolicy,
        long policyGeneration
) {
    StepProjectionSnapshot {
        state = state == null ? Map.of() : state;
        approvedToolsByPolicy = approvedToolsByPolicy == null ? Map.of() : approvedToolsByPolicy;
    }

    static StepProjectionSnapshot from(SessionProjection projection, long policyGeneration) {
        return new StepProjectionSnapshot(
                projection.state(),
                projection.approvedToolsByPolicy(),
                policyGeneration
        );
    }

    boolean matchesPolicyGeneration(long currentGeneration) {
        return this.policyGeneration == currentGeneration;
    }

    boolean isToolApprovedForPolicy(String policyFingerprint, String toolName) {
        Set<String> granted = approvedToolsByPolicy.get(policyFingerprint);
        return granted != null && (granted.contains(toolName) || granted.contains("*"));
    }
}
