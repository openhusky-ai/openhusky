package dev.openhusky.mcp;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.server.McpHttpServer;
import dev.openhusky.mcp.server.McpServer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;
import static org.junit.jupiter.api.Assertions.*;

class McpArgumentPolicyIntegrationTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    @Test
    void localMcpToolEnforcesArgumentPolicyAllowOneShotApprovalAndDeny() throws Exception {
        AtomicInteger serverExecs = new AtomicInteger();
        AgentTool serverRefund = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("refund", "Refund order via MCP",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                serverExecs.incrementAndGet();
                return ToolResult.ok("mcp-refunded:" + arguments.get("amountInCents"));
            }
        };

        McpServer server = McpServer.builder()
                .serverInfo("billing-mcp", "1.0.0")
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(serverRefund)
                .build();

        try (McpHttpServer http = McpHttpServer.start(server, 0);
             McpClient client = McpClient.builder("billing",
                             StreamableHttpMcpTransport.builder(http.endpointUrl())
                                     .sessionMode(StreamableHttpMcpTransport.SessionMode.STATELESS)
                                     .build())
                     .build()) {
            client.initialize();
            McpToolkit toolkit = McpToolkit.builder().client(client).build();
            String exposedName = toolkit.tools().get(0).spec().name();

            AtomicInteger approvals = new AtomicInteger();
            Queue<ChatResponse> responses = new ConcurrentLinkedQueue<>(List.of(
                    toolCall("c1", exposedName, "{\"amountInCents\":5000}"),
                    endText("small ok"),
                    toolCall("c2", exposedName, "{\"amountInCents\":50000}"),
                    endText("large ok"),
                    toolCall("c3", exposedName, "{\"amountInCents\":50000}"),
                    endText("large ok 2"),
                    toolCall("c4", exposedName, "{\"amountInCents\":5000000}"),
                    endText("denied")
            ));
            LlmProvider provider = (ChatRequest req, AbortSignal sig, java.util.function.Consumer<dev.openhusky.ai.model.StreamEvent> cb) -> {
                ChatResponse r = responses.poll();
                return r != null ? r : endText("done");
            };
            LlmClient llm = new LlmClient(provider, List.of());

            PermissionPolicy policy = PermissionPolicy.failClosed()
                    .allow(exposedName)
                    .argumentPolicy(exposedName, "mcp-refund-v1", request -> {
                        long cents = request.requireLong("amountInCents");
                        if (cents <= 0 || cents > 1_000_000L) return DENY;
                        return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
                    })
                    .build();

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .llmClient(llm)
                    .model(MODEL)
                    .permissionPolicy(policy)
                    .approvalHandler((req, sig) -> {
                        approvals.incrementAndGet();
                        assertTrue(req.reason().contains("mcp-refund-v1"));
                        assertTrue(req.reason().contains("one-time"));
                        return ApprovalDecision.approveForSession();
                    })
                    .tools(toolkit.tools())
                    .build()) {
                AgentSession session = runtime.openSession("s-mcp-arg", Principal.of("alice", "t1"));
                session.prompt("1");
                assertEquals(1, serverExecs.get());
                assertEquals(0, approvals.get());
                session.prompt("2");
                assertEquals(2, serverExecs.get());
                assertEquals(1, approvals.get());
                session.prompt("3");
                assertEquals(3, serverExecs.get());
                assertEquals(2, approvals.get(), "Second large MCP refund must still require approval");
                session.prompt("4");
                assertEquals(3, serverExecs.get(), "Over-limit MCP refund must never reach server");
                assertEquals(2, approvals.get());
            }
        }
    }

    private static ChatResponse toolCall(String callId, String name, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock(callId, name, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse endText(String text) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(text)),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }
}
