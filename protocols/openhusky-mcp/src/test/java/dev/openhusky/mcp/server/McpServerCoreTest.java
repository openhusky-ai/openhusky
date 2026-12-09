package dev.openhusky.mcp.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.McpProtocol;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class McpServerCoreTest {

    public static class MathTools {
        @Tool(name = "add_numbers", description = "Adds two integers", readOnly = true)
        public String add(@ToolParam(description = "Left") int a, @ToolParam(description = "Right") int b) {
            return String.valueOf(a + b);
        }
    }

    @Test
    void initializeCapabilitiesReflectionVersionNegotiationAndStrictMethodNotFound() {
        try (McpServer emptyServer = McpServer.builder()
                .serverInfo("empty", "1.2.3")
                .build()) {

            ObjectNode initReq = McpProtocol.request(1, "initialize",
                    McpProtocol.objectNode().put("protocolVersion", "2025-06-18"));
            McpServer.DispatchResult initRes = emptyServer.dispatch(initReq,
                    new McpServer.DispatchContext("", "", Principal.anonymous(), AbortSignal.none(), null, Map.of()));
            JsonNode result = initRes.response().path("result");
            assertEquals("2025-06-18", result.path("protocolVersion").asText());
            assertEquals("empty", result.path("serverInfo").path("name").asText());
            assertFalse(result.path("capabilities").has("tools"));
            assertFalse(result.path("capabilities").has("resources"));
            assertFalse(result.path("capabilities").has("prompts"));
            assertTrue(result.path("instructions").isMissingNode());

            // Zero-tool server returns -32601 on tools/list
            JsonNode toolsListErr = emptyServer.dispatch(
                    McpProtocol.request(2, "tools/list", null),
                    new McpServer.DispatchContext("", "", Principal.anonymous(), AbortSignal.none(), null, Map.of()))
                    .response().path("error");
            assertEquals(McpProtocol.JSONRPC_METHOD_NOT_FOUND, toolsListErr.path("code").asInt());

            // Deprecated SEP-2577 sampling/* & roots/* return -32601
            assertEquals(McpProtocol.JSONRPC_METHOD_NOT_FOUND, emptyServer.dispatch(
                    McpProtocol.request(3, "sampling/createMessage", null),
                    new McpServer.DispatchContext("", "", Principal.anonymous(), AbortSignal.none(), null, Map.of()))
                    .response().path("error").path("code").asInt());
            assertEquals(McpProtocol.JSONRPC_METHOD_NOT_FOUND, emptyServer.dispatch(
                    McpProtocol.request(4, "roots/list", null),
                    new McpServer.DispatchContext("", "", Principal.anonymous(), AbortSignal.none(), null, Map.of()))
                    .response().path("error").path("code").asInt());
        }
    }

    @Test
    void toolsCatalogPrecedencePermissionPolicyAndInterceptorChain() {
        AtomicBoolean writeExecuted = new AtomicBoolean(false);
        AtomicBoolean approvalExecuted = new AtomicBoolean(false);
        List<String> interceptorTrace = new ArrayList<>();

        AgentTool staticTool = simpleTool("echo", true, (ctx, args) ->
                ToolResult.ok("static:" + args.get("msg")));
        AgentTool shadowingDynamicTool = simpleTool("echo", true, (ctx, args) ->
                ToolResult.ok("dynamic-shadow"));
        AgentTool writeTool = simpleTool("delete_item", false, (ctx, args) -> {
            writeExecuted.set(true);
            return ToolResult.ok("deleted");
        });
        AgentTool approvalTool = simpleTool("deploy_prod", false, (ctx, args) -> {
            approvalExecuted.set(true);
            return ToolResult.ok("deployed");
        });

        ToolInterceptor firstInterceptor = (inv, next) -> {
            interceptorTrace.add("first-before");
            Map<String, Object> modified = new java.util.LinkedHashMap<>(inv.arguments());
            if ("echo".equals(inv.tool().spec().name())) {
                modified.put("msg", modified.get("msg") + "!");
            }
            ToolResult res = next.proceed(inv.withArguments(modified));
            interceptorTrace.add("first-after");
            return res;
        };
        ToolInterceptor secondInterceptor = (inv, next) -> {
            interceptorTrace.add("second-before");
            ToolResult res = next.proceed(inv);
            interceptorTrace.add("second-after");
            return res;
        };

        try (McpServer server = McpServer.builder()
                .serverInfo("gov", "1.0.0")
                .tool(staticTool)
                .toolsFrom(new MathTools())
                .tool(writeTool)
                .tool(approvalTool)
                .toolProvider(ToolProvider.of(shadowingDynamicTool))
                .permissionPolicyResolver(principal -> {
                    if ("admin".equals(principal.id())) {
                        return PermissionPolicy.failClosed()
                                .allow("echo", "add_numbers")
                                .requireApproval("deploy_prod")
                                .build();
                    }
                    return PermissionPolicy.readOnly();
                })
                .hideDeniedToolsFromList(true)
                .toolInterceptor(firstInterceptor)
                .toolInterceptor(secondInterceptor)
                .build()) {

            // Admin sees allowed tools only (echo, add_numbers); delete_item and deploy_prod hidden
            McpServer.DispatchContext adminCtx = new McpServer.DispatchContext(
                    "", "", Principal.of("admin"), AbortSignal.none(), null, Map.of());
            JsonNode adminList = server.dispatch(McpProtocol.request(1, "tools/list", null), adminCtx)
                    .response().path("result").path("tools");
            assertEquals(2, adminList.size());
            assertEquals("echo", adminList.get(0).path("name").asText());
            assertTrue(adminList.get(0).path("annotations").path("readOnlyHint").asBoolean());
            assertEquals("add_numbers", adminList.get(1).path("name").asText());

            // Static tool was NOT shadowed by dynamic provider; interceptor chain ran in order
            JsonNode echoRes = server.dispatch(
                    McpProtocol.request(2, "tools/call", McpProtocol.objectNode()
                            .put("name", "echo")
                            .set("arguments", McpProtocol.objectNode().put("msg", "hello"))),
                    adminCtx).response().path("result");
            assertFalse(echoRes.path("isError").asBoolean(false));
            assertEquals("static:hello!", echoRes.path("content").get(0).path("text").asText());
            assertEquals(List.of("first-before", "second-before", "second-after", "first-after"), interceptorTrace);

            // @Tool bean invocation
            JsonNode mathRes = server.dispatch(
                    McpProtocol.request(3, "tools/call", McpProtocol.objectNode()
                            .put("name", "add_numbers")
                            .set("arguments", McpProtocol.objectNode().put("a", 7).put("b", 5))),
                    adminCtx).response().path("result");
            assertEquals("12", mathRes.path("content").get(0).path("text").asText());

            // DENY fails closed with isError=true
            JsonNode denyRes = server.dispatch(
                    McpProtocol.request(4, "tools/call", McpProtocol.objectNode().put("name", "delete_item")),
                    adminCtx).response().path("result");
            assertTrue(denyRes.path("isError").asBoolean());
            assertFalse(writeExecuted.get());

            // REQUIRE_APPROVAL fails closed with isError=true without invoking tool
            JsonNode approvalRes = server.dispatch(
                    McpProtocol.request(5, "tools/call", McpProtocol.objectNode().put("name", "deploy_prod")),
                    adminCtx).response().path("result");
            assertTrue(approvalRes.path("isError").asBoolean());
            assertTrue(approvalRes.path("content").get(0).path("text").asText().contains("requires interactive approval"));
            assertFalse(approvalExecuted.get());
        }
    }

    @Test
    void agentToolSessionIsolationResumeAndTenantIsolation() {
        LlmProvider mockProvider = (req, signal, onEvent) -> {
            String lastText = req.messages().get(req.messages().size() - 1).plainText();
            return new ChatResponse(
                    Message.AssistantMessage.text("reply(" + req.messages().size() + "):" + lastText),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    req.model().id()
            );
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(dev.openhusky.ai.provider.LlmClient.of(mockProvider))
                .model(ModelSpec.custom("stub-1", 32_000, 4_096))
                .sessionStore(new InMemorySessionStore())
                .build();
             McpServer server = McpServer.builder()
                     .serverInfo("agent-mcp", "1.0.0")
                     .agentTool("ask_agent", "Ask the OpenHusky agent", runtime)
                     .permissionPolicy(PermissionPolicy.allowAll())
                     .build()) {

            McpServer.DispatchContext aliceCtx = new McpServer.DispatchContext(
                    "", "", Principal.of("alice", "acme"), AbortSignal.none(), null, Map.of());
            JsonNode turn1 = server.dispatch(
                    McpProtocol.request(1, "tools/call", McpProtocol.objectNode()
                            .put("name", "ask_agent")
                            .set("arguments", McpProtocol.objectNode().put("prompt", "first"))),
                    aliceCtx).response().path("result");
            assertFalse(turn1.path("isError").asBoolean(false));
            String text1 = turn1.path("content").get(0).path("text").asText();
            assertTrue(text1.contains("reply(1):first"));
            String sessionId = extractSessionId(text1);
            assertNotNull(sessionId);

            // Same tenant/principal can resume session_id
            JsonNode turn2 = server.dispatch(
                    McpProtocol.request(2, "tools/call", McpProtocol.objectNode()
                            .put("name", "ask_agent")
                            .set("arguments", McpProtocol.objectNode()
                                    .put("prompt", "second")
                                    .put("session_id", sessionId))),
                    aliceCtx).response().path("result");
            assertFalse(turn2.path("isError").asBoolean(false));
            assertTrue(turn2.path("content").get(0).path("text").asText().contains("reply(3):second"));

            // Different tenant cannot resume Alice's session_id
            McpServer.DispatchContext malloryCtx = new McpServer.DispatchContext(
                    "", "", Principal.of("mallory", "evil"), AbortSignal.none(), null, Map.of());
            JsonNode hijack = server.dispatch(
                    McpProtocol.request(3, "tools/call", McpProtocol.objectNode()
                            .put("name", "ask_agent")
                            .set("arguments", McpProtocol.objectNode()
                                    .put("prompt", "steal")
                                    .put("session_id", sessionId))),
                    malloryCtx).response().path("result");
            assertTrue(hijack.path("isError").asBoolean());
        }
    }

    @Test
    void resourcesTemplatesPathTraversalPromptsAndPagination() {
        try (McpServer server = McpServer.builder()
                .serverInfo("data", "1.0.0")
                .maxPageSize(1)
                .resource(McpServerResource.text("app://config", "cfg", "App config", "application/json", () -> "{}"))
                .resource(McpServerResource.text("app://version", "ver", "App version", "text/plain", () -> "1.0"))
                .resourceTemplate(McpServerResourceTemplate.of(
                        "docs://{category}/{slug}", "doc", "Doc entry", "text/markdown",
                        (vars, ctx) -> new McpModels.ResourceContent(
                                null, "text/markdown", vars.get("category") + ":" + vars.get("slug"), null)))
                .prompt(McpServerPrompt.of("review", "Code review",
                        List.of(new McpModels.PromptArgument("target", "Target file", true)),
                        (args, ctx) -> new McpModels.PromptResult("Reviewing", List.of(
                                new McpModels.PromptMessage("user",
                                        new McpModels.TextItem("Review " + args.get("target")))))))
                .build()) {

            McpServer.DispatchContext ctx = new McpServer.DispatchContext(
                    "", "", Principal.anonymous(), AbortSignal.none(), null, Map.of());

            // Stateless cursor pagination on resources/list
            JsonNode resPage1 = server.dispatch(McpProtocol.request(1, "resources/list", null), ctx)
                    .response().path("result");
            assertEquals(1, resPage1.path("resources").size());
            String cursor = resPage1.path("nextCursor").asText();
            assertFalse(cursor.isBlank());
            JsonNode resPage2 = server.dispatch(McpProtocol.request(2, "resources/list",
                    McpProtocol.objectNode().put("cursor", cursor)), ctx).response().path("result");
            assertEquals(1, resPage2.path("resources").size());
            assertTrue(resPage2.path("nextCursor").isMissingNode());

            // Template match & read
            JsonNode tplRead = server.dispatch(McpProtocol.request(3, "resources/read",
                    McpProtocol.objectNode().put("uri", "docs://api/auth")), ctx).response().path("result");
            assertEquals("api:auth", tplRead.path("contents").get(0).path("text").asText());

            // Path traversal in URI template rejected -> -32002
            JsonNode traversalErr = server.dispatch(McpProtocol.request(4, "resources/read",
                    McpProtocol.objectNode().put("uri", "docs://../secrets")), ctx).response().path("error");
            assertEquals(McpProtocol.JSONRPC_RESOURCE_NOT_FOUND, traversalErr.path("code").asInt());

            // Missing required prompt argument -> -32602
            JsonNode missingPromptArg = server.dispatch(McpProtocol.request(5, "prompts/get",
                    McpProtocol.objectNode().put("name", "review")), ctx).response().path("error");
            assertEquals(McpProtocol.JSONRPC_INVALID_PARAMS, missingPromptArg.path("code").asInt());

            // Valid prompt render
            JsonNode okPrompt = server.dispatch(McpProtocol.request(6, "prompts/get",
                    McpProtocol.objectNode()
                            .put("name", "review")
                            .set("arguments", McpProtocol.objectNode().put("target", "Main.java"))), ctx)
                    .response().path("result");
            assertEquals("Review Main.java", okPrompt.path("messages").get(0).path("content").path("text").asText());
        }
    }

    private static AgentTool simpleTool(String name,
                                        boolean readOnly,
                                        java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ToolSpec spec = new ToolSpec(name, name, McpProtocol.objectNode().put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    private static String extractSessionId(String text) {
        int idx = text.indexOf("[session_id: ");
        if (idx < 0) {
            return null;
        }
        int end = text.indexOf(']', idx);
        return end > idx ? text.substring(idx + "[session_id: ".length(), end) : null;
    }
}
