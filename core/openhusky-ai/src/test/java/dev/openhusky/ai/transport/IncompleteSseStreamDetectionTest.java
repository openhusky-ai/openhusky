package dev.openhusky.ai.transport;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline wire tests verifying incomplete/truncated SSE stream detection across OpenAI Chat Completions,
 * Google Gemini, and Anthropic Messages providers.
 */
class IncompleteSseStreamDetectionTest {

    private static final ModelSpec OPENAI_MODEL = ModelSpec.custom("gpt-4o", 128_000, 16_384);
    private static final ModelSpec GEMINI_MODEL = new ModelSpec(
            "gemini-2.5-flash", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
            1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final ModelSpec ANTHROPIC_MODEL = new ModelSpec(
            "claude-sonnet-4-20250514", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 64_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;
    private final AtomicReference<String> nextSseBody = new AtomicReference<>("");

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor("ai-r07-test-srv-");
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] payload = nextSseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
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

    // ---- OpenAI Chat Completions ----

    @Test
    void openAiNormalFinishWithFinishReasonAndDoneSucceeds() {
        nextSseBody.set(""
                + "data: {\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}\n\n"
                + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n");

        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);
        List<StreamEvent> events = new ArrayList<>();
        ChatResponse resp = provider.stream(request(OPENAI_MODEL), AbortSignal.none(), events::add);

        assertEquals("Hello", resp.message().plainText());
        assertEquals(StopReason.END_TURN, resp.stopReason());
        assertTrue(events.stream().anyMatch(StreamEvent.Done.class::isInstance));
    }

    @Test
    void openAiFinishReasonOnlyWithoutDoneSucceeds() {
        nextSseBody.set(""
                + "data: {\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Complete\"}}]}\n\n"
                + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n");

        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);
        List<StreamEvent> events = new ArrayList<>();
        ChatResponse resp = provider.stream(request(OPENAI_MODEL), AbortSignal.none(), events::add);

        assertEquals("Complete", resp.message().plainText());
        assertEquals(StopReason.END_TURN, resp.stopReason());
        assertTrue(events.stream().anyMatch(StreamEvent.Done.class::isInstance));
    }

    @Test
    void openAiDoneOnlyWithValidTextAndValidToolJsonSucceeds() {
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);

        // Text-only with [DONE] and no finish_reason
        nextSseBody.set(""
                + "data: {\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Gateway text\"}}]}\n\n"
                + "data: [DONE]\n\n");
        List<StreamEvent> textEvents = new ArrayList<>();
        ChatResponse textResp = provider.stream(request(OPENAI_MODEL), AbortSignal.none(), textEvents::add);
        assertEquals("Gateway text", textResp.message().plainText());
        assertTrue(textEvents.stream().anyMatch(StreamEvent.Done.class::isInstance));

        // Valid tool JSON with [DONE] and no finish_reason
        nextSseBody.set(""
                + "data: {\"id\":\"c2\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\"}}]}}]}\n\n"
                + "data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"ok\\\"}\"}}]}}]}\n\n"
                + "data: [DONE]\n\n");
        List<StreamEvent> toolEvents = new ArrayList<>();
        ChatResponse toolResp = provider.stream(request(OPENAI_MODEL), AbortSignal.none(), toolEvents::add);
        assertEquals(StopReason.TOOL_USE, toolResp.stopReason());
        assertEquals(1, toolResp.message().toolCalls().size());
        assertEquals("{\"q\":\"ok\"}", toolResp.message().toolCalls().get(0).argumentsJson());
        assertTrue(toolEvents.stream().anyMatch(StreamEvent.ToolCallEnd.class::isInstance));
        assertTrue(toolEvents.stream().anyMatch(StreamEvent.Done.class::isInstance));
    }

    @Test
    void openAiDoneOnlyWithTruncatedOrNonObjectToolJsonThrowsBeforeToolCallEndAndDone() {
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);

