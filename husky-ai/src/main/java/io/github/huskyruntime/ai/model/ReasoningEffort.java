package io.github.huskyruntime.ai.model;

/**
 * Provider-agnostic reasoning / extended thinking intensity knob (modeled after pi-ai).
 * Individual wire transports translate this into provider-specific fields
 * (e.g. Anthropic thinking.budget_tokens, OpenAI reasoning.effort).
 */
public enum ReasoningEffort {
    NONE,
    MINIMAL,
    LOW,
    MEDIUM,
    HIGH,
    XHIGH
}
