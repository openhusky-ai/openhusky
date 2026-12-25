package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Local MCP stub verification for RFC-032 progressive discovery of MCP tools.
 */
class ToolDiscoveryMcpIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void mcpToolsClassifiedExplicitlyAsDeferredAreDiscoveredAndInvokedOnNextTurn() {
        AtomicInteger remoteCalls = new AtomicInteger();
        McpClient githubClient = McpClient.builder("github", stubGithubTransport(remoteCalls)).build();

        try (McpToolkit toolkit = McpToolkit.builder().client(githubClient).build()) {
            Set<String> githubToolNames = toolkit.tools().stream()
                    .map(t -> t.spec().name())
                    .collect(java.util.stream.Collectors.toSet());
            assertEquals(2, githubToolNames.size());
            String createPrTool = githubToolNames.stream()
                    .filter(n -> n.contains("create_pr"))
                    .findFirst().orElseThrow();

            ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                    .classifier(tool -> tool instanceof McpToolAdapter adapter
                            && "github".equals(adapter.client().serverName())
                            ? Exposure.deferred("github")
                            : Exposure.direct())
                    .build();

            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            try (AgentRuntime rt = AgentRuntime.builder()
                    .model(MODEL)
                    .provider((req, signal, sink) -> {
                        requests.add(req);
                        if (requests.size() == 1) {
                            return new ChatResponse(new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock(
                                            "c1", "search_tools", "{\"query\":\"github create pr\"}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                        }
                        if (requests.size() == 2) {
                            return new ChatResponse(new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock(
                                            "c2", createPrTool, "{\"title\":\"Fix bug\"}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                        }
                        return new ChatResponse(new Message.AssistantMessage(
                                List.of(new ContentBlock.TextBlock("PR created")),
                                StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
                    })
                    .toolProvider(toolkit.asToolProvider())
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .toolDiscovery(discovery)
                    .build()) {
                rt.openSession("mcp-disc-1", Principal.of("dev", "tenant-1")).prompt("Create a PR");

                assertEquals(3, requests.size());
                assertEquals(List.of("search_tools"),
                        requests.get(0).tools().stream().map(ToolSpec::name).toList());
                assertTrue(requests.get(0).systemPrompt().contains("- group: github"));
                assertTrue(requests.get(1).tools().stream().map(ToolSpec::name).toList().contains(createPrTool));
                assertEquals(1, remoteCalls.get());
            }
        }
    }

    private static McpTransport stubGithubTransport(AtomicInteger remoteCalls) {
        return new McpTransport() {
            @Override
            public void start() {
            }

            @Override
            public Response sendRequest(long id, String method, JsonNode params,
                                        Duration timeout, AbortSignal signal,
                                        Consumer<JsonNode> onNotification) {
                return switch (method) {
                    case "initialize" -> {
                        ObjectNode res = MAPPER.createObjectNode();
                        res.put("protocolVersion", "2025-03-26");
                        res.putObject("capabilities").putObject("tools");
                        res.putObject("serverInfo").put("name", "github-stub").put("version", "1.0");
                        yield new Response(res, null);
                    }
                    case "tools/list" -> {
                        ObjectNode res = MAPPER.createObjectNode();
                        ArrayNode arr = res.putArray("tools");
                        ObjectNode t1 = arr.addObject();
                        t1.put("name", "create_pr");
                        t1.put("description", "Create a pull request on GitHub");
                        t1.putObject("inputSchema").put("type", "object")
                                .putObject("properties").putObject("title").put("type", "string");
                        ObjectNode t2 = arr.addObject();
                        t2.put("name", "list_repos");
                        t2.put("description", "List GitHub repositories");
                        t2.putObject("inputSchema").put("type", "object");
                        yield new Response(res, null);
                    }
                    case "tools/call" -> {
                        remoteCalls.incrementAndGet();
                        ObjectNode res = MAPPER.createObjectNode();
                        res.putArray("content").addObject().put("type", "text").put("text", "PR #42 created");
                        res.put("isError", false);
                        yield new Response(res, null);
                    }
                    default -> new Response(MAPPER.createObjectNode(), null);
                };
            }

            @Override
            public void sendNotification(String method, JsonNode params) {
            }

            @Override
            public void setNotificationHandler(Consumer<JsonNode> handler) {
            }

            @Override
            public void close() {
            }
        };
    }
}
