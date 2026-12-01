package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompatTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;
    private final AtomicReference<JsonNode> capturedRequest = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/v1/chat/completions", exchange -> {
            capturedRequest.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            String body = """
                    {
                      "id": "chatcmpl-1",
                      "model": "test-model",
                      "choices": [{
                        "index": 0,
                        "finish_reason": "stop",
                        "message": { "role": "assistant", "content": "ok" }
                      }],
                      "usage": { "prompt_tokens": 10, "completion_tokens": 5 }
                    }
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        HuskyExecutors.close(serverExecutor);
    }

    @Test
    void qwenSendsEnableThinkingThinkingBudgetAndMaxTokens() {
        ModelSpec qwenModel = new ModelSpec("qwen3-235b-a22b", "qwen", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.qwen("sk-qwen", baseUrl);

        ChatResponse resp = provider.complete(
                ChatRequest.builder(qwenModel)
                        .systemPrompt("Be helpful")
                        .messages(List.of(Message.UserMessage.of("hi")))
                        .maxOutputTokens(2048)
                        .reasoningEffort(ReasoningEffort.HIGH)
                        .build(),
                AbortSignal.none());

        assertEquals("ok", resp.message().plainText());
        JsonNode req = capturedRequest.get();
        assertTrue(req.path("enable_thinking").asBoolean());
        assertEquals(16384, req.path("thinking_budget").asInt());
        assertEquals(2048, req.path("max_tokens").asInt());
        assertTrue(req.path("max_completion_tokens").isMissingNode());
        assertTrue(req.path("reasoning_effort").isMissingNode());
        assertEquals("system", req.path("messages").get(0).path("role").asText());
    }

    @Test
    void zhipuSendsThinkingEnabledAndDisabledWithMaxTokens() {
        ModelSpec glmModel = new ModelSpec("glm-4.5", "zhipu", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.zhipu("sk-zhipu", baseUrl);

        provider.complete(
                ChatRequest.builder(glmModel)
                        .messages(List.of(Message.UserMessage.of("think")))
                        .maxOutputTokens(1024)
                        .reasoningEffort(ReasoningEffort.MEDIUM)
                        .build(),
                AbortSignal.none());

        JsonNode reqEnabled = capturedRequest.get();
        assertEquals("enabled", reqEnabled.path("thinking").path("type").asText());
        assertEquals(1024, reqEnabled.path("max_tokens").asInt());
        assertTrue(reqEnabled.path("max_completion_tokens").isMissingNode());

        provider.complete(
                ChatRequest.builder(glmModel)
                        .messages(List.of(Message.UserMessage.of("fast")))
                        .maxOutputTokens(512)
                        .reasoningEffort(ReasoningEffort.NONE)
                        .build(),
                AbortSignal.none());

        JsonNode reqDisabled = capturedRequest.get();
        assertEquals("disabled", reqDisabled.path("thinking").path("type").asText());
        assertEquals(512, reqDisabled.path("max_tokens").asInt());
    }

    @Test
    void mistralIncludesToolNameOnToolMessagesAndUsesMaxTokens() {
        ModelSpec mistralModel = new ModelSpec("mistral-large-latest", "mistral", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.mistral("sk-mistral", baseUrl);

        List<Message> history = List.of(
                Message.UserMessage.of("weather?"),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc_1", "get_weather", "{\"city\":\"Paris\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("tc_1", "get_weather", "20C", false))
        );

        provider.complete(
                ChatRequest.builder(mistralModel)
                        .messages(history)
                        .maxOutputTokens(4096)
                        .reasoningEffort(ReasoningEffort.HIGH)
                        .build(),
                AbortSignal.none());

        JsonNode req = capturedRequest.get();
        assertEquals(4096, req.path("max_tokens").asInt());
        assertTrue(req.path("reasoning_effort").isMissingNode());
        JsonNode toolMsg = req.path("messages").get(2);
        assertEquals("tool", toolMsg.path("role").asText());
        assertEquals("tc_1", toolMsg.path("tool_call_id").asText());
        assertEquals("get_weather", toolMsg.path("name").asText());
    }

    @Test
    void deepseekReplaysReasoningContentOnToolTurn() {
        ModelSpec dsModel = new ModelSpec("deepseek-reasoner", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 64_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.deepseek("sk-ds", baseUrl);

        List<Message> history = List.of(
                Message.UserMessage.of("run tool"),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc_1", "search", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO,
                        Map.of(MessageTransformer.META_PROVIDER, "deepseek",
                                MessageTransformer.META_MODEL, "deepseek-reasoner")),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("tc_1", "search", "done", false))
        );

        provider.complete(
                ChatRequest.builder(dsModel)
                        .messages(history)
                        .maxOutputTokens(8192)
                        .build(),
                AbortSignal.none());

        JsonNode req = capturedRequest.get();
        assertEquals(8192, req.path("max_tokens").asInt());
        JsonNode assistantMsg = req.path("messages").get(1);
        assertTrue(assistantMsg.has("reasoning_content"));
        assertEquals("", assistantMsg.path("reasoning_content").asText());
    }

    @Test
    void openAiUsesMaxCompletionTokensAndDeveloperRoleForThinkingModel() {
        ModelSpec reasoningModel = new ModelSpec("o3", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                200_000, 100_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-openai", baseUrl);

        provider.complete(
                ChatRequest.builder(reasoningModel)
                        .systemPrompt("Follow rules strictly")
                        .messages(List.of(Message.UserMessage.of("solve")))
                        .maxOutputTokens(4096)
                        .reasoningEffort(ReasoningEffort.HIGH)
                        .build(),
                AbortSignal.none());

        JsonNode req = capturedRequest.get();
        assertEquals(4096, req.path("max_completion_tokens").asInt());
        assertTrue(req.path("max_tokens").isMissingNode());
        assertEquals("high", req.path("reasoning_effort").asText());
        assertEquals("developer", req.path("messages").get(0).path("role").asText());
    }

    @Test
    void autoDetectRecognizesProvidersAndUrls() {
        assertEquals(OpenAiCompat.deepseek(), OpenAiCompat.autoDetect("deepseek", "https://api.deepseek.com"));
        assertEquals(OpenAiCompat.qwen(), OpenAiCompat.autoDetect("custom", "https://dashscope.aliyuncs.com/compatible-mode"));
        assertEquals(OpenAiCompat.zhipu(), OpenAiCompat.autoDetect("custom", "https://open.bigmodel.cn/api/paas/v4"));
        assertEquals(OpenAiCompat.mistral(), OpenAiCompat.autoDetect("mistral", "https://api.mistral.ai"));
        assertEquals(OpenAiCompat.ollama(), OpenAiCompat.autoDetect("custom", "http://localhost:11434"));
        assertEquals(OpenAiCompat.vllm(), OpenAiCompat.autoDetect("vllm", "http://localhost:8000"));
        assertEquals(OpenAiCompat.openai(), OpenAiCompat.autoDetect("openai", "https://api.openai.com"));
    }
}
