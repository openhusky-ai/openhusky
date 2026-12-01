package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmProvider;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class GoogleGeminiProviderTest {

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
    void streamsThinkingSignatureToolCallsUsageAndRoundTripsToolResultWithImage() throws Exception {
        List<JsonNode> capturedRequests = new ArrayList<>();
        AtomicReference<String> capturedUri = new AtomicReference<>();
        AtomicReference<String> capturedApiKeyHeader = new AtomicReference<>();
        AtomicInteger callCount = new AtomicInteger();

        server.createContext("/v1beta/models/", exchange -> {
            capturedUri.set(exchange.getRequestURI().toString());
            capturedApiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            capturedRequests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));

            int n = callCount.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse;
                if (n == 1) {
                    sse = ""
                            + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"thought\":true,\"text\":\"Thinking step \",\"thoughtSignature\":\"c2lnX3RoaW5r\"}]}}]}\n\n"
                            + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Checking tool.\"}]}}]}\n\n"
                            + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"inspect_ui\",\"args\":{\"screen\":\"home\"}},\"thoughtSignature\":\"c2lnX3Rvb2w=\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":200,\"cachedContentTokenCount\":50,\"candidatesTokenCount\":30,\"thoughtsTokenCount\":20}}\n\n";
                } else {
                    sse = ""
                            + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Done.\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":300,\"cachedContentTokenCount\":100,\"candidatesTokenCount\":10,\"thoughtsTokenCount\":0}}\n\n";
                }
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });

        ModelSpec gemini25 = new ModelSpec("gemini-2.5-pro", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        GoogleGeminiProvider provider = Providers.gemini("gem-secret-key", baseUrl);

        ToolSpec tool = new ToolSpec("inspect_ui", "Inspect screen",
                MAPPER.readTree("{\"$schema\":\"http://json-schema.org/draft-07/schema#\",\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\"screen\":{\"type\":\"string\"}}}"));

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse r1 = provider.stream(
                ChatRequest.builder(gemini25)
                        .systemPrompt("Be concise")
                        .messages(List.of(Message.UserMessage.of("check home")))
                        .tools(List.of(tool))
                        .reasoningEffort(ReasoningEffort.MEDIUM)
                        .build(),
                AbortSignal.none(),
                events::add);

        assertEquals("/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse", capturedUri.get());
        assertFalse(capturedUri.get().contains("gem-secret-key"), "API key must never appear in URL");
        assertEquals("gem-secret-key", capturedApiKeyHeader.get());

        JsonNode req1 = capturedRequests.get(0);
        assertEquals("Be concise", req1.path("systemInstruction").path("parts").get(0).path("text").asText());
        assertEquals(8192, req1.path("generationConfig").path("thinkingConfig").path("thinkingBudget").asInt());
        assertTrue(req1.path("generationConfig").path("thinkingConfig").path("includeThoughts").asBoolean());
        assertTrue(req1.path("generationConfig").path("thinkingConfig").path("thinkingLevel").isMissingNode());

        JsonNode declParams = req1.path("tools").get(0).path("functionDeclarations").get(0).path("parameters");
        assertTrue(declParams.path("$schema").isMissingNode());
        assertTrue(declParams.path("additionalProperties").isMissingNode());
        assertEquals("object", declParams.path("type").asText());

        assertEquals(StopReason.TOOL_USE, r1.stopReason());
        assertEquals(150, r1.usage().inputTokens());
        assertEquals(50, r1.usage().outputTokens());
        assertEquals(50, r1.usage().cacheReadTokens());
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ThinkingDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.TextDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallEnd));
        assertInstanceOf(StreamEvent.Done.class, events.get(events.size() - 1));

        ContentBlock.ToolCallBlock tc = r1.message().toolCalls().get(0);
        assertEquals("call_0", tc.id());
        assertEquals("c2lnX3Rvb2w=", tc.thoughtSignature());

        // Multi-turn: pass r1.message() + two consecutive ToolMessages (one with ImageBlock)
        Message.ToolMessage tm1 = Message.ToolMessage.of(
                new ContentBlock.ToolResultBlock(tc.id(), "inspect_ui",
                        List.of(new ContentBlock.TextBlock("screenshot"),
                                ContentBlock.ImageBlock.fromBase64("image/png", "AQID")),
                        false));
        Message.ToolMessage tm2 = Message.ToolMessage.of(
                ContentBlock.ToolResultBlock.text("call_extra", "other_tool", "err text", true));

        ChatResponse r2 = provider.stream(
                ChatRequest.builder(gemini25)
                        .messages(List.of(Message.UserMessage.of("check home"), r1.message(), tm1, tm2))
                        .build(),
                AbortSignal.none(),
                e -> {});

        assertEquals("Done.", r2.message().plainText());
        JsonNode req2 = capturedRequests.get(1);
        JsonNode contents2 = req2.path("contents");
        assertEquals(3, contents2.size()); // user, model, merged user(functionResponse + inlineData + functionResponse)

        JsonNode modelParts = contents2.get(1).path("parts");
        assertEquals("model", contents2.get(1).path("role").asText());
        assertTrue(modelParts.get(0).path("thought").asBoolean());
        assertEquals("c2lnX3RoaW5r", modelParts.get(0).path("thoughtSignature").asText());
        assertEquals("c2lnX3Rvb2w=", modelParts.get(2).path("thoughtSignature").asText());

        JsonNode mergedToolUser = contents2.get(2);
        assertEquals("user", mergedToolUser.path("role").asText());
        JsonNode mergedParts = mergedToolUser.path("parts");
        assertEquals("inspect_ui", mergedParts.get(0).path("functionResponse").path("name").asText());
        assertEquals("screenshot", mergedParts.get(0).path("functionResponse").path("response").path("output").asText());
        assertEquals("image/png", mergedParts.get(1).path("inlineData").path("mimeType").asText());
        assertEquals("AQID", mergedParts.get(1).path("inlineData").path("data").asText());
        assertEquals("err text", mergedParts.get(2).path("functionResponse").path("response").path("error").asText());
    }

    @Test
    void switchesBetweenThinkingBudgetAndThinkingLevelAndSupportsComplete() throws Exception {
        AtomicReference<JsonNode> lastReq = new AtomicReference<>();
        AtomicReference<String> lastPath = new AtomicReference<>();

        server.createContext("/v1beta/models/", exchange -> {
            lastPath.set(exchange.getRequestURI().toString());
            lastReq.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            String body = """
                    {
                      "candidates": [{
                        "content": { "role": "model", "parts": [{ "text": "Gemini 3 reply" }] },
                        "finishReason": "STOP"
                      }],
                      "usageMetadata": {
                        "promptTokenCount": 40,
                        "candidatesTokenCount": 12,
                        "thoughtsTokenCount": 8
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

        ModelSpec gemini3 = new ModelSpec("gemini-3.1-pro-preview", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        LlmProvider provider = Providers.forConfig(ModelSpec.Protocol.GOOGLE_GEMINI,
                ProviderConfig.builder("google", baseUrl).apiKey("k").build());

        ChatResponse resp = provider.complete(
                ChatRequest.builder(gemini3)
                        .messages(List.of(Message.UserMessage.of("hi")))
                        .reasoningEffort(ReasoningEffort.HIGH)
                        .build(),
                AbortSignal.none());

        assertEquals("/v1beta/models/gemini-3.1-pro-preview:generateContent", lastPath.get());
        JsonNode tc = lastReq.get().path("generationConfig").path("thinkingConfig");
        assertEquals("HIGH", tc.path("thinkingLevel").asText());
        assertTrue(tc.path("includeThoughts").asBoolean());
        assertTrue(tc.path("thinkingBudget").isMissingNode());
        assertEquals("Gemini 3 reply", resp.message().plainText());
        assertEquals(20, resp.usage().outputTokens());
    }

    @Test
    void classifiesOverflowRateLimitAndSafetyErrors() {
        server.createContext("/overflow/v1beta/models/", exchange -> {
            byte[] err = "{\"error\":{\"code\":400,\"message\":\"input token count exceeds the maximum allowed\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, err.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(err);
            }
        });
        server.createContext("/ratelimit/v1beta/models/", exchange -> {
            byte[] err = "{\"error\":{\"code\":429,\"message\":\"Resource has been exhausted\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "4");
            exchange.sendResponseHeaders(429, err.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(err);
            }
        });
        server.createContext("/safety/v1beta/models/", exchange -> {
            byte[] body = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[]},\"finishReason\":\"SAFETY\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });

        ModelSpec model = new ModelSpec("gemini-2.5-flash", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

        assertThrows(ContextOverflowException.class, () -> Providers.gemini("k", baseUrl + "/overflow")
                .complete(ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                        AbortSignal.none()));

        RateLimitException rle = assertThrows(RateLimitException.class, () -> Providers.gemini("k", baseUrl + "/ratelimit")
                .complete(ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                        AbortSignal.none()));
        assertEquals(4L, rle.retryAfter().orElseThrow().toSeconds());

        assertThrows(InvalidRequestException.class, () -> Providers.gemini("k", baseUrl + "/safety")
                .complete(ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                        AbortSignal.none()));
    }

    @Test
    void abortsMidStreamWithin500ms() throws Exception {
        CountDownLatch firstChunkSent = new CountDownLatch(1);
        CountDownLatch serverRelease = new CountDownLatch(1);

        server.createContext("/v1beta/models/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String chunk = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Hello\"}]}}]}\n\n";
                out.write(chunk.getBytes(StandardCharsets.UTF_8));
                out.flush();
                firstChunkSent.countDown();
                serverRelease.await(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when client closes stream on abort.
            }
        });

        ModelSpec model = new ModelSpec("gemini-2.5-flash", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        GoogleGeminiProvider provider = Providers.gemini("k", baseUrl);
        AbortSignal.Controller controller = AbortSignal.create();

        Thread aborter = HuskyExecutors.startThread(() -> {
            try {
                assertTrue(firstChunkSent.await(3, TimeUnit.SECONDS));
                controller.abort("cancelled");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });

        long start = System.nanoTime();
        try {
            assertThrows(AbortSignal.AbortedException.class, () -> provider.stream(
                    ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    controller.signal(), e -> {}));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 500, "Expected abort within 500ms, took " + elapsedMs + "ms");
        } finally {
            serverRelease.countDown();
            aborter.join(1000);
        }
    }

    @Test
    void messageTransformerKeepsGeminiThinkingSameModelAndStripsCrossProvider() {
        ModelSpec gemini = new ModelSpec("gemini-2.5-pro", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        ModelSpec openai = new ModelSpec("gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

        var assistant = new Message.AssistantMessage(
                List.of(
                        ContentBlock.ThinkingBlock.signed("deep thought", "c2ln"),
                        new ContentBlock.TextBlock("answer"),
                        ContentBlock.ToolCallBlock.signed("c1", "fn", "{}", "c2lnX3Rvb2w=")
                ),
                StopReason.TOOL_USE,
                TokenUsage.ZERO,
                Map.of(
                        MessageTransformer.META_PROVIDER, "google",
                        MessageTransformer.META_MODEL, "gemini-2.5-pro",
                        MessageTransformer.META_PROTOCOL, ModelSpec.Protocol.GOOGLE_GEMINI.name()
                )
        );
        var toolResult = Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("c1", "fn", "ok", false));

        List<Message> sameModel = MessageTransformer.transform(List.of(assistant, toolResult), gemini);
        Message.AssistantMessage kept = (Message.AssistantMessage) sameModel.get(0);
        assertEquals(3, kept.content().size());
        assertInstanceOf(ContentBlock.ThinkingBlock.class, kept.content().get(0));
        assertEquals("c2lnX3Rvb2w=", ((ContentBlock.ToolCallBlock) kept.content().get(2)).thoughtSignature());

        List<Message> crossProvider = MessageTransformer.transform(List.of(assistant, toolResult), openai);
        Message.AssistantMessage stripped = (Message.AssistantMessage) crossProvider.get(0);
        assertEquals(2, stripped.content().size());
        assertInstanceOf(ContentBlock.TextBlock.class, stripped.content().get(0));
        assertNull(((ContentBlock.ToolCallBlock) stripped.content().get(1)).thoughtSignature());
    }

    @Test
    void capturesTrailingThoughtSignatureOnTextPartsAndClampsThinkingLevels() throws Exception {
        assertEquals("HIGH", GoogleGeminiProvider.thinkingLevelFor("gemini-4-hydrogen", ReasoningEffort.XHIGH));
        assertEquals("LOW", GoogleGeminiProvider.thinkingLevelFor("gemini-4-hydrogen", ReasoningEffort.MINIMAL));
        assertEquals("LOW", GoogleGeminiProvider.thinkingLevelFor("gemini-3.8-flash", ReasoningEffort.MINIMAL));
        assertEquals("MINIMAL", GoogleGeminiProvider.thinkingLevelFor("gemini-3.5-flash", ReasoningEffort.MINIMAL));

        List<JsonNode> captured = new ArrayList<>();
        AtomicInteger call = new AtomicInteger();
        server.createContext("/v1beta/models/", exchange -> {
            captured.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            int n = call.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = n == 1
                        ? "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"910\"}]}}]}\n\n"
                          + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"\",\"thoughtSignature\":\"sig_sse_trailing\"}]},\"finishReason\":\"STOP\"}]}\n\n"
                        : "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"900\"}]},\"finishReason\":\"STOP\"}]}\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });

        ModelSpec hydrogen = new ModelSpec("gemini-4-hydrogen", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        GoogleGeminiProvider provider = Providers.gemini("k", baseUrl);

        ChatResponse r1 = provider.stream(
                ChatRequest.builder(hydrogen)
                        .messages(List.of(Message.UserMessage.of("29*31+11")))
                        .reasoningEffort(ReasoningEffort.XHIGH)
                        .build(),
                AbortSignal.none(), e -> {});

        assertEquals("HIGH", captured.get(0).path("generationConfig").path("thinkingConfig").path("thinkingLevel").asText());
        assertEquals("910", r1.message().plainText());
        List<ContentBlock.ThinkingBlock> tbs = r1.message().content().stream()
                .filter(ContentBlock.ThinkingBlock.class::isInstance)
                .map(ContentBlock.ThinkingBlock.class::cast)
                .toList();
        assertEquals(1, tbs.size());
        assertEquals("sig_sse_trailing", tbs.get(0).signature());

        // Replay back to same model: opaque signature part must be preserved without "thought":true
        provider.stream(
                ChatRequest.builder(hydrogen)
                        .messages(List.of(Message.UserMessage.of("29*31+11"), r1.message(), Message.UserMessage.of("-10")))
                        .reasoningEffort(ReasoningEffort.MINIMAL)
                        .build(),
                AbortSignal.none(), e -> {});

        assertEquals("LOW", captured.get(1).path("generationConfig").path("thinkingConfig").path("thinkingLevel").asText());
        JsonNode replayParts = captured.get(1).path("contents").get(1).path("parts");
        assertEquals("910", replayParts.get(0).path("text").asText());
        assertEquals("sig_sse_trailing", replayParts.get(1).path("thoughtSignature").asText());
        assertTrue(replayParts.get(1).path("thought").isMissingNode());
    }
}
