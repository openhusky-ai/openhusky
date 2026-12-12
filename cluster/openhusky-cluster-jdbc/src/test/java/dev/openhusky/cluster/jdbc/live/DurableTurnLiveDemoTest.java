package dev.openhusky.cluster.jdbc.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.OpenAiChatCompletionsProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.JdbcClusterSchema;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ReconciliationDeniedException;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnIdempotencyConflictException;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.PendingApprovalConflictException;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end live acceptance demo for RFC-028 Durable Turn Runtime against a real LiteLLM
 * gateway ({@code LITELLM_BASE_URL} + {@code LITELLM_API_KEY}) backed by H2 PostgreSQL-mode JDBC:
 * <ol>
 *   <li>Multi-step real-model Durable Turn + step-unique 69-char {@code ohv1:<sha256>} idempotency keys
 *       + atomic {@code StatePatchEntry} provenance &amp; null-key deletion + logical single-stream AG-UI</li>
 *   <li>Two-pod mid-turn crash takeover: memoizing completed read tool without re-execution +
 *       fail-closed mutating tool crash -> {@code SUSPENDED_UNKNOWN_EFFECT} -> non-operator 403 denial
 *       -> privileged operator reconciliation with {@code stateDelta} flush + single logical AG-UI stream</li>
 *   <li>Cross-pod durable HITL {@code ApprovalMode.SUSPEND} -> inline mixed-mode guard rejection ->
 *       idempotent &amp; conflicting approval acceptance -> Pod B completion</li>
 *   <li>Strict per-session FIFO queueing + idempotency dedup &amp; 409 conflict + started turn
 *       {@code CANCEL_CLEANUP_PENDING} leaving clean session history for next real-model turn</li>
 *   <li>Ecosystem synergy: {@code ScheduleDispatcher} backed by {@code DurableTurnRuntime} submitting
 *       idempotent scheduled durable turns</li>
 * </ol>
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DurableTurnLiveDemoTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final String DEFAULT_MODEL = "deepseek-v4-1-flash-1017";

    private record LiveEnv(LlmClient client, ModelSpec model) {}

    private static LiveEnv requireLiveEnv() {
        String baseUrl = System.getenv("LITELLM_BASE_URL");
        String apiKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(baseUrl != null && !baseUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "LITELLM_API_KEY not set");
        String modelId = System.getenv("LITELLM_MODEL");
        if (modelId == null || modelId.isBlank()) {
            modelId = DEFAULT_MODEL;
        }
        ModelSpec model = new ModelSpec(
                modelId,
                "litellm",
                ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000,
                16_384,
                new ModelSpec.Capabilities(true, false, false, true),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0)
        );
        OpenAiChatCompletionsProvider provider = Providers.litellm(baseUrl, apiKey);
        LlmClient client = LlmClient.of(provider)
                .withInterceptor(RetryInterceptor.builder()
                        .maxRetries(3)
                        .initialBackoff(Duration.ofMillis(400))
                        .build());
        return new LiveEnv(client, model);
    }

    private static ObjectNode schema(String json) {
        try {
            return (ObjectNode) MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JdbcDataSource newPostgresModeH2(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:durable_live_" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static JdbcCluster newCluster(JdbcDataSource ds) {
        JdbcClusterSchema.initAll(ds, JdbcDialect.POSTGRESQL, JdbcDialect.DEFAULT_TABLE_PREFIX);
        return JdbcCluster.builder(ds)
                .dialect(JdbcDialect.POSTGRESQL)
                .schemaAutoInit(true)
                .build();
    }

    private static TurnRecord awaitStatus(DurableTurnRuntime runtime,
                                          Principal principal,
                                          String turnId,
                                          Set<TurnStatus> targets,
                                          Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            TurnRecord rec = runtime.getTurn(principal, turnId).orElseThrow();
            if (targets.contains(rec.status())) {
                return rec;
            }
            Thread.sleep(100L);
        }
        TurnRecord last = runtime.getTurn(principal, turnId).orElseThrow();
        fail("Timed out waiting for turn '" + turnId + "' to reach " + targets
                + "; last status=" + last.status() + ", phase=" + last.checkpoint().phase()
                + ", error=" + last.errorCode() + "/" + last.errorMessage());
        return last;
    }

    @Test
    @Order(1)
    void scenario1_multiStepRealModelDurableTurnWithProvenanceAndLogicalAgUiStream() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newPostgresModeH2("s1");
        Principal user = Principal.of("user-alice", "tenant-live");

        List<String> observedKeys = new CopyOnWriteArrayList<>();

        AgentTool lookupOrder = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("lookup_order", "Look up an e-commerce order by order_id.",
                        schema("{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"}},\"required\":[\"order_id\"]}"));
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
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                observedKeys.add(ctx.idempotencyKey());
                assertNotNull(ctx.assistantMessageEntryId(), "assistantMessageEntryId must be populated");
                assertTrue(ctx.idempotencyKey().startsWith("ohv1:") && ctx.idempotencyKey().length() == 69,
                        "Expected 69-char ohv1:<sha256> key, got: " + ctx.idempotencyKey());
                return ToolResult.ok("{\"order_id\":\"ORD-9001\",\"subtotal\":200,\"currency\":\"USD\"}");
            }
        };

        AgentTool applyCoupon = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("apply_coupon", "Apply a coupon code to an order and update cart state.",
                        schema("{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"},\"coupon\":{\"type\":\"string\"}},\"required\":[\"order_id\",\"coupon\"]}"));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolRecoveryPolicy recoveryPolicy() {
                return ToolRecoveryPolicy.AUTO_RETRY;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                observedKeys.add(ctx.idempotencyKey());
                assertTrue(ctx.idempotencyKey().startsWith("ohv1:") && ctx.idempotencyKey().length() == 69);
                Map<String, Object> delta = new LinkedHashMap<>();
                delta.put("discountApplied", "SAVE20");
                delta.put("finalTotal", 180);
                delta.put("pendingReview", null); // verify null-deletion preserved across atomic commit
                return ToolResult.okWithState("Coupon SAVE20 applied. Final total is 180 USD.", "order", delta);
            }
        };

        try (JdbcCluster cluster = newCluster(ds)) {
            JdbcEventStreamLog streamLog = JdbcEventStreamLog.builder(ds)
                    .dialect(JdbcDialect.POSTGRESQL)
                    .schemaAutoInit(true)
                    .build();

            String sessionId = "live-s1-" + UUID.randomUUID();
            cluster.sessionStore().create(SessionHeader.builder(sessionId)
                    .tenantId(user.tenantId())
                    .principalId(user.id())
                    .build());
            cluster.sessionStore().appendToLeaf(sessionId, parentId -> new SessionEntry.StatePatchEntry(
                    UUID.randomUUID().toString(), parentId, Instant.now(),
                    "order", Map.of("pendingReview", true)));

            try (AgentRuntime agentRuntime = AgentRuntime.builder()
                    .llmClient(env.client())
                    .model(env.model())
                    .temperature(0.0)
                    .systemPrompt("You are an order assistant. Always call lookup_order first, then apply_coupon, then briefly summarize the final total.")
                    .sessionStore(cluster.sessionStore())
                    .leaseManager(cluster.leaseManager())
                    .controlPlane(cluster.controlPlane())
                    .turnStore(cluster.turnStore())
                    .toolExecutionJournal(cluster.toolExecutionJournal())
                    .approvalStore(cluster.approvalStore())
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .tool(lookupOrder)
                    .tool(applyCoupon)
                    .build();
                 DurableTurnRuntime durable = DurableTurnRuntime.builder(agentRuntime)
                         .instanceId("live-pod-1")
                         .pollInterval(Duration.ofMillis(50))
                         .autoStart(false)
                         .build();
                 DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.attach(durable, streamLog)) {

                durable.start();
                TurnRecord submitted = durable.submit(user, TurnSubmission.builder(
                        sessionId,
                        "Look up order ORD-9001 and then apply coupon SAVE20 to it. Report the final total clearly."
                ).idempotencyKey("s1-order-9001").build());

                TurnRecord done = durable.awaitCompletion(user, submitted.turnId(), Duration.ofSeconds(60));
                assertEquals(TurnStatus.COMPLETED, done.status(),
                        "Expected COMPLETED, error=" + done.errorCode() + "/" + done.errorMessage());
                assertNotNull(done.finalOutputText());
                assertTrue(done.finalOutputText().contains("180"),
                        "Expected final answer to mention 180, got: " + done.finalOutputText());
                assertTrue(observedKeys.size() >= 2, "Expected both tools called, got: " + observedKeys.size());
                assertEquals(observedKeys.size(), observedKeys.stream().distinct().count(),
                        "Every tool invocation must have a distinct step-unique idempotencyKey");

                SessionHead head = cluster.sessionStore().loadHead(sessionId).orElseThrow();
                Map<String, Object> orderState = head.snapshot().state().get("order");
                assertNotNull(orderState);
                assertEquals("SAVE20", orderState.get("discountApplied"));
                assertEquals(180, ((Number) orderState.get("finalTotal")).intValue());
                assertFalse(orderState.containsKey("pendingReview"), "Null-valued stateDelta must delete pendingReview");

                List<SessionEntry> branch = cluster.sessionStore().getBranch(sessionId, head.activeLeafId());
                boolean foundProvenancePatch = branch.stream()
                        .filter(SessionEntry.StatePatchEntry.class::isInstance)
                        .map(SessionEntry.StatePatchEntry.class::cast)
                        .anyMatch(p -> submitted.turnId().equals(p.turnId()) && p.invocationId() != null);
                assertTrue(foundProvenancePatch, "StatePatchEntry must carry turnId & invocationId provenance");

                List<EventStreamLog.SequencedEvent> events = streamLog.readAfter(submitted.turnId(), 0L, 500);
                long runStartedCount = events.stream().filter(e -> e.event() instanceof AgUiEvent.RunStarted).count();
                long runFinishedCount = events.stream().filter(e -> e.event() instanceof AgUiEvent.RunFinished).count();
                assertEquals(1L, runStartedCount, "Logical AG-UI stream must emit exactly one RUN_STARTED");
                assertEquals(1L, runFinishedCount, "Logical AG-UI stream must emit exactly one RUN_FINISHED");
                assertTrue(streamLog.isTerminal(submitted.turnId()), "Stream must be terminal after COMPLETED");
                System.out.println("[LIVE-S1 PASS] turnId=" + submitted.turnId()
                        + " steps=" + done.checkpoint().totalSteps()
                        + " aguiEvents=" + events.size()
                        + " output=" + done.finalOutputText().replace("\n", " "));
            }
        }
    }

    @Test
    @Order(2)
    void scenario2_twoPodCrashTakeoverFailClosedUnknownEffectAndPrivilegedReconciliation() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newPostgresModeH2("s2");
        Principal user = Principal.of("user-bob", "tenant-live");
        Principal operator = Principal.of("ops-admin", "tenant-live");

        AtomicInteger quoteCalls = new AtomicInteger(0);
        AtomicInteger chargeCalls = new AtomicInteger(0);
        AtomicBoolean simulateCrashOnCharge = new AtomicBoolean(true);

        AgentTool fetchQuote = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("fetch_quote", "Fetch immutable shipping quote for a shipment.",
                        schema("{\"type\":\"object\",\"properties\":{\"shipment_id\":{\"type\":\"string\"}},\"required\":[\"shipment_id\"]}"));
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                quoteCalls.incrementAndGet();
                return ToolResult.ok("{\"shipment_id\":\"SHP-77\",\"price_usd\":45}");
            }
        };

        // Non-readOnly -> fail-closed default ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION!
        AgentTool chargeCard = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("charge_card", "Irreversibly charge customer card for a shipment.",
                        schema("{\"type\":\"object\",\"properties\":{\"shipment_id\":{\"type\":\"string\"},\"amount_usd\":{\"type\":\"integer\"}},\"required\":[\"shipment_id\",\"amount_usd\"]}"));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                chargeCalls.incrementAndGet();
                if (simulateCrashOnCharge.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Simulated Pod A OOM/DB drop mid-charge_card");
                }
                return ToolResult.ok("{\"charged\":true,\"receipt\":\"RCP-LIVE\"}");
            }
        };

        try (JdbcCluster cluster = newCluster(ds)) {
            JdbcEventStreamLog streamLog = JdbcEventStreamLog.builder(ds)
                    .dialect(JdbcDialect.POSTGRESQL)
                    .schemaAutoInit(true)
                    .build();

            String sessionId = "live-s2-" + UUID.randomUUID();

            try (AgentRuntime runtimeA = AgentRuntime.builder()
                    .instanceId("pod-a")
                    .llmClient(env.client())
                    .model(env.model())
                    .temperature(0.0)
                    .systemPrompt("You are a shipping payment assistant. First call fetch_quote for the shipment, then call charge_card for the exact quoted price, then confirm payment with the receipt ID.")
                    .sessionStore(cluster.sessionStore())
                    .leaseManager(cluster.leaseManager())
                    .controlPlane(cluster.controlPlane())
                    .turnStore(cluster.turnStore())
                    .toolExecutionJournal(cluster.toolExecutionJournal())
                    .approvalStore(cluster.approvalStore())
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .tool(fetchQuote)
                    .tool(chargeCard)
                    .build();
                 DurableTurnRuntime podA = DurableTurnRuntime.builder(runtimeA)
                         .instanceId("pod-a")
                         .leaseTtl(Duration.ofSeconds(10))
                         .baseRetryBackoff(Duration.ofMillis(100))
                         .maxRetryBackoff(Duration.ofMillis(200))
                         .autoStart(false)
                         .build();
                 DurableAgUiStreamBridge bridgeA = DurableAgUiStreamBridge.attach(podA, streamLog)) {

                TurnRecord submitted = podA.submit(user, TurnSubmission.builder(
                        sessionId,
                        "Fetch the quote for shipment SHP-77 and then charge the card for that quoted amount."
                ).build());

                assertTrue(podA.processNextTurnOnce(), "Pod A should claim and process attempt 1");
                assertEquals(1, quoteCalls.get(), "fetch_quote should have executed once on Pod A");
                assertEquals(1, chargeCalls.get(), "charge_card was dispatched once on Pod A before crash");

                TurnRecord afterCrash = podA.getTurn(user, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.QUEUED, afterCrash.status(),
                        "After transient infra crash, turn should be QUEUED for takeover");
                assertFalse(streamLog.isTerminal(submitted.turnId()),
                        "AG-UI logical stream MUST stay non-terminal across Pod A crash!");

                Thread.sleep(250L);

                try (AgentRuntime runtimeB = AgentRuntime.builder()
                        .instanceId("pod-b")
                        .llmClient(env.client())
                        .model(env.model())
                        .temperature(0.0)
                        .systemPrompt("You are a shipping payment assistant. First call fetch_quote for the shipment, then call charge_card for the exact quoted price, then confirm payment with the receipt ID.")
                        .sessionStore(cluster.sessionStore())
                        .leaseManager(cluster.leaseManager())
                        .controlPlane(cluster.controlPlane())
                        .turnStore(cluster.turnStore())
                        .toolExecutionJournal(cluster.toolExecutionJournal())
                        .approvalStore(cluster.approvalStore())
                        .permissionPolicy(PermissionPolicy.allowAll())
                        .tool(fetchQuote)
                        .tool(chargeCard)
                        .build();
                     DurableTurnRuntime podB = DurableTurnRuntime.builder(runtimeB)
                             .instanceId("pod-b")
                             .pollInterval(Duration.ofMillis(50))
                             .reconciliationPolicy((op, turn, info, res) -> "ops-admin".equals(op.id()))
                             .autoStart(false)
                             .build();
                     DurableAgUiStreamBridge bridgeB = DurableAgUiStreamBridge.attach(podB, streamLog)) {

                    assertTrue(podB.processNextTurnOnce(), "Pod B should claim attempt 2");
                    TurnRecord suspended = podB.getTurn(user, submitted.turnId()).orElseThrow();
                    assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspended.status(),
                            "Dispatched mutating tool MUST fail-closed into SUSPENDED_UNKNOWN_EFFECT");
                    assertEquals(1, quoteCalls.get(), "Completed fetch_quote MUST NOT be re-executed on Pod B!");
                    assertEquals(1, chargeCalls.get(), "Uncertain charge_card MUST NOT be double-charged on Pod B!");
                    assertFalse(streamLog.isTerminal(submitted.turnId()),
                            "AG-UI logical stream MUST stay non-terminal while SUSPENDED_UNKNOWN_EFFECT!");

                    List<UnknownEffectInfo> unknowns = podB.listUnknownEffects(operator, submitted.turnId());
                    assertEquals(1, unknowns.size());
                    UnknownEffectInfo unknown = unknowns.get(0);
                    assertEquals("charge_card", unknown.toolName());

                    ReconciliationResolution supplyRes = ReconciliationResolution.supplyResult(
                            JournalResultPayload.fromToolResult(
                                    ToolResult.okWithState(
                                            "{\"charged\":true,\"receipt\":\"RCP-VERIFIED-STRIPE\"}",
                                            "payment",
                                            Map.of("paymentStatus", "CAPTURED")),
                                    null),
                            "Verified capture in Stripe dashboard");
                    assertThrows(ReconciliationDeniedException.class,
                            () -> podB.reconcileUnknownEffect(user, submitted.turnId(), unknown.invocationId(), supplyRes));

                    ReconciliationOutcome reconciled = podB.reconcileUnknownEffect(
                            operator, submitted.turnId(), unknown.invocationId(), supplyRes);
                    assertTrue(reconciled.turnResumed());
                    assertEquals(1, cluster.toolExecutionJournal().listAuditByTurn(submitted.turnId()).size());

                    podB.start();
                    TurnRecord completed = podB.awaitCompletion(user, submitted.turnId(), Duration.ofSeconds(60));
                    assertEquals(TurnStatus.COMPLETED, completed.status(),
                            "Expected COMPLETED after reconciliation, err=" + completed.errorMessage());
                    assertEquals(1, quoteCalls.get(), "fetch_quote must remain executed exactly once");
                    assertEquals(1, chargeCalls.get(), "charge_card must NEVER be double-charged");
                    assertTrue(completed.finalOutputText().contains("RCP-VERIFIED-STRIPE")
                                    || completed.finalOutputText().contains("45")
                                    || completed.finalOutputText().toLowerCase().contains("paid")
                                    || completed.finalOutputText().toLowerCase().contains("charged"),
                            "Expected confirmation referencing verified payment, got: " + completed.finalOutputText());

                    SessionHead head = cluster.sessionStore().loadHead(sessionId).orElseThrow();
                    assertEquals("CAPTURED", head.snapshot().state().get("payment").get("paymentStatus"));

                    List<EventStreamLog.SequencedEvent> events = streamLog.readAfter(submitted.turnId(), 0L, 500);
                    long runStartedCount = events.stream().filter(e -> e.event() instanceof AgUiEvent.RunStarted).count();
                    long runFinishedCount = events.stream().filter(e -> e.event() instanceof AgUiEvent.RunFinished).count();
                    assertEquals(1L, runStartedCount, "Single logical RUN_STARTED across multi-pod takeover");
                    assertEquals(1L, runFinishedCount, "Single logical RUN_FINISHED only on terminal COMPLETED");
                    assertTrue(streamLog.isTerminal(submitted.turnId()));
                    System.out.println("[LIVE-S2 PASS] quoteCalls=" + quoteCalls.get()
                            + " chargeCalls=" + chargeCalls.get()
                            + " generations=" + completed.executionGeneration()
                            + " output=" + completed.finalOutputText().replace("\n", " "));
                }
            }
        }
    }

    @Test
    @Order(3)
    void scenario3_crossPodDurableHitlApprovalMixedModeGuardAndIdempotency() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newPostgresModeH2("s3");
        Principal user = Principal.of("user-carol", "tenant-live");

        AtomicInteger refundCalls = new AtomicInteger(0);
        AgentTool refundOrder = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("refund_order", "Refund an order (requires human approval).",
                        schema("{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"}},\"required\":[\"order_id\"]}"));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                refundCalls.incrementAndGet();
                return ToolResult.ok("{\"refunded\":true,\"order_id\":\"" + args.get("order_id") + "\",\"ref\":\"RF-2026\"}");
            }
        };

        PermissionPolicy requireRefundApproval = PermissionPolicy.requireApprovalForWrites();

        try (JdbcCluster cluster = newCluster(ds)) {
            String sessionId = "live-s3-" + UUID.randomUUID();
            try (AgentRuntime rtA = AgentRuntime.builder()
                    .instanceId("hitl-pod-a")
                    .llmClient(env.client())
                    .model(env.model())
                    .temperature(0.0)
                    .systemPrompt("Always call refund_order when asked to refund an order, then report the refund reference.")
                    .sessionStore(cluster.sessionStore())
                    .leaseManager(cluster.leaseManager())
                    .controlPlane(cluster.controlPlane())
                    .turnStore(cluster.turnStore())
                    .toolExecutionJournal(cluster.toolExecutionJournal())
                    .approvalStore(cluster.approvalStore())
                    .permissionPolicy(requireRefundApproval)
                    .approvalMode(ApprovalMode.SUSPEND)
                    .tool(refundOrder)
                    .build();
                 AgentRuntime rtB = AgentRuntime.builder()
                         .instanceId("hitl-pod-b")
                         .llmClient(env.client())
                         .model(env.model())
                         .temperature(0.0)
                         .systemPrompt("Always call refund_order when asked to refund an order, then report the refund reference.")
                         .sessionStore(cluster.sessionStore())
                         .leaseManager(cluster.leaseManager())
                         .controlPlane(cluster.controlPlane())
                         .turnStore(cluster.turnStore())
                         .toolExecutionJournal(cluster.toolExecutionJournal())
                         .approvalStore(cluster.approvalStore())
                         .permissionPolicy(requireRefundApproval)
                         .approvalMode(ApprovalMode.SUSPEND)
                         .tool(refundOrder)
                         .build();
                 DurableTurnRuntime podA = DurableTurnRuntime.builder(rtA)
                         .instanceId("hitl-pod-a").pollInterval(Duration.ofMillis(50)).autoStart(true).build();
                 DurableTurnRuntime podB = DurableTurnRuntime.builder(rtB)
                         .instanceId("hitl-pod-b").pollInterval(Duration.ofMillis(50)).autoStart(false).build()) {

                TurnRecord submitted = podA.submit(user, TurnSubmission.builder(
                        sessionId, "Please refund order ORD-555 now."
                ).build());

                TurnRecord suspended = awaitStatus(podA, user, submitted.turnId(),
                        Set.of(TurnStatus.SUSPENDED_WAITING_APPROVAL), Duration.ofSeconds(45));
                assertNotNull(suspended.checkpoint().activeApprovalId());
                assertEquals(0, refundCalls.get(), "refund_order must NOT execute before approval");

                // Mixed-mode isolation guard: direct inline AgentSession.prompt() MUST be rejected!
                AgentSession inlineSession = rtB.openSession(sessionId, user);
                assertThrows(DurableSessionConflictException.class,
                        () -> inlineSession.prompt("Sneaky inline prompt"));

                podA.shutdownGracefully(Duration.ofSeconds(3));
                String approvalId = suspended.checkpoint().activeApprovalId();
                TurnRecord resumed1 = podB.resumeApproval(user, submitted.turnId(), approvalId, ApprovalDecision.approveOnce());
                assertEquals(TurnStatus.QUEUED, resumed1.status());

                TurnRecord resumed2 = podB.resumeApproval(user, submitted.turnId(), approvalId, ApprovalDecision.approveOnce());
                assertEquals(submitted.turnId(), resumed2.turnId());

                assertThrows(DurableSessionConflictException.class,
                        () -> podB.resumeApproval(user, submitted.turnId(), approvalId, ApprovalDecision.reject("changed mind")));

                podB.start();
                TurnRecord completed = podB.awaitCompletion(user, submitted.turnId(), Duration.ofSeconds(60));
                assertEquals(TurnStatus.COMPLETED, completed.status());
                assertEquals(1, refundCalls.get(), "refund_order must execute exactly once on Pod B");
                assertTrue(completed.finalOutputText().contains("RF-2026")
                                || completed.finalOutputText().contains("ORD-555"),
                        "Expected refund summary, got: " + completed.finalOutputText());
                System.out.println("[LIVE-S3 PASS] approvalId=" + approvalId
                        + " refundCalls=" + refundCalls.get()
                        + " output=" + completed.finalOutputText().replace("\n", " "));
            }
        }
    }

    @Test
    @Order(4)
    void scenario4_fifoOrderingIdempotencyConflictAndCancelCleanupUnblockingNextTurn() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newPostgresModeH2("s4");
        Principal user = Principal.of("user-dave", "tenant-live");

        AgentTool gatedTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("delete_archive", "Delete archive by id (requires approval).",
                        schema("{\"type\":\"object\",\"properties\":{\"archive_id\":{\"type\":\"string\"}},\"required\":[\"archive_id\"]}"));
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("deleted");
            }
        };

        try (JdbcCluster cluster = newCluster(ds);
             AgentRuntime rt = AgentRuntime.builder()
                     .llmClient(env.client())
                     .model(env.model())
                     .temperature(0.0)
                     .systemPrompt("Be very concise (1 short sentence). Only call delete_archive if explicitly asked to delete an archive.")
                     .sessionStore(cluster.sessionStore())
                     .leaseManager(cluster.leaseManager())
                     .controlPlane(cluster.controlPlane())
                     .turnStore(cluster.turnStore())
                     .toolExecutionJournal(cluster.toolExecutionJournal())
                     .approvalStore(cluster.approvalStore())
                     .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                     .approvalMode(ApprovalMode.SUSPEND)
                     .tool(gatedTool)
                     .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(rt)
                     .pollInterval(Duration.ofMillis(50))
                     .autoStart(false)
                     .build()) {

            String fifoSession = "live-s4-fifo-" + UUID.randomUUID();
            TurnRecord t1 = durable.submit(user, TurnSubmission.builder(
                    fifoSession, "Remember the secret codeword is HUSKY-42. Just reply OK."
            ).idempotencyKey("idem-1").build());
            TurnRecord t1Dup = durable.submit(user, TurnSubmission.builder(
                    fifoSession, "Remember the secret codeword is HUSKY-42. Just reply OK."
            ).idempotencyKey("idem-1").build());
            assertEquals(t1.turnId(), t1Dup.turnId(), "Same idempotencyKey + payload must deduplicate");

            assertThrows(TurnIdempotencyConflictException.class, () -> durable.submit(user, TurnSubmission.builder(
                    fifoSession, "Different payload under same key"
            ).idempotencyKey("idem-1").build()));

            TurnRecord t2 = durable.submit(user, TurnSubmission.builder(
                    fifoSession, "What is the exact secret codeword I just told you?"
            ).idempotencyKey("idem-2").build());
            assertEquals(1L, t1.seqNo());
            assertEquals(2L, t2.seqNo());

            durable.start();
            TurnRecord done1 = durable.awaitCompletion(user, t1.turnId(), Duration.ofSeconds(45));
            TurnRecord done2 = durable.awaitCompletion(user, t2.turnId(), Duration.ofSeconds(45));
            assertEquals(TurnStatus.COMPLETED, done1.status());
            assertEquals(TurnStatus.COMPLETED, done2.status());
            assertTrue(done2.finalOutputText().contains("HUSKY-42"),
                    "Turn 2 must run strictly after Turn 1 and recall HUSKY-42, got: " + done2.finalOutputText());

            String cancelSession = "live-s4-cancel-" + UUID.randomUUID();
            TurnRecord t3 = durable.submit(user, TurnSubmission.builder(
                    cancelSession, "Please call delete_archive for archive ARC-99."
            ).build());
            awaitStatus(durable, user, t3.turnId(),
                    Set.of(TurnStatus.SUSPENDED_WAITING_APPROVAL), Duration.ofSeconds(45));

            durable.cancelTurn(user, t3.turnId(), "User aborted deletion");
            TurnRecord cancelled = durable.awaitCompletion(user, t3.turnId(), Duration.ofSeconds(30));
            assertEquals(TurnStatus.CANCELLED, cancelled.status());

            TurnRecord t4 = durable.submit(user, TurnSubmission.builder(
                    cancelSession, "Never mind deleting anything. Just reply with the word CLEAN_OK."
            ).build());
            TurnRecord done4 = durable.awaitCompletion(user, t4.turnId(), Duration.ofSeconds(45));
            assertEquals(TurnStatus.COMPLETED, done4.status(),
                    "Turn 4 after CANCEL_CLEANUP_PENDING must succeed cleanly with real LLM, err=" + done4.errorMessage());
            assertTrue(done4.finalOutputText().contains("CLEAN_OK"),
                    "Expected CLEAN_OK, got: " + done4.finalOutputText());
            System.out.println("[LIVE-S4 PASS] fifoT2=" + done2.finalOutputText().replace("\n", " ")
                    + " postCancelT4=" + done4.finalOutputText().replace("\n", " "));
        }
    }

    @Test
    @Order(5)
    void scenario5_scheduleDispatcherDurableTurnSynergyWithRealModel() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newPostgresModeH2("s5");
        Principal user = Principal.of("user-eve", "tenant-live");

        try (JdbcCluster cluster = newCluster(ds);
             AgentRuntime rt = AgentRuntime.builder()
                     .llmClient(env.client())
                     .model(env.model())
                     .temperature(0.0)
                     .systemPrompt("Reply very concisely in one short phrase.")
                     .sessionStore(cluster.sessionStore())
                     .leaseManager(cluster.leaseManager())
                     .controlPlane(cluster.controlPlane())
                     .turnStore(cluster.turnStore())
                     .toolExecutionJournal(cluster.toolExecutionJournal())
                     .approvalStore(cluster.approvalStore())
                     .permissionPolicy(PermissionPolicy.allowAll())
                     .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(rt)
                     .pollInterval(Duration.ofMillis(50))
                     .autoStart(true)
                     .build();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(cluster.scheduleStore())
                     .durableTurnRuntime(durable)
                     .pollInterval(Duration.ofMillis(100))
                     .autoStart(false)
                     .build()) {

            String sessionId = "live-s5-sched-" + UUID.randomUUID();
            cluster.sessionStore().create(SessionHeader.builder(sessionId)
                    .tenantId(user.tenantId())
                    .principalId(user.id())
                    .build());

            ScheduleRecord sched = dispatcher.scheduleOnceDelay(
                    sessionId,
                    user,
                    Duration.ofSeconds(1),
                    "Patrol check triggered: reply with PATROL_DURABLE_OK.",
                    TimerCondition.none(),
                    ScheduleDeliveryMode.WAKEUP,
                    "live-patrol",
                    Map.of("env", "live-demo"));
            assertNotNull(sched);

            long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            TurnRecord completedTurn = null;
            while (System.nanoTime() < deadline) {
                dispatcher.pollOnceAndAwait();
                List<TurnRecord> turns = durable.listTurns(user, sessionId, 10);
                if (!turns.isEmpty() && turns.get(0).status().isTerminal()) {
                    completedTurn = turns.get(0);
                    break;
                }
                Thread.sleep(150L);
            }
            assertNotNull(completedTurn, "Expected ScheduleDispatcher to submit and complete a durable turn");
            assertEquals(TurnStatus.COMPLETED, completedTurn.status());
            assertTrue(completedTurn.idempotencyKey() != null && completedTurn.idempotencyKey().startsWith("sched:"),
                    "Expected sched:* idempotencyKey, got: " + completedTurn.idempotencyKey());
            assertTrue(completedTurn.finalOutputText().contains("PATROL_DURABLE_OK"),
                    "Expected PATROL_DURABLE_OK, got: " + completedTurn.finalOutputText());
            System.out.println("[LIVE-S5 PASS] schedId=" + sched.scheduleId()
                    + " turnId=" + completedTurn.turnId()
                    + " idemKey=" + completedTurn.idempotencyKey()
                    + " output=" + completedTurn.finalOutputText().replace("\n", " "));
        }
    }

    @Test
    @Order(6)
    void scenario6_agUiHttpSseTurnsEndpointReplayAndCrossTenant403WithRealModel() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newPostgresModeH2("s6");

        try (JdbcCluster cluster = newCluster(ds)) {
            JdbcEventStreamLog streamLog = JdbcEventStreamLog.builder(ds)
                    .dialect(JdbcDialect.POSTGRESQL)
                    .schemaAutoInit(true)
                    .build();

            try (AgentRuntime rt = AgentRuntime.builder()
                    .llmClient(env.client())
                    .model(env.model())
                    .temperature(0.0)
                    .systemPrompt("Reply very concisely in one short phrase.")
                    .sessionStore(cluster.sessionStore())
                    .leaseManager(cluster.leaseManager())
                    .controlPlane(cluster.controlPlane())
                    .turnStore(cluster.turnStore())
                    .toolExecutionJournal(cluster.toolExecutionJournal())
                    .approvalStore(cluster.approvalStore())
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build();
                 DurableTurnRuntime durable = DurableTurnRuntime.builder(rt)
                         .instanceId("http-live-pod")
                         .pollInterval(Duration.ofMillis(50))
                         .autoStart(true)
                         .build();
                 AgUiRunner runner = AgUiRunner.builder(rt)
                         .eventStreamLog(streamLog)
                         .durableTurnRuntime(durable)
                         .build()) {

                AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                        .principalResolver(exchange -> {
                            String user = exchange.getRequestHeaders().getFirst("X-User");
                            String tenant = exchange.getRequestHeaders().getFirst("X-Tenant");
                            if (user == null || user.isBlank()) {
                                return null;
                            }
                            return Principal.of(user, tenant != null ? tenant : "tenant-live");
                        })
                        .heartbeatInterval(Duration.ZERO)
                        .build();

                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                ExecutorService httpExec = HuskyExecutors.newVirtualOrCachedExecutor("live-agui-turns-");
                server.setExecutor(httpExec);
                server.createContext("/agui", handler);
                server.start();
                String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/agui";
                HttpClient http = HttpClient.newHttpClient();
                String sessionId = "live-s6-" + UUID.randomUUID();

                try {
                    // 1. POST /turns (Accept: text/event-stream) -> submit + live stream real LiteLLM tokens!
                    HttpResponse<String> sseSubmit = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                            .header("Content-Type", "application/json")
                            .header("Accept", "text/event-stream")
                            .header("X-User", "alice")
                            .header("X-Tenant", "tenant-live")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"sessionId\":\"" + sessionId
                                    + "\",\"prompt\":\"Say hello and include the exact code HUSKY-SSE-99.\",\"idempotencyKey\":\"http-live-1\"}"))
                            .build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, sseSubmit.statusCode(), sseSubmit.body());
                    assertTrue(sseSubmit.body().contains("RUN_STARTED"));
                    assertTrue(sseSubmit.body().contains("RUN_FINISHED"));
                    StringBuilder streamedText = new StringBuilder();
                    for (String line : sseSubmit.body().split("\n")) {
                        if (line.startsWith("data:")) {
                            JsonNode ev = MAPPER.readTree(line.substring("data:".length()).trim());
                            if ("TEXT_MESSAGE_CONTENT".equals(ev.path("type").asText())) {
                                streamedText.append(ev.path("delta").asText());
                            }
                        }
                    }
                    assertTrue(streamedText.toString().contains("HUSKY-SSE-99"),
                            "Concatenated SSE TEXT_MESSAGE_CONTENT deltas should contain HUSKY-SSE-99, got: " + streamedText);

                    // 2. Duplicate POST /turns JSON -> 202 with sanitized TurnView (no raw checkpointJson/inputJson!)
                    HttpResponse<String> dedupJson = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json")
                            .header("X-User", "alice")
                            .header("X-Tenant", "tenant-live")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"sessionId\":\"" + sessionId
                                    + "\",\"prompt\":\"Say hello and include the exact code HUSKY-SSE-99.\",\"idempotencyKey\":\"http-live-1\"}"))
                            .build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(202, dedupJson.statusCode(), dedupJson.body());
                    JsonNode view = MAPPER.readTree(dedupJson.body());
                    String turnId = view.get("turnId").asText();
                    assertEquals("COMPLETED", view.get("status").asText());
                    assertEquals(view.get("finalOutputText").asText(), streamedText.toString(),
                            "Streamed SSE text must match persisted finalOutputText byte-for-byte!");
                    assertNull(view.get("inputJson"), "Sanitized TurnView must never expose raw inputJson");
                    assertNull(view.get("checkpointJson"), "Sanitized TurnView must never expose raw checkpointJson");

                    // 3. Last-Event-ID replay skips RUN_STARTED (event 1) and delivers remaining events cleanly
                    HttpResponse<String> replay = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + turnId + "/events"))
                            .header("X-User", "alice")
                            .header("X-Tenant", "tenant-live")
                            .header("Last-Event-ID", "1")
                            .GET()
                            .build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, replay.statusCode());
                    assertFalse(replay.body().contains("RUN_STARTED"));
                    assertTrue(replay.body().contains("RUN_FINISHED"));

                    // 4. Cross-tenant GET /turns/{turnId} -> HTTP 403 Forbidden
                    HttpResponse<String> crossTenant = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + turnId))
                            .header("X-User", "mallory")
                            .header("X-Tenant", "tenant-evil")
                            .GET()
                            .build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(403, crossTenant.statusCode(), "Cross-tenant turn read must return 403");

                    System.out.println("[LIVE-S6 PASS] turnId=" + turnId
                            + " sseBytes=" + sseSubmit.body().length()
                            + " crossTenantStatus=" + crossTenant.statusCode());
                } finally {
                    server.stop(0);
                    HuskyExecutors.close(httpExec);
                }
            }
        }
    }
}
