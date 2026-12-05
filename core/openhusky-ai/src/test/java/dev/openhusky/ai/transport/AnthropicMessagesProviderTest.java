package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transform.MessageTransformer;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicMessagesProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        HuskyExecutors.close(serverExecutor);
    }

    @Test
    void mergesToolResultsInjectsCacheControlAndRoundTripsThinkingSignature() throws Exception {
        List<JsonNode> capturedRequests = new ArrayList<>();
        AtomicInteger callIdx = new AtomicInteger();

        server.createContext("/v1/messages", exchange -> {
            assertEquals("2023-06-01", exchange.getRequestHeaders().getFirst("anthropic-version"));
            assertEquals("sk-ant-test", exchange.getRequestHeaders().getFirst("x-api-key"));
            capturedRequests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));

            int n = callIdx.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse;
                if (n == 1) {
                    sse = ""
                            + "event: message_start\n"
                            + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-sonnet-4-20250514\",\"usage\":{\"input_tokens\":50,\"cache_read_input_tokens\":1000,\"cache_creation_input_tokens\":200,\"output_tokens\":1}}}\n\n"
                            + "event: content_block_start\n"
                            + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n"
                            + "event: content_block_delta\n"
                            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Deep \"}}\n\n"
                            + "event: content_block_delta\n"
                            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"thought\"}}\n\n"
                            + "event: content_block_delta\n"
                            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig_part1_\"}}\n\n"
                            + "event: content_block_delta\n"
                            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig_part2\"}}\n\n"
                            + "event: content_block_stop\n"
                            + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                            + "event: content_block_start\n"
                            + "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                            + "event: content_block_delta\n"
                            + "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"Round 1 done.\"}}\n\n"
                            + "event: content_block_stop\n"
                            + "data: {\"type\":\"content_block_stop\",\"index\":1}\n\n"
                            + "event: message_delta\n"
                            + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":45}}\n\n"
                            + "event: message_stop\n"
                            + "data: {\"type\":\"message_stop\"}\n\n";
                } else {
                    sse = ""
                            + "event: message_start\n"
                            + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"model\":\"claude-sonnet-4-20250514\",\"usage\":{\"input_tokens\":80,\"output_tokens\":1}}}\n\n"
                            + "event: content_block_start\n"
                            + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                            + "event: content_block_delta\n"
                            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Round 2 done.\"}}\n\n"
                            + "event: content_block_stop\n"
                            + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                            + "event: message_delta\n"
                            + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":10}}\n\n"
                            + "event: message_stop\n"
                            + "data: {\"type\":\"message_stop\"}\n\n";
                }
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });

        ModelSpec claude = new ModelSpec("claude-sonnet-4-20250514", "anthropic",
                ModelSpec.Protocol.ANTHROPIC_MESSAGES, 200_000, 64_000,
                ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant-test", baseUrl);

        ToolSpec toolA = new ToolSpec("read_img", "Read image",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}"));
        ToolSpec toolB = new ToolSpec("finish", "Finish",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{}}"));

        // Consecutive ToolMessages (one containing an ImageBlock) must merge into a single user message!
        var priorAssistant = new Message.AssistantMessage(
                List.of(
                        new ContentBlock.ToolCallBlock("tc_1", "read_img", "{}"),
                        new ContentBlock.ToolCallBlock("tc_2", "finish", "{}")
                ),
                StopReason.TOOL_USE, null, Map.of());
        var tm1 = Message.ToolMessage.of(new ContentBlock.ToolResultBlock(
                "tc_1", "read_img",
                List.of(new ContentBlock.TextBlock("see image"), ContentBlock.ImageBlock.fromBase64("image/png", "AQID")),
                false));
        var tm2 = Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("tc_2", "finish", "ok", false));

        ChatRequest req1 = ChatRequest.builder(claude)
                .systemPrompt("System instructions")
                .messages(List.of(Message.UserMessage.of("go"), priorAssistant, tm1, tm2))
                .tools(List.of(toolA, toolB))
                .temperature(0.7) // Must be omitted when thinking is enabled!
                .reasoningEffort(ReasoningEffort.MEDIUM)
                .cacheRetention(CacheRetention.SHORT)
                .build();

        List<StreamEvent> events1 = new ArrayList<>();
        ChatResponse resp1 = provider.stream(req1, AbortSignal.none(), events1::add);

        // Verify round 1 request structure
        JsonNode r1 = capturedRequests.get(0);
        assertFalse(r1.has("temperature"), "temperature must be omitted when thinking is enabled");
        assertEquals("enabled", r1.path("thinking").path("type").asText());
        assertEquals(8192, r1.path("thinking").path("budget_tokens").asInt());

        // Cache breakpoints on system, last tool, and second-to-last message
        assertEquals("ephemeral", r1.path("system").get(0).path("cache_control").path("type").asText());
        assertFalse(r1.path("tools").get(0).has("cache_control"));
        assertEquals("ephemeral", r1.path("tools").get(1).path("cache_control").path("type").asText());

        JsonNode wireMsgs = r1.path("messages");
        // [0]=user("go"), [1]=assistant(tool_use), [2]=user(merged tool_results) -> second-to-last is index 1!
        assertEquals(3, wireMsgs.size());
        JsonNode asstContent = wireMsgs.get(1).path("content");
        assertEquals("ephemeral", asstContent.get(asstContent.size() - 1).path("cache_control").path("type").asText());

        // Merged tool_result blocks + ImageBlock inside tool_result
        JsonNode mergedToolUser = wireMsgs.get(2);
        assertEquals("user", mergedToolUser.path("role").asText());
        assertEquals(2, mergedToolUser.path("content").size());
        JsonNode tr1 = mergedToolUser.path("content").get(0);
        assertEquals("tool_result", tr1.path("type").asText());
        assertEquals("image", tr1.path("content").get(1).path("type").asText());
        assertEquals("base64", tr1.path("content").get(1).path("source").path("type").asText());

        // Verify usage aggregation across message_start + message_delta
        assertEquals(50, resp1.usage().inputTokens());
        assertEquals(45, resp1.usage().outputTokens());
        assertEquals(1000, resp1.usage().cacheReadTokens());
        assertEquals(200, resp1.usage().cacheWriteTokens());

        // Verify signature assembly
        ContentBlock.ThinkingBlock tb = (ContentBlock.ThinkingBlock) resp1.message().content().get(0);
        assertEquals("Deep thought", tb.thinking());
        assertEquals("sig_part1_sig_part2", tb.signature());
        assertEquals("anthropic", resp1.message().metadata().get(MessageTransformer.META_PROVIDER));

        // Round 2: pass resp1.message() back and verify thinking + signature round-trip verbatim!
        ChatRequest req2 = ChatRequest.builder(claude)
                .systemPrompt("System instructions")
                .messages(List.of(Message.UserMessage.of("go"), resp1.message(), Message.UserMessage.of("next")))
                .reasoningEffort(ReasoningEffort.MEDIUM)
                .build();
        provider.stream(req2, AbortSignal.none(), e -> {});

        JsonNode r2AssistantContent = capturedRequests.get(1).path("messages").get(1).path("content");
        assertEquals("thinking", r2AssistantContent.get(0).path("type").asText());
        assertEquals("Deep thought", r2AssistantContent.get(0).path("thinking").asText());
        assertEquals("sig_part1_sig_part2", r2AssistantContent.get(0).path("signature").asText());
    }

    @Test
    void abortsMidStreamWithin500ms() throws Exception {
        CountDownLatch sentFirst = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        server.createContext("/v1/messages", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":10}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
                sentFirst.countDown();
                release.await(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        });

        ModelSpec claude = new ModelSpec("claude-sonnet-4-20250514", "anthropic",
                ModelSpec.Protocol.ANTHROPIC_MESSAGES, 200_000, 64_000,
                ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant-test", baseUrl);
        AbortSignal.Controller ctrl = AbortSignal.create();

        Thread aborter = HuskyExecutors.startThread(() -> {
            try {
                assertTrue(sentFirst.await(3, TimeUnit.SECONDS));
                ctrl.abort("stop");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });

        long start = System.nanoTime();
        try {
            assertThrows(AbortSignal.AbortedException.class, () -> provider.stream(
                    ChatRequest.builder(claude).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    ctrl.signal(), e -> {}));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 500, "Abort took " + elapsedMs + "ms");
        } finally {
            release.countDown();
            aborter.join(1000);
        }
    }
}
