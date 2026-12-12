package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.ClaimedTurn;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ReconciliationAuditEntry;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnReconciliationPolicy;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end two-pod H2 JDBC integration tests for RFC-028 Step 2 ({@link DurableTurnRuntime},
 * {@link JdbcTurnStore}, {@link JdbcToolExecutionJournal}, {@link JdbcApprovalStore},
 * {@link JdbcSessionLeaseManager}, {@link JdbcSessionStore}, and {@link JdbcRunControlPlane})
 * verified across PostgreSQL and MySQL H2 dialect modes.
 */
class JdbcDurableTurnRuntimeIntegrationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final Principal USER = Principal.of("alice", "tenant-1");
    private static final Principal OPS = Principal.of("ops-1", "tenant-1");

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void twoPodH2CrashTakeoverMemoizesCommittedToolAndFencesStalePod(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_rt_takeover");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T12:00:00Z"));

        try (JdbcCluster clusterA = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(true).clock(clock).build();
             JdbcCluster clusterB = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(false).clock(clock).build()) {

            AtomicInteger tool1Execs = new AtomicInteger();
            AtomicInteger tool2Execs = new AtomicInteger();
            AtomicInteger llmStep = new AtomicInteger();

            LlmProvider provider = (req, sig, onEvent) -> {
                if (llmStep.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(
                                            new ContentBlock.ToolCallBlock("c1", "step_one_write", "{}"),
                                            new ContentBlock.ToolCallBlock("c2", "step_two_read", "{}")
                                    ),
                                    StopReason.TOOL_USE, new TokenUsage(30, 15, 0, 0), Map.of()),
                            StopReason.TOOL_USE, new TokenUsage(30, 15, 0, 0), MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("two-pod-complete"),
                        StopReason.END_TURN, new TokenUsage(20, 10, 0, 0), MODEL.id());
            };

            AgentTool tool1 = new AgentTool() {
                @Override public ToolSpec spec() { return new ToolSpec("step_one_write", "w1", emptySchema()); }
                @Override public boolean readOnly() { return false; }
                @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                    tool1Execs.incrementAndGet();
                    return ToolResult.okWithState("tool1-ok", "orders", Map.of("orderId", "ORD-42"));
                }
            };
            AgentTool tool2 = new AgentTool() {
                @Override public ToolSpec spec() { return new ToolSpec("step_two_read", "r2", emptySchema()); }
                @Override public boolean readOnly() { return true; }
                @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                    tool2Execs.incrementAndGet();
                    Object ord = ctx.state("orders").get("orderId");
                    return ToolResult.ok("saw:" + ord);
                }
            };

            // Simulate Pod A hard crash: Pod A claims turn, appends INITIAL_USER + AssistantMessage + commits tool1
            // atomically via JdbcToolExecutionJournal.recordFinishedAtomic, then dies WITHOUT releasing its lease!
            try (AgentRuntime rtA = buildRuntime("pod-a", clusterA, provider, List.of(tool1, tool2), PermissionPolicy.allowAll());
                 AgentRuntime rtB = buildRuntime("pod-b", clusterB, provider, List.of(tool1, tool2), PermissionPolicy.allowAll());
                 DurableTurnRuntime podA = DurableTurnRuntime.builder(rtA).autoStart(false).clock(clock).build();
                 DurableTurnRuntime podB = DurableTurnRuntime.builder(rtB).autoStart(false).clock(clock)
                         .baseRetryBackoff(Duration.ZERO).build()) {

                TurnRecord submitted = podA.submit(USER, TurnSubmission.text("sess-2pod", "process order"));
                ClaimedTurn podAClaim = clusterA.turnStore()
                        .claimNextRunnable("pod-a", Duration.ofSeconds(10), clock.instant()).orElseThrow();
                String asstId = "asst-pod-a-1";
                clusterA.sessionStore().create(SessionHeader.builder("sess-2pod")
                        .tenantId(USER.tenantId()).principalId(USER.id()).build());
                clusterA.sessionStore().appendToLeafFenced("sess-2pod", podAClaim.ownership().leaseFencingToken(),
                        p -> new SessionEntry.MessageEntry("u-1", p, clock.instant(),
                                Message.UserMessage.of("process order", Map.of(
                                        "openhusky.durable.turnId", submitted.turnId(),
                                        "openhusky.durable.kind", "INITIAL_USER"))));
                clusterA.sessionStore().appendToLeafFenced("sess-2pod", podAClaim.ownership().leaseFencingToken(),
                        p -> new SessionEntry.MessageEntry(asstId, p, clock.instant(),
                                new Message.AssistantMessage(
                                        List.of(
                                                new ContentBlock.ToolCallBlock("c1", "step_one_write", "{}"),
                                                new ContentBlock.ToolCallBlock("c2", "step_two_read", "{}")
                                        ), StopReason.TOOL_USE, new TokenUsage(30, 15, 0, 0),
                                        Map.of("openhusky.durable.turnId", submitted.turnId(),
                                                "openhusky.durable.kind", "ASSISTANT", "openhusky.durable.step", 1))));
                llmStep.set(1);

                // Pod A executes tool 1 and commits atomically via JdbcToolExecutionJournal
                ToolResult t1Res = tool1.execute(null, Map.of());
                ToolInvocationId inv1 = new ToolInvocationId(submitted.turnId(), asstId, "c1");
                clusterA.toolExecutionJournal().recordFinishedAtomic(
                        "sess-2pod", podAClaim.ownership(), inv1, 1, "step_one_write", null, "{}",
                        ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                        JournalEntryStatus.COMPLETED, JournalResultPayload.fromToolResult(t1Res, null),
                        null, clock.instant());
                ContinuationCheckpoint midCp = podAClaim.turn().checkpoint().toBuilder()
                        .phase(ContinuationPhase.TOOL_BATCH_PENDING)
                        .stepInTurn(1).totalSteps(1).activeStepInProgress(true)
                        .lastCommittedEntryId(asstId).activeAssistantEntryId(asstId).build();
                clusterA.turnStore().updateCheckpoint(submitted.turnId(), podAClaim.ownership(), midCp, clock.instant());

                // Pod A freezes/dies -> lease TTL expires -> Pod B reclaims stale running turn!
                clock.advance(Duration.ofSeconds(15));
                List<TurnRecord> reclaimed = podB.reclaimStaleOnce();
                assertEquals(1, reclaimed.size());
                assertEquals(1, reclaimed.get(0).recoveryAttempts());

                // Stale Pod A late write MUST be fenced immediately!
                assertThrows(StaleTurnOwnershipException.class, () ->
                        clusterA.turnStore().updateCheckpoint(submitted.turnId(), podAClaim.ownership(), midCp, clock.instant()));

                // Pod B claims and completes: MUST memoize tool1 (execs == 1), run tool2 seeing ORD-42, finish!
                assertTrue(podB.processNextTurnOnce());
                TurnRecord done = podB.getTurn(USER, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.COMPLETED, done.status());
                assertEquals("two-pod-complete", done.finalOutputText());
                assertEquals(1, tool1Execs.get(), "Pod B MUST memoize tool 1 from JdbcToolExecutionJournal without re-execution");
                assertEquals(1, tool2Execs.get(), "Pod B MUST execute remaining tool 2 seeing committed state");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void twoPodH2ApprovedDispatchCrashAndPrivilegedReconciliationWithStateProvenance(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_rt_p03_h2");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T12:00:00Z"));

        try (JdbcCluster clusterA = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(true).clock(clock).build();
             JdbcCluster clusterB = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(false).clock(clock).build()) {

            AtomicInteger llmStep = new AtomicInteger();
            AtomicInteger chargeExecs = new AtomicInteger();
            AtomicBoolean crashOnPodA = new AtomicBoolean(true);

            LlmProvider provider = (req, sig, onEvent) -> {
                if (llmStep.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("pay-1", "charge_invoice", "{\"amt\":500}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("invoice-settled"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };

            AgentTool chargeTool = new AgentTool() {
                @Override public ToolSpec spec() { return new ToolSpec("charge_invoice", "charge", emptySchema()); }
                @Override public boolean readOnly() { return false; }
                @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                    chargeExecs.incrementAndGet();
                    if (crashOnPodA.compareAndSet(true, false)) {
                        throw new DurableInfrastructureException("Pod A lost DB connectivity after DISPATCHED");
                    }
                    return ToolResult.ok("charged");
                }
            };

            PermissionPolicy policy = PermissionPolicy.failClosed().requireApproval("charge_invoice").build();
            try (AgentRuntime rtA = buildRuntime("pod-a", clusterA, provider, List.of(chargeTool), policy);
                 AgentRuntime rtB = buildRuntime("pod-b", clusterB, provider, List.of(chargeTool), policy);
                 DurableTurnRuntime podA = DurableTurnRuntime.builder(rtA)
                         .autoStart(false).clock(clock).baseRetryBackoff(Duration.ZERO).build();
                 DurableTurnRuntime podB = DurableTurnRuntime.builder(rtB)
                         .autoStart(false).clock(clock).baseRetryBackoff(Duration.ZERO)
                         .reconciliationPolicy((op, t, u, r) -> OPS.id().equals(op.id()))
                         .build()) {

                TurnRecord submitted = podA.submit(USER, TurnSubmission.text("sess-h2-p03", "pay invoice"));
                assertTrue(podA.processNextTurnOnce()); // Suspends waiting for approval
                TurnRecord suspAppr = podA.getTurn(USER, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, suspAppr.status());
                String approvalId = suspAppr.checkpoint().activeApprovalId();

                // Approve on Pod B
                podB.resumeApproval(USER, submitted.turnId(), approvalId, ApprovalDecision.approveOnce());

                // Pod A claims APPROVAL_DECISION_READY -> writes DISPATCHED -> crashes inside tool!
                assertTrue(podA.processNextTurnOnce());
                assertEquals(1, chargeExecs.get());

                // Pod B takes over -> inspects JdbcToolExecutionJournal -> suspends SUSPENDED_UNKNOWN_EFFECT (NEVER re-executes!)
                assertTrue(podB.processNextTurnOnce());
                assertEquals(1, chargeExecs.get());
                TurnRecord suspUnk = podB.getTurn(USER, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspUnk.status());

                UnknownEffectInfo uei = podB.listUnknownEffects(USER, submitted.turnId()).get(0);
                JournalResultPayload supplied = new JournalResultPayload(
                        1, List.of(new ContentBlock.TextBlock("settled_tx_777")), false,
                        "payments", Map.of("txRef", "777"), Map.of(), null, null);
                ReconciliationOutcome recon = podB.reconcileUnknownEffect(
                        OPS, submitted.turnId(), uei.invocationId(),
                        ReconciliationResolution.supplyResult(supplied, "Confirmed settled_tx_777"));
                assertTrue(recon.turnResumed());

                // Verify immutable JDBC audit row
                List<ReconciliationAuditEntry> audits = clusterB.toolExecutionJournal().listAuditByTurn(submitted.turnId());
                assertEquals(1, audits.size());
                assertEquals(OPS.id(), audits.get(0).operatorPrincipalId());

                // Pod B completes turn and flushes StatePatchEntry atomically with provenance!
                assertTrue(podB.processNextTurnOnce());
                TurnRecord done = podB.getTurn(USER, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.COMPLETED, done.status());
                assertEquals("invoice-settled", done.finalOutputText());
                assertEquals(1, chargeExecs.get());

                SessionEntry.StatePatchEntry patch = clusterB.sessionStore().getActiveBranch("sess-h2-p03").stream()
                        .filter(SessionEntry.StatePatchEntry.class::isInstance)
                        .map(SessionEntry.StatePatchEntry.class::cast)
                        .findFirst().orElseThrow();
                assertEquals("777", patch.patch().get("txRef"));
                assertEquals(submitted.turnId(), patch.turnId());
                assertEquals(uei.invocationId().canonicalKey(), patch.invocationId());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void twoPodH2MixedModeGuardAndCooperativeShutdownYieldTakeover(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_rt_yield_h2");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T12:00:00Z"));

        try (JdbcCluster clusterA = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(true).clock(clock).build();
             JdbcCluster clusterB = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(false).clock(clock).build()) {

            CountDownLatch inStep1Tool = new CountDownLatch(1);
            CountDownLatch releaseStep1Tool = new CountDownLatch(1);
            AtomicInteger llmStep = new AtomicInteger();

            LlmProvider provider = (req, sig, onEvent) -> {
                if (llmStep.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("c1", "work_step", "{}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("yield-takeover-ok"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };

            AgentTool workStep = new AgentTool() {
                @Override public ToolSpec spec() { return new ToolSpec("work_step", "work", emptySchema()); }
                @Override public boolean readOnly() { return true; }
                @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                    inStep1Tool.countDown();
                    try {
                        releaseStep1Tool.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.ok("work-done");
                }
            };

            List<AgentEvent> podBEvents = new CopyOnWriteArrayList<>();
            try (AgentRuntime rtA = buildRuntime("pod-a", clusterA, provider, List.of(workStep), PermissionPolicy.allowAll());
                 AgentRuntime rtB = buildRuntime("pod-b", clusterB, provider, List.of(workStep), PermissionPolicy.allowAll());
                 DurableTurnRuntime podA = DurableTurnRuntime.builder(rtA)
                         .pollInterval(Duration.ofMillis(15)).clock(clock).build();
                 DurableTurnRuntime podB = DurableTurnRuntime.builder(rtB)
                         .autoStart(false).clock(clock).eventListener(podBEvents::add).build()) {

                TurnRecord submitted = podA.submit(USER, TurnSubmission.text("sess-h2-yield", "start"));
                assertTrue(inStep1Tool.await(5, TimeUnit.SECONDS));

                // Cross-pod inline mutation on Pod B MUST fail with DurableSessionConflictException!
                AgentSession inlineOnB = rtB.openSession("sess-h2-yield", USER);
                assertThrows(DurableSessionConflictException.class, () -> inlineOnB.prompt("inline hijack"));
                assertThrows(DurableSessionConflictException.class, () -> inlineOnB.setModel(MODEL));

                // Cooperatively shut down Pod A -> yields cleanly back to QUEUED -> Pod B resumes and completes!
                Thread shutdownThread = new Thread(() -> assertTrue(podA.shutdownGracefully(Duration.ofSeconds(5))));
                shutdownThread.start();
                Thread.sleep(30);
                releaseStep1Tool.countDown();
                shutdownThread.join(5_000);

                TurnRecord afterYield = podB.getTurn(USER, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.QUEUED, afterYield.status());
                assertEquals(1, afterYield.yieldCount());

                assertTrue(podB.processNextTurnOnce());
                TurnRecord done = podB.getTurn(USER, submitted.turnId()).orElseThrow();
                assertEquals(TurnStatus.COMPLETED, done.status());
                assertEquals(RunTerminationReason.COMPLETED, done.terminationReason());
                assertEquals("yield-takeover-ok", done.finalOutputText());
                assertTrue(podBEvents.stream().anyMatch(AgentEvent.TurnRecovered.class::isInstance));
            }
        }
    }

    private static AgentRuntime buildRuntime(String instanceId,
                                             JdbcCluster cluster,
                                             LlmProvider provider,
                                             List<AgentTool> tools,
                                             PermissionPolicy policy) {
        return AgentRuntime.builder()
                .instanceId(instanceId)
                .provider(provider)
                .model(MODEL)
                .tools(tools)
                .permissionPolicy(policy)
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(cluster.sessionStore())
                .leaseManager(cluster.leaseManager())
                .controlPlane(cluster.controlPlane())
                .turnStore(cluster.turnStore())
                .toolExecutionJournal(cluster.toolExecutionJournal())
                .approvalStore(cluster.approvalStore())
                .build();
    }

    private static ObjectNode emptySchema() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "object");
        node.putObject("properties");
        return node;
    }
}