        // Truncated tool JSON with [DONE]
        nextSseBody.set(""
                + "data: {\"id\":\"c3\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\"unterminated\"}}]}}]}\n\n"
                + "data: [DONE]\n\n");
        List<StreamEvent> truncatedEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(OPENAI_MODEL), AbortSignal.none(), truncatedEvents::add));
        assertTrue(truncatedEvents.stream().noneMatch(StreamEvent.ToolCallEnd.class::isInstance),
                "Must not emit ToolCallEnd on truncated tool JSON");
        assertTrue(truncatedEvents.stream().noneMatch(StreamEvent.Done.class::isInstance),
                "Must not emit Done on truncated tool JSON");

        // Non-object JSON (array) with [DONE]
        nextSseBody.set(""
                + "data: {\"id\":\"c4\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"[1,2,3]\"}}]}}]}\n\n"
                + "data: [DONE]\n\n");
        List<StreamEvent> arrayEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(OPENAI_MODEL), AbortSignal.none(), arrayEvents::add));
        assertTrue(arrayEvents.stream().noneMatch(StreamEvent.ToolCallEnd.class::isInstance));
        assertTrue(arrayEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));
    }

    @Test
    void openAiRejectsEmptyStreamDoneWithoutDataPartialTextAndTruncatedToolWithoutTermination() {
        OpenAiChatCompletionsProvider provider = Providers.openai("sk-test", baseUrl);

        // 1. Completely empty 200 SSE stream
        nextSseBody.set("");
        List<StreamEvent> emptyEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(OPENAI_MODEL), AbortSignal.none(), emptyEvents::add));
        assertTrue(emptyEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 2. [DONE] without any data chunk
        nextSseBody.set("data: [DONE]\n\n");
        List<StreamEvent> doneOnlyNoData = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(OPENAI_MODEL), AbortSignal.none(), doneOnlyNoData::add));
        assertTrue(doneOnlyNoData.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 3. Partial text without finish_reason or [DONE]
        nextSseBody.set("data: {\"id\":\"c5\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Halfway\"}}]}\n\n");
        List<StreamEvent> partialTextEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(OPENAI_MODEL), AbortSignal.none(), partialTextEvents::add));
        assertTrue(partialTextEvents.stream().anyMatch(StreamEvent.TextDelta.class::isInstance));
        assertTrue(partialTextEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 4. Truncated tool args without finish_reason or [DONE]
        nextSseBody.set("data: {\"id\":\"c6\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_3\",\"type\":\"function\",\"function\":{\"name\":\"edit\",\"arguments\":\"{\\\"path\\\":\\\"a\"}}]}}]}\n\n");
        List<StreamEvent> partialToolEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(OPENAI_MODEL), AbortSignal.none(), partialToolEvents::add));
        assertTrue(partialToolEvents.stream().noneMatch(StreamEvent.ToolCallEnd.class::isInstance));
        assertTrue(partialToolEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));
    }

    // ---- Google Gemini ----

    @Test
    void geminiNormalFinishSucceedsAndMissingFinishReasonOrEmptyStreamThrowsBeforeUsageAndDone() {
        GoogleGeminiProvider provider = Providers.gemini("k", baseUrl);

        // 1. Normal finish with finishReason: STOP
        nextSseBody.set(""
                + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Hello Gemini\"}]}}]}\n\n"
                + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"!\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":5}}\n\n");
        List<StreamEvent> okEvents = new ArrayList<>();
        ChatResponse okResp = provider.stream(request(GEMINI_MODEL), AbortSignal.none(), okEvents::add);
        assertEquals("Hello Gemini!", okResp.message().plainText());
        assertTrue(okEvents.stream().anyMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(okEvents.stream().anyMatch(StreamEvent.Done.class::isInstance));

        // 2. Empty 200 SSE stream
        nextSseBody.set("");
        List<StreamEvent> emptyEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(GEMINI_MODEL), AbortSignal.none(), emptyEvents::add));
        assertTrue(emptyEvents.stream().noneMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(emptyEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 3. Partial text + usageMetadata without finishReason
        nextSseBody.set(""
                + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Truncated\"}]}}],\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":3}}\n\n");
        List<StreamEvent> partialEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(GEMINI_MODEL), AbortSignal.none(), partialEvents::add));
        assertTrue(partialEvents.stream().noneMatch(StreamEvent.UsageDelta.class::isInstance),
                "Must not emit UsageDelta when finishReason is missing");
        assertTrue(partialEvents.stream().noneMatch(StreamEvent.Done.class::isInstance),
                "Must not emit Done when finishReason is missing");

        // 4. Function call chunk without finishReason
        nextSseBody.set(""
                + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"read_file\",\"args\":{\"path\":\"README.md\"}}}]}}]}\n\n");
        List<StreamEvent> toolNoFinish = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(GEMINI_MODEL), AbortSignal.none(), toolNoFinish::add));
        assertTrue(toolNoFinish.stream().noneMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(toolNoFinish.stream().noneMatch(StreamEvent.Done.class::isInstance));
    }

    // ---- Anthropic Messages ----

    @Test
    void anthropicNormalFinishSucceedsAndEmptyPartialOrUnclosedToolUseThrows() {
        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant-test", baseUrl);

        // 1. Normal finish with message_delta + message_stop
        nextSseBody.set(""
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"model\":\"claude-sonnet-4-20250514\",\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"All good\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":4}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n");
        List<StreamEvent> okEvents = new ArrayList<>();
        ChatResponse okResp = provider.stream(request(ANTHROPIC_MODEL), AbortSignal.none(), okEvents::add);
        assertEquals("All good", okResp.message().plainText());
        assertTrue(okEvents.stream().anyMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(okEvents.stream().anyMatch(StreamEvent.Done.class::isInstance));

        // 2. Empty 200 SSE stream (no message_start, no message_stop)
        nextSseBody.set("");
        List<StreamEvent> emptyEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(ANTHROPIC_MODEL), AbortSignal.none(), emptyEvents::add));
        assertTrue(emptyEvents.stream().noneMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(emptyEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 3. Partial text without message_delta or message_stop
        nextSseBody.set(""
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m2\",\"usage\":{\"input_tokens\":10}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Partial\"}}\n\n");
        List<StreamEvent> partialText = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(ANTHROPIC_MODEL), AbortSignal.none(), partialText::add));
        assertTrue(partialText.stream().noneMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(partialText.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 4. tool_use started without content_block_stop and without message_stop (even with stop_reason)
        nextSseBody.set(""
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m3\",\"usage\":{\"input_tokens\":10}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"run_cmd\",\"input\":{}}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"cmd\\\":\\\"ls\"}}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":8}}\n\n");
        List<StreamEvent> unclosedToolEvents = new ArrayList<>();
        assertThrows(TransientLlmException.class,
                () -> provider.stream(request(ANTHROPIC_MODEL), AbortSignal.none(), unclosedToolEvents::add));
        assertTrue(unclosedToolEvents.stream().noneMatch(StreamEvent.ToolCallEnd.class::isInstance),
                "Must not emit ToolCallEnd for unclosed tool_use block");
        assertTrue(unclosedToolEvents.stream().noneMatch(StreamEvent.UsageDelta.class::isInstance));
        assertTrue(unclosedToolEvents.stream().noneMatch(StreamEvent.Done.class::isInstance));

        // 5. tool_use properly closed with content_block_stop + message_delta(stop_reason) succeeds even without trailing message_stop
        nextSseBody.set(""
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m4\",\"usage\":{\"input_tokens\":10}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_2\",\"name\":\"run_cmd\",\"input\":{}}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"cmd\\\":\\\"ls\\\"}\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":8}}\n\n");
        List<StreamEvent> closedToolEvents = new ArrayList<>();
        ChatResponse closedToolResp = provider.stream(request(ANTHROPIC_MODEL), AbortSignal.none(), closedToolEvents::add);
        assertEquals(StopReason.TOOL_USE, closedToolResp.stopReason());
        assertEquals("{\"cmd\":\"ls\"}", closedToolResp.message().toolCalls().get(0).argumentsJson());
        assertTrue(closedToolEvents.stream().anyMatch(StreamEvent.Done.class::isInstance));
    }

    private static ChatRequest request(ModelSpec model) {
        return ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("hi")))
                .build();
    }
}
