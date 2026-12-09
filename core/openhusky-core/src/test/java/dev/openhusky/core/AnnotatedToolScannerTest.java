package dev.openhusky.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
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

    record SearchFilter(
            @ToolParam(minimum = 1, maximum = 50) int limit,
            @NotBlank String category
    ) {}

    static class ValidatedTools {
        final AtomicBoolean invoked = new AtomicBoolean(false);

        @Tool(name = "search_orders", description = "Search orders with constraints")
        public String searchOrders(
                @ToolParam(notBlank = true, minLength = 3, maxLength = 20, pattern = "ORD-[0-9]+") String query,
                @ToolParam(minimum = 1, maximum = 100, defaultValue = "25") int pageSize,
                @ToolParam(defaultValue = "HIGH") Priority priority,
                @ToolParam(defaultValue = "true") boolean includeArchived,
                @JsonProperty("filter_obj") SearchFilter filter,
                @Schema(name = "region_code", allowableValues = {"us", "eu"}, defaultValue = "us") String region
        ) {
            invoked.set(true);
            return query + ":" + pageSize + ":" + priority + ":" + includeArchived + ":" + filter.limit() + ":" + region;
        }
    }

    static class InvalidRegexTools {
        @Tool(name = "bad_regex", description = "Broken regex")
        public String bad(@ToolParam(pattern = "[unclosed") String q) { return q; }
    }

    static class InvalidDefaultTools {
        @Tool(name = "bad_default", description = "Broken default")
        public String bad(@ToolParam(defaultValue = "not_an_int") int n) { return "" + n; }
    }

    @Test
    void preCompilesConstraintsFailFastAppliesDefaultsAndAggregatesViolationsWithoutInvokingMethod() {
        // 1. Fail-Fast at scan time on invalid regex or invalid defaultValue
        assertThrows(IllegalArgumentException.class, () -> AnnotatedToolScanner.scan(new InvalidRegexTools()));
        assertThrows(IllegalArgumentException.class, () -> AnnotatedToolScanner.scan(new InvalidDefaultTools()));

        // 2. Schema emits defaults, marks defaulted params optional, respects @JsonProperty & @Schema names
        ValidatedTools bean = new ValidatedTools();
        AgentTool tool = AnnotatedToolScanner.scan(bean).get(0);
        JsonNode props = tool.spec().inputSchema().path("properties");
        assertTrue(props.has("filter_obj"));
        assertTrue(props.has("region_code"));
        assertEquals(25, props.path("pageSize").path("default").asInt());
        assertTrue(props.path("includeArchived").path("default").asBoolean());
        assertEquals("HIGH", props.path("priority").path("default").asText());

        List<String> req = new java.util.ArrayList<>();
        tool.spec().inputSchema().path("required").forEach(n -> req.add(n.asText()));
        assertTrue(req.contains("query"));
        assertTrue(req.contains("filter_obj"));
        assertFalse(req.contains("pageSize"), "Parameter with defaultValue must be optional in schema");
        assertFalse(req.contains("priority"));
        assertFalse(req.contains("includeArchived"));
        assertFalse(req.contains("region_code"));

        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

        // 3. Multiple violations across top-level + nested record fields aggregated in one ToolResult.error without invoking body
        ToolResult invalid = tool.execute(ctx, Map.of(
                "query", "  ",
                "pageSize", 500,
                "filter_obj", Map.of("limit", 0, "category", "   "),
                "region_code", "ap"
        ));
        assertTrue(invalid.isError());
        assertFalse(bean.invoked.get(), "Method body MUST NOT be invoked when validation fails");
        String errText = invalid.plainText();
        assertTrue(errText.contains("Invalid arguments for tool 'search_orders'"));
        assertTrue(errText.contains("query: must not be blank"));
        assertTrue(errText.contains("pageSize: value 500 must be <= 100"));
        assertTrue(errText.contains("filter_obj.limit: value 0 must be >= 1"));
        assertTrue(errText.contains("filter_obj.category: must not be blank"));
        assertTrue(errText.contains("region_code: value 'ap' must be one of [us, eu]"));
        assertTrue(errText.contains("Please fix the arguments and retry."));

        // 4. Valid call omitting defaulted parameters applies defaults & uses unanchored find() pattern matching
        ToolResult valid = tool.execute(ctx, Map.of(
                "query", "prefix-ORD-123",
                "filter_obj", Map.of("limit", 10, "category", "books")
        ));
        assertFalse(valid.isError(), valid.plainText());
        assertTrue(bean.invoked.get());
        assertEquals("prefix-ORD-123:25:HIGH:true:10:us", valid.plainText());
    }

    @Test
    void fallsBackToJsonPropertyAndEmitsActionableErrorWhenCompiledWithoutParametersFlag() throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac must be available in test environment");

        Path tempDir = Files.createTempDirectory("no-params-tool-test");
        try {
            Path fallbackSrc = tempDir.resolve("NoParamsFallbackTool.java");
            Files.writeString(fallbackSrc, """
                    import com.fasterxml.jackson.annotation.JsonProperty;
                    import dev.openhusky.core.tool.Tool;
                    public class NoParamsFallbackTool {
                        @Tool(name = "fallback_ok", description = "Uses @JsonProperty without -parameters")
                        public String run(@JsonProperty("order_id") String orderId) {
                            return orderId;
                        }
                    }
                    """, StandardCharsets.UTF_8);

            Path missingNameSrc = tempDir.resolve("NoParamsMissingNameTool.java");
            Files.writeString(missingNameSrc, """
                    import dev.openhusky.core.tool.Tool;
                    public class NoParamsMissingNameTool {
                        @Tool(name = "missing_name", description = "No annotations and no -parameters")
                        public String searchOrders(String query) {
                            return query;
                        }
                    }
                    """, StandardCharsets.UTF_8);

            // Compile explicitly WITHOUT -parameters
            String classpath = System.getProperty("java.class.path");
            int rc = compiler.run(null, null, null,
                    "-cp", classpath, "-d", tempDir.toString(),
                    fallbackSrc.toString(), missingNameSrc.toString());
            assertEquals(0, rc);

            try (URLClassLoader loader = new URLClassLoader(
                    new URL[]{tempDir.toUri().toURL()}, AnnotatedToolScannerTest.class.getClassLoader())) {
                Object fallbackBean = loader.loadClass("NoParamsFallbackTool").getDeclaredConstructor().newInstance();
                List<AgentTool> scanned = AnnotatedToolScanner.scan(fallbackBean);
                assertEquals(1, scanned.size());
                assertTrue(scanned.get(0).spec().inputSchema().path("properties").has("order_id"));

                Object missingBean = loader.loadClass("NoParamsMissingNameTool").getDeclaredConstructor().newInstance();
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> AnnotatedToolScanner.scan(missingBean));
                assertTrue(ex.getMessage().contains("Parameter #1 (String)"));
                assertTrue(ex.getMessage().contains("NoParamsMissingNameTool.searchOrders"));
                assertTrue(ex.getMessage().contains("-parameters"));
                assertTrue(ex.getMessage().contains("@ToolParam(name = \"...\")"));
                assertTrue(ex.getMessage().contains("@JsonProperty(\"...\")"));
            }
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }
}
