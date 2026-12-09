package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.mcp.McpAuthProvider;
import dev.openhusky.mcp.McpResourceToolkit;
import dev.openhusky.mcp.McpToolkit;
import dev.openhusky.mcp.server.McpHttpServer;
import dev.openhusky.mcp.server.McpServer;
import dev.openhusky.mcp.server.McpServerResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyMcpAutoConfigurationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyMcpAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    @Test
    void remainsDormantWhenNoServersConfigured() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());

        contextRunner
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues("openhusky.provider.model=gpt-4.1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(McpToolkit.class);
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                });
    }

    @Test
    void mountsHttpMcpServerSupportsLiveRefreshAgentScopingAndClosesOnShutdown() throws Exception {
        AtomicBoolean addSecondTool = new AtomicBoolean(false);
        AtomicInteger deleteCount = new AtomicInteger(0);
        AtomicInteger listCount = new AtomicInteger(0);
        List<String> receivedAuthHeaders = new CopyOnWriteArrayList<>();

        HttpServer server = startStubMcpServer(addSecondTool, deleteCount, listCount, receivedAuthHeaders);
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/mcp";

            List<ChatRequest> captured = new CopyOnWriteArrayList<>();
            LlmProvider provider = (req, sig, onEvent) -> {
                captured.add(req);
                return new ChatResponse(
                        Message.AssistantMessage.text("done"),
                        StopReason.END_TURN,
                        TokenUsage.ZERO,
                        req.model().id()
                );
            };

            McpAuthProvider authProvider = () -> Map.of("Authorization", "Bearer mcp-secret");

            contextRunner
                    .withBean("stubProv", LlmProvider.class, () -> provider)
                    .withBean(McpAuthProvider.class, () -> authProvider)
                    .withPropertyValues(
                            "openhusky.permissions.mode=allow-all",
                            "openhusky.models.m1.provider=stubProv",
                            "openhusky.models.m1.model=gpt-4.1",
                            "openhusky.default-agent=shop",
                            "openhusky.agents.shop.model=m1",
                            "openhusky.agents.support.model=m1",
                            "openhusky.mcp.naming=mcp_prefixed",
                            "openhusky.mcp.session-mode=shared_stateful",
                            "openhusky.mcp.servers.crm.transport=http",
                            "openhusky.mcp.servers.crm.url=" + url,
                            "openhusky.mcp.servers.crm.agents=shop"
                    )
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        McpToolkit toolkit = context.getBean(McpToolkit.class);
                        assertThat(toolkit.tools()).extracting(t -> t.spec().name())
                                .containsExactly("mcp__crm__lookup");
                        assertThat(receivedAuthHeaders).contains("Bearer mcp-secret");

                        OpenHuskyAgentRegistry registry = context.getBean(OpenHuskyAgentRegistry.class);
                        registry.require("shop").openSession("s-shop", Principal.of("u1")).prompt("hi");
                        registry.require("support").openSession("s-sup", Principal.of("u1")).prompt("hi");

                        assertThat(captured).hasSize(2);
                        assertThat(captured.get(0).tools()).extracting(t -> t.name())
                                .contains("mcp__crm__lookup");
                        assertThat(captured.get(1).tools()).extracting(t -> t.name())
                                .doesNotContain("mcp__crm__lookup");

                        // Simulate server tool list update + refresh
                        addSecondTool.set(true);
                        toolkit.refreshAllTools();
                        registry.require("shop").openSession("s-shop-2", Principal.of("u1")).prompt("hi2");
                        assertThat(captured.get(2).tools()).extracting(t -> t.name())
                                .containsExactlyInAnyOrder("mcp__crm__lookup", "mcp__crm__create");
                        assertThat(listCount.get()).isGreaterThanOrEqualTo(2);
                    });

            assertThat(deleteCount.get()).isGreaterThanOrEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void registersResourceToolsIncludesServerInstructionsWithAgentScopingAndComposesWithSkills(@TempDir Path tempDir)
            throws Exception {
        Path skillDir = tempDir.resolve("refund-policy");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: refund-policy
                description: Handle order refunds cleanly.
                ---
                # Refund Policy
                Follow policy.
                """, StandardCharsets.UTF_8);

        McpServer docsServer = McpServer.builder()
                .serverInfo("docs", "1.0.0")
                .instructions("Always cite docs://guide before answering.")
                .resource(McpServerResource.text("docs://guide", "guide", "Guide", "text/plain", () -> "Guide body"))
                .build();

        try (McpHttpServer docsHttp = McpHttpServer.start(docsServer, 0)) {
            List<ChatRequest> captured = new CopyOnWriteArrayList<>();
            LlmProvider provider = (req, sig, onEvent) -> {
                captured.add(req);
                return new ChatResponse(
                        Message.AssistantMessage.text("done"),
                        StopReason.END_TURN,
                        TokenUsage.ZERO,
                        req.model().id()
                );
            };

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            OpenHuskySkillsAutoConfiguration.class,
                            OpenHuskyMcpAutoConfiguration.class,
                            OpenHuskyAutoConfiguration.class
                    ))
                    .withBean("stubProv", LlmProvider.class, () -> provider)
                    .withPropertyValues(
                            "openhusky.permissions.mode=allow-all",
                            "openhusky.models.m1.provider=stubProv",
                            "openhusky.models.m1.model=gpt-4.1",
                            "openhusky.default-agent=shop",
                            "openhusky.agents.shop.model=m1",
                            "openhusky.agents.shop.system-prompt=Shop Assistant",
                            "openhusky.agents.support.model=m1",
                            "openhusky.agents.support.system-prompt=Support Assistant",
                            "openhusky.skills.locations=" + tempDir.toAbsolutePath(),
                            "openhusky.mcp.register-resource-tools=true",
                            "openhusky.mcp.resource-max-chars=16000",
                            "openhusky.mcp.resource-max-bytes=32768",
                            "openhusky.mcp.include-server-instructions=true",
                            "openhusky.mcp.servers.docs.transport=http",
                            "openhusky.mcp.servers.docs.url=" + docsHttp.endpointUrl(),
                            "openhusky.mcp.servers.docs.agents=shop"
                    )
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        OpenHuskyAgentRegistry registry = context.getBean(OpenHuskyAgentRegistry.class);

                        registry.require("shop").openSession("s-shop", Principal.of("u1")).prompt("hi");
                        registry.require("support").openSession("s-sup", Principal.of("u1")).prompt("hi");

                        assertThat(captured).hasSize(2);
                        ChatRequest shopReq = captured.get(0);
                        ChatRequest supportReq = captured.get(1);

                        // Shop gets resource tools + Skills + MCP server instructions
                        assertThat(shopReq.tools()).extracting(t -> t.name())
                                .contains(McpResourceToolkit.TOOL_LIST_RESOURCES, McpResourceToolkit.TOOL_READ_RESOURCE);
                        assertThat(shopReq.systemPrompt())
                                .contains("Shop Assistant")
                                .contains("<available_skills>")
                                .contains("<name>refund-policy</name>")
                                .contains("## Connected MCP Server Instructions")
                                .contains("### MCP Server: docs")
                                .contains("Always cite docs://guide before answering.");

                        // Support gets Skills, but NOT docs resource tools or docs server instructions
                        assertThat(supportReq.tools()).extracting(t -> t.name())
                                .doesNotContain(McpResourceToolkit.TOOL_LIST_RESOURCES, McpResourceToolkit.TOOL_READ_RESOURCE);
                        assertThat(supportReq.systemPrompt())
                                .contains("Support Assistant")
                                .contains("<available_skills>")
                                .doesNotContain("Always cite docs://guide before answering.");
                    });
        }
    }

    private static HttpServer startStubMcpServer(
            AtomicBoolean addSecondTool,
            AtomicInteger deleteCount,
            AtomicInteger listCount,
            List<String> receivedAuthHeaders
    ) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                deleteCount.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null) {
                receivedAuthHeaders.add(auth);
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");

            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "mcp-sess-1");
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", "2025-11-25");
                res.putObject("serverInfo").put("name", "crm").put("version", "1.0.0");
                res.putObject("capabilities").putObject("tools");
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }
            if ("tools/list".equals(method)) {
                listCount.incrementAndGet();
                ObjectNode res = MAPPER.createObjectNode();
                ArrayNode tools = res.putArray("tools");
                ObjectNode lookup = tools.addObject();
                lookup.put("name", "lookup");
                lookup.put("description", "Lookup CRM record");
                lookup.putObject("inputSchema").put("type", "object");
                if (addSecondTool.get()) {
                    ObjectNode create = tools.addObject();
                    create.put("name", "create");
                    create.put("description", "Create CRM record");
                    create.putObject("inputSchema").put("type", "object");
                }
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }
            sendJsonRpcResult(exchange, idNode, MAPPER.createObjectNode());
        });
        server.start();
        return server;
    }

    private static void sendJsonRpcResult(HttpExchange exchange, JsonNode idNode, JsonNode result) throws IOException {
        ObjectNode env = MAPPER.createObjectNode();
        env.put("jsonrpc", "2.0");
        if (idNode != null) {
            env.set("id", idNode);
        }
        env.set("result", result);
        byte[] bytes = MAPPER.writeValueAsBytes(env);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }
}
