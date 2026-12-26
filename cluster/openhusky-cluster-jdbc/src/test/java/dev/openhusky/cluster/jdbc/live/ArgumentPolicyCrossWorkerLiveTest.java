package dev.openhusky.cluster.jdbc.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.ExternalJobResult;
import dev.openhusky.core.durable.InteractionReceipt;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.interaction.ExternalJobAdapter;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.SqlDialect;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL / MySQL {@code @Tag("live")} acceptance test for RFC-034 cross-worker controlled
 * approvals and external dispatch revocation / no-duplicate-execution.
 *
 * <p>Reuses {@link InteractionCrossJvmLiveTest}'s environment variables:</p>
 * <ul>
 *   <li>{@code OPENHUSKY_LIVE_JDBC_URL} ({@code jdbc:postgresql://...} or {@code jdbc:mysql://...})</li>
 *   <li>{@code OPENHUSKY_LIVE_JDBC_USER}</li>
 *   <li>{@code OPENHUSKY_LIVE_JDBC_PASSWORD}</li>
 *   <li>{@code OPENHUSKY_LIVE_TABLE_PREFIX} (optional; defaults to an isolated random prefix)</li>
 * </ul>
 *
 * <p>Uses a loopback HTTP mock external gateway (zero external network calls) to count raw dispatch
 * attempts vs deduplicated business acceptance keys.</p>
 */
@Tag("live")
class ArgumentPolicyCrossWorkerLiveTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    private static ToolSpec objectSpec(String name) {
        return new ToolSpec(name, name,
                ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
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

    @Test
    void crossWorkerControlledApprovalAndExternalDispatchRevokeOnRealJdbc() throws Exception {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        String user = System.getenv("OPENHUSKY_LIVE_JDBC_USER");
        String pass = System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "OPENHUSKY_LIVE_JDBC_URL not set");
        Assumptions.assumeTrue(user != null && !user.isBlank(), "OPENHUSKY_LIVE_JDBC_USER not set");

        String prefix = Optional.ofNullable(System.getenv("OPENHUSKY_LIVE_TABLE_PREFIX"))
                .filter(s -> !s.isBlank())
                .orElse("oh34_" + (System.nanoTime() % 1_000_000) + "_");
        DataSource ds = new InteractionCrossJvmLiveTest.SimpleDataSource(url, user, pass != null ? pass : "");
        SqlDialect dialect = url.contains(":mysql:") ? JdbcDialect.MYSQL : JdbcDialect.POSTGRESQL;

        AtomicInteger refundExecs = new AtomicInteger();
        AtomicInteger rawHttpAttempts = new AtomicInteger();
        Set<String> acceptedKeys = ConcurrentHashMap.newKeySet();
        AtomicBoolean allowAsync = new AtomicBoolean(true);
        var uncertain = new CountDownLatch(1);
        AtomicBoolean mockReturns503 = new AtomicBoolean(false);

        HttpServer mockGateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockGateway.createContext("/refund", ex -> {
            rawHttpAttempts.incrementAndGet();
            String idemKey = ex.getRequestHeaders().getFirst("Idempotency-Key");
            if (idemKey != null) {
                acceptedKeys.add(idemKey);
            }
            int code = mockReturns503.get() ? 503 : 202;
            byte[] body = (code == 202 ? "{\"accepted\":true}" : "{\"error\":\"temp\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockGateway.start();
        HttpClient httpClient = HttpClient.newHttpClient();
        String gatewayUrl = "http://127.0.0.1:" + mockGateway.getAddress().getPort() + "/refund";

        try {
            AgentTool refund = new AgentTool() {
                @Override public ToolSpec spec() { return objectSpec("refund"); }
                @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                    refundExecs.incrementAndGet();
                    return ToolResult.ok("refunded:" + args.get("amountInCents"));
                }
            };
            InteractionTool refundAsync = new InteractionTool() {
                @Override public ToolSpec spec() { return objectSpec("refund_async"); }
                @Override public InteractionKind kind() { return InteractionKind.EXTERNAL; }
                @Override public String adapterId() { return "refund-gw"; }
                @Override public InteractionPlan prepare(ToolContext ctx, Map<String, Object> args) {
                    JsonNode payload = ProviderConfig.sharedObjectMapper().valueToTree(args);
                    return new InteractionPlan.ExternalJob("refund-gw", payload, Duration.ofHours(1));
                }
            };
            ExternalJobAdapter adapter = (req, sig) -> {
                try {
                    HttpResponse<String> r = httpClient.send(
                            HttpRequest.newBuilder(URI.create(gatewayUrl))
                                    .header("Idempotency-Key", req.durableIdempotencyKey())
                                    .POST(HttpRequest.BodyPublishers.ofString(req.payload().toString()))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
                    return r.statusCode() == 202
                            ? ExternalJobAdapter.DispatchOutcome.accepted()
                            : ExternalJobAdapter.DispatchOutcome.uncertain("HTTP_" + r.statusCode(), "temporary");
                } catch (Exception e) {
                    return ExternalJobAdapter.DispatchOutcome.uncertain("IO_ERROR", "transport error");
                }
            };

            PermissionPolicy v1 = PermissionPolicy.failClosed()
                    .allow("refund", "refund_async")
                    .argumentPolicy("refund", "live-refund-v1", r -> {
                        long cents = r.requireLong("amountInCents");
                        if (cents <= 0 || cents > 1_000_000L) return DENY;
                        return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
                    })
                    .argumentPolicy("refund_async", "live-async-v1", r -> {
                        long cents = r.requireLong("amountInCents");
                        if (cents <= 0 || cents > 1_000_000L) return DENY;
                        return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
                    })
                    .build();
            PermissionPolicy v1DenyAsync = PermissionPolicy.failClosed()
                    .allow("refund", "refund_async")
                    .argumentPolicy("refund", "live-refund-v1", r -> DENY)
                    .argumentPolicy("refund_async", "live-async-v1", r -> DENY)
                    .build();

            Queue<ChatResponse> llmA = new ConcurrentLinkedQueue<>(List.of(
                    toolCall("c1", "refund", "{\"amountInCents\":50000}")
            ));
            Queue<ChatResponse> llmB = new ConcurrentLinkedQueue<>(List.of(
                    endText("worker-b-done"),
                    toolCall("c2", "refund", "{\"amountInCents\":50000}"),
                    toolCall("c3", "refund_async", "{\"amountInCents\":5000}"),
                    endText("revoked-before-call"),
                    toolCall("c4", "refund_async", "{\"amountInCents\":5000}"),
                    endText("after-callback")
            ));
            LlmProvider provA = (req, sig, cb) -> { ChatResponse r = llmA.poll(); return r != null ? r : endText("a"); };
            LlmProvider provB = (req, sig, cb) -> { ChatResponse r = llmB.poll(); return r != null ? r : endText("b"); };
            LlmClient clientA = new LlmClient(provA, List.of());
            LlmClient clientB = new LlmClient(provB, List.of());

            try (JdbcCluster clusterA = JdbcCluster.builder(ds).dialect(dialect).tablePrefix(prefix)
                         .schemaAutoInit(true).interactionsEnabled(true).build();
                 JdbcCluster clusterB = JdbcCluster.builder(ds).dialect(dialect).tablePrefix(prefix)
                         .schemaAutoInit(false).interactionsEnabled(true).build();
                 AgentRuntime rtA = AgentRuntime.builder()
                         .instanceId("live-worker-a").llmClient(clientA).model(MODEL)
                         .sessionStore(clusterA.sessionStore())
                         .turnStore(clusterA.turnStore())
                         .approvalStore(clusterA.approvalStore())
                         .toolExecutionJournal(clusterA.toolExecutionJournal())
                         .permissionPolicy(v1)
                         .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                         .runOptionsResolver(ctx -> RunOptions.builder()
                                 .permissionPolicy(allowAsync.get() ? v1 : v1DenyAsync).build())
                         .interactionConfig(InteractionConfig.builder()
                                 .enabled(true).adapter("refund-gw", adapter)
                                 .callbackPolicy((svc, r) -> "gw-svc".equals(svc.id()))
                                 .build())
                         .tool(refund).tool(refundAsync).build();
                 AgentRuntime rtB = AgentRuntime.builder()
                         .instanceId("live-worker-b").llmClient(clientB).model(MODEL)
                         .sessionStore(clusterB.sessionStore())
                         .turnStore(clusterB.turnStore())
                         .approvalStore(clusterB.approvalStore())
                         .toolExecutionJournal(clusterB.toolExecutionJournal())
                         .permissionPolicy(v1)
                         .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                         .runOptionsResolver(ctx -> RunOptions.builder()
                                 .permissionPolicy(allowAsync.get() ? v1 : v1DenyAsync).build())
                         .interactionConfig(InteractionConfig.builder()
                                 .enabled(true).adapter("refund-gw", adapter)
                                 .callbackPolicy((svc, r) -> "gw-svc".equals(svc.id()))
                                 .build())
                         .tool(refund).tool(refundAsync).build();
                 DurableTurnRuntime dtrA = DurableTurnRuntime.builder(rtA).workerEnabled(false).build();
                 DurableTurnRuntime dtrB = DurableTurnRuntime.builder(rtB)
                         .workerEnabled(false)
                         .observer(new dev.openhusky.core.durable.DurableTurnObserver() {
                             @Override
                             public void onInteractionDispatchAttempt(String id, String adapter, String outcome) {
                                 if ("UNCERTAIN".equals(outcome)) uncertain.countDown();
                             }

                             @Override
                             public void onTurnSuspendedWaitingInteraction(TurnRecord t,
                                     dev.openhusky.core.durable.DurableOwnership o,
                                     dev.openhusky.core.durable.InteractionRecord i) {
                                 if ("refund-gw".equals(i.adapterId()) && !mockReturns503.get()) {
                                     allowAsync.set(false);
                                 }
                             }
                         })
                         .build()) {

                Principal alice = Principal.of("alice", "t-live");
                String sessionId = "live-argpol-" + prefix;

                // 1. Worker A suspends; APPROVE_SESSION submitted; Worker B executes ONCE
                TurnRecord t1 = dtrA.submit(alice, TurnSubmission.builder(sessionId, "refund 500").build());
                assertTrue(dtrA.processNextTurnOnce());
                String apr1 = dtrA.getTurn(alice, t1.turnId()).orElseThrow().checkpoint().activeApprovalId();
                dtrA.resumeApproval(alice, t1.turnId(), apr1, ApprovalDecision.approveForSession());
                assertTrue(dtrB.processNextTurnOnce());
                assertEquals(1, refundExecs.get());
                assertEquals(TurnStatus.COMPLETED, dtrB.getTurn(alice, t1.turnId()).orElseThrow().status());

                // 2. Second large refund still requires approval (no session grant)
                TurnRecord t2 = dtrB.submit(alice, TurnSubmission.builder(sessionId, "refund 500 #2").build());
                assertTrue(dtrB.processNextTurnOnce());
                assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, dtrB.getTurn(alice, t2.turnId()).orElseThrow().status());
                assertEquals(1, refundExecs.get());
                dtrB.cancelTurn(alice, t2.turnId(), "cleanup");
                assertTrue(dtrB.processNextTurnOnce());

                // 3. Parked external refund revoked BEFORE first HTTP dispatch
                TurnRecord t3 = dtrB.submit(alice, TurnSubmission.builder(sessionId, "async revoke").build());
                assertTrue(dtrB.processNextTurnOnce());
                long deadline3 = System.currentTimeMillis() + 3000;
                while (dtrB.getTurn(alice, t3.turnId()).orElseThrow().status() == TurnStatus.SUSPENDED_WAITING_INTERACTION
                        && System.currentTimeMillis() < deadline3) {
                    dtrB.runInteractionMaintenanceOnce();
                    Thread.yield();
                }
                assertEquals(0, rawHttpAttempts.get());
                assertEquals(TurnStatus.QUEUED, dtrB.getTurn(alice, t3.turnId()).orElseThrow().status());
                assertTrue(dtrB.processNextTurnOnce());
                assertEquals(TurnStatus.COMPLETED, dtrB.getTurn(alice, t3.turnId()).orElseThrow().status());

                // 4. Uncertain attempt 1 -> revoke stops retry -> idempotent callback dedup -> disclosure denied
                allowAsync.set(true);
                mockReturns503.set(true);
                TurnRecord t4 = dtrB.submit(alice, TurnSubmission.builder(sessionId, "async retry stop").build());
                assertTrue(dtrB.processNextTurnOnce());
                String intId = clusterB.turnStore().findOpenInteraction(t4.turnId(), t4.executionIncarnation())
                        .orElseThrow().interactionId();
                dtrB.runInteractionMaintenanceOnce();
                assertTrue(uncertain.await(5, TimeUnit.SECONDS), "First dispatch must record a retry");
                assertEquals(1, rawHttpAttempts.get());
                assertEquals(1, acceptedKeys.size());
                assertNotNull(clusterB.turnStore().getInteraction(intId).orElseThrow().nextDispatchAt());

                // 等待数据库中的重试实际到期，确认撤权已清除下一次派发。
                allowAsync.set(false);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                do {
                    dtrB.runInteractionMaintenanceOnce();
                    if (clusterB.turnStore().getInteraction(intId).orElseThrow().nextDispatchAt() == null) break;
                    Thread.sleep(50);
                } while (System.nanoTime() < deadline);
                var revoked = clusterB.turnStore().getInteraction(intId).orElseThrow();
                assertNull(revoked.nextDispatchAt());
                assertEquals(InteractionErrorCodes.PERMISSION_REVOKED, revoked.reasonCode());
                assertEquals(1, revoked.attempts());
                assertEquals(1, rawHttpAttempts.get(), "No retry after revoke");

                Principal svc = Principal.of("gw-svc", "t-live");
                InteractionReceipt r1 = dtrB.completeExternal(svc, t4.turnId(), intId, "cb-live-1", ExternalJobResult.ok("LIVE-HIDDEN"));
                InteractionReceipt r2 = dtrB.completeExternal(svc, t4.turnId(), intId, "cb-live-1", ExternalJobResult.ok("LIVE-HIDDEN"));
                assertEquals(r1.requestId(), r2.requestId());
                assertEquals(r1.interactionId(), r2.interactionId());
                assertTrue(dtrB.processNextTurnOnce());

                var callbackResults = clusterB.sessionStore().getActiveBranch(sessionId).stream()
                        .filter(SessionEntry.MessageEntry.class::isInstance)
                        .map(SessionEntry.MessageEntry.class::cast)
                        .map(SessionEntry.MessageEntry::message)
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .flatMap(m -> m.toolResults().stream())
                        .filter(result -> "c4".equals(result.toolCallId()))
                        .toList();
                assertEquals(1, callbackResults.size());
                assertFalse(callbackResults.get(0).toString().contains("LIVE-HIDDEN"));
                assertTrue(callbackResults.get(0).toString().contains(InteractionErrorCodes.DISCLOSURE_DENIED));
            }
        } finally {
            mockGateway.stop(0);
        }
    }
}
