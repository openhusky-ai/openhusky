package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.AnnotatedToolScanner;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.Tool;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolParam;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AnnotatedToolScannerTest {

    enum Priority { LOW, HIGH }

    record OrderItem(String sku, int quantity, Optional<String> note) {}

    static class CyclicNode {
        public String name;
        public CyclicNode next;
    }

    static class SampleTools {

        @Tool(description = "Lookup an order with complex types", mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true, timeoutSeconds = 15)
        public ToolResult lookupOrder(
                @ToolParam(description = "Customer identifier") String customerId,
                @ToolParam(description = "Item price") BigDecimal maxPrice,
                Priority priority,
                List<OrderItem> items,
                Set<String> tags,
                Map<String, Integer> weights,
                Optional<String> coupon,
                ToolContext context,
                Principal principal,
                AbortSignal signal
        ) {
            assertNotNull(context);
            assertNotNull(principal);
            assertNotNull(signal);
            return ToolResult.ok(customerId + ":" + maxPrice + ":" + priority
                    + ":items=" + items.size()
                    + ":tags=" + tags.size()
                    + ":weights=" + weights.get("a")
                    + ":coupon=" + coupon.orElse("NONE")
                    + ":principal=" + principal.id());
        }

        @Tool(name = "explode_tool", description = "Throws an exception or aborts")
        public String explodeTool(@ToolParam(description = "Abort instead of fail") boolean shouldAbort) {
            if (shouldAbort) {
                throw new AbortSignal.AbortedException("cancelled inside tool");
            }
            throw new IllegalStateException("boom");
        }

        @Tool(description = "Uses cyclic POJO safely")
        public String inspectGraph(CyclicNode node) {
            return node.name;
        }
    }

    static class DuplicateTools {
        @Tool(name = "dup", description = "one")
        public String first() { return "1"; }

        @Tool(name = "dup", description = "two")
        public String second() { return "2"; }
    }

    @Test
    void generatesSchemasAndBindsComplexTypesAndContextParameters() {
        List<AgentTool> tools = AnnotatedToolScanner.scan(new SampleTools());
        assertEquals(3, tools.size());
        // Sorted deterministically by tool name
        assertEquals(List.of("explode_tool", "inspect_graph", "lookup_order"),
                tools.stream().map(t -> t.spec().name()).toList());

        AgentTool lookup = tools.stream().filter(t -> "lookup_order".equals(t.spec().name())).findFirst().orElseThrow();
        assertEquals(ToolExecutionMode.PARALLEL_SAFE, lookup.executionMode());
        assertTrue(lookup.readOnly());
        assertEquals(Duration.ofSeconds(15), lookup.timeout());

        JsonNode schema = lookup.spec().inputSchema();
        JsonNode props = schema.path("properties");
        // Context types must be omitted from JSON Schema
        assertFalse(props.has("context"));
        assertFalse(props.has("principal"));
        assertFalse(props.has("signal"));

        assertEquals("string", props.path("customerId").path("type").asText());
        assertEquals("Customer identifier", props.path("customerId").path("description").asText());
        assertEquals("number", props.path("maxPrice").path("type").asText());
        assertEquals("string", props.path("priority").path("type").asText());
        assertEquals(2, props.path("priority").path("enum").size());
        assertEquals("array", props.path("items").path("type").asText());
        assertEquals("object", props.path("items").path("items").path("type").asText());
        assertEquals("integer", props.path("items").path("items").path("properties").path("quantity").path("type").asText());
        assertEquals("array", props.path("tags").path("type").asText());
        assertEquals("object", props.path("weights").path("type").asText());
        assertEquals("integer", props.path("weights").path("additionalProperties").path("type").asText());
        assertEquals("string", props.path("coupon").path("type").asText());

        // coupon is Optional<String>, so it must NOT be in required
        List<String> required = new java.util.ArrayList<>();
        schema.path("required").forEach(n -> required.add(n.asText()));
        assertTrue(required.contains("customerId"));
        assertFalse(required.contains("coupon"));

        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.of("alice"), AbortSignal.none(), null, Map.of());
        ToolResult ok = lookup.execute(ctx, Map.of(
                "customerId", "C-1",
                "maxPrice", 99.5,
                "priority", "HIGH",
                "items", List.of(Map.of("sku", "SKU-1", "quantity", 2)),
                "tags", List.of("fast", "sale"),
                "weights", Map.of("a", 7)
        ));
        assertFalse(ok.isError());
        assertEquals("C-1:99.5:HIGH:items=1:tags=2:weights=7:coupon=NONE:principal=alice", ok.plainText());

        // Missing required argument returns ToolResult.error
        ToolResult missing = lookup.execute(ctx, Map.of("maxPrice", 10));
        assertTrue(missing.isError());
        assertTrue(missing.plainText().contains("Missing required argument: customerId"));
    }

    @Test
    void unwrapsInvocationExceptionsAndBreaksCyclicPojoSchemas() {
        List<AgentTool> tools = AnnotatedToolScanner.scan(new SampleTools());
        AgentTool explode = tools.stream().filter(t -> "explode_tool".equals(t.spec().name())).findFirst().orElseThrow();
        AgentTool inspect = tools.stream().filter(t -> "inspect_graph".equals(t.spec().name())).findFirst().orElseThrow();
        assertFalse(explode.readOnly(), "Default @Tool.readOnly() must be false");

        // Cyclic POJO schema must terminate cleanly
        JsonNode nodeProp = inspect.spec().inputSchema().path("properties").path("node");
        assertEquals("object", nodeProp.path("type").asText());
        assertEquals("object", nodeProp.path("properties").path("next").path("type").asText());

        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());
        ToolResult err = explode.execute(ctx, Map.of("shouldAbort", false));
        assertTrue(err.isError());
        assertTrue(err.plainText().contains("boom"));

        assertThrows(AbortSignal.AbortedException.class, () ->
                explode.execute(ctx, Map.of("shouldAbort", true)));
    }

    @Test
    void rejectsDuplicateToolNames() {
        assertThrows(IllegalArgumentException.class, () -> AnnotatedToolScanner.scan(new DuplicateTools()));
    }

    @Test
    void integratesWithAgentRuntimeToolsFrom() {
        ModelSpec model = ModelSpec.custom("test-model", 16_000, 2_048);
        AtomicInteger step = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                assertTrue(req.tools().stream().anyMatch(t -> "lookup_order".equals(t.name())));
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "lookup_order",
                                "{\"customerId\":\"C-9\",\"maxPrice\":42.0,\"priority\":\"LOW\",\"items\":[],\"tags\":[],\"weights\":{\"a\":3},\"coupon\":\"SAVE10\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, TokenUsage.ZERO, model.id());
            }
            boolean sawToolResult = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> tr.plainText().contains("coupon=SAVE10"));
            assertTrue(sawToolResult);
            return new ChatResponse(Message.AssistantMessage.text("Done!"), StopReason.END_TURN, TokenUsage.ZERO, model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(model)
                .toolsFrom(new SampleTools())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunResult result = runtime.openSession("s-anno", Principal.of("bob")).prompt("Check order");
        assertEquals("Done!", result.finalText());
    }
}
