package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ServerToolWireTest {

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
    void openAiResponsesCoexistenceStreamingAndCompleteMetadataWithZeroFakeToolCalls() throws Exception {
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        server.createContext("/v1/responses", exchange -> {
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            payloads.add(req);
            if (req.path("stream").asBoolean()) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    String sse = ""
                            + "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"in_progress\"}}\n\n"
                            + "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"completed\"}}\n\n"
                            + "data: {\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"type\":\"message\",\"id\":\"msg_1\"}}\n\n"
                            + "data: {\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"OpenHusky supports RFC-021.\"}\n\n"
                            + "data: {\"type\":\"response.output_text.annotation.added\",\"output_index\":1,\"annotation\":{\"type\":\"url_citation\",\"url\":\"https://openhusky.dev\",\"title\":\"OpenHusky\",\"start_index\":0,\"end_index\":9}}\n\n"
                            + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"model\":\"gpt-4.1\",\"status\":\"completed\",\"output\":[{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"completed\"},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"OpenHusky supports RFC-021.\",\"annotations\":[{\"type\":\"url_citation\",\"url\":\"https://openhusky.dev\",\"title\":\"OpenHusky\",\"start_index\":0,\"end_index\":9}]}]}]}}\n\n";
                    out.write(sse.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } else {
                byte[] ok = ("{\"id\":\"r2\",\"model\":\"gpt-4.1\",\"status\":\"completed\",\"output\":["
                        + "{\"type\":\"web_search_call\",\"id\":\"ws_2\",\"status\":\"completed\"},"
                        + "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Answer\",\"annotations\":[{\"type\":\"file_citation\",\"file_id\":\"file-9\",\"filename\":\"doc.pdf\",\"index\":3}]}]}"
                        + "]}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ok.length);
                try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
            }
        });

        ModelSpec model = new ModelSpec("gpt-4.1", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);
        ToolSpec clientTool = new ToolSpec("get_time", "Get time",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{}}"));
        ServerTool rawSearch = ServerTool.raw(MAPPER.readTree("{\"type\":\"web_search\",\"search_context_size\":\"high\"}"));

        // Fail-closed on unsupported UrlContext
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model)
                        .messages(List.of(Message.UserMessage.of("hi")))
                        .serverTools(ServerTool.urlContext())
                        .build(), AbortSignal.none()));

        ChatRequest req = ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("Search OpenHusky")))
                .tools(List.of(clientTool))
                .serverTools(ServerTool.webSearch(), ServerTool.codeExecution(), rawSearch)
                .build();

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse streamed = provider.stream(req, AbortSignal.none(), events::add);
        assertEquals(StopReason.END_TURN, streamed.stopReason());
        assertFalse(streamed.message().hasToolCalls());
        assertTrue(events.stream().noneMatch(e -> e instanceof StreamEvent.ToolCallStart
                || e instanceof StreamEvent.ToolCallDelta || e instanceof StreamEvent.ToolCallEnd));
        assertEquals("OpenHusky supports RFC-021.", streamed.message().plainText());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> citations = (List<Map<String, Object>>)
                streamed.message().metadata().get(Message.AssistantMessage.META_CITATIONS);
        assertNotNull(citations);
        assertEquals(1, citations.size());
        assertEquals("https://openhusky.dev", citations.get(0).get("url"));
        assertEquals("OpenHusky", citations.get(0).get("title"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> serverResults = (List<Map<String, Object>>)
                streamed.message().metadata().get(Message.AssistantMessage.META_SERVER_TOOL_RESULTS);
        assertNotNull(serverResults);
        assertEquals(1, serverResults.size());
        assertEquals("web_search_call", serverResults.get(0).get("type"));

        // Verify tools array preserves client tool first + server tools appended
        JsonNode tools = payloads.get(0).path("tools");
        assertEquals(4, tools.size());
        assertEquals("function", tools.get(0).path("type").asText());
        assertEquals("get_time", tools.get(0).path("name").asText());
        assertEquals("web_search", tools.get(1).path("type").asText());
        assertEquals("code_interpreter", tools.get(2).path("type").asText());
        assertEquals("auto", tools.get(2).path("container").path("type").asText());
        assertEquals("high", tools.get(3).path("search_context_size").asText());

        // Non-streaming complete()
        ChatResponse completed = provider.complete(req, AbortSignal.none());
        assertEquals(StopReason.END_TURN, completed.stopReason());
        assertFalse(completed.message().hasToolCalls());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fileCitations = (List<Map<String, Object>>)
                completed.message().metadata().get(Message.AssistantMessage.META_CITATIONS);
        assertEquals("file-9", fileCitations.get(0).get("fileId"));
        assertEquals("doc.pdf", fileCitations.get(0).get("filename"));
    }

    @Test
    void anthropicKeepsCacheControlOnLastClientToolAutoMergesCodeExecBetaAndParsesCitations() throws Exception {
        AtomicReference<JsonNode> capturedBody = new AtomicReference<>();
        AtomicReference<Headers> capturedHeaders = new AtomicReference<>();
        server.createContext("/v1/messages", exchange -> {
            capturedHeaders.set(exchange.getRequestHeaders());
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            capturedBody.set(req);
            if (req.path("stream").asBoolean()) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    String sse = ""
                            + "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"model\":\"claude-sonnet-4-5-20250929\",\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}\n\n"
                            + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_1\",\"name\":\"web_search\",\"input\":{}}}\n\n"
                            + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"query\\\":\\\"java\\\"}\"}}\n\n"
                            + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                            + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"web_search_tool_result\",\"tool_use_id\":\"srvtoolu_1\",\"content\":[]}}\n\n"
                            + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":1}\n\n"
                            + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                            + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"text_delta\",\"text\":\"Java 21 rocks\"}}\n\n"
                            + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"citations_delta\",\"citation\":{\"type\":\"web_search_result_location\",\"url\":\"https://openjdk.org\",\"title\":\"OpenJDK\",\"cited_text\":\"Virtual threads\"}}}\n\n"
                            + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":2}\n\n"
                            + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":12}}\n\n"
                            + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
                    out.write(sse.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } else {
                byte[] ok = ("{\"id\":\"m1\",\"model\":\"claude-sonnet-4-5-20250929\",\"content\":["
                        + "{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_2\",\"name\":\"code_execution\",\"input\":{\"code\":\"print(1)\"}},"
                        + "{\"type\":\"text\",\"text\":\"Result is 1\",\"citations\":[{\"type\":\"web_search_result_location\",\"url\":\"https://example.com\",\"title\":\"Example\",\"cited_text\":\"1\"}]}"
                        + "],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":5,\"output_tokens\":5}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ok.length);
                try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
            }
        });

        ModelSpec model = new ModelSpec("claude-sonnet-4-5-20250929", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant", baseUrl);
        ToolSpec clientTool = new ToolSpec("lookup", "Lookup", MAPPER.readTree("{\"type\":\"object\",\"properties\":{}}"));

        // Fail-closed on UrlContext
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model)
                        .messages(List.of(Message.UserMessage.of("hi")))
                        .serverTools(ServerTool.urlContext())
                        .build(), AbortSignal.none()));

        ChatRequest req = ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("Run python and search")))
                .tools(List.of(clientTool))
                .serverTools(ServerTool.webSearch(), ServerTool.codeExecution())
                .cacheRetention(CacheRetention.SHORT)
                .build();

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse streamed = provider.stream(req, AbortSignal.none(), events::add);
        assertEquals(StopReason.END_TURN, streamed.stopReason());
        assertFalse(streamed.message().hasToolCalls());
        assertTrue(events.stream().noneMatch(e -> e instanceof StreamEvent.ToolCallStart
                || e instanceof StreamEvent.ToolCallDelta || e instanceof StreamEvent.ToolCallEnd));

        assertEquals("code-execution-2025-05-22", capturedHeaders.get().getFirst("anthropic-beta"));
        JsonNode tools = capturedBody.get().path("tools");
        assertEquals(3, tools.size());
        // cache_control stays on last client tool, NOT on server tools!
        assertTrue(tools.get(0).has("cache_control"));
        assertFalse(tools.get(1).has("cache_control"));
        assertFalse(tools.get(2).has("cache_control"));
        assertEquals("web_search_20250305", tools.get(1).path("type").asText());
        assertEquals("code_execution_20250522", tools.get(2).path("type").asText());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> citations = (List<Map<String, Object>>)
                streamed.message().metadata().get(Message.AssistantMessage.META_CITATIONS);
        assertEquals(1, citations.size());
        assertEquals("https://openjdk.org", citations.get(0).get("url"));
        assertEquals("Virtual threads", citations.get(0).get("citedText"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> srvResults = (List<Map<String, Object>>)
                streamed.message().metadata().get(Message.AssistantMessage.META_SERVER_TOOL_RESULTS);
        assertEquals(2, srvResults.size());
        assertEquals("server_tool_use", srvResults.get(0).get("type"));

        ChatResponse completed = provider.complete(req, AbortSignal.none());
        assertFalse(completed.message().hasToolCalls());
        assertNotNull(completed.message().metadata().get(Message.AssistantMessage.META_CITATIONS));
        assertNotNull(completed.message().metadata().get(Message.AssistantMessage.META_SERVER_TOOL_RESULTS));
    }

    @Test
    void geminiEncodesAllServerToolsDegradesResponseFormatAndExtractsGroundingCitations() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        server.createContext("/v1beta/models/gemini-2.5-pro:generateContent", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = ("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                    + "{\"executableCode\":{\"language\":\"PYTHON\",\"code\":\"print(2+2)\"}},"
                    + "{\"codeExecutionResult\":{\"outcome\":\"OUTCOME_OK\",\"output\":\"4\\n\"}},"
                    + "{\"text\":\"The result is 4.\"}"
                    + "]},\"finishReason\":\"STOP\","
                    + "\"groundingMetadata\":{\"webSearchQueries\":[\"2+2\"],\"groundingChunks\":[{\"web\":{\"uri\":\"https://math.example.com\",\"title\":\"Math\"}}]},"
                    + "\"urlContextMetadata\":{\"urlMetadata\":[{\"retrievedUrl\":\"https://math.example.com\"}]}"
                    + "}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec model = new ModelSpec("gemini-2.5-pro", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        GoogleGeminiProvider provider = Providers.gemini("gem-key", baseUrl);
        ToolSpec fn = new ToolSpec("my_fn", "desc", MAPPER.readTree("{\"type\":\"object\",\"properties\":{}}"));

        ChatResponse response = provider.complete(ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("compute")))
                .tools(List.of(fn))
                .serverTools(ServerTool.webSearch(), ServerTool.codeExecution(), ServerTool.urlContext())
                .responseFormat(ResponseFormat.jsonObject())
                .build(), AbortSignal.none());

        // ResponseFormat degrades cleanly when serverTools are present (no responseMimeType=application/json)
        assertTrue(captured.get().path("generationConfig").path("responseMimeType").isMissingNode());
        JsonNode tools = captured.get().path("tools");
        assertEquals(4, tools.size());
        assertTrue(tools.get(0).has("functionDeclarations"));
        assertTrue(tools.get(1).has("googleSearch"));
        assertTrue(tools.get(2).has("codeExecution"));
        assertTrue(tools.get(3).has("urlContext"));

        assertEquals(StopReason.END_TURN, response.stopReason());
        assertFalse(response.message().hasToolCalls());
        assertEquals("The result is 4.", response.message().plainText());

        @SuppressWarnings("unchecked")
        Map<String, Object> grounding = (Map<String, Object>)
                response.message().metadata().get(Message.AssistantMessage.META_GROUNDING_METADATA);
        assertNotNull(grounding);
        assertTrue(grounding.containsKey("webSearchQueries"));
        assertTrue(grounding.containsKey("urlContextMetadata"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> citations = (List<Map<String, Object>>)
                response.message().metadata().get(Message.AssistantMessage.META_CITATIONS);
        assertEquals(1, citations.size());
        assertEquals("grounding_chunk", citations.get(0).get("type"));
        assertEquals("https://math.example.com", citations.get(0).get("url"));
        assertEquals("Math", citations.get(0).get("title"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> serverResults = (List<Map<String, Object>>)
                response.message().metadata().get(Message.AssistantMessage.META_SERVER_TOOL_RESULTS);
        assertEquals(2, serverResults.size());
        assertEquals("executableCode", serverResults.get(0).get("type"));
        assertEquals("codeExecutionResult", serverResults.get(1).get("type"));
    }

    @Test
    void openAiChatFailsClosedOnPortableServerToolsSupportsRawAndLegacyTwelveArgChatRequestCompiles() throws Exception {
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

        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi")))
                        .serverTools(ServerTool.webSearch()).build(), AbortSignal.none()));
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi")))
                        .serverTools(ServerTool.codeExecution()).build(), AbortSignal.none()));
        assertThrows(InvalidRequestException.class, () -> provider.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi")))
                        .serverTools(ServerTool.urlContext()).build(), AbortSignal.none()));

        // Raw escape hatch works
        provider.complete(ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("hi")))
                .serverTools(ServerTool.raw(MAPPER.readTree("{\"type\":\"vendor_custom_tool\"}")))
                .build(), AbortSignal.none());
        assertEquals("vendor_custom_tool", captured.get().path("tools").get(0).path("type").asText());

        // Legacy 12-arg ChatRequest constructor compiles and defaults serverTools to List.of()
        ChatRequest legacy = new ChatRequest(
                model, "sys", List.of(Message.UserMessage.of("hi")), List.of(),
                null, null, null, null, null, Map.of(), Map.of(), null);
        assertTrue(legacy.serverTools().isEmpty());
    }
}
