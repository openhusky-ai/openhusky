package dev.openhusky.core.runtime;

import dev.openhusky.core.durable.UnknownEffectInfo;

import java.util.Objects;

/**
 * Package-private control-flow exception raised when a dispatched non-{@code AUTO_RETRY} tool
 * invocation encounters an uncertain timeout/interrupt and must suspend fail-closed for operator
 * reconciliation (RFC-028 §6.2).
 */
final class ToolUnknownEffectException extends RuntimeException {

    private final UnknownEffectInfo unknownEffect;

    ToolUnknownEffectException(UnknownEffectInfo unknownEffect, String message) {
        super(message);
        this.unknownEffect = Objects.requireNonNull(unknownEffect, "unknownEffect");
    }

    UnknownEffectInfo unknownEffect() {
        return unknownEffect;
    }
}
