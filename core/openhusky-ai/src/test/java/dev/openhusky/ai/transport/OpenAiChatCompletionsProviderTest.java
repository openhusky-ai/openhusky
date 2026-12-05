package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.RateLimitException;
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
import dev.openhusky.ai.provider.ContextOverflowException;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiChatCompletionsProviderTest {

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
    void streamsReasoningTextChunkedToolCallsAndUsageAndPreservesHeadersAndImages() throws Exception {
        AtomicReference<JsonNode> capturedBody = new AtomicReference<>();
        AtomicReference<String> capturedHeader = new AtomicReference<>();

        server.createContext("/v1/chat/completions", exchange -> {
            capturedHeader.set(exchange.getRequestHeaders().getFirst("x-litellm-trace"));
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(MAPPER.readTree(reqBytes));

            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = ""
                        + "data: {\"id\":\"c1\",\"model\":\"deepseek-reasoner\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Think 1 \"}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Think 2\"}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Checking \"}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"weather.\"}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\"}}]}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Tokyo\\\"}\"}}]}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":30,\"prompt_cache_hit_tokens\":40}}\n\n"
                        + "data: [DONE]\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });

        ModelSpec model = new ModelSpec("deepseek-reasoner", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 64_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.deepseek("sk-test", baseUrl);

        ToolSpec weatherTool = new ToolSpec("get_weather", "Get weather",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}"));
        Message userMsg = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("What is this?"),
                ContentBlock.ImageBlock.fromUrl("https://example.com/a.png"),
                ContentBlock.ImageBlock.fromBase64("image/png", "AQID")
        ), Map.of());

        ChatRequest request = ChatRequest.builder(model)
                .systemPrompt("Be concise")
                .messages(List.of(userMsg))
                .tools(List.of(weatherTool))
                .reasoningEffort(ReasoningEffort.HIGH)
                .cacheRetention(CacheRetention.SHORT)
                .cacheKey("sess-42")
                .extraHeaders(Map.of("x-litellm-trace", "trace-999"))
                .extraOptions(Map.of("user", "u-1"))
                .build();

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse response = provider.stream(request, AbortSignal.none(), events::add);

        // Request assertions
        assertEquals("trace-999", capturedHeader.get());
        JsonNode reqJson = capturedBody.get();
        assertTrue(reqJson.path("stream").asBoolean());
        assertTrue(reqJson.path("stream_options").path("include_usage").asBoolean());
        assertEquals("high", reqJson.path("reasoning_effort").asText());
        assertEquals("sess-42", reqJson.path("prompt_cache_key").asText());
        assertEquals("u-1", reqJson.path("user").asText());

        JsonNode userContent = reqJson.path("messages").get(1).path("content");
        assertEquals("https://example.com/a.png", userContent.get(1).path("image_url").path("url").asText());
        assertEquals("data:image/png;base64,AQID", userContent.get(2).path("image_url").path("url").asText());

        // Event order assertions
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ThinkingDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.TextDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallStart));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallEnd));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.UsageDelta));
        assertInstanceOf(StreamEvent.Done.class, events.get(events.size() - 1));

        // Response assertions
        assertEquals(StopReason.TOOL_USE, response.stopReason());
        assertEquals(60, response.usage().inputTokens()); // 100 - 40 cacheRead
        assertEquals(40, response.usage().cacheReadTokens());
        assertEquals(30, response.usage().outputTokens());
        assertEquals("{\"city\":\"Tokyo\"}", response.message().toolCalls().get(0).argumentsJson());
    }

    @Test
    void completeParsesOpenAiCachedTokensAndToolCallsWithoutStreaming() throws Exception {
        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            assertFalse(req.path("stream").asBoolean());

            String body = """
                    {
                      "id": "chatcmpl-1",
                      "model": "gpt-4o",
                      "choices": [{
                        "index": 0,
                        "finish_reason": "stop",
                        "message": {
                          "role": "assistant",
                          "content": "Hello world"
                        }
                      }],
                      "usage": {
                        "prompt_tokens": 200,
                        "completion_tokens": 12,
                        "prompt_tokens_details": { "cached_tokens": 50 }
                      }
                    }
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });

        ModelSpec model = new ModelSpec("gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);

        ChatResponse response = provider.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none());

        assertEquals("Hello world", response.message().plainText());
        assertEquals(150, response.usage().inputTokens());
        assertEquals(50, response.usage().cacheReadTokens());
        assertEquals(12, response.usage().outputTokens());
    }

    @Test
    void mapsHttp400OverflowAnd429RateLimit() {
        server.createContext("/overflow/v1/chat/completions", exchange -> {
            byte[] err = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"maximum context length exceeded\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, err.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(err);
            }
        });
        server.createContext("/ratelimit/v1/chat/completions", exchange -> {
            byte[] err = "{\"error\":{\"message\":\"rate limited\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "7");
            exchange.sendResponseHeaders(429, err.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(err);
            }
        });

        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 16_384);
        OpenAiChatCompletionsProvider overflowProvider = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("openai", baseUrl + "/overflow").apiKey("k").build());
        assertThrows(ContextOverflowException.class, () -> overflowProvider.stream(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none(), e -> {}));

        OpenAiChatCompletionsProvider rateProvider = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("openai", baseUrl + "/ratelimit").apiKey("k").build());
        RateLimitException rle = assertThrows(RateLimitException.class, () -> rateProvider.stream(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none(), e -> {}));
        assertEquals(7L, rle.retryAfter().orElseThrow().toSeconds());
    }

    @Test
    void abortsMidStreamWithin500ms() throws Exception {
        CountDownLatch firstChunkSent = new CountDownLatch(1);
        CountDownLatch serverRelease = new CountDownLatch(1);

        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String chunk1 = "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello \"}}]}\n\n";
                out.write(chunk1.getBytes(StandardCharsets.UTF_8));
                out.flush();
                firstChunkSent.countDown();
                // Hang until test tears down
                serverRelease.await(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when client closes stream on abort.
            }
        });

        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 16_384);
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);
        AbortSignal.Controller controller = AbortSignal.create();

        Thread aborter = HuskyExecutors.startThread(() -> {
            try {
                assertTrue(firstChunkSent.await(3, TimeUnit.SECONDS));
                controller.abort("user cancelled");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });

        long startNanos = System.nanoTime();
        try {
            assertThrows(AbortSignal.AbortedException.class, () -> provider.stream(
                    ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    controller.signal(), e -> {}));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 500, "Expected abort within 500ms, took " + elapsedMs + "ms");
        } finally {
            serverRelease.countDown();
            aborter.join(1000);
        }
    }

    @Test
    void emitsToolCallEndMidStreamWhenNextToolStartsAndForRemainingToolsAtFinish() throws Exception {
        CountDownLatch tool0EndObserved = new CountDownLatch(1);
        CountDownLatch releaseTool1Tail = new CountDownLatch(1);

        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                // Tool 0 starts and streams complete arguments
                out.write(("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_0\",\"type\":\"function\",\"function\":{\"name\":\"read_a\",\"arguments\":\"{\\\"k\\\":\"}}]}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"v0\\\"}\"}}]}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                // Tool 1 starts -> must immediately trigger ToolCallEnd for tool 0 mid-stream!
                out.write(("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"read_b\",\"arguments\":\"{\\\"k\\\":\"}}]}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();

                // Hold stream open until test confirms ToolCallEnd(0) arrived before tool 1 finished
                releaseTool1Tail.await(3, TimeUnit.SECONDS);

                out.write(("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":1,\"function\":{\"arguments\":\"\\\"v1\\\"}\"}}]}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":8}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        });

        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 16_384);
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse response = provider.stream(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("call both"))).build(),
                AbortSignal.none(),
                ev -> {
                    events.add(ev);
                    if (ev instanceof StreamEvent.ToolCallEnd tce && tce.index() == 0) {
                        tool0EndObserved.countDown();
                        releaseTool1Tail.countDown();
                    }
                });

        assertTrue(tool0EndObserved.await(2, TimeUnit.SECONDS),
                "ToolCallEnd for tool 0 must be emitted mid-stream as soon as tool 1 begins");

        List<StreamEvent.ToolCallEnd> toolEnds = events.stream()
                .filter(StreamEvent.ToolCallEnd.class::isInstance)
                .map(StreamEvent.ToolCallEnd.class::cast)
                .toList();
        assertEquals(2, toolEnds.size(), "Must emit exactly one ToolCallEnd per tool call without duplicates");
        assertEquals(0, toolEnds.get(0).index());
        assertEquals("call_0", toolEnds.get(0).toolCall().id());
        assertEquals("read_a", toolEnds.get(0).toolCall().name());
        assertEquals("{\"k\":\"v0\"}", toolEnds.get(0).toolCall().argumentsJson());
        assertEquals(1, toolEnds.get(1).index());
        assertEquals("call_1", toolEnds.get(1).toolCall().id());
        assertEquals("read_b", toolEnds.get(1).toolCall().name());
        assertEquals("{\"k\":\"v1\"}", toolEnds.get(1).toolCall().argumentsJson());

        // Verify ToolCallEnd(0) appeared strictly BEFORE ToolCallStart(1)
        int end0Pos = -1;
        int start1Pos = -1;
        int end1Pos = -1;
        int donePos = -1;
        for (int i = 0; i < events.size(); i++) {
            StreamEvent ev = events.get(i);
            if (ev instanceof StreamEvent.ToolCallEnd tce && tce.index() == 0) {
                end0Pos = i;
            } else if (ev instanceof StreamEvent.ToolCallStart tcs && tcs.index() == 1) {
                start1Pos = i;
            } else if (ev instanceof StreamEvent.ToolCallEnd tce && tce.index() == 1) {
                end1Pos = i;
            } else if (ev instanceof StreamEvent.Done) {
                donePos = i;
            }
        }
        assertTrue(end0Pos >= 0 && start1Pos > end0Pos,
                "ToolCallEnd(0) should precede ToolCallStart(1): end0=" + end0Pos + ", start1=" + start1Pos);
        assertTrue(end1Pos > start1Pos && donePos > end1Pos,
                "ToolCallEnd(1) should precede Done: end1=" + end1Pos + ", done=" + donePos);
        assertEquals(2, response.message().toolCalls().size());
    }
}
