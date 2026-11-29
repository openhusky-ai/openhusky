package dev.openhusky.examples.common;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Auto-detects live LLM credentials from environment variables and falls back cleanly
 * to deterministic offline scripted providers when no API key is configured or {@code --mock} is set.
 */
public final class DemoProviderFactory {

    public record ProviderSelection(
            LlmProvider provider,
            ModelSpec model,
            boolean live,
            String mode,
            String providerId,
            String modelId,
            String displayLabel
    ) {}

    private DemoProviderFactory() {}

    public static ProviderSelection select(
            boolean forceMock,
            Supplier<LlmProvider> scriptedSupplier,
            ModelSpec scriptedModel
    ) {
        return select(forceMock, scriptedSupplier, scriptedModel, System.getenv());
    }

    static ProviderSelection select(
            boolean forceMock,
            Supplier<LlmProvider> scriptedSupplier,
            ModelSpec scriptedModel,
            Map<String, String> env
    ) {
        Objects.requireNonNull(scriptedSupplier, "scriptedSupplier");
        Objects.requireNonNull(scriptedModel, "scriptedModel");
        if (forceMock || env == null) {
            return offline(scriptedSupplier.get(), scriptedModel);
        }

        String openHuskyKey = nonBlank(env.get("OPENHUSKY_API_KEY"));
        if (openHuskyKey != null) {
            return buildCustomOrOpenAi(openHuskyKey, env);
        }

        String openAiKey = nonBlank(env.get("OPENAI_API_KEY"));
        if (openAiKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("OPENAI_BASE_URL"), Providers.DEFAULT_OPENAI_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("OPENAI_MODEL"), "gpt-4o-mini");
            ModelSpec model = resolveModel(modelId, "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS);
            return live(Providers.openai(openAiKey, baseUrl), model);
        }

        String anthropicKey = nonBlank(env.get("ANTHROPIC_API_KEY"));
        if (anthropicKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("ANTHROPIC_BASE_URL"), Providers.DEFAULT_ANTHROPIC_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("ANTHROPIC_MODEL"), "claude-sonnet-4-20250514");
            ModelSpec model = resolveModel(modelId, "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES);
            return live(Providers.anthropic(anthropicKey, baseUrl), model);
        }

        String deepseekKey = nonBlank(env.get("DEEPSEEK_API_KEY"));
        if (deepseekKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("DEEPSEEK_BASE_URL"), Providers.DEFAULT_DEEPSEEK_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("DEEPSEEK_MODEL"), "deepseek-chat");
            ModelSpec model = resolveModel(modelId, "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS);
            return live(Providers.deepseek(deepseekKey, baseUrl), model);
        }

        String geminiKey = nonBlank(env.get("GEMINI_API_KEY"));
        if (geminiKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("GEMINI_BASE_URL"), Providers.DEFAULT_GEMINI_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("GEMINI_MODEL"), "gemini-2.5-flash");
            ModelSpec model = resolveModel(modelId, "google", ModelSpec.Protocol.GOOGLE_GEMINI);
            return live(Providers.gemini(geminiKey, baseUrl), model);
        }

        return offline(scriptedSupplier.get(), scriptedModel);
    }

    private static ProviderSelection buildCustomOrOpenAi(String apiKey, Map<String, String> env) {
        String providerId = nonBlankOrDefault(env.get("OPENHUSKY_PROVIDER"), "openai").toLowerCase(Locale.ROOT);
        String modelId = nonBlankOrDefault(env.get("OPENHUSKY_MODEL"), switch (providerId) {
            case "anthropic" -> "claude-sonnet-4-20250514";
            case "deepseek" -> "deepseek-chat";
            case "google", "gemini" -> "gemini-2.5-flash";
            default -> "gpt-4o-mini";
        });
        LlmProvider provider = switch (providerId) {
            case "anthropic" -> Providers.anthropic(apiKey,
                    nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_ANTHROPIC_BASE_URL));
            case "deepseek" -> Providers.deepseek(apiKey,
                    nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_DEEPSEEK_BASE_URL));
            case "google", "gemini" -> Providers.gemini(apiKey,
                    nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_GEMINI_BASE_URL));
            default -> {
                String baseUrl = nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_OPENAI_BASE_URL);
                yield new dev.openhusky.ai.transport.OpenAiChatCompletionsProvider(
                        ProviderConfig.builder(providerId, baseUrl).apiKey(apiKey).build());
            }
        };
        ModelSpec.Protocol protocol = switch (providerId) {
            case "anthropic" -> ModelSpec.Protocol.ANTHROPIC_MESSAGES;
            case "google", "gemini" -> ModelSpec.Protocol.GOOGLE_GEMINI;
            default -> ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        };
        ModelSpec model = resolveModel(modelId, providerId, protocol);
        return live(provider, model);
    }

    private static ModelSpec resolveModel(String modelId, String providerId, ModelSpec.Protocol protocol) {
        return ModelCatalog.defaults().find(modelId)
                .orElseGet(() -> new ModelSpec(
                        modelId,
                        providerId,
                        protocol,
                        128_000,
                        8_192,
                        ModelSpec.Capabilities.full(),
                        ModelSpec.Pricing.ZERO
                ));
    }

    private static ProviderSelection offline(LlmProvider provider, ModelSpec model) {
        return new ProviderSelection(
                provider,
                model,
                false,
                "mock",
                "scripted",
                model.id(),
                "Offline Demo"
        );
    }

    private static ProviderSelection live(LlmProvider provider, ModelSpec model) {
        return new ProviderSelection(
                provider,
                model,
                true,
                "live",
                model.provider(),
                model.id(),
                "Live · " + model.provider() + "/" + model.id()
        );
    }

    private static String nonBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        String trimmed = nonBlank(value);
        return trimmed != null ? trimmed : fallback;
    }
}
