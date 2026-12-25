package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two-pod JDBC integration test for RFC-032: search → business approval → switch node → execute once.
 *
 * <p>{@link #verifySearchApproveFailoverExecutesOnce(DataSource, JdbcDialect)} is public and reusable
 * against real PostgreSQL and MySQL instances.</p>
 */
public class JdbcToolDiscoveryIntegrationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final Principal USER = Principal.of("alice", "tenant-1");

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void searchApproveSwitchNodeExecutesOnceOnH2(JdbcDialect dialect) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(dialect, "disc_" + dialect.name().toLowerCase());
        verifySearchApproveFailoverExecutesOnce(ds, dialect);
    }

    /**
     * Reusable cross-database verification for RFC-032 §5:
     * <ol>
     *   <li>Pod A searches and activates a deferred write tool ({@code refund_order}) requiring approval.</li>
     *   <li>Pod A invokes {@code refund_order} and suspends waiting for approval (0 side effects executed).</li>
     *   <li>Approval is submitted and Pod B (a separate {@link AgentRuntime} + {@link DurableTurnRuntime})
     *       claims and finishes the turn.</li>
     *   <li>{@code refund_order} executes strictly ONCE and activated state persists across pods.</li>
     * </ol>
     */
    public static void verifySearchApproveFailoverExecutesOnce(DataSource dataSource, JdbcDialect dialect) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String sessionId = "s-disc-" + suffix;
        String turnId = "t-disc-" + suffix;

        AtomicInteger refundExecutions = new AtomicInteger();
        AgentTool refundOrder = writeTool("refund_order", "Issue a customer refund", refundExecutions);
        AgentTool lookupOrder = readTool("lookup_order", "Lookup order status");

        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> "lookup_order".equals(t.spec().name())
                        ? Exposure.direct()
                        : Exposure.deferred("billing"))
                .build();
        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("lookup_order")
                .requireApproval("refund_order")
                .build();

        List<ChatRequest> podARequests = new CopyOnWriteArrayList<>();
        LlmProvider podAProvider = (req, signal, sink) -> {
            podARequests.add(req);
            if (podARequests.size() == 1) {
                return toolCall("c1", "search_tools", "{\"query\":\"refund\"}");
            }
            if (podARequests.size() == 2) {
                return toolCall("c2", "refund_order", "{\"orderId\":\"ord-1\"}");
            }
            return text("unexpected-pod-a");
        };

        List<ChatRequest> podBRequests = new CopyOnWriteArrayList<>();
        LlmProvider podBProvider = (req, signal, sink) -> {
            podBRequests.add(req);
            return text("refund-completed");
        };

        final String approvalId;
        try (JdbcCluster clusterA = JdbcCluster.builder(dataSource).dialect(dialect).schemaAutoInit(true).build();
             AgentRuntime runtimeA = AgentRuntime.builder()
                     .instanceId("pod-a-" + suffix)
                     .model(MODEL)
                     .provider(podAProvider)
                     .tools(lookupOrder, refundOrder)
                     .permissionPolicy(policy)
                     .approvalMode(ApprovalMode.SUSPEND)
                     .toolDiscovery(discovery)
                     .infrastructure(clusterA.durableInfrastructure())
                     .build();
             DurableTurnRuntime workerA = DurableTurnRuntime.builder(runtimeA).autoStart(false).build()) {
            workerA.submit(USER, TurnSubmission.builder(sessionId, "Refund ord-1").turnId(turnId).build());
            assertTrue(workerA.processNextTurnOnce());

            var suspended = workerA.getTurn(USER, turnId).orElseThrow();
            assertNotNull(suspended.checkpoint().activeApprovalId(), "Turn must suspend awaiting approval for refund_order");
            approvalId = suspended.checkpoint().activeApprovalId();

            assertEquals(2, podARequests.size());
            assertEquals(List.of("lookup_order", "search_tools"), toolNames(podARequests.get(0)));
            assertEquals(List.of("lookup_order", "search_tools", "refund_order"), toolNames(podARequests.get(1)));
            assertEquals(0, refundExecutions.get());
        }

        try (JdbcCluster clusterB = JdbcCluster.builder(dataSource).dialect(dialect).schemaAutoInit(true).build();
             AgentRuntime runtimeB = AgentRuntime.builder()
                     .instanceId("pod-b-" + suffix)
                     .model(MODEL)
                     .provider(podBProvider)
                     .tools(lookupOrder, refundOrder)
                     .permissionPolicy(policy)
                     .approvalMode(ApprovalMode.SUSPEND)
                     .toolDiscovery(discovery)
                     .infrastructure(clusterB.durableInfrastructure())
                     .build();
             DurableTurnRuntime workerB = DurableTurnRuntime.builder(runtimeB).autoStart(false).build()) {
            workerB.resumeApproval(USER, turnId, approvalId, ApprovalDecision.approveOnce());
            assertTrue(workerB.processNextTurnOnce());

            assertEquals(1, refundExecutions.get(), "Approved write tool must execute strictly once across pods");
            assertEquals(1, podBRequests.size());
            assertEquals(List.of("lookup_order", "search_tools", "refund_order"), toolNames(podBRequests.get(0)));
        }
    }

    private static List<String> toolNames(ChatRequest req) {
        return req.tools().stream().map(ToolSpec::name).toList();
    }

    private static AgentTool readTool(String name, String description) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("orderId").put("type", "string");
        ToolSpec spec = new ToolSpec(name, description, schema);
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
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL_SAFE;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("read:" + name);
            }
        };
    }

    private static AgentTool writeTool(String name, String description, AtomicInteger counter) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("orderId").put("type", "string");
        ToolSpec spec = new ToolSpec(name, description, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.SEQUENTIAL;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                counter.incrementAndGet();
                return ToolResult.ok("executed:" + name);
            }
        };
    }

    private static ChatResponse toolCall(String id, String name, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(id, name, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse text(String text) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(text)),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }
}
