package io.github.huskyruntime.ai.catalog;

import io.github.huskyruntime.ai.model.CostBreakdown;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.TokenUsage;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe registry of known {@link ModelSpec} metadata (context limits, capabilities, and pricing).
 */
public final class ModelCatalog {

    private static final Map<String, ModelSpec> BUILT_IN_MODELS;

    static {
        Map<String, ModelSpec> specs = new LinkedHashMap<>();
        // OpenAI
        putSpec(specs, new ModelSpec(
                "gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384,
                new ModelSpec.Capabilities(true, false, true, true),
                new ModelSpec.Pricing(2.50, 10.00, 1.25, 0.0)));
        putSpec(specs, new ModelSpec(
                "gpt-4o-mini", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384,
                new ModelSpec.Capabilities(true, false, true, true),
                new ModelSpec.Pricing(0.15, 0.60, 0.075, 0.0)));
        putSpec(specs, new ModelSpec(
                "gpt-4.1", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                1_047_576, 32_768,
                new ModelSpec.Capabilities(true, false, true, true),
                new ModelSpec.Pricing(2.00, 8.00, 0.50, 0.0)));
        putSpec(specs, new ModelSpec(
                "gpt-4.1-mini", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                1_047_576, 32_768,
                new ModelSpec.Capabilities(true, false, true, true),
                new ModelSpec.Pricing(0.40, 1.60, 0.10, 0.0)));
        putSpec(specs, new ModelSpec(
                "gpt-5", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                400_000, 128_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(1.25, 10.00, 0.125, 0.0)));
        putSpec(specs, new ModelSpec(
                "gpt-5-mini", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                400_000, 128_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(0.25, 2.00, 0.025, 0.0)));
        putSpec(specs, new ModelSpec(
                "o3", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                200_000, 100_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(2.00, 8.00, 0.50, 0.0)));
        putSpec(specs, new ModelSpec(
                "o4-mini", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                200_000, 100_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(1.10, 4.40, 0.275, 0.0)));

        // Anthropic
        putSpec(specs, new ModelSpec(
                "claude-sonnet-4-20250514", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 64_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(3.00, 15.00, 0.30, 3.75)));
        putSpec(specs, new ModelSpec(
                "claude-opus-4-20250514", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 32_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(15.00, 75.00, 1.50, 18.75)));
        putSpec(specs, new ModelSpec(
                "claude-3-7-sonnet-20250219", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 64_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(3.00, 15.00, 0.30, 3.75)));
        putSpec(specs, new ModelSpec(
                "claude-3-5-sonnet-20241022", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 8_192,
                new ModelSpec.Capabilities(true, false, true, true),
                new ModelSpec.Pricing(3.00, 15.00, 0.30, 3.75)));
        putSpec(specs, new ModelSpec(
                "claude-3-5-haiku-20241022", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 8_192,
                new ModelSpec.Capabilities(true, false, true, true),
                new ModelSpec.Pricing(0.80, 4.00, 0.08, 1.00)));
        putSpec(specs, new ModelSpec(
                "claude-haiku-4-5-20251001", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 64_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(1.00, 5.00, 0.10, 1.25)));
        putSpec(specs, new ModelSpec(
                "claude-sonnet-4-5-20250929", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 64_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(3.00, 15.00, 0.30, 3.75)));

        // DeepSeek
        putSpec(specs, new ModelSpec(
                "deepseek-chat", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 8_192,
                new ModelSpec.Capabilities(true, true, false, true),
                new ModelSpec.Pricing(0.27, 1.10, 0.07, 0.0)));
        putSpec(specs, new ModelSpec(
                "deepseek-reasoner", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 64_000,
                new ModelSpec.Capabilities(true, true, false, true),
                new ModelSpec.Pricing(0.55, 2.19, 0.14, 0.0)));

        // Google Gemini (catalog metadata)
        putSpec(specs, new ModelSpec(
                "gemini-2.5-pro", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(1.25, 10.00, 0.31, 0.0)));
        putSpec(specs, new ModelSpec(
                "gemini-2.5-flash", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(0.15, 0.60, 0.0375, 0.0)));

        BUILT_IN_MODELS = Map.copyOf(specs);
    }

    private final ConcurrentMap<String, ModelSpec> models;

    private ModelCatalog(Map<String, ModelSpec> initial) {
        this.models = new ConcurrentHashMap<>(initial);
    }

    /**
     * Returns a thread-safe catalog pre-populated with built-in OpenAI, Anthropic, DeepSeek, and Gemini models.
     */
    public static ModelCatalog defaults() {
        return new ModelCatalog(BUILT_IN_MODELS);
    }

    /**
     * Returns an empty thread-safe catalog.
     */
    public static ModelCatalog empty() {
        return new ModelCatalog(Map.of());
    }

    public Optional<ModelSpec> find(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(models.get(modelId));
    }

    public ModelSpec require(String modelId) {
        return find(modelId).orElseThrow(() -> new IllegalArgumentException("Unknown model in catalog: " + modelId));
    }

    public void register(ModelSpec spec) {
        Objects.requireNonNull(spec, "spec");
        models.put(spec.id(), spec);
    }

    public Collection<ModelSpec> all() {
        return List.copyOf(models.values());
    }

    public CostBreakdown calculateCost(ModelSpec spec, TokenUsage usage) {
        return spec == null ? CostBreakdown.ZERO : CostBreakdown.calculate(spec.pricing(), usage);
    }

    public CostBreakdown calculateCost(String modelId, TokenUsage usage) {
        return find(modelId).map(spec -> calculateCost(spec, usage)).orElse(CostBreakdown.ZERO);
    }

    private static void putSpec(Map<String, ModelSpec> map, ModelSpec spec) {
        map.put(spec.id(), spec);
    }
}
