package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.gateway.CostTrackerInterceptor;
import io.github.huskyruntime.ai.gateway.RetryInterceptor;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.OpenAiChatCompletionsProvider;
import io.github.huskyruntime.ai.transport.Providers;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end live smoke test for {@code husky-core} wiring {@link AgentRuntime},
 * {@link Providers#litellm(String, String)}, {@link RetryInterceptor},
 * {@link CostTrackerInterceptor}, and a real {@link AgentTool}.
 */
@Tag("live")
class LiteLLMCoreLiveTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void agentRuntimeMultiStepToolCallingSmoke() throws Exception {
        String baseUrl = System.getenv("LITELLM_BASE_URL");
        String apiKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(baseUrl != null && !baseUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "LITELLM_API_KEY not set");

        String modelId = "deepseek-v4-1-flash-1017";
        ModelSpec model = new ModelSpec(
                modelId,
                "litellm",
                ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000,
                16_384,
                new ModelSpec.Capabilities(true, false, false, true),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0)
        );
        ModelCatalog catalog = ModelCatalog.empty();
        catalog.register(model);

        OpenAiChatCompletionsProvider provider = Providers.litellm(baseUrl, apiKey);
        RetryInterceptor retry = RetryInterceptor.builder()
                .maxRetries(2)
                .initialBackoff(Duration.ofMillis(250))
                .build();
        CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, null);

        LlmClient llmClient = LlmClient.of(provider)
                .withInterceptor(costTracker)
                .withInterceptor(retry);

        AtomicInteger toolExecutions = new AtomicInteger();
        ToolSpec inventorySpec = new ToolSpec(
                "lookup_inventory",
                "Look up warehouse stock count and unit price for a SKU.",
                MAPPER.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "sku": { "type": "string", "description": "Product SKU code" }
                          },
                          "required": ["sku"]
                        }
                        """)
        );
        AgentTool inventoryTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return inventorySpec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL_SAFE;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                toolExecutions.incrementAndGet();
                String sku = String.valueOf(arguments.getOrDefault("sku", ""));
                return ToolResult.ok("{\"sku\":\"" + sku + "\",\"in_stock\":42,\"unit_price_usd\":19.50}");
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(llmClient)
                .model(model)
                .systemPrompt("You are a warehouse assistant. Always call lookup_inventory for SKU questions.")
                .maxOutputTokens(512)
                .temperature(0.0)
                .tool(inventoryTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("live-smoke-session", Principal.of("live-tester"));
        List<AgentEvent> events = new ArrayList<>();

        long startNanos = System.nanoTime();
        RunResult result = session.prompt(
                "Check SKU-8841 using lookup_inventory and tell me how many units are in stock and the unit price.",
                events::add
        );
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        System.out.printf("[LIVE][Core E2E] model=%s latencyMs=%d steps=%d calls=%d usage=%s costUsd=%s text=%s%n",
                modelId, latencyMs, result.stepsExecuted(), costTracker.callCount(),
                result.totalUsage(), costTracker.totalCost().totalCostUsd(), result.finalText().trim());

        assertEquals(StopReason.END_TURN, result.stopReason());
        assertTrue(result.stepsExecuted() >= 2, "Expected >= 2 steps (tool call + final answer)");
        assertTrue(toolExecutions.get() >= 1, "Expected lookup_inventory tool to execute");
        assertTrue(costTracker.callCount() >= 2, "Expected >= 2 LLM calls tracked");
        assertTrue(costTracker.totalUsage().inputTokens() > 0);
        assertTrue(costTracker.totalUsage().outputTokens() > 0);
        assertTrue(costTracker.totalCost().totalCostUsd().compareTo(BigDecimal.ZERO) > 0);
        assertTrue(result.finalText().contains("42"), "Expected stock count 42 in finalText: " + result.finalText());
        assertTrue(result.finalText().contains("19.5"), "Expected price 19.50 in finalText: " + result.finalText());

        assertTrue(events.stream().anyMatch(AgentEvent.RunStarted.class::isInstance));
        assertTrue(events.stream().anyMatch(AgentEvent.ToolCallStarted.class::isInstance));
        assertTrue(events.stream().anyMatch(AgentEvent.ToolCallFinished.class::isInstance));
        assertTrue(events.stream().anyMatch(AgentEvent.TextDelta.class::isInstance));
        assertTrue(events.stream().anyMatch(AgentEvent.RunFinished.class::isInstance));
    }
}
