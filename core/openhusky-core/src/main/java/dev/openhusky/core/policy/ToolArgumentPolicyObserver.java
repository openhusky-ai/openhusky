package dev.openhusky.core.policy;

/**
 * Optional low-overhead observer for argument-level permission policy evaluations (RFC-034 §4).
 *
 * <p>Telemetry backends such as {@code openhusky-otel} MUST export only the bounded enum fields
 * ({@link Observation#decision()}, {@link Observation#stage()}, {@link Observation#reason()}) as
 * metric labels and MUST NEVER attach {@code ruleId}, tool arguments, principals, state, or
 * exception messages as metric dimensions.</p>
 */
@FunctionalInterface
public interface ToolArgumentPolicyObserver {

    void onDecision(Observation observation);

    enum Stage {
        PRE_APPROVAL,
        MODIFIED_ARGS,
        PRE_DISPATCH,
        RECOVERY,
        INTERACTION_READ,
        INTERACTION_ANSWER,
        INTERACTION_DISPATCH,
        INTERACTION_DISCLOSURE
    }

    enum Reason {
        NONE,
        RULE_ALLOW,
        RULE_REQUIRE_APPROVAL,
        RULE_DENY,
        BASE_DENY,
        BASE_REQUIRE_APPROVAL,
        POLICY_ERROR,
        POLICY_CHANGED,
        CONTEXT_MISMATCH,
        MISSING_MARKER,
        INTERCEPTOR_MODIFIED,
        INTERCEPTOR_REQUIRES_APPROVAL,
        NON_SERIALIZABLE_ARGS,
        PRINCIPAL_MISMATCH,
        PROFILE_MISMATCH
    }

    record Observation(
            PermissionPolicy.Decision decision,
            Stage stage,
            Reason reason,
            String ruleId,
            long durationNanos
    ) {}
}
