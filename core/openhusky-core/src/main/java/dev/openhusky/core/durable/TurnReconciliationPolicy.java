package dev.openhusky.core.durable;

import dev.openhusky.core.tool.Principal;

/**
 * Privileged authorization policy governing operator reconciliation of uncertain tool side effects
 * (RFC-028 §6.2, §8). Distinct from tenant-wide {@code SessionAccessPolicy} and defaults to
 * {@link #denyAll()} (fail-closed).
 */
@FunctionalInterface
public interface TurnReconciliationPolicy {

    boolean canReconcile(
            Principal operator,
            TurnRecord turn,
            UnknownEffectInfo unknownEffect,
            ReconciliationResolution resolution
    );

    static TurnReconciliationPolicy denyAll() {
        return (operator, turn, unknownEffect, resolution) -> false;
    }

    static TurnReconciliationPolicy allowAll() {
        return (operator, turn, unknownEffect, resolution) -> true;
    }
}
