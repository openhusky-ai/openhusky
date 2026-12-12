package dev.openhusky.core.durable;

/**
 * Irreversible input guardrail decision recorded inside {@link ContinuationCheckpoint} (RFC-028 §5.1).
 */
public enum GuardrailDecision {
    NONE,
    ALLOW,
    BLOCK_OMITTED,
    BLOCK_REDACTED,
    BLOCK_REFUSAL
}
