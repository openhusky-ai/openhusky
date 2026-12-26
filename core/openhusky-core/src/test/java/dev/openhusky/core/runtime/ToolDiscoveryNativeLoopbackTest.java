package dev.openhusky.core.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.AnthropicMessagesProvider;
import dev.openhusky.ai.transport.OpenAiResponsesProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real AgentLoop + local HTTP loopback end-to-end tests for RFC-032 §4.1–§4.2 native loading
 * (OpenAI Responses client tool_search & Anthropic Messages custom tool_reference),
 * plus 5-property validation matrix, fork/reopen, and temporarily-invisible unload/reset.
 */
class ToolDiscoveryNativeLoopbackTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec RESPONSES_MODEL = new ModelSpec(
            "gpt-5", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
            400_000, 128_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final ModelSpec ANTHROPIC_MODEL = new ModelSpec(
            "claude-sonnet-4-5", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");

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

    private static AgentTool tool(String name, String desc, AtomicInteger calls) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("orderId").put("type", "string");
        ToolSpec spec = new ToolSpec(name, desc, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                if (calls != null) {
                    calls.incrementAndGet();
                }
                return ToolResult.ok("refunded:" + args.get("orderId"));
            }
        };
    }

    @Test
    void endToEndOpenAiResponsesNativeClientSearchOverHttpLoopback() {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger refundCalls = new AtomicInteger();

        server.createContext("/v1/responses", exchange -> {
            JsonNode body = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(body);
            int turn = requests.size();
            String sse;
            if (turn == 1) {
                sse = ""
                        + "event: response.completed\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":["
                        + "{\"type\":\"tool_search_call\",\"id\":\"tsc_1\",\"call_id\":\"call_ts_1\",\"execution\":\"client\",\"arguments\":{\"query\":\"refund\",\"limit\":4}}"
                        + "],\"usage\":{\"input_tokens\":15,\"output_tokens\":5}}}\n\n";
            } else if (turn == 2) {
                sse = ""
                        + "event: response.completed\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r2\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":["
                        + "{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_rf_1\",\"name\":\"refund_order\",\"arguments\":\"{\\\"orderId\\\":\\\"ORD-42\\\"}\"}"
                        + "],\"usage\":{\"input_tokens\":25,\"output_tokens\":8}}}\n\n";
            } else {
                sse = ""
                        + "event: response.output_text.delta\n"
                        + "data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"Done ORD-42\"}\n\n"
                        + "event: response.completed\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r3\",\"model\":\"gpt-5\",\"status\":\"completed\",\"usage\":{\"input_tokens\":30,\"output_tokens\":6}}}\n\n";
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sse.getBytes(StandardCharsets.UTF_8));
            }
        });

        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);
        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().equals("refund_order") ? Exposure.deferred("billing") : Exposure.direct())
                .groupDescription("billing", "Refund and billing operations")
                .nativeLoadingWhen(m -> m.equals(RESPONSES_MODEL))
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(RESPONSES_MODEL).provider(provider)
                .tool(tool("refund_order", "Refund a paid order", refundCalls))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            RunResult result = runtime.openSession("s-resp-loop", ALICE).prompt("Refund ORD-42");
            assertEquals("Done ORD-42", result.finalText());
        }

        assertEquals(3, requests.size());
        assertEquals(1, refundCalls.get());

        // Turn 1: only client tool_search declared (no function search_tools, no refund_order)
        JsonNode req1Tools = requests.get(0).path("tools");
        assertEquals(1, req1Tools.size());
        assertEquals("tool_search", req1Tools.get(0).path("type").asText());
        assertEquals("client", req1Tools.get(0).path("execution").asText());

        // Turn 2: tool_search_call (no fc_ id) + tool_search_output (5 fields, defer_loading:true refund_order)
        JsonNode req2Input = requests.get(1).path("input");
        assertEquals("tool_search_call", req2Input.get(1).path("type").asText());
        assertFalse(req2Input.get(1).has("id"));
        assertEquals("tool_search_output", req2Input.get(2).path("type").asText());
        assertEquals(5, req2Input.get(2).size());
        assertEquals("refund_order", req2Input.get(2).path("tools").get(0).path("name").asText());
        assertTrue(req2Input.get(2).path("tools").get(0).path("defer_loading").asBoolean());
        // Not duplicated in top-level tools[]
        assertEquals(1, requests.get(1).path("tools").size());
        assertEquals("tool_search", requests.get(1).path("tools").get(0).path("type").asText());
    }

    @Test
    void endToEndAnthropicNativeCustomSearchOverHttpLoopback() {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        List<String> betaHeaders = new CopyOnWriteArrayList<>();
        AtomicInteger refundCalls = new AtomicInteger();

        server.createContext("/v1/messages", exchange -> {
            betaHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("anthropic-beta")));
            JsonNode body = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(body);
            int turn = requests.size();
            String sse;
            if (turn == 1) {
                sse = ""
                        + "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"model\":\"claude-sonnet-4-5\",\"usage\":{\"input_tokens\":20,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_s1\",\"name\":\"search_tools\",\"input\":{}}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"query\\\":\\\"refund\\\"}\"}}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":6}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n";
            } else if (turn == 2) {
                sse = ""
                        + "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m2\",\"model\":\"claude-sonnet-4-5\",\"usage\":{\"input_tokens\":25,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_r1\",\"name\":\"refund_order\",\"input\":{}}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"orderId\\\":\\\"ORD-9\\\"}\"}}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":6}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n";
            } else {
                sse = ""
                        + "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m3\",\"model\":\"claude-sonnet-4-5\",\"usage\":{\"input_tokens\":30,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"Done ORD-9\"}}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":4}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n";
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sse.getBytes(StandardCharsets.UTF_8));
            }
        });

        AnthropicMessagesProvider provider = Providers.anthropic("sk-ant", baseUrl);
        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("billing"))
                .nativeLoadingWhen(m -> m.equals(ANTHROPIC_MODEL))
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ANTHROPIC_MODEL).provider(provider)
                .tool(tool("refund_order", "Refund a paid order", refundCalls))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            RunResult result = runtime.openSession("s-ant-loop", ALICE).prompt("Refund ORD-9");
            assertEquals("Done ORD-9", result.finalText());
        }

        assertEquals(3, requests.size());
        assertEquals(1, refundCalls.get());
        assertTrue(betaHeaders.stream().allMatch("null"::equals), "Must not force anthropic-beta header");

        // Turn 1: search_tools non-deferred with cache_control, refund_order defer_loading=true without cache_control
        JsonNode req1Tools = requests.get(0).path("tools");
        assertEquals(2, req1Tools.size());
        assertEquals("search_tools", req1Tools.get(0).path("name").asText());
        assertTrue(req1Tools.get(0).has("cache_control"));
        assertFalse(req1Tools.get(0).has("defer_loading"));
        assertEquals("refund_order", req1Tools.get(1).path("name").asText());
        assertTrue(req1Tools.get(1).path("defer_loading").asBoolean());
        assertFalse(req1Tools.get(1).has("cache_control"));

        // Turn 2: tool_result contains ONLY tool_reference block for refund_order
        JsonNode req2ResultContent = requests.get(1).path("messages").get(2).path("content").get(0).path("content");
        assertTrue(req2ResultContent.isArray());
        assertEquals(1, req2ResultContent.size());
        assertEquals("tool_reference", req2ResultContent.get(0).path("type").asText());
        assertEquals("refund_order", req2ResultContent.get(0).path("tool_name").asText());
    }

    @Test
    void rejectsInvalidFivePropertyArgumentCombinations() {
        List<String> badArgs = List.of(
                "{\"query\":\"a\",\"names\":[\"t1\"]}",
                "{\"query\":\"a\",\"unload\":[\"t1\"]}",
                "{\"query\":\"a\",\"reset\":true}",
                "{\"names\":[\"t1\"],\"unload\":[\"t1\"]}",
                "{\"names\":[\"t1\"],\"reset\":true}",
                "{\"unload\":[\"t1\"],\"reset\":true}",
                "{\"unload\":[\"t1\"],\"limit\":2}",
                "{\"reset\":true,\"limit\":2}",
                "{\"reset\":false}",
                "{\"reset\":\"true\"}",
                "{\"unload\":[]}",
                "{\"unload\":[\"\"]}",
                "{\"unload\":null}",
                "{\"reset\":null}",
                "{\"unknown\":1}"
        );
        List<AgentEvent.ToolCallFinished> finished = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelSpec.custom("gpt-4o-mini", 128_000, 4_096))
                .provider((req, sig, sink) -> {
                    int idx = step.getAndIncrement();
                    if (idx < badArgs.size()) {
                        return new dev.openhusky.ai.model.ChatResponse(
                                new dev.openhusky.ai.model.Message.AssistantMessage(
                                        List.of(new dev.openhusky.ai.model.ContentBlock.ToolCallBlock(
                                                "c" + idx, "search_tools", badArgs.get(idx))),
                                        dev.openhusky.ai.model.StopReason.TOOL_USE,
                                        dev.openhusky.ai.model.TokenUsage.ZERO, Map.of()),
                                dev.openhusky.ai.model.StopReason.TOOL_USE,
                                dev.openhusky.ai.model.TokenUsage.ZERO, "gpt-4o-mini");
                    }
                    return new dev.openhusky.ai.model.ChatResponse(
                            dev.openhusky.ai.model.Message.AssistantMessage.text("done"),
                            dev.openhusky.ai.model.StopReason.END_TURN,
                            dev.openhusky.ai.model.TokenUsage.ZERO, "gpt-4o-mini");
                })
                .tool(tool("t1", "Tool one", null))
                .toolDiscovery(ToolDiscoveryConfig.builder().classifier(t -> Exposure.deferred("grp")).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-bad", ALICE).prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    finished.add(tcf);
                }
            });
        }

        assertEquals(badArgs.size(), finished.size());
        for (int i = 0; i < badArgs.size(); i++) {
            assertTrue(finished.get(i).isError(), "Expected error for invalid args: " + badArgs.get(i));
        }
    }

    @Test
    void resetClearsTemporarilyInvisibleToolAndForkReopenPreservesDiscoveryState() {
        InMemorySessionStore store = new InMemorySessionStore();
        ModelSpec model = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
        List<List<String>> seen = new CopyOnWriteArrayList<>();
        AtomicReference<String> nextCall = new AtomicReference<>();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(model)
                .provider((req, sig, sink) -> {
                    seen.add(req.tools().stream().map(ToolSpec::name).toList());
                    String call = nextCall.getAndSet(null);
                    if (call != null) {
                        return new dev.openhusky.ai.model.ChatResponse(
                                new dev.openhusky.ai.model.Message.AssistantMessage(
                                        List.of(new dev.openhusky.ai.model.ContentBlock.ToolCallBlock(
                                                "c_" + seen.size(), "search_tools", call)),
                                        dev.openhusky.ai.model.StopReason.TOOL_USE,
                                        dev.openhusky.ai.model.TokenUsage.ZERO, Map.of()),
                                dev.openhusky.ai.model.StopReason.TOOL_USE,
                                dev.openhusky.ai.model.TokenUsage.ZERO, model.id());
                    }
                    return new dev.openhusky.ai.model.ChatResponse(
                            dev.openhusky.ai.model.Message.AssistantMessage.text("ok"),
                            dev.openhusky.ai.model.StopReason.END_TURN,
                            dev.openhusky.ai.model.TokenUsage.ZERO, model.id());
                })
                .sessionStore(store)
                .tool(tool("t1", "Tool one", null))
                .tool(tool("t2", "Tool two", null))
                .toolDiscovery(ToolDiscoveryConfig.builder().classifier(t -> Exposure.deferred("grp")).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-origin", ALICE);
            nextCall.set("{\"names\":[\"t1\",\"t2\"]}");
            session.prompt("load both");
            assertTrue(seen.get(seen.size() - 1).containsAll(List.of("t1", "t2")));

            // Fork keeps activated tools; reopen preserves them.
            var branch = store.getActiveBranch("s-origin");
            String leafId = branch.get(branch.size() - 1).id();
            AgentSession forked = session.fork(leafId, "s-fork");
            forked.prompt("check fork");
            assertTrue(seen.get(seen.size() - 1).containsAll(List.of("t1", "t2")));

            // Temporarily hide t2, reset, then restore t2: t2 must NOT reappear!
            session.setPermissionPolicy(PermissionPolicy.failClosed().allow("t1").deny("t2").build());
            nextCall.set("{\"reset\":true}");
            session.prompt("reset while t2 hidden");

            session.setPermissionPolicy(PermissionPolicy.allowAll());
            session.prompt("check restored");
            List<String> afterRestore = seen.get(seen.size() - 1);
            assertFalse(afterRestore.contains("t1"));
            assertFalse(afterRestore.contains("t2"), "reset must prevent temporarily hidden tool from reappearing");
        }
    }
}
