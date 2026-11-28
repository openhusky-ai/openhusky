package io.github.huskyruntime.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class McpToolkitAndCoreIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void toolNamingSanitizesAndTruncatesDeterministicallyAt64Chars() {
        assertEquals("mcp__weather_v1__get_forecast",
                McpToolNaming.MCP_PREFIXED.format("weather.v1", "get/forecast"));
        assertEquals("weather_v1__get_forecast",
                McpToolNaming.SERVER_PREFIXED.format("weather.v1", "get/forecast"));
        assertEquals("get_forecast",
                McpToolNaming.RAW.format("weather.v1", "get:forecast"));

        String longA = McpToolNaming.MCP_PREFIXED.format("very-long-enterprise-mcp-server-name",
                "extremely_long_tool_operation_identifier_version_alpha_001");
        String longB = McpToolNaming.MCP_PREFIXED.format("very-long-enterprise-mcp-server-name",
                "extremely_long_tool_operation_identifier_version_alpha_002");

        assertEquals(64, longA.length());
        assertEquals(64, longB.length());
        assertTrue(longA.matches("[a-zA-Z0-9_-]{64}"));
        assertEquals(longA, McpToolNaming.MCP_PREFIXED.format("very-long-enterprise-mcp-server-name",
                "extremely_long_tool_operation_identifier_version_alpha_001"));
        assertNotEquals(longA, longB);
    }

    @Test
    void serverConfigParsesStdioHttpPlaceholdersAndDisabledServers() {
        String json = """
                {
                  "mcpServers": {
                    "fs": {
                      "command": "npx",
                      "args": ["-y", "@mcp/fs", "${ROOT_DIR:-/tmp/work}"],
                      "env": {
                        "TOKEN": "${API_TOKEN}",
                        "OPT": "${EMPTY_VAR:-default_val}"
                      },
                      "cwd": "${ROOT_DIR:-/tmp/work}",
                      "timeoutMs": 15000,
                      "trustReadOnlyHint": true
                    },
                    "remote": {
                      "url": "https://${HOST}/mcp",
                      "headers": {
                        "Authorization": "Bearer ${API_TOKEN}"
                      }
                    },
                    "ignored": {
                      "command": "should-skip",
                      "disabled": true
                    }
                  }
                }
                """;

        Map<String, String> env = Map.of(
                "API_TOKEN", "secret-123",
                "HOST", "mcp.example.com",
                "EMPTY_VAR", ""
        );
        List<McpServerConfig> configs = McpServerConfig.parseMcpJson(json, env::get);
        assertEquals(2, configs.size());

        McpServerConfig.Stdio stdio = assertInstanceOf(McpServerConfig.Stdio.class, configs.get(0));
        assertEquals("fs", stdio.name());
        assertEquals(List.of("npx", "-y", "@mcp/fs", "/tmp/work"), stdio.command());
        assertEquals("secret-123", stdio.env().get("TOKEN"));
        assertEquals("default_val", stdio.env().get("OPT"));
        assertEquals("/tmp/work", stdio.workingDirectory().toString());
        assertEquals(Duration.ofMillis(15000), stdio.timeout());
        assertTrue(stdio.trustReadOnlyHint());

        McpServerConfig.StreamableHttp http = assertInstanceOf(McpServerConfig.StreamableHttp.class, configs.get(1));
        assertEquals("remote", http.name());
        assertEquals("https://mcp.example.com/mcp", http.url());
        assertEquals("Bearer secret-123", http.headers().get("Authorization"));
        assertFalse(http.trustReadOnlyHint(), "trustReadOnlyHint must default to false (fail-closed)");

        // Backward-compatible 5-arg / 4-arg constructors default trustReadOnlyHint to false
        assertFalse(new McpServerConfig.Stdio("s", List.of("echo"), Map.of(), null, null).trustReadOnlyHint());
        assertFalse(new McpServerConfig.StreamableHttp("h", "https://example.com", Map.of(), null).trustReadOnlyHint());
    }

    @Test
    void resilientStartupRecordsFailuresLoadsHealthyServersAndRefreshes() {
        McpClient broken = McpClient.builder("broken", failingTransport()).build();
        AtomicBoolean extraToolAdded = new AtomicBoolean(false);
        McpClient healthy = McpClient.builder("healthy", inMemoryTransport(extraToolAdded)).build();

        try (McpToolkit toolkit = McpToolkit.builder()
                .client(broken)
                .client(healthy)
                .resilientStartup(true)
                .build()) {

            assertEquals(1, toolkit.startupErrors().size());
            assertTrue(toolkit.startupErrors().containsKey("broken"));
            assertTrue(toolkit.client("broken").isEmpty());
            assertTrue(toolkit.client("healthy").isPresent());
            assertEquals(2, toolkit.tools().size());

            extraToolAdded.set(true);
            toolkit.refreshAllTools();
            assertEquals(3, toolkit.tools().size());
        }
    }

    @Test
    void toolAdapterMapsMultimodalStructuredContentErrorsAndReadOnlyMode() {
        AtomicBoolean extraTool = new AtomicBoolean(false);
        try (McpClient client = McpClient.builder("mock", inMemoryTransport(extraTool)).build()) {
            List<AgentTool> tools = client.toAgentTools();
            AgentTool inspectTool = tools.stream()
                    .filter(t -> t.spec().name().equals("mcp__mock__inspect_chart"))
                    .findFirst().orElseThrow();
            AgentTool mutateTool = tools.stream()
                    .filter(t -> t.spec().name().equals("mcp__mock__mutate_state"))
                    .findFirst().orElseThrow();

            assertEquals(ToolExecutionMode.PARALLEL_SAFE, inspectTool.executionMode());
            assertEquals(ToolExecutionMode.SEQUENTIAL, mutateTool.executionMode());
            // Fail-closed by default even when annotations.readOnlyHint == true
            assertFalse(inspectTool.readOnly());
            assertFalse(mutateTool.readOnly());

            List<String> progressLog = new ArrayList<>();
            ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(),
                    AbortSignal.none(), progressLog::add, Map.of());

            ToolResult res = inspectTool.execute(ctx, Map.of("mode", "multimodal"));
            assertFalse(res.isError());
            assertEquals(5, res.content().size());
            assertEquals("chart ready", ((ContentBlock.TextBlock) res.content().get(0)).text());
            ContentBlock.ImageBlock img = assertInstanceOf(ContentBlock.ImageBlock.class, res.content().get(1));
            assertEquals("image/png", img.mediaType());
            assertEquals("AQI=", img.base64Data());
            assertTrue(((ContentBlock.TextBlock) res.content().get(2)).text().contains("[Audio: audio/mp3]"));
            assertTrue(((ContentBlock.TextBlock) res.content().get(3)).text().contains("[Resource: mem://cfg]"));
            assertTrue(((ContentBlock.TextBlock) res.content().get(4)).text().contains("[Resource Link: Report"));
            assertEquals("mock", res.details().get("mcpServer"));
            assertEquals("inspect_chart", res.details().get("mcpToolName"));
            assertEquals(Map.of("score", 99), res.details().get("structuredContent"));
            assertEquals(List.of("rendering"), progressLog);

            // Structured-only tool result still produces a JSON TextBlock for the model.
            ToolResult structuredOnly = inspectTool.execute(ctx, Map.of("mode", "structured-only"));
            assertFalse(structuredOnly.isError());
            assertEquals("{\"ok\":true}", structuredOnly.plainText());

            // isError preservation.
            ToolResult errRes = mutateTool.execute(ctx, Map.of("fail", true));
            assertTrue(errRes.isError());
            assertEquals("mutation rejected", errRes.plainText());
        }
    }

    @Test
    void endToEndAgentRuntimeWithMcpToolsAndFailClosedPermissionPolicy() {
        AtomicBoolean extraTool = new AtomicBoolean(false);
        try (McpToolkit toolkit = McpToolkit.builder()
                .client(McpClient.builder("mock", inMemoryTransport(extraTool)).build())
                .build()) {

            AtomicInteger llmStep = new AtomicInteger(0);
            LlmProvider scriptedLlm = (req, sig, onEvent) -> {
                int step = llmStep.incrementAndGet();
                if (step == 1) {
                    // Only allowed mock tools should be visible in ToolSpecs.
                    assertTrue(req.tools().stream().allMatch(t -> t.name().startsWith("mcp__mock__")));
                    var assistant = new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock(
                                    "call-1", "mcp__mock__inspect_chart", "{\"mode\":\"multimodal\"}")),
                            StopReason.TOOL_USE, new TokenUsage(50, 10, 0, 0), Map.of());
                    return new ChatResponseWithHelper(assistant).toResponse();
                }
                boolean sawImage = req.messages().stream()
                        .filter(m -> m instanceof Message.ToolMessage)
                        .flatMap(m -> ((Message.ToolMessage) m).toolResults().stream())
                        .flatMap(tr -> tr.content().stream())
                        .anyMatch(b -> b instanceof ContentBlock.ImageBlock);
                assertTrue(sawImage, "Expected multimodal ImageBlock in ToolMessage sent back to LLM");

                String reply = "Chart score is 99.";
                onEvent.accept(new StreamEvent.TextDelta(reply));
                return new ChatResponseWithHelper(Message.AssistantMessage.text(reply)).toResponse();
            };

            AgentRuntime runtime = AgentRuntime.builder()
                    .provider(scriptedLlm)
                    .model(TEST_MODEL)
                    .tools(toolkit.tools())
                    .permissionPolicy(PermissionPolicy.failClosed().allow("mcp__mock__*").build())
                    .build();

            AgentSession session = runtime.openSession("mcp-e2e", Principal.of("user-1"));
            List<AgentEvent> events = new ArrayList<>();
            RunResult result = session.prompt("Inspect the chart", events::add);

            assertEquals(StopReason.END_TURN, result.stopReason());
            assertEquals("Chart score is 99.", result.finalText());

            AgentEvent.ToolCallFinished finished = events.stream()
                    .filter(e -> e instanceof AgentEvent.ToolCallFinished)
                    .map(e -> (AgentEvent.ToolCallFinished) e)
                    .findFirst().orElseThrow();
            assertEquals("mcp__mock__inspect_chart", finished.toolName());
            assertFalse(finished.isError());
            assertEquals("mock", finished.details().get("mcpServer"));
        }
    }

    @Test
    void trustReadOnlyHintOptInEnablesReadOnlyPolicyFiltering() {
        AtomicBoolean extraTool = new AtomicBoolean(false);
        try (McpClient untrusted = McpClient.builder("untrusted", inMemoryTransport(extraTool)).build();
             McpClient trusted = McpClient.builder("trusted", inMemoryTransport(extraTool))
                     .trustReadOnlyHint(true)
                     .build()) {

            AgentTool untrustedInspect = untrusted.toAgentTools().stream()
                    .filter(t -> t.spec().name().equals("mcp__untrusted__inspect_chart"))
                    .findFirst().orElseThrow();
            AgentTool trustedInspect = trusted.toAgentTools().stream()
                    .filter(t -> t.spec().name().equals("mcp__trusted__inspect_chart"))
                    .findFirst().orElseThrow();
            AgentTool trustedMutate = trusted.toAgentTools().stream()
                    .filter(t -> t.spec().name().equals("mcp__trusted__mutate_state"))
                    .findFirst().orElseThrow();

            PermissionPolicy readOnly = PermissionPolicy.readOnly();
            assertEquals(PermissionPolicy.Decision.DENY, readOnly.evaluate(untrustedInspect));
            assertEquals(PermissionPolicy.Decision.ALLOW, readOnly.evaluate(trustedInspect));
            assertEquals(PermissionPolicy.Decision.DENY, readOnly.evaluate(trustedMutate));
        }
    }

    private record ChatResponseWithHelper(Message.AssistantMessage assistant) {
        io.github.huskyruntime.ai.model.ChatResponse toResponse() {
            return new io.github.huskyruntime.ai.model.ChatResponse(
                    assistant, assistant.stopReason(), assistant.usage(), TEST_MODEL.id());
        }
    }

    private static McpTransport failingTransport() {
        return new McpTransport() {
            @Override public void start() { throw new McpException("connection refused"); }
            @Override public Response sendRequest(long id, String m, JsonNode p, Duration t, AbortSignal s, Consumer<JsonNode> n) {
                throw new McpException("unreachable");
            }
            @Override public void sendNotification(String m, JsonNode p) {}
            @Override public void setNotificationHandler(Consumer<JsonNode> h) {}
            @Override public void close() {}
        };
    }

    private static McpTransport inMemoryTransport(AtomicBoolean extraToolFlag) {
        return new McpTransport() {
            @Override public void start() {}

            @Override
            public Response sendRequest(long requestId, String method, JsonNode params,
                                        Duration timeout, AbortSignal signal, Consumer<JsonNode> onNotification) {
                return switch (method) {
                    case "initialize" -> {
                        ObjectNode res = MAPPER.createObjectNode();
                        res.put("protocolVersion", "2025-11-25");
                        res.putObject("serverInfo").put("name", "mock").put("version", "1.0");
                        res.putObject("capabilities").putObject("tools");
                        yield new Response(res, null);
                    }
                    case "tools/list" -> {
                        ObjectNode res = MAPPER.createObjectNode();
                        ArrayNode arr = res.putArray("tools");
                        ObjectNode t1 = arr.addObject();
                        t1.put("name", "inspect_chart");
                        t1.put("description", "Inspect chart");
                        t1.putObject("inputSchema").put("type", "object");
                        t1.putObject("annotations").put("readOnlyHint", true);

                        ObjectNode t2 = arr.addObject();
                        t2.put("name", "mutate_state");
                        t2.put("description", "Mutate state");
                        // Intentionally omit inputSchema to test default {"type":"object"} normalization.

                        if (extraToolFlag.get()) {
                            ObjectNode t3 = arr.addObject();
                            t3.put("name", "extra_tool");
                            t3.putObject("inputSchema").put("type", "object");
                        }
                        yield new Response(res, null);
                    }
                    case "tools/call" -> {
                        String tool = params.path("name").asText();
                        JsonNode args = params.path("arguments");
                        if ("inspect_chart".equals(tool)) {
                            if (onNotification != null) {
                                ObjectNode prog = MAPPER.createObjectNode();
                                prog.put("jsonrpc", "2.0");
                                prog.put("method", "notifications/progress");
                                ObjectNode p = prog.putObject("params");
                                p.put("progressToken", params.path("_meta").path("progressToken").asText());
                                p.put("progress", 0.5);
                                p.put("message", "rendering");
                                onNotification.accept(prog);
                            }
                            if ("structured-only".equals(args.path("mode").asText())) {
                                ObjectNode res = MAPPER.createObjectNode();
                                res.putArray("content");
                                res.putObject("structuredContent").put("ok", true);
                                res.put("isError", false);
                                yield new Response(res, null);
                            }
                            ObjectNode res = MAPPER.createObjectNode();
                            ArrayNode content = res.putArray("content");
                            content.addObject().put("type", "text").put("text", "chart ready");
                            content.addObject().put("type", "image").put("data", "AQI=").put("mimeType", "image/png");
                            content.addObject().put("type", "audio").put("data", "AAA=").put("mimeType", "audio/mp3");
                            ObjectNode emb = content.addObject().put("type", "resource");
                            emb.putObject("resource").put("uri", "mem://cfg").put("text", "k=v");
                            content.addObject().put("type", "resource_link")
                                    .put("uri", "mem://rep").put("name", "Report").put("description", "PDF");
                            res.putObject("structuredContent").put("score", 99);
                            res.put("isError", false);
                            yield new Response(res, null);
                        }
                        ObjectNode res = MAPPER.createObjectNode();
                        res.putArray("content").addObject().put("type", "text").put("text", "mutation rejected");
                        res.put("isError", args.path("fail").asBoolean(false));
                        yield new Response(res, null);
                    }
                    default -> new Response(MAPPER.createObjectNode(), null);
                };
            }

            @Override public void sendNotification(String method, JsonNode params) {}
            @Override public void setNotificationHandler(Consumer<JsonNode> handler) {}
            @Override public void close() {}
        };
    }
}
