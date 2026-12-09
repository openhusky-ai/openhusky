package dev.openhusky.ai.model;

import java.util.Objects;

/**
 * Describes a concrete model's capabilities, context limits, and pricing metadata.
 * Context compaction and prompt caching derive thresholds from this spec instead of global constants.
 */
public record ModelSpec(
        String id,
        String provider,
        Protocol protocol,
        int contextWindow,
        int maxOutputTokens,
        Capabilities capabilities,
        Pricing pricing
) {
    public enum Protocol {
        OPENAI_RESPONSES,
        OPENAI_CHAT_COMPLETIONS,
        ANTHROPIC_MESSAGES,
        GOOGLE_GEMINI,
        LITELLM_PROXY,
        CUSTOM
    }

    public record Capabilities(
            boolean toolCalling,
            boolean thinking,
            boolean vision,
            boolean promptCaching
    ) {
        public static Capabilities full() {
            return new Capabilities(true, true, true, true);
        }

        public static Capabilities standard() {
            return new Capabilities(true, false, true, false);
        }
    }

    public record Pricing(
            double inputPerMillionUsd,
            double outputPerMillionUsd,
            double cacheReadPerMillionUsd,
            double cacheWritePerMillionUsd
    ) {
        public static final Pricing ZERO = new Pricing(0.0, 0.0, 0.0, 0.0);
    }

    public ModelSpec {
        id = Objects.requireNonNull(id, "id");
        provider = provider == null ? "custom" : provider;
        protocol = protocol == null ? Protocol.CUSTOM : protocol;
        if (contextWindow <= 0) {
            throw new IllegalArgumentException("contextWindow must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
        capabilities = capabilities == null ? Capabilities.standard() : capabilities;
        pricing = pricing == null ? Pricing.ZERO : pricing;
    }

    /**
     * Returns a copy of this spec with a different wire model ID (or {@code this} if already equal).
     */
    public ModelSpec withId(String newId) {
        Objects.requireNonNull(newId, "newId");
        if (this.id.equals(newId)) {
            return this;
        }
        return new ModelSpec(newId, provider, protocol, contextWindow, maxOutputTokens, capabilities, pricing);
    }

    public static ModelSpec custom(String id, int contextWindow, int maxOutputTokens) {
        return new ModelSpec(id, "custom", Protocol.CUSTOM, contextWindow, maxOutputTokens,
                Capabilities.full(), Pricing.ZERO);
    }
}
