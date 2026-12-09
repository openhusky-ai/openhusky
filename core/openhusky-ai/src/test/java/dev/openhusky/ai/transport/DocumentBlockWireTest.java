package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DocumentBlockWireTest {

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
    void compactConstructorValidatesSingleSourceAndMediaType() {
        // 0 sources rejected
        assertThrows(IllegalArgumentException.class,
                () -> new ContentBlock.DocumentBlock("application/pdf", "a.pdf", null, null, null));
        // >1 sources rejected
        assertThrows(IllegalArgumentException.class,
                () -> new ContentBlock.DocumentBlock("application/pdf", "a.pdf", "JVBERi0=", "https://x/a.pdf", null));
        assertThrows(IllegalArgumentException.class,
                () -> new ContentBlock.DocumentBlock("application/pdf", "a.pdf", null, "https://x/a.pdf", "file-1"));
        // base64 without mediaType rejected
        assertThrows(IllegalArgumentException.class,
                () -> new ContentBlock.DocumentBlock("   ", "a.pdf", "JVBERi0=", null, null));

        ContentBlock.DocumentBlock b64 = ContentBlock.DocumentBlock.fromBase64("application/pdf", "a.pdf", "JVBERi0=");
        assertEquals("application/pdf", b64.mediaType());
        assertEquals("a.pdf", b64.filename());
        assertEquals("JVBERi0=", b64.base64Data());
        assertNull(b64.url());
        assertNull(b64.fileId());
    }

    @Test
    void openAiResponsesEncodesAllThreeSourcesInUserMessageAndToolResult() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        server.createContext("/v1/responses", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = "{\"id\":\"r1\",\"model\":\"gpt-4.1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec nonVisionModel = new ModelSpec("gpt-4.1", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                128_000, 4_096, new ModelSpec.Capabilities(true, false, false, true), ModelSpec.Pricing.ZERO);
        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);

        Message user = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("Analyze these"),
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "invoice.pdf", "JVBERi0="),
                ContentBlock.DocumentBlock.fromUrl("https://example.com/spec.pdf"),
                ContentBlock.DocumentBlock.fromFileId("file-123")
        ), Map.of());
        Message assistant = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("call_1", "fetch_doc", "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        Message tool = Message.ToolMessage.of(new ContentBlock.ToolResultBlock(
                "call_1", "fetch_doc", List.of(
                        new ContentBlock.TextBlock("loaded"),
                        ContentBlock.DocumentBlock.fromBase64("text/plain", null, Base64.getEncoder().encodeToString("hi".getBytes(StandardCharsets.UTF_8)))
                ), false));

        provider.complete(ChatRequest.builder(nonVisionModel)
                .messages(List.of(user, assistant, tool)).build(), AbortSignal.none());

        JsonNode input = captured.get().path("input");
        JsonNode userContent = input.get(0).path("content");
        assertEquals("input_file", userContent.get(1).path("type").asText());
        assertEquals("invoice.pdf", userContent.get(1).path("filename").asText());
        assertEquals("data:application/pdf;base64,JVBERi0=", userContent.get(1).path("file_data").asText());
        assertEquals("https://example.com/spec.pdf", userContent.get(2).path("file_url").asText());
        assertEquals("file-123", userContent.get(3).path("file_id").asText());

        // ToolResultBlock includes DocumentBlock even when vision=false
        JsonNode toolOut = input.get(2).path("output");
        assertTrue(toolOut.isArray());
        assertEquals("input_text", toolOut.get(0).path("type").asText());
        assertEquals("input_file", toolOut.get(1).path("type").asText());
        assertEquals("document.txt", toolOut.get(1).path("filename").asText());
    }

    @Test
    void openAiChatEncodesBase64AndFileIdDefersToolDocsAndFailsClosedOnUrl() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = "{\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec model = new ModelSpec("gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 4_096, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);

        // Fail-closed on URL
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model)
                        .messages(List.of(new Message.UserMessage(
                                List.of(ContentBlock.DocumentBlock.fromUrl("https://example.com/a.pdf")), Map.of())))
                        .build(), AbortSignal.none()));

        Message user = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("Check"),
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "contract.pdf", "JVBERi0="),
                ContentBlock.DocumentBlock.fromFileId("file-xyz")
        ), Map.of());
        Message assistant = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("c1", "read_pdf", "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        Message tool = Message.ToolMessage.of(new ContentBlock.ToolResultBlock(
                "c1", "read_pdf", List.of(ContentBlock.DocumentBlock.fromFileId("file-tool-1")), false));

        provider.complete(ChatRequest.builder(model)
                .messages(List.of(user, assistant, tool)).build(), AbortSignal.none());

        JsonNode msgs = captured.get().path("messages");
        JsonNode userParts = msgs.get(0).path("content");
        assertEquals("file", userParts.get(1).path("type").asText());
        assertEquals("contract.pdf", userParts.get(1).path("file").path("filename").asText());
        assertEquals("data:application/pdf;base64,JVBERi0=", userParts.get(1).path("file").path("file_data").asText());
        assertEquals("file-xyz", userParts.get(2).path("file").path("file_id").asText());

        // Tool message followed by synthetic user attachment message
        assertEquals("tool", msgs.get(2).path("role").asText());
        assertEquals("user", msgs.get(3).path("role").asText());
        assertEquals("file-tool-1", msgs.get(3).path("content").get(1).path("file").path("file_id").asText());
    }

    @Test
    void anthropicEncodesPdfTextPlainUrlFileIdAndMergesFilesApiBetaHeader() throws Exception {
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        List<Headers> headers = new CopyOnWriteArrayList<>();
        server.createContext("/v1/messages", exchange -> {
            headers.add(exchange.getRequestHeaders());
            bodies.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = "{\"id\":\"m1\",\"model\":\"claude-sonnet-4-5-20250929\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec model = new ModelSpec("claude-sonnet-4-5-20250929", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant", baseUrl);

        String txtBase64 = Base64.getEncoder().encodeToString("Hello UTF-8 世界".getBytes(StandardCharsets.UTF_8));
        Message user = new Message.UserMessage(List.of(
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "r.pdf", "JVBERi0="),
                ContentBlock.DocumentBlock.fromBase64("text/plain", "notes.txt", txtBase64),
                ContentBlock.DocumentBlock.fromUrl("application/pdf", "web.pdf", "https://example.com/web.pdf"),
                ContentBlock.DocumentBlock.fromFileId("application/pdf", "uploaded.pdf", "file_01ABC")
        ), Map.of());
        Message assistant = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("toolu_1", "fetch", "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        Message toolErr = Message.ToolMessage.of(new ContentBlock.ToolResultBlock(
                "toolu_1", "fetch", List.of(
                        new ContentBlock.TextBlock("partial error"),
                        ContentBlock.DocumentBlock.fromBase64("application/pdf", "err.pdf", "JVBERi0=")
                ), true));

        provider.complete(ChatRequest.builder(model)
                .messages(List.of(user, assistant, toolErr))
                .extraHeaders(Map.of("anthropic-beta", "prompt-caching-2024-07-31, files-api-2025-04-14"))
                .build(), AbortSignal.none());

        // Beta header deduplicated & merged
        assertEquals("prompt-caching-2024-07-31,files-api-2025-04-14",
                headers.get(0).getFirst("anthropic-beta"));

        JsonNode userContent = bodies.get(0).path("messages").get(0).path("content");
        assertEquals("document", userContent.get(0).path("type").asText());
        assertEquals("base64", userContent.get(0).path("source").path("type").asText());
        assertEquals("r.pdf", userContent.get(0).path("title").asText());

        // text/plain decoded to source.type = "text"
        assertEquals("text", userContent.get(1).path("source").path("type").asText());
        assertEquals("Hello UTF-8 世界", userContent.get(1).path("source").path("data").asText());
        assertEquals("notes.txt", userContent.get(1).path("title").asText());

        // url and file_id
        assertEquals("url", userContent.get(2).path("source").path("type").asText());
        assertEquals("https://example.com/web.pdf", userContent.get(2).path("source").path("url").asText());
        assertEquals("file", userContent.get(3).path("source").path("type").asText());
        assertEquals("file_01ABC", userContent.get(3).path("source").path("file_id").asText());

        // is_error=true tool_result defers document block after tool_result block
        JsonNode toolUserContent = bodies.get(0).path("messages").get(2).path("content");
        assertEquals("tool_result", toolUserContent.get(0).path("type").asText());
        assertTrue(toolUserContent.get(0).path("content").isTextual());
        assertEquals("document", toolUserContent.get(2).path("type").asText());

        // Invalid base64 for text/plain fails closed
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model)
                        .messages(List.of(new Message.UserMessage(
                                List.of(ContentBlock.DocumentBlock.fromBase64("text/plain", "bad.txt", "!!!not-base64!!!")),
                                Map.of())))
                        .build(), AbortSignal.none()));
    }

    @Test
    void geminiEncodesInlineAndFileDataAndFailsClosedOnOpaqueFileIdAndUnknownMimeUrl() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        server.createContext("/v1beta/models/gemini-2.5-pro:generateContent", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec model = new ModelSpec("gemini-2.5-pro", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        GoogleGeminiProvider provider = Providers.gemini("gem-key", baseUrl);

        // Fail-closed on opaque fileId
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model)
                        .messages(List.of(new Message.UserMessage(
                                List.of(ContentBlock.DocumentBlock.fromFileId("file-abc123")), Map.of())))
                        .build(), AbortSignal.none()));

        // Fail-closed on URL with unknown MIME and no extension
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model)
                        .messages(List.of(new Message.UserMessage(
                                List.of(ContentBlock.DocumentBlock.fromUrl("https://example.com/download?id=99")), Map.of())))
                        .build(), AbortSignal.none()));

        Message user = new Message.UserMessage(List.of(
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "a.pdf", "JVBERi0="),
                ContentBlock.DocumentBlock.fromUrl("gs://my-bucket/docs/report.pdf"),
                ContentBlock.DocumentBlock.fromUrl("data:text/plain;base64,SGVsbG8="),
                ContentBlock.DocumentBlock.fromFileId("application/pdf", null, "https://generativelanguage.googleapis.com/v1beta/files/xyz")
        ), Map.of());

        provider.complete(ChatRequest.builder(model).messages(List.of(user)).build(), AbortSignal.none());

        JsonNode parts = captured.get().path("contents").get(0).path("parts");
        assertEquals("application/pdf", parts.get(0).path("inlineData").path("mimeType").asText());
        assertEquals("JVBERi0=", parts.get(0).path("inlineData").path("data").asText());
        assertEquals("gs://my-bucket/docs/report.pdf", parts.get(1).path("fileData").path("fileUri").asText());
        assertEquals("application/pdf", parts.get(1).path("fileData").path("mimeType").asText());
        assertEquals("text/plain", parts.get(2).path("inlineData").path("mimeType").asText());
        assertEquals("SGVsbG8=", parts.get(2).path("inlineData").path("data").asText());
        assertEquals("https://generativelanguage.googleapis.com/v1beta/files/xyz",
                parts.get(3).path("fileData").path("fileUri").asText());
    }

    @Test
    void retryInterceptorTreatsDocumentBlockAsNonEmptyResponse() {
        AtomicInteger calls = new AtomicInteger(0);
        LlmProvider docReturningProvider = new LlmProvider() {
            @Override
            public String id() { return "mock"; }
            @Override
            public ChatResponse stream(ChatRequest request, AbortSignal signal, java.util.function.Consumer<dev.openhusky.ai.model.StreamEvent> onEvent) {
                calls.incrementAndGet();
                Message.AssistantMessage am = new Message.AssistantMessage(
                        List.of(ContentBlock.DocumentBlock.fromUrl("application/pdf", "out.pdf", "https://example.com/out.pdf")),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.END_TURN, TokenUsage.ZERO, request.model().id());
            }
        };
        LlmClient client = new LlmClient(docReturningProvider,
                List.of(RetryInterceptor.builder().retryOnEmptyResponse(true).maxRetries(2).build()));
        ChatResponse response = client.complete(ChatRequest.builder(ModelSpec.custom("m", 10_000, 1_000))
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
        assertEquals(1, calls.get());
        assertEquals(1, response.message().content().size());
    }
}
