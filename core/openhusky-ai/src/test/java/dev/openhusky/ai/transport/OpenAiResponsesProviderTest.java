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
import dev.openhusky.ai.model.TokenUsage;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiResponsesProviderTest {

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
    void serializesResponsesPayloadAndParsesSseStateMachine() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();

        server.createContext("/v1/responses", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = ""
                        + "event: response.created\n"
                        + "data: {\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\",\"model\":\"gpt-5\"}}\n\n"
                        + "event: response.output_item.added\n"
                        + "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[]}}\n\n"
                        + "event: response.reasoning_summary_text.delta\n"
                        + "data: {\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"Analyzing query\"}\n\n"
                        + "event: response.output_item.done\n"
                        + "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Analyzing query\"}],\"encrypted_content\":\"enc_xyz\"}}\n\n"
                        + "event: response.output_item.added\n"
                        + "data: {\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"type\":\"message\",\"id\":\"msg_1\",\"content\":[]}}\n\n"
                        + "event: response.output_text.delta\n"
                        + "data: {\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"Calling tool.\"}\n\n"
                        + "event: response.output_item.done\n"
                        + "data: {\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"type\":\"message\",\"id\":\"msg_1\",\"content\":[{\"type\":\"output_text\",\"text\":\"Calling tool.\"}]}}\n\n"
                        + "event: response.output_item.added\n"
                        + "data: {\"type\":\"response.output_item.added\",\"output_index\":2,\"item\":{\"type\":\"function_call\",\"id\":\"fc_99\",\"call_id\":\"call_99\",\"name\":\"calc\",\"arguments\":\"\"}}\n\n"
                        + "event: response.function_call_arguments.delta\n"
                        + "data: {\"type\":\"response.function_call_arguments.delta\",\"output_index\":2,\"delta\":\"{\\\"x\\\":1\"}\n\n"
                        + "event: response.function_call_arguments.delta\n"
                        + "data: {\"type\":\"response.function_call_arguments.delta\",\"output_index\":2,\"delta\":\",\\\"y\\\":2}\"}\n\n"
                        + "event: response.output_item.done\n"
                        + "data: {\"type\":\"response.output_item.done\",\"output_index\":2,\"item\":{\"type\":\"function_call\",\"id\":\"fc_99\",\"call_id\":\"call_99\",\"name\":\"calc\",\"arguments\":\"{\\\"x\\\":1,\\\"y\\\":2}\"}}\n\n"
                        + "event: response.completed\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"model\":\"gpt-5\",\"status\":\"completed\",\"usage\":{\"input_tokens\":120,\"output_tokens\":25,\"input_tokens_details\":{\"cached_tokens\":30}}}}\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });

        ModelSpec model = new ModelSpec("gpt-5", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                400_000, 128_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);

        ToolSpec calc = new ToolSpec("calc", "Calculator",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"integer\"}}}"));

        List<Message> history = List.of(
                Message.UserMessage.of("start"),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("call_prev|fc_prev", "calc", "{\"x\":0}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of("provider", "openai", "model", "gpt-5")),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("call_prev|fc_prev", "calc", "0", false)),
                Message.UserMessage.of("now add 1 and 2")
        );

        ChatRequest request = ChatRequest.builder(model)
                .systemPrompt("You are helpful.")
                .messages(history)
                .tools(List.of(calc))
                .reasoningEffort(ReasoningEffort.MEDIUM)
                .cacheRetention(CacheRetention.SHORT)
                .cacheKey("resp-cache-1")
                .build();

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse response = provider.stream(request, AbortSignal.none(), events::add);

        JsonNode reqJson = captured.get();
        assertEquals("You are helpful.", reqJson.path("instructions").asText());
        assertEquals("medium", reqJson.path("reasoning").path("effort").asText());
        assertEquals("resp-cache-1", reqJson.path("prompt_cache_key").asText());
        assertEquals("function", reqJson.path("tools").get(0).path("type").asText());
        assertEquals("calc", reqJson.path("tools").get(0).path("name").asText());

        JsonNode input = reqJson.path("input");
        assertEquals("user", input.get(0).path("role").asText());
        assertEquals("function_call", input.get(1).path("type").asText());
        assertEquals("call_prev", input.get(1).path("call_id").asText());
        assertEquals("fc_prev", input.get(1).path("id").asText());
        assertEquals("function_call_output", input.get(2).path("type").asText());
        assertEquals("call_prev", input.get(2).path("call_id").asText());

        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ThinkingDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.TextDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallStart));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallDelta));
        assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ToolCallEnd));
        assertInstanceOf(StreamEvent.Done.class, events.get(events.size() - 1));

        assertEquals(StopReason.TOOL_USE, response.stopReason());
        assertEquals(90, response.usage().inputTokens());
        assertEquals(30, response.usage().cacheReadTokens());
        assertEquals(25, response.usage().outputTokens());
        assertEquals("call_99|fc_99", response.message().toolCalls().get(0).id());
        assertEquals("{\"x\":1,\"y\":2}", response.message().toolCalls().get(0).argumentsJson());
    }

    @Test
    void classifiesResponseFailedAndHttpErrors() {
        server.createContext("/failed/v1/responses", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = "event: response.failed\n"
                        + "data: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"Your input exceeds the context window of this model\"}}}\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/rate/v1/responses", exchange -> {
            byte[] err = "{\"error\":{\"message\":\"too many requests\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "4");
            exchange.sendResponseHeaders(429, err.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(err);
            }
        });

        ModelSpec model = ModelSpec.custom("gpt-5", 400_000, 128_000);
        OpenAiResponsesProvider failedProvider = new OpenAiResponsesProvider(
                ProviderConfig.builder("openai", baseUrl + "/failed").apiKey("k").build());
        assertThrows(ContextOverflowException.class, () -> failedProvider.stream(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none(), e -> {}));

        OpenAiResponsesProvider rateProvider = new OpenAiResponsesProvider(
                ProviderConfig.builder("openai", baseUrl + "/rate").apiKey("k").build());
        RateLimitException rle = assertThrows(RateLimitException.class, () -> rateProvider.stream(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none(), e -> {}));
        assertEquals(4L, rle.retryAfter().orElseThrow().toSeconds());
    }
}
