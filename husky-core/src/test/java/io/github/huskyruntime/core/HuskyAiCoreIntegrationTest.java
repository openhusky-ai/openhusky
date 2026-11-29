package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.gateway.CostTrackerInterceptor;
import io.github.huskyruntime.ai.gateway.RetryInterceptor;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.OpenAiChatCompletionsProvider;
import io.github.huskyruntime.ai.transport.Providers;
import io.github.huskyruntime.core.context.ContextPipeline;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration test wiring {@link AgentRuntime} with a real {@link OpenAiChatCompletionsProvider}
 * (against a local JDK {@link HttpServer}), {@link RetryInterceptor}, and {@link CostTrackerInterceptor}.
 */
class HuskyAiCoreIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void runsToolCallLoopWithRetryAndOverflowAutoCompactionAgainstRealWireTransport() throws Exception {
        AtomicInteger httpAttempts = new AtomicInteger();

        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            int n = httpAttempts.incrementAndGet();

            if (n == 1) {
                // Attempt 1: transient 503 -> RetryInterceptor retries transparently
                byte[] err = "{\"error\":{\"message\":\"upstream busy\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }

            if (n == 2) {
                // Attempt 2 (retry of step 1): emit tool_call lookup_weather
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    String sse = ""
                            + "data: {\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_w1\",\"type\":\"function\",\"function\":{\"name\":\"lookup_weather\",\"arguments\":\"{\\\"city\\\":\\\"Tokyo\\\"}\"}}]}}]}\n\n"
                            + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":100}}\n\n"
                            + "data: [DONE]\n\n";
                    out.write(sse.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }

            if (n == 3) {
                // Attempt 3 (step 2 after tool execution): return HTTP 400 context overflow -> triggers emergency compaction!
                byte[] err = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"This model's maximum context length is 128000 tokens.\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }

            // Attempt 4 (after emergency compaction): verify compacted message arrived and return final answer
            boolean sawCompactedSummary = req.path("messages").toString().contains("Compacted Tokyo weather");
            assertTrue(sawCompactedSummary, "Expected compacted summary in retried request");

            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = ""
                        + "data: {\"id\":\"c2\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Tokyo is sunny, 24C.\"}}]}\n\n"
                        + "data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":500,\"completion_tokens\":50}}\n\n"
                        + "data: [DONE]\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
            }
        });

        // gpt-4o pricing: input=2.50/M, output=10.00/M
        ModelSpec model = ModelCatalog.defaults().require("gpt-4o");
        ModelCatalog catalog = ModelCatalog.defaults();

        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);
        RetryInterceptor retry = RetryInterceptor.builder()
                .maxRetries(2)
                .initialBackoff(Duration.ofMillis(1))
                .sleeper((d, s) -> s.throwIfAborted())
                .build();
        CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, null);

        LlmClient llmClient = LlmClient.of(provider)
                .withInterceptor(costTracker)
                .withInterceptor(retry);

        ToolSpec weatherSpec = new ToolSpec("lookup_weather", "Lookup city weather",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}"));
        AgentTool weatherTool = new AgentTool() {
            @Override public ToolSpec spec() { return weatherSpec; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("Weather in " + arguments.get("city") + ": Sunny 24C");
            }
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .compactionThresholdRatio(0.95)
                .maxOldToolResultChars(4000)
                .protectedTailMessages(2)
                .compactor(req -> new ContextPipeline.CompactionOutcome("Compacted",
                        List.of(Message.UserMessage.of("Compacted Tokyo weather: Sunny 24C. Please answer."))))
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(llmClient)
                .model(model)
                .systemPrompt("You are a weather assistant.")
                .tool(weatherTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("s-e2e", Principal.of("user-1"));
        List<AgentEvent> events = new ArrayList<>();
        RunResult result = session.prompt("How is Tokyo weather?", events::add);

        assertEquals("Tokyo is sunny, 24C.", result.finalText());
        assertEquals(4, httpAttempts.get(), "Expected 503 + tool call + 400 overflow + compacted final answer");
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.CompactionApplied));

        // Cost check:
        // Call 1 (success): 1000 input * 2.50/1M (0.0025) + 100 output * 10.00/1M (0.0010) = 0.0035
        // Call 2 (success): 500 input * 2.50/1M (0.00125) + 50 output * 10.00/1M (0.0005) = 0.00175
        // Total = 0.00525
        assertEquals(2, costTracker.callCount());
        assertEquals(0, new BigDecimal("0.00525").compareTo(costTracker.totalCost().totalCostUsd()));
    }
}
