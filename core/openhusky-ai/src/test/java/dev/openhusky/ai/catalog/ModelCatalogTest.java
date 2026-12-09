package dev.openhusky.ai.catalog;

import dev.openhusky.ai.model.CostBreakdown;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelCatalogTest {

    @Test
    void builtInModelsAreQueryableAndHaveValidLimits() {
        ModelCatalog catalog = ModelCatalog.defaults();

        ModelSpec gpt4o = catalog.require("gpt-4o");
        ModelSpec sonnet = catalog.require("claude-sonnet-4-20250514");
        ModelSpec deepseek = catalog.require("deepseek-chat");
        ModelSpec deepseekR1 = catalog.require("deepseek-reasoner");

        assertEquals("openai", gpt4o.provider());
        assertEquals(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, gpt4o.protocol());
        assertEquals("anthropic", sonnet.provider());
        assertEquals(ModelSpec.Protocol.ANTHROPIC_MESSAGES, sonnet.protocol());
        assertEquals("deepseek", deepseek.provider());
        assertTrue(deepseekR1.capabilities().thinking());

        assertFalse(catalog.all().isEmpty());
        for (ModelSpec spec : catalog.all()) {
            assertTrue(spec.contextWindow() > spec.maxOutputTokens(),
                    () -> "Expected contextWindow > maxOutputTokens for " + spec.id());
            assertTrue(spec.maxOutputTokens() > 0,
                    () -> "Expected maxOutputTokens > 0 for " + spec.id());
        }
        assertTrue(catalog.find("non-existent-model").isEmpty());
    }

    @Test
    void customRegistrationOverridesBuiltInWithoutMutatingFreshDefaults() {
        ModelCatalog catalog = ModelCatalog.defaults();
        ModelSpec custom = new ModelSpec(
                "gpt-4o",
                "litellm",
                ModelSpec.Protocol.LITELLM_PROXY,
                256_000,
                32_000,
                ModelSpec.Capabilities.full(),
                new ModelSpec.Pricing(1.0, 2.0, 0.25, 0.5)
        );
        catalog.register(custom);

        ModelSpec overridden = catalog.require("gpt-4o");
        assertEquals("litellm", overridden.provider());
        assertEquals(256_000, overridden.contextWindow());

        // Fresh catalog still has original built-in spec.
        assertEquals("openai", ModelCatalog.defaults().require("gpt-4o").provider());
    }

    @Test
    void calculateCostComputesExactBigDecimalWithoutFloatingPointDrift() {
        ModelCatalog catalog = ModelCatalog.defaults();
        ModelSpec claude = catalog.require("claude-sonnet-4-20250514");
        // Pricing: input=3.00, output=15.00, cacheRead=0.30, cacheWrite=3.75 per 1M
        TokenUsage usage = new TokenUsage(100_000, 20_000, 500_000, 10_000);

        CostBreakdown cost = catalog.calculateCost(claude, usage);
        // 100k * 3.00 / 1M = 0.30
        // 20k * 15.00 / 1M = 0.30
        // 500k * 0.30 / 1M = 0.15
        // 10k * 3.75 / 1M = 0.0375
        // Total = 0.7875
        assertEquals(0, new BigDecimal("0.30").compareTo(cost.inputCostUsd()));
        assertEquals(0, new BigDecimal("0.30").compareTo(cost.outputCostUsd()));
        assertEquals(0, new BigDecimal("0.15").compareTo(cost.cacheReadCostUsd()));
        assertEquals(0, new BigDecimal("0.0375").compareTo(cost.cacheWriteCostUsd()));
        assertEquals(0, new BigDecimal("0.7875").compareTo(cost.totalCostUsd()));
    }

    @Test
    void builtInJsonIncludesAllLegacyNineteenIdsAndMainstream2026Models() {
        ModelCatalog catalog = ModelCatalog.defaults();
        List<String> legacyIds = List.of(
                "gpt-4o", "gpt-4o-mini", "gpt-4.1", "gpt-4.1-mini", "gpt-5", "gpt-5-mini", "o3", "o4-mini",
                "claude-sonnet-4-20250514", "claude-opus-4-20250514", "claude-3-7-sonnet-20250219",
                "claude-3-5-sonnet-20241022", "claude-3-5-haiku-20241022", "claude-haiku-4-5-20251001",
                "claude-sonnet-4-5-20250929", "deepseek-chat", "deepseek-reasoner",
                "gemini-2.5-pro", "gemini-2.5-flash"
        );
        for (String id : legacyIds) {
            assertTrue(catalog.find(id).isPresent(), () -> "Missing legacy built-in model: " + id);
        }
        // New 2025-2026 mainstream & domestic models
        for (String id : List.of("gpt-4.1-nano", "gpt-5-nano", "o3-mini", "claude-opus-4-1-20250805",
                "gemini-2.5-flash-lite", "gemini-2.0-flash", "qwen3-max", "qwen-plus", "qwen3-coder-plus",
                "glm-4.5", "doubao-seed-1-6", "doubao-1-5-pro-32k", "mistral-large-latest")) {
            assertTrue(catalog.find(id).isPresent(), () -> "Missing 2025-2026 model: " + id);
        }
    }

    @Test
    void threeTierSmartResolutionHandlesGatewayPrefixesBedrockRegionsAndSnapshots() {
        ModelCatalog catalog = ModelCatalog.defaults();

        assertEquals("gpt-4o", catalog.require("openai/gpt-4o").id());
        assertEquals("claude-sonnet-4-5-20250929",
                catalog.require("openrouter/anthropic/claude-sonnet-4-5:thinking").id());
        assertEquals("claude-sonnet-4-20250514",
                catalog.require("us.anthropic.claude-sonnet-4-20250514-v1:0").id());
        assertEquals("gemini-2.5-pro",
                catalog.require("publishers/google/models/gemini-2.5-pro").id());
        assertEquals("gpt-4o", catalog.require("gpt-4o-2024-11-20").id());
        assertEquals("claude-sonnet-4-5-20250929", catalog.require("claude-sonnet-4-5").id());
        assertEquals("doubao-seed-1-6-250615", catalog.require("doubao-seed-1-6").id());
        assertEquals("gemini-2.5-pro", catalog.require("gemini-2.5-pro-preview-05-06").id());
        assertTrue(catalog.find("my-custom-finetune-v1").isEmpty());

        // Custom exact registration wins over prefix stripping
        ModelSpec exactPrefixed = new ModelSpec("openai/gpt-4o", "openrouter",
                ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 64_000, 8_192,
                ModelSpec.Capabilities.standard(), new ModelSpec.Pricing(9.0, 18.0, 0.0, 0.0));
        catalog.register(exactPrefixed);
        assertEquals("openrouter", catalog.require("openai/gpt-4o").provider());
        assertEquals(64_000, catalog.require("openai/gpt-4o").contextWindow());

        // Cost calculation inherits smart lookup
        CostBreakdown cost = ModelCatalog.defaults().calculateCost(
                "openai/gpt-4o-2024-11-20", new TokenUsage(1_000_000, 100_000, 0, 0));
        assertTrue(cost.totalCostUsd().compareTo(BigDecimal.ZERO) > 0);
        assertEquals(0, new BigDecimal("3.50").compareTo(cost.totalCostUsd()));

        // ModelSpec.withId preserves metadata while swapping wire ID
        ModelSpec canonical = ModelCatalog.defaults().require("gpt-4o");
        assertSame(canonical, canonical.withId("gpt-4o"));
        ModelSpec wire = canonical.withId("openai/gpt-4o");
        assertEquals("openai/gpt-4o", wire.id());
        assertEquals(canonical.contextWindow(), wire.contextWindow());
        assertEquals(canonical.pricing(), wire.pricing());
    }

    @Test
    void fromJsonAndMergeFromJsonSupportWrappedAndArrayAndFailAtomically(@TempDir Path tempDir) throws Exception {
        String wrappedJson = """
                {
                  "schemaVersion": 1,
                  "models": [
                    {
                      "id": "enterprise-custom-1",
                      "provider": "corp",
                      "protocol": "OPENAI_CHAT_COMPLETIONS",
                      "contextWindow": 512000,
                      "maxOutputTokens": 16384,
                      "capabilities": { "toolCalling": true, "thinking": true, "vision": false, "promptCaching": true },
                      "pricing": { "inputPerMillionUsd": 0.5, "outputPerMillionUsd": 1.5 },
                      "aliases": ["corp-default"]
                    }
                  ]
                }
                """;
        ModelCatalog fromStr = ModelCatalog.fromJson(wrappedJson);
        assertEquals(1, fromStr.all().size());
        assertEquals("enterprise-custom-1", fromStr.require("corp-default").id());

        // Bare array via InputStream & Path override built-in pricing
        String arrayOverride = """
                [
                  {
                    "id": "gpt-4o",
                    "provider": "azure-openai",
                    "protocol": "OPENAI_CHAT_COMPLETIONS",
                    "contextWindow": 128000,
                    "maxOutputTokens": 16384,
                    "pricing": { "inputPerMillionUsd": 1.00, "outputPerMillionUsd": 4.00 }
                  }
                ]
                """;
        ModelCatalog catalog = ModelCatalog.defaults();
        catalog.mergeFromJson(new ByteArrayInputStream(arrayOverride.getBytes(StandardCharsets.UTF_8)));
        assertEquals("azure-openai", catalog.require("gpt-4o").provider());
        assertEquals(1.00, catalog.require("gpt-4o").pricing().inputPerMillionUsd());

        Path jsonFile = tempDir.resolve("extra-models.json");
        Files.writeString(jsonFile, wrappedJson, StandardCharsets.UTF_8);
        catalog.mergeFromJson(jsonFile);
        assertEquals("enterprise-custom-1", catalog.require("corp-default").id());

        // Atomic failure: 1st entry valid, 2nd entry invalid -> catalog unchanged!
        String partialBadJson = """
                [
                  { "id": "should-not-stick", "provider": "corp", "protocol": "CUSTOM", "contextWindow": 1000, "maxOutputTokens": 100 },
                  { "id": "bad-entry", "provider": "corp", "protocol": "NO_SUCH_PROTOCOL", "contextWindow": 1000, "maxOutputTokens": 100 }
                ]
                """;
        assertThrows(IllegalArgumentException.class, () -> catalog.mergeFromJson(partialBadJson));
        assertTrue(catalog.find("should-not-stick").isEmpty());
    }
}
