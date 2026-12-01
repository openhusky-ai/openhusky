package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live end-to-end AG-UI v1.0 HTTP SSE verification backed by real Google Gemini 4 Hydrogen,
 * streaming reasoning, tool calls, RFC 6902 {@code STATE_DELTA}, and assistant text over
 * {@link AgUiJdkHttpHandler}.
 */
@Tag("live")
class AgUiLiveIntegrationTest {

    public static final class CartTools {
        @Tool(name = "add_to_cart", description = "Adds an item with quantity to the shopping cart.", mode = ToolExecutionMode.SEQUENTIAL)
        public ToolResult addToCart(
                @ToolParam(description = "Item SKU") String sku,
                @ToolParam(description = "Quantity") int qty
        ) {
            return ToolResult.okWithState(
                    "Added " + qty + " x " + sku + " to cart.",
                    "cart",
                    Map.of("lastSku", sku, "qty", qty)
            );
        }
    }

    @Test
    void liveGeminiStreamsCompleteAgUiProtocolOverJdkHttpServer() throws Exception {
        String googleKey = System.getenv("GOOGLE_AI_STUDIO_API_KEY");
        Assumptions.assumeTrue(googleKey != null && !googleKey.isBlank(), "GOOGLE_AI_STUDIO_API_KEY not set");

        ModelSpec hydrogen = new ModelSpec(
                "gemini-4-hydrogen", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, new ModelSpec.Capabilities(true, true, true, true), ModelSpec.Pricing.ZERO);

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(LlmClient.of(Providers.gemini(googleKey)))
                .model(hydrogen)
                .reasoningEffort(ReasoningEffort.LOW)
                .maxOutputTokens(2048)
                .systemPrompt("Always call add_to_cart when the user asks to add an item to their cart, then confirm briefly.")
                .toolsFrom(new CartTools())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgUiRunner runner = AgUiRunner.builder(runtime).build();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/ag-ui", AgUiJdkHttpHandler.of(runner));
        server.start();

        try {
            int port = server.getAddress().getPort();
            String reqJson = """
                    {
                      "threadId": "agui-live-thread-1",
                      "runId": "agui-live-run-1",
                      "messages": [
                        {"id": "u1", "role": "user", "content": "Please add 2 units of SKU-HUSKY-01 to my cart."}
                      ]
                    }
                    """;

            HttpClient client = HttpClient.newHttpClient();
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ag-ui"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(reqJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("content-type").orElse("").contains("text/event-stream"));

            List<JsonNode> events = new ArrayList<>();
            try (InputStream in = resp.body()) {
                AgUiSseCodec.readSseStream(in, AbortSignal.none(), events::add);
            }

            List<String> types = events.stream().map(e -> e.path("type").asText()).toList();
            StringBuilder text = new StringBuilder();
            for (JsonNode ev : events) {
                if ("TEXT_MESSAGE_CONTENT".equals(ev.path("type").asText())) {
                    text.append(ev.path("delta").asText());
                }
            }

            System.out.printf("[LIVE][AG-UI+Gemini] eventCount=%d types=%s text=%s%n",
                    events.size(), types, text.toString().trim());

            assertEquals("RUN_STARTED", types.get(0));
            assertEquals("RUN_FINISHED", types.get(types.size() - 1));
            assertTrue(types.contains("STEP_STARTED"));
            assertTrue(types.contains("STEP_FINISHED"));
            assertTrue(types.contains("TOOL_CALL_START"));
            assertTrue(types.contains("TOOL_CALL_END"));
            assertTrue(types.contains("TOOL_CALL_RESULT"));
            assertTrue(types.contains("STATE_DELTA"));
            assertTrue(types.contains("TEXT_MESSAGE_START"));
            assertTrue(types.contains("TEXT_MESSAGE_CONTENT"));
            assertTrue(types.contains("TEXT_MESSAGE_END"));

            // Verify RFC 6902 JSON Patch STATE_DELTA for /cart/lastSku and /cart/qty
            JsonNode stateDelta = events.stream()
                    .filter(e -> "STATE_DELTA".equals(e.path("type").asText()))
                    .findFirst()
                    .orElseThrow();
            String deltaStr = stateDelta.path("delta").toString();
            assertTrue(deltaStr.contains("/cart/lastSku") && deltaStr.contains("SKU-HUSKY-01"),
                    "Expected RFC 6902 /cart/lastSku patch: " + deltaStr);
            assertTrue(text.toString().contains("SKU-HUSKY-01"));
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExecutor);
        }
    }
}
