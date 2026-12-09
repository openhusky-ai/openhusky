package dev.openhusky.mcp;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.server.McpHttpServer;
import dev.openhusky.mcp.server.McpServer;
import dev.openhusky.mcp.server.McpServerPrompt;
import dev.openhusky.mcp.server.McpServerResource;
import dev.openhusky.mcp.server.McpServerResourceTemplate;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class McpResourceToolkitAndInstructionsTest {

    @Test
    void capabilityGatingAndResourceOnlyServerStartup() throws Exception {
        McpServer toolsOnlyServer = McpServer.builder()
                .serverInfo("tools-only", "1.0.0")
                .instructions("   Tools only guidance.  ")
                .tool(new SimpleEchoTool())
                .build();

        McpServer resourcesOnlyServer = McpServer.builder()
                .serverInfo("docs-only", "1.0.0")
                .instructions("Read docs before editing.")
                .resource(McpServerResource.text(
                        "docs://readme", "readme", "Project README", "text/markdown",
                        () -> "# Hello OpenHusky"))
                .resourceTemplate(McpServerResourceTemplate.of(
                        "docs://{section}/{page}", "doc-page", "Doc page", "text/markdown",
                        (vars, ctx) -> new McpModels.ResourceContent(
                                "docs://" + vars.get("section") + "/" + vars.get("page"),
                                "text/markdown",
                                "Section " + vars.get("section") + " / " + vars.get("page"),
                                null)))
                .build();

        try (McpHttpServer toolsHttp = McpHttpServer.start(toolsOnlyServer, 0);
             McpHttpServer docsHttp = McpHttpServer.start(resourcesOnlyServer, 0);
             McpToolkit toolsOnlyToolkit = McpToolkit.builder()
                     .httpServer("tools-only", toolsHttp.endpointUrl(), Map.of())
                     .build();
             McpToolkit combinedToolkit = McpToolkit.builder()
                     .httpServer("tools-only", toolsHttp.endpointUrl(), Map.of())
                     .httpServer("docs-only", docsHttp.endpointUrl(), Map.of())
                     .build()) {

            // Tools-only toolkit has zero resource-capable servers -> empty tools
            McpResourceToolkit emptyResourceToolkit = toolsOnlyToolkit.resourceToolkit();
            assertFalse(emptyResourceToolkit.hasCapableServers());
            assertTrue(emptyResourceToolkit.capableServerNames().isEmpty());
            assertTrue(emptyResourceToolkit.tools().isEmpty());
            assertTrue(emptyResourceToolkit.resolve(
                    new ToolResolutionContext("s1", Principal.anonymous(), null, Map.of(), Map.of())).isEmpty());

            // Resource-only server initialized cleanly without failing on tools/list
            assertEquals(1, combinedToolkit.tools().size());
            assertEquals("mcp__tools-only__echo", combinedToolkit.tools().get(0).spec().name());

            McpResourceToolkit resourceToolkit = combinedToolkit.resourceToolkit();
            assertTrue(resourceToolkit.hasCapableServers());
            assertEquals(List.of("docs-only"), resourceToolkit.capableServerNames());
            assertEquals(2, resourceToolkit.tools().size());
            for (AgentTool tool : resourceToolkit.tools()) {
                assertEquals(ToolExecutionMode.PARALLEL_SAFE, tool.executionMode());
                assertTrue(tool.readOnly());
            }

            // Server instructions aggregation & filtering
            assertEquals(
                    Map.of("tools-only", "Tools only guidance.", "docs-only", "Read docs before editing."),
                    combinedToolkit.serverInstructionsByName()
            );
            String allInstructions = combinedToolkit.serverInstructions();
            assertTrue(allInstructions.startsWith("## Connected MCP Server Instructions"));
            assertTrue(allInstructions.contains("### MCP Server: tools-only\nTools only guidance."));
            assertTrue(allInstructions.contains("### MCP Server: docs-only\nRead docs before editing."));

            String filtered = combinedToolkit.serverInstructions("docs-only"::equals);
            assertFalse(filtered.contains("tools-only"));
            assertTrue(filtered.contains("### MCP Server: docs-only\nRead docs before editing."));

            assertEquals("Base prompt.\n\n" + allInstructions,
                    combinedToolkit.appendServerInstructions("Base prompt."));

            // Direct McpToolkit resource facade
            List<McpModels.ResourceContent> read = combinedToolkit.readResource("docs-only", "docs://guides/intro");
            assertEquals(1, read.size());
            assertEquals("Section guides / intro", read.get(0).text());
        }
    }

    @Test
    void listResourcesPaginationLimitClampingAndGracefulUnsupportedTemplates() throws Exception {
        McpServer pagedServer = McpServer.builder()
                .serverInfo("paged", "1.0.0")
                .maxPageSize(2)
                .resource(McpServerResource.text("mem://r/1", "r1", "First", "text/plain", () -> "one"))
                .resource(McpServerResource.text("mem://r/2", "r2", "Second", "text/plain", () -> "two"))
                .resource(McpServerResource.text("mem://r/3", "r3", "Third", "text/plain", () -> "three"))
                .build();

        // Raw stub HTTP server that returns -32601 on resources/templates/list
        HttpServer stubNoTemplates = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger templatesCalls = new AtomicInteger(0);
        stubNoTemplates.createContext("/mcp", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            var req = McpProtocol.mapper().readTree(reqBytes);
            String method = req.path("method").asText("");
            var idNode = req.get("id");
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            byte[] outBytes;
            if ("initialize".equals(method)) {
                var res = McpProtocol.objectNode();
                res.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
                res.putObject("serverInfo").put("name", "no-tpl").put("version", "1.0");
                res.putObject("capabilities").putObject("resources");
                outBytes = McpProtocol.mapper().writeValueAsBytes(McpProtocol.responseResult(idNode, res));
            } else if ("resources/list".equals(method)) {
                var res = McpProtocol.objectNode();
                res.putArray("resources").addObject().put("uri", "mem://stub/1").put("name", "stub1");
                outBytes = McpProtocol.mapper().writeValueAsBytes(McpProtocol.responseResult(idNode, res));
            } else if ("resources/templates/list".equals(method)) {
                templatesCalls.incrementAndGet();
                outBytes = McpProtocol.mapper().writeValueAsBytes(McpProtocol.responseError(
                        idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND, "Templates not supported"));
            } else {
                outBytes = McpProtocol.mapper().writeValueAsBytes(McpProtocol.responseResult(
                        idNode, McpProtocol.objectNode()));
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, outBytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(outBytes);
            }
            exchange.close();
        });
        stubNoTemplates.start();

        try (McpHttpServer pagedHttp = McpHttpServer.start(pagedServer, 0);
             McpToolkit toolkit = McpToolkit.builder()
                     .httpServer("paged", pagedHttp.endpointUrl(), Map.of())
                     .httpServer("no-tpl", "http://127.0.0.1:" + stubNoTemplates.getAddress().getPort() + "/mcp", Map.of())
                     .build()) {

            McpResourceToolkit rt = toolkit.resourceToolkitBuilder()
                    .defaultListLimit(2)
                    .maxListLimit(5)
                    .build();

            AgentTool listTool = rt.tools().get(0);
            assertEquals(McpResourceToolkit.TOOL_LIST_RESOURCES, listTool.spec().name());

            // Single server page 1 (limit 2 -> cursor returned)
            ToolResult page1 = listTool.execute(null, Map.of("server", "paged", "limit", 2));
            assertFalse(page1.isError());
            assertEquals(2, page1.details().get("resourceCount"));
            assertEquals(true, page1.details().get("truncated"));
            String cursor = (String) page1.details().get("nextCursor");
            assertNotNull(cursor);
            assertTrue(page1.plainText().contains("mem://r/1"));
            assertTrue(page1.plainText().contains("mem://r/2"));
            assertFalse(page1.plainText().contains("mem://r/3"));

            // Page 2 using cursor
            ToolResult page2 = listTool.execute(null, Map.of("server", "paged", "cursor", cursor, "limit", 10));
            assertFalse(page2.isError());
            assertEquals(1, page2.details().get("resourceCount"));
            assertNull(page2.details().get("nextCursor"));
            assertTrue(page2.plainText().contains("mem://r/3"));

            // Cursor without server when multiple servers exist -> self-correcting error
            ToolResult missingServer = listTool.execute(null, Map.of("cursor", cursor));
            assertTrue(missingServer.isError());
            assertTrue(missingServer.plainText().contains("Specify 'server'"));

            // Graceful -32601 fallback on no-tpl server
            ToolResult noTplRes = listTool.execute(null, Map.of("server", "no-tpl"));
            assertFalse(noTplRes.isError());
            assertEquals(1, templatesCalls.get());
            assertTrue(noTplRes.plainText().contains("mem://stub/1"));
        } finally {
            stubNoTemplates.stop(0);
        }
    }

    @Test
    void readResourceTruncationUtf16BoundaryAndBinaryBlobGuards() throws Exception {
        String emojiAndCjk = "你好🌟世界🚀再见"; // multi-byte UTF-8 and surrogate pairs
        byte[] pdfBytes = "%PDF-1.4\n%test".getBytes(StandardCharsets.UTF_8);
        String pdfBase64 = Base64.getEncoder().encodeToString(pdfBytes);
        String pngBase64 = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4, 5, 6});

        McpServer server = McpServer.builder()
                .serverInfo("guards", "1.0.0")
                .resource(McpServerResource.text("res://unicode", "uni", null, "text/plain", () -> emojiAndCjk))
                .resource(McpServerResource.of(
                        new McpModels.ResourceInfo("res://doc.pdf", "doc", null, "application/pdf"),
                        ctx -> new McpModels.ResourceContent("res://doc.pdf", "application/pdf", null, pdfBase64)))
                .resource(McpServerResource.of(
                        new McpModels.ResourceInfo("res://img.png", "img", null, "image/png"),
                        ctx -> new McpModels.ResourceContent("res://img.png", "image/png", null, pngBase64)))
                .build();

        try (McpHttpServer http = McpHttpServer.start(server, 0);
             McpToolkit toolkit = McpToolkit.builder()
                     .httpServer("guards", http.endpointUrl(), Map.of())
                     .build()) {

            // Default Fail-Closed binary omission + tight maxChars truncation at surrogate boundary
            McpResourceToolkit strictRt = toolkit.resourceToolkitBuilder()
                    .maxChars(3) // "你好🌟" is 2 + 2 = 4 UTF-16 chars, so maxChars=3 must NOT split 🌟!
                    .maxBytes(1024)
                    .build();
            AgentTool strictRead = strictRt.tools().get(1);

            ToolResult truncatedText = strictRead.execute(null, Map.of("uri", "res://unicode"));
            assertFalse(truncatedText.isError());
            assertEquals(true, truncatedText.details().get("truncated"));
            assertEquals(2, truncatedText.details().get("charsReturned"));
            String rendered = truncatedText.plainText();
            assertTrue(rendered.startsWith("你好\n\n[Truncated: returned 2 of "));
            for (int i = 0; i < rendered.length(); i++) {
                assertFalse(Character.isHighSurrogate(rendered.charAt(i))
                        && (i + 1 >= rendered.length() || !Character.isLowSurrogate(rendered.charAt(i + 1))),
                        "Split surrogate pair detected");
            }

            // Default binary omission
            ToolResult omittedPdf = strictRead.execute(null, Map.of("uri", "res://doc.pdf"));
            assertFalse(omittedPdf.isError());
            assertEquals(1, omittedPdf.content().size());
            assertInstanceOf(ContentBlock.TextBlock.class, omittedPdf.content().get(0));
            assertTrue(omittedPdf.plainText().contains("[Binary resource omitted to protect context window"));

            // Opt-in allowInlineBinaryDocuments emits ImageBlock and DocumentBlock
            McpResourceToolkit binaryRt = toolkit.resourceToolkitBuilder()
                    .allowInlineBinaryDocuments(true)
                    .maxBytes(1024)
                    .build();
            AgentTool binaryRead = binaryRt.tools().get(1);

            ToolResult pdfResult = binaryRead.execute(null, Map.of("uri", "res://doc.pdf"));
            assertInstanceOf(ContentBlock.DocumentBlock.class, pdfResult.content().get(0));
            ContentBlock.DocumentBlock docBlock = (ContentBlock.DocumentBlock) pdfResult.content().get(0);
            assertEquals("application/pdf", docBlock.mediaType());
            assertEquals("doc.pdf", docBlock.filename());
            assertEquals(pdfBase64, docBlock.base64Data());

            ToolResult imgResult = binaryRead.execute(null, Map.of("uri", "res://img.png"));
            assertInstanceOf(ContentBlock.ImageBlock.class, imgResult.content().get(0));
            ContentBlock.ImageBlock imgBlock = (ContentBlock.ImageBlock) imgResult.content().get(0);
            assertEquals("image/png", imgBlock.mediaType());
            assertEquals(pngBase64, imgBlock.base64Data());
        }
    }

    @Test
    void multiTenantRequestContextPropagatesAcrossResourcesAndPrompts() throws Exception {
        McpServer server = McpServer.builder()
                .serverInfo("tenant-srv", "1.0.0")
                .resource(McpServerResource.text("res://whoami", "whoami", null, "text/plain",
                        ctx -> ctx.principal().tenantId() + ":" + ctx.principal().id()))
                .prompt(McpServerPrompt.of("welcome", "Welcome prompt", List.of(),
                        (args, ctx) -> new McpModels.PromptResult("Welcome", List.of(
                                new McpModels.PromptMessage("user",
                                        new McpModels.TextItem("tenant=" + ctx.principal().tenantId()))))))
                .build();

        List<McpRequestContext> observedContexts = new CopyOnWriteArrayList<>();
        McpAuthProvider authProvider = new McpAuthProvider() {
            @Override
            public Map<String, String> authorizationHeaders() {
                return Map.of();
            }

            @Override
            public Map<String, String> authorizationHeaders(McpRequestContext context) {
                observedContexts.add(context);
                return Map.of(
                        "X-Tenant", context.principal().tenantId(),
                        "X-User", context.principal().id()
                );
            }
        };

        try (McpHttpServer http = McpHttpServer.builder(server)
                .port(0)
                .principalResolver(exchange -> {
                    String tenant = exchange.getRequestHeaders().getFirst("X-Tenant");
                    String user = exchange.getRequestHeaders().getFirst("X-User");
                    return Principal.of(user != null ? user : "anon", tenant != null ? tenant : "default");
                })
                .start();
             McpToolkit toolkit = McpToolkit.builder()
                     .httpServer("tenant-srv", http.endpointUrl(), Map.of())
                     .authProviderFactory(cfg -> authProvider)
                     .build()) {

            ToolContextKeyHolder keyHolder = new ToolContextKeyHolder();
            ToolContext aliceCtx = new ToolContext(
                    "sess-a", "run-1", "tc-1",
                    Principal.of("alice", "acme"),
                    AbortSignal.none(), null,
                    Map.of("customAttr", "val-a"),
                    Map.of()
            );

            McpResourceToolkit rt = toolkit.resourceToolkit();
            rt.tools().get(0).execute(aliceCtx, Map.of());
            ToolResult readRes = rt.tools().get(1).execute(aliceCtx, Map.of("uri", "res://whoami"));
            assertEquals("acme:alice", readRes.plainText());

            McpRequestContext bobReqCtx = new McpRequestContext(
                    "tenant-srv", Principal.of("bob", "globex"), Map.of("trace", keyHolder.toString()));
            toolkit.listPrompts("tenant-srv", bobReqCtx);
            McpModels.PromptResult promptResult = toolkit.getPrompt("tenant-srv", "welcome", Map.of(), bobReqCtx);
            assertEquals("tenant=globex", ((McpModels.TextItem) promptResult.messages().get(0).content()).text());

            assertTrue(observedContexts.stream().anyMatch(c ->
                    "acme".equals(c.principal().tenantId())
                            && "alice".equals(c.principal().id())
                            && "val-a".equals(c.toolAttributes().get("customAttr"))));
            assertTrue(observedContexts.stream().anyMatch(c ->
                    "globex".equals(c.principal().tenantId())
                            && "bob".equals(c.principal().id())));
        }
    }

    private static final class ToolContextKeyHolder {}

    private static final class SimpleEchoTool implements AgentTool {
        private final dev.openhusky.ai.model.ToolSpec spec = new dev.openhusky.ai.model.ToolSpec(
                "echo", "Echoes text", McpProtocol.objectNode().put("type", "object"));

        @Override
        public dev.openhusky.ai.model.ToolSpec spec() {
            return spec;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            return ToolResult.ok(String.valueOf(arguments.getOrDefault("text", "")));
        }
    }
}
