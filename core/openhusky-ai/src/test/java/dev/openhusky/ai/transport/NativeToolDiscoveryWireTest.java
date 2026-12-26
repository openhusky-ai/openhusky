package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.NativeToolDiscovery;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline wire & HTTP loopback tests for RFC-032 §4.1–§4.2 native tool discovery
 * (OpenAI Responses client tool_search & Anthropic Messages custom tool_reference).
 */
class NativeToolDiscoveryWireTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private static final ModelSpec RESPONSES_MODEL = new ModelSpec(
            "gpt-5", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
            400_000, 128_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final ModelSpec RESPONSES_OTHER_MODEL = new ModelSpec(
            "gpt-4.1", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
            400_000, 128_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final ModelSpec ANTHROPIC_MODEL = new ModelSpec(
            "claude-sonnet-4-5", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final ModelSpec CHAT_MODEL = new ModelSpec(
            "gpt-4o-mini", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

    private static final ToolSpec DIRECT_TOOL = spec("get_time", "Get current time");
    private static final ToolSpec SEARCH_TOOL = spec("search_tools", "Search on-demand tools");
    private static final ToolSpec REFUND_TOOL = spec("refund_order", "Refund a customer order");
    private static final ToolSpec SHIP_TOOL = spec("track_shipment", "Track shipment status");
    private static final ToolSpec ORPHAN_ACTIVE_TOOL = spec("invoice_pdf", "Generate invoice PDF");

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

    private static ToolSpec spec(String name, String description) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("id").put("type", "string");
        return new ToolSpec(name, description, schema);
    }

    private static Message.AssistantMessage searchCallMsg(String id, String argsJson, ModelSpec model) {
        return new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock(id, "search_tools", argsJson)),
                StopReason.TOOL_USE, TokenUsage.ZERO,
                Map.of("provider", model.provider(), "model", model.id(), "protocol", model.protocol().name()));
    }

    private static Message.ToolMessage searchResultMsg(String id, String name, String text, boolean isError) {
        return Message.ToolMessage.of(List.of(ContentBlock.ToolResultBlock.text(id, name, text, isError)));
    }

    @Test
    void chatRequestPreservesNativeMetadataOnEqualModelAndClearsOnDifferentModel() {
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL), List.of("refund_order"),
                Map.of("refund_order", "ts_1"));

        ChatRequest req = ChatRequest.builder(RESPONSES_MODEL)
                .tools(List.of(DIRECT_TOOL, SEARCH_TOOL, REFUND_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();

        assertEquals(nativeMeta, req.nativeToolDiscovery());
        assertEquals(nativeMeta, req.toBuilder().build().nativeToolDiscovery());
        assertEquals(nativeMeta, req.withModel(RESPONSES_MODEL).nativeToolDiscovery());
        assertNull(req.withModel(RESPONSES_OTHER_MODEL).nativeToolDiscovery());
        assertNull(req.withModel(CHAT_MODEL).nativeToolDiscovery());
        assertFalse(req.extraOptions().containsKey("nativeToolDiscovery"));
        // tools() always retains the generic view
        assertEquals(List.of("get_time", "search_tools", "refund_order"),
                req.tools().stream().map(ToolSpec::name).toList());
    }

    @Test
    void fallbackProviderKeepsNativeOnSameModelPrimaryRouteAndDropsOnDifferentModel() {
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL), List.of(), Map.of());
        AtomicReference<ChatRequest> seenPrimary = new AtomicReference<>();
        AtomicReference<ChatRequest> seenSecondary = new AtomicReference<>();

        FallbackProvider fallback = FallbackProvider.of(
                new FallbackProvider.Route(RESPONSES_MODEL, (req, sig, sink) -> {
                    seenPrimary.set(req);
                    throw new dev.openhusky.ai.error.TransientLlmException("boom", "p1", 503, null, null);
                }),
                new FallbackProvider.Route(RESPONSES_OTHER_MODEL, (req, sig, sink) -> {
                    seenSecondary.set(req);
                    return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN,
                            TokenUsage.ZERO, RESPONSES_OTHER_MODEL.id());
                })
        );

        ChatRequest req = ChatRequest.builder(RESPONSES_MODEL)
                .tools(List.of(DIRECT_TOOL, SEARCH_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();

        fallback.stream(req, AbortSignal.none(), e -> {});
        assertNotNull(seenPrimary.get().nativeToolDiscovery());
        assertNull(seenSecondary.get().nativeToolDiscovery());
    }

    @Test
    void responsesEncoderUsesClientToolSearchAndReplaysPairedHistoryWithoutFcId() {
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL,
                SEARCH_TOOL,
                List.of(REFUND_TOOL, SHIP_TOOL, ORPHAN_ACTIVE_TOOL),
                List.of("refund_order", "invoice_pdf"),
                Map.of("refund_order", "ts_good|fc_old", "invoice_pdf", "ts_compacted_away")
        );

        ChatRequest req = ChatRequest.builder(RESPONSES_MODEL)
                .messages(List.of(
                        Message.UserMessage.of("Refund my order"),
                        searchCallMsg("ts_good|fc_old", "{\"query\":\"refund\"}", RESPONSES_MODEL),
                        searchResultMsg("ts_good|fc_old", "search_tools", "Activated refund_order", false),
                        searchCallMsg("ts_bad_args", "[not-an-object]", RESPONSES_MODEL),
                        searchResultMsg("ts_bad_args", "search_tools", "Ignored", false),
                        searchCallMsg("ts_err", "{\"query\":\"ship\"}", RESPONSES_MODEL),
                        searchResultMsg("ts_err", "search_tools", "Strategy failed", true),
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c_biz|fc_biz", "get_time", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO,
                                Map.of("provider", "openai", "model", "gpt-5", "protocol", "OPENAI_RESPONSES")),
                        searchResultMsg("c_biz|fc_biz", "get_time", "12:00", false)
                ))
                .tools(List.of(DIRECT_TOOL, SEARCH_TOOL, REFUND_TOOL, ORPHAN_ACTIVE_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();

        ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl).build();
        ObjectNode payload = OpenAiResponsesRequestEncoder.buildPayload(req, cfg, false);

        // Top-level tools: DIRECT, client tool_search, and fallback active tool (invoice_pdf).
        // refund_order MUST NOT be duplicated at top level; search_tools MUST NOT be a function.
        JsonNode tools = payload.path("tools");
        assertEquals(3, tools.size(), tools.toPrettyString());
        assertEquals("function", tools.get(0).path("type").asText());
        assertEquals("get_time", tools.get(0).path("name").asText());

        assertEquals("tool_search", tools.get(1).path("type").asText());
        assertEquals("client", tools.get(1).path("execution").asText());
        assertFalse(tools.get(1).has("name"));
        assertTrue(tools.get(1).path("parameters").isObject());

        assertEquals("function", tools.get(2).path("type").asText());
        assertEquals("invoice_pdf", tools.get(2).path("name").asText());
        assertFalse(tools.get(2).has("defer_loading"));

        // Verify replayed input items
        JsonNode input = payload.path("input");
        // Item 1: tool_search_call without fc_ id
        JsonNode tsCall = input.get(1);
        assertEquals("tool_search_call", tsCall.path("type").asText());
        assertEquals("ts_good", tsCall.path("call_id").asText());
        assertFalse(tsCall.has("id"), "tool_search_call replay must NOT attach fc_ id");
        assertEquals("client", tsCall.path("execution").asText());
        assertEquals("completed", tsCall.path("status").asText());
        assertEquals("refund", tsCall.path("arguments").path("query").asText());

        // Item 2: tool_search_output with strictly 5 fields and defer_loading:true
        JsonNode tsOut = input.get(2);
        assertEquals("tool_search_output", tsOut.path("type").asText());
        assertEquals("ts_good", tsOut.path("call_id").asText());
        assertEquals("client", tsOut.path("execution").asText());
        assertEquals("completed", tsOut.path("status").asText());
        assertEquals(5, tsOut.size(), "tool_search_output must contain only type, call_id, execution, status, tools");
        assertEquals(1, tsOut.path("tools").size());
        assertEquals("refund_order", tsOut.path("tools").get(0).path("name").asText());
        assertTrue(tsOut.path("tools").get(0).path("defer_loading").asBoolean());

        // Item 3 & 4: invalid non-object historical arguments replay as {} with empty tools
        assertEquals("tool_search_call", input.get(3).path("type").asText());
        assertTrue(input.get(3).path("arguments").isObject());
        assertTrue(input.get(3).path("arguments").isEmpty());
        assertEquals("tool_search_output", input.get(4).path("type").asText());
        assertEquals(0, input.get(4).path("tools").size());

        // Item 5 & 6: error result emits empty tools (no error text exposed)
        assertEquals("tool_search_output", input.get(6).path("type").asText());
        assertEquals(0, input.get(6).path("tools").size());
        assertFalse(input.get(6).has("output"));

        // Item 7 & 8: normal business call remains function_call / function_call_output
        assertEquals("function_call", input.get(7).path("type").asText());
        assertEquals("fc_biz", input.get(7).path("id").asText());
        assertEquals("function_call_output", input.get(8).path("type").asText());
    }

    @Test
    void responsesRejectsConflictingServerToolSearchBeforeHttp() {
        ObjectNode rawToolSearch = MAPPER.createObjectNode().put("type", "tool_search");
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL), List.of(), Map.of());
        ChatRequest req = ChatRequest.builder(RESPONSES_MODEL)
                .tools(List.of(SEARCH_TOOL))
                .serverTools(ServerTool.raw(rawToolSearch))
                .nativeToolDiscovery(nativeMeta)
                .build();

        AtomicInteger httpHits = new AtomicInteger();
        server.createContext("/v1/responses", exchange -> {
            httpHits.incrementAndGet();
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });

        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);
        assertThrows(InvalidRequestException.class, () -> provider.complete(req, AbortSignal.none()));
        assertThrows(InvalidRequestException.class, () -> RetryInterceptor.defaults()
                .intercept(req, AbortSignal.none(), e -> {}, provider::stream));
        assertEquals(0, httpHits.get(), "Conflict must fail before HTTP");
    }

    @Test
    void responsesJsonAndSseParseClientToolSearchAndIsolateHostedSearch() {
        server.createContext("/v1/responses", exchange -> {
            JsonNode body = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            boolean streaming = body.path("stream").asBoolean(false);
            if (!streaming) {
                String json = """
                        {
                          "id": "resp_1",
                          "model": "gpt-5",
                          "status": "completed",
                          "output": [
                            {"type": "tool_search_call", "id": "tsc_hosted", "execution": "server", "arguments": {"query": "x"}},
                            {"type": "tool_search_output", "id": "tso_hosted", "execution": "server", "tools": []},
                            {"type": "tool_search_call", "id": "tsc_99", "call_id": "call_ts_99", "execution": "client", "arguments": {"query": "refund", "limit": 4}}
                          ],
                          "usage": {"input_tokens": 20, "output_tokens": 5}
                        }
                        """;
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            } else {
                // Out-of-order output_index + terminal-only call backfill!
                String sse = ""
                        + "event: response.output_item.added\n"
                        + "data: {\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"type\":\"tool_search_call\",\"id\":\"tsc_2\",\"call_id\":\"call_2\",\"execution\":\"client\"}}\n\n"
                        + "event: response.output_item.done\n"
                        + "data: {\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"type\":\"tool_search_call\",\"id\":\"tsc_2\",\"call_id\":\"call_2\",\"execution\":\"client\",\"arguments\":{\"names\":[\"refund_order\"]}}}\n\n"
                        + "event: response.completed\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_2\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":["
                        + "{\"type\":\"tool_search_call\",\"id\":\"tsc_0\",\"call_id\":\"call_0\",\"execution\":\"client\",\"arguments\":{\"query\":\"ship\"}},"
                        + "{\"type\":\"tool_search_call\",\"id\":\"tsc_2\",\"call_id\":\"call_2\",\"execution\":\"client\",\"arguments\":{\"names\":[\"refund_order\"]}}"
                        + "],\"usage\":{\"input_tokens\":30,\"output_tokens\":10}}}\n\n";
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sse.getBytes(StandardCharsets.UTF_8));
                }
            }
        });

        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL, SHIP_TOOL), List.of(), Map.of());
        ChatRequest req = ChatRequest.builder(RESPONSES_MODEL)
                .messages(List.of(Message.UserMessage.of("find tools")))
                .tools(List.of(SEARCH_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();

        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);

        // JSON response
        ChatResponse jsonResp = provider.complete(req, AbortSignal.none());
        assertEquals(StopReason.TOOL_USE, jsonResp.stopReason());
        assertEquals(1, jsonResp.message().toolCalls().size());
        ContentBlock.ToolCallBlock tc = jsonResp.message().toolCalls().get(0);
        assertEquals("call_ts_99", tc.id(), "Internal ID must be call_id without item id");
        assertEquals("search_tools", tc.name());
        assertEquals("{\"query\":\"refund\",\"limit\":4}", tc.argumentsJson());

        // Hosted search stays in serverToolResults
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> serverResults = (List<Map<String, Object>>)
                jsonResp.message().metadata().get(Message.AssistantMessage.META_SERVER_TOOL_RESULTS);
        assertNotNull(serverResults);
        assertEquals(2, serverResults.size());
        assertEquals("tool_search_output", serverResults.get(1).get("type"));
        assertEquals("server", serverResults.get(0).get("execution"));

        // SSE response: sorted by output_index, terminal-only item backfilled, Start and End exactly once each
        List<StreamEvent> events = new ArrayList<>();
        ChatResponse sseResp = provider.stream(req, AbortSignal.none(), events::add);
        assertEquals(StopReason.TOOL_USE, sseResp.stopReason());
        List<ContentBlock.ToolCallBlock> calls = sseResp.message().toolCalls();
        assertEquals(2, calls.size());
        assertEquals("call_0", calls.get(0).id());
        assertEquals("call_2", calls.get(1).id());

        assertEquals(1, events.stream().filter(e -> e instanceof StreamEvent.ToolCallStart s && "call_0".equals(s.id())).count());
        assertEquals(1, events.stream().filter(e -> e instanceof StreamEvent.ToolCallEnd s && "call_0".equals(s.toolCall().id())).count());
        assertEquals(1, events.stream().filter(e -> e instanceof StreamEvent.ToolCallStart s && "call_2".equals(s.id())).count());
        assertEquals(1, events.stream().filter(e -> e instanceof StreamEvent.ToolCallEnd s && "call_2".equals(s.toolCall().id())).count());
    }

    @Test
    void terminalOutputPreservesTextAndDoesNotRedispatchAnEnrichedFunctionCall() {
        server.createContext("/v1/responses", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String sse = """
                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":2,"item":{"type":"function_call","name":"get_time","call_id":"clock","arguments":"{}"}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Searching"}]},{"type":"tool_search_call","execution":"client","call_id":"find","arguments":{"query":"refund"}},{"type":"function_call","name":"get_time","call_id":"clock","id":"fc_1","arguments":"{}"},{"type":"tool_search_output","id":"hosted","execution":"server","tools":[]}]}}

                    """;
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(sse.getBytes(StandardCharsets.UTF_8));
            }
        });
        var request = ChatRequest.builder(RESPONSES_MODEL)
                .messages(List.of(Message.UserMessage.of("find tools")))
                .tools(List.of(DIRECT_TOOL, SEARCH_TOOL))
                .nativeToolDiscovery(new NativeToolDiscovery(
                        RESPONSES_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL), List.of(), Map.of()))
                .build();
        var events = new ArrayList<StreamEvent>();
        var result = Providers.openaiResponses("test", baseUrl).stream(request, AbortSignal.none(), events::add);
        var message = result.message();
        assertAll(
                () -> assertEquals(List.of("find", "clock"), message.toolCalls().stream().map(ContentBlock.ToolCallBlock::id).toList()),
                () -> assertEquals(new ContentBlock.TextBlock("Searching"), message.content().get(0)),
                () -> assertEquals(1, events.stream().filter(StreamEvent.TextDelta.class::isInstance).count()),
                () -> assertEquals(2, events.stream().filter(StreamEvent.ToolCallStart.class::isInstance).count()),
                () -> assertEquals(2, events.stream().filter(StreamEvent.ToolCallEnd.class::isInstance).count()),
                () -> assertNotNull(message.metadata().get(Message.AssistantMessage.META_SERVER_TOOL_RESULTS)));
    }

    @Test
    void responsesRejectsUnexpectedClientCallMissingCallIdAndNonObjectArgs() {
        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);
        AtomicReference<String> bodyRef = new AtomicReference<>();
        server.createContext("/v1/responses", exchange -> {
            byte[] bytes = bodyRef.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });

        // 1. Unexpected client tool_search_call when native discovery is NOT enabled
        bodyRef.set("{\"id\":\"r\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":[{\"type\":\"tool_search_call\",\"call_id\":\"c1\",\"execution\":\"client\",\"arguments\":{\"query\":\"x\"}}]}");
        ChatRequest genericReq = ChatRequest.builder(RESPONSES_MODEL).messages(List.of(Message.UserMessage.of("hi"))).build();
        assertThrows(InvalidRequestException.class, () -> provider.complete(genericReq, AbortSignal.none()));

        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL), List.of(), Map.of());
        ChatRequest nativeReq = genericReq.toBuilder().tools(List.of(SEARCH_TOOL)).nativeToolDiscovery(nativeMeta).build();

        // 2. Missing call_id
        bodyRef.set("{\"id\":\"r\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":[{\"type\":\"tool_search_call\",\"execution\":\"client\",\"arguments\":{\"query\":\"x\"}}]}");
        assertThrows(InvalidRequestException.class, () -> provider.complete(nativeReq, AbortSignal.none()));

        // 3. Non-object final arguments
        bodyRef.set("{\"id\":\"r\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":[{\"type\":\"tool_search_call\",\"call_id\":\"c1\",\"execution\":\"client\",\"arguments\":\"not-object\"}]}");
        assertThrows(InvalidRequestException.class, () -> provider.complete(nativeReq, AbortSignal.none()));
    }

    @Test
    void anthropicEncoderEmitsDeferLoadingToolReferencesAndPreservesNonDeferredCacheControl() {
        // Cross-protocol ID containing '|' which MessageTransformer normalizes for Anthropic!
        String origCallId = "call_old|fc_123";
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                ANTHROPIC_MODEL,
                SEARCH_TOOL,
                List.of(REFUND_TOOL, SHIP_TOOL, ORPHAN_ACTIVE_TOOL),
                List.of("refund_order", "invoice_pdf"),
                Map.of("refund_order", origCallId, "invoice_pdf", "missing_origin")
        );

        ChatRequest req = ChatRequest.builder(ANTHROPIC_MODEL)
                .cacheRetention(CacheRetention.SHORT)
                .messages(List.of(
                        Message.UserMessage.of("Check billing"),
                        searchCallMsg(origCallId, "{\"query\":\"refund\"}", RESPONSES_MODEL),
                        searchResultMsg(origCallId, "search_tools", "Activated refund_order", false),
                        searchCallMsg("c_err", "{\"query\":\"ship\"}", ANTHROPIC_MODEL),
                        searchResultMsg("c_err", "search_tools", "No results", false)
                ))
                .tools(List.of(DIRECT_TOOL, SEARCH_TOOL, REFUND_TOOL, ORPHAN_ACTIVE_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();

        ProviderConfig cfg = ProviderConfig.builder("anthropic", baseUrl).build();
        ObjectNode payload = AnthropicRequestEncoder.buildPayload(req, cfg, false);

        // Non-deferred tools: get_time, search_tools, invoice_pdf (fallback active).
        // cache_control MUST be on invoice_pdf (last non-deferred tool) and NEVER on deferred tools!
        JsonNode tools = payload.path("tools");
        assertEquals(5, tools.size(), tools.toPrettyString());
        assertEquals("get_time", tools.get(0).path("name").asText());
        assertFalse(tools.get(0).has("defer_loading"));
        assertEquals("search_tools", tools.get(1).path("name").asText());
        assertFalse(tools.get(1).has("defer_loading"));
        assertEquals("invoice_pdf", tools.get(2).path("name").asText());
        assertFalse(tools.get(2).has("defer_loading"));
        assertTrue(tools.get(2).has("cache_control"), "cache_control must land on last non-deferred tool");

        // Deferred tools: refund_order, track_shipment (no cache_control, no duplicates)
        assertEquals("refund_order", tools.get(3).path("name").asText());
        assertTrue(tools.get(3).path("defer_loading").asBoolean());
        assertFalse(tools.get(3).has("cache_control"));
        assertEquals("track_shipment", tools.get(4).path("name").asText());
        assertTrue(tools.get(4).path("defer_loading").asBoolean());
        assertFalse(tools.get(4).has("cache_control"));

        // Replayed tool_result for origCallId (after MessageTransformer ID rewrite!) has ONLY tool_reference blocks
        JsonNode toolMsgContent = payload.path("messages").get(2).path("content");
        assertEquals(1, toolMsgContent.size());
        JsonNode refContent = toolMsgContent.get(0).path("content");
        assertTrue(refContent.isArray());
        assertEquals(1, refContent.size());
        assertEquals("tool_reference", refContent.get(0).path("type").asText());
        assertEquals("refund_order", refContent.get(0).path("tool_name").asText());

        // No-hit result keeps plain string content
        JsonNode noHitContent = payload.path("messages").get(4).path("content").get(0).path("content");
        assertTrue(noHitContent.isTextual());
        assertEquals("No results", noHitContent.asText());
    }

    @Test
    void anthropicRejectsConflictingServerToolSearchAndDoesNotForceBetaHeader() {
        ObjectNode rawAnthropicSearch = MAPPER.createObjectNode()
                .put("type", "tool_search_tool_bm25_20251119")
                .put("name", "tool_search_tool_bm25");
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                ANTHROPIC_MODEL, SEARCH_TOOL, List.of(REFUND_TOOL), List.of(), Map.of());
        ChatRequest conflictReq = ChatRequest.builder(ANTHROPIC_MODEL)
                .tools(List.of(SEARCH_TOOL))
                .serverTools(ServerTool.raw(rawAnthropicSearch))
                .nativeToolDiscovery(nativeMeta)
                .build();

        AtomicInteger httpHits = new AtomicInteger();
        AtomicReference<String> betaHeader = new AtomicReference<>();
        server.createContext("/v1/messages", exchange -> {
            httpHits.incrementAndGet();
            betaHeader.set(exchange.getRequestHeaders().getFirst("anthropic-beta"));
            byte[] bytes = "{\"id\":\"m1\",\"model\":\"claude-sonnet-4-5\",\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });

        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant", baseUrl);
        assertThrows(InvalidRequestException.class, () -> provider.complete(conflictReq, AbortSignal.none()));
        assertEquals(0, httpHits.get());

        // Without conflict: no forced anthropic-beta header
        ChatRequest okReq = ChatRequest.builder(ANTHROPIC_MODEL)
                .messages(List.of(Message.UserMessage.of("hi")))
                .tools(List.of(SEARCH_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();
        ChatResponse resp = provider.complete(okReq, AbortSignal.none());
        assertEquals("ok", resp.message().plainText());
        assertNull(betaHeader.get(), "Native loading must NOT force an anthropic-beta header");
    }

    @Test
    void duplicateCallIdAssociatesOriginsOnlyWithMostRecentValidPair() {
        NativeToolDiscovery nativeMeta = new NativeToolDiscovery(
                RESPONSES_MODEL,
                SEARCH_TOOL,
                List.of(REFUND_TOOL),
                List.of("refund_order"),
                Map.of("refund_order", "dup_id")
        );
        ChatRequest req = ChatRequest.builder(RESPONSES_MODEL)
                .messages(List.of(
                        Message.UserMessage.of("first"),
                        searchCallMsg("dup_id", "{\"query\":\"refund\"}", RESPONSES_MODEL),
                        searchResultMsg("dup_id", "search_tools", "first result", false),
                        searchCallMsg("dup_id", "{\"query\":\"refund\"}", RESPONSES_MODEL),
                        searchResultMsg("dup_id", "search_tools", "second result", false),
                        searchCallMsg("dup_id", "{\"unload\":[\"track_shipment\"]}", RESPONSES_MODEL),
                        searchResultMsg("dup_id", "search_tools", "removed", false)
                ))
                .tools(List.of(SEARCH_TOOL, REFUND_TOOL))
                .nativeToolDiscovery(nativeMeta)
                .build();

        ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl).build();
        ObjectNode payload = OpenAiResponsesRequestEncoder.buildPayload(req, cfg, false);
        JsonNode input = payload.path("input");
        assertEquals(0, input.get(6).path("tools").size(), "Unloading cannot be a source of definitions");
        assertEquals(0, input.get(2).path("tools").size(), "Earlier duplicate ID must not claim origins");
        assertEquals(1, input.get(4).path("tools").size(), "Most recent valid pair owns the origin");
        assertEquals("refund_order", input.get(4).path("tools").get(0).path("name").asText());
    }

    @Test
    void messageTransformerTransformWithIdMapExposesNormalizedMapping() {
        String rawId = "call_abc|fc_xyz";
        MessageTransformer.TransformResult tr = MessageTransformer.transformWithIdMap(
                List.of(
                        searchCallMsg(rawId, "{}", RESPONSES_MODEL),
                        searchResultMsg(rawId, "search_tools", "ok", false)
                ),
                MessageTransformer.Target.from(ANTHROPIC_MODEL)
        );
        String mapped = tr.toolCallIdMap().get(rawId);
        assertNotNull(mapped);
        assertNotEquals(rawId, mapped);
        assertEquals(mapped, ((Message.AssistantMessage) tr.messages().get(0)).toolCalls().get(0).id());
        assertEquals(mapped, ((Message.ToolMessage) tr.messages().get(1)).toolResults().get(0).toolCallId());
    }
}
