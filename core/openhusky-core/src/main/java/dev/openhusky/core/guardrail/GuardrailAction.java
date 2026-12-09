package dev.openhusky.core.guardrail;

/**
 * Enforcement action taken by a guardrail when content triggers a policy rule.
 */
public enum GuardrailAction {
    MODIFY,
    BLOCK
}
