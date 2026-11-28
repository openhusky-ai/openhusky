package io.github.huskyruntime.ai.catalog;

import io.github.huskyruntime.ai.model.CostBreakdown;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.TokenUsage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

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
}
