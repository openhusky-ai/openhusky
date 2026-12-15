package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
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
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnReconciliationPolicy;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentDefinition;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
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

    @Test
    void handoffSurvivesRestartAtSpecialistApproval() {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "handoff");
        var definition = AgentDefinition.builder("support").model(MODEL)
                .profile(AgentProfile.builder("sales").description("Sales").systemPrompt("Sales")
                        .handoffTarget("billing").build())
                .profile(AgentProfile.builder("billing").description("Billing").systemPrompt("Billing")
                        .tool(writeTool("refund")).build())
                .defaultProfileId("sales")
                .permissionPolicy(PermissionPolicy.failClosed().allow("transfer_to_billing").requireApproval("write").build())
                .build();
        var prompts = new CopyOnWriteArrayList<String>();
        LlmProvider provider = (request, signal, sink) -> {
            prompts.add(request.systemPrompt());
            String name = prompts.size() == 1 ? "transfer_to_billing" : "write";
            return new ChatResponse(new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("call-" + prompts.size(), name, "{}")),
                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        try (var cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             var runtime = AgentRuntime.builder(definition).provider(provider).approvalMode(ApprovalMode.SUSPEND)
                     .infrastructure(cluster.durableInfrastructure()).build();
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            worker.submit(USER, TurnSubmission.builder("s", "refund").turnId("t").build());
            assertTrue(worker.processNextTurnOnce());
            var pending = worker.getTurn(USER, "t").orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, pending.status());
            assertEquals("billing", pending.checkpoint().activeProfileId());
            assertEquals(1, pending.checkpoint().handoffCount());
            assertEquals(List.of("Sales", "Billing"), prompts);
            assertThrows(DurableSessionConflictException.class, () -> runtime.openSession("s", USER).prompt("inline"));
        }
        try (var cluster = JdbcCluster.builder(ds).build();
             var runtime = AgentRuntime.builder(definition).provider((request, signal, sink) -> {
                 prompts.add(request.systemPrompt());
                 return new ChatResponse(Message.AssistantMessage.text("refunded"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
             }).approvalMode(ApprovalMode.SUSPEND).infrastructure(cluster.durableInfrastructure()).build();
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            var checkpoint = worker.getTurn(USER, "t").orElseThrow().checkpoint();
            worker.resumeApproval(USER, "t", checkpoint.activeApprovalId(), ApprovalDecision.approveOnce());
            assertTrue(worker.processNextTurnOnce());
            var completed = worker.getTurn(USER, "t").orElseThrow();
            assertEquals(TurnStatus.COMPLETED, completed.status());
            assertEquals("refunded", completed.finalOutputText());
            assertEquals(List.of("Sales", "Billing", "Billing"), prompts);
            assertEquals(1, cluster.sessionStore().getAllEntries("s").stream()
                    .filter(SessionEntry.ProfileChangeEntry.class::isInstance).count());
            assertEquals(1, cluster.toolExecutionJournal().listByTurn("t").stream()
                    .filter(entry -> "write".equals(entry.toolName())).count());
        }
    }

    @Test
    void sharedQueueDoesNotRouteRunnableTurnsByAgentId() {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "shared_queue");
        try (var cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             var orders = businessAgent("orders", cluster);
             var invoices = businessAgent("invoices", cluster);
             var submitter = DurableTurnRuntime.builder(orders).autoStart(false).build();
             var worker = DurableTurnRuntime.builder(invoices).autoStart(false).build()) {
            cluster.sessionStore().create(SessionHeader.builder("s").agentId(orders.agentId())
                    .principalId(USER.id()).tenantId(USER.tenantId()).build());
            submitter.submit(USER, TurnSubmission.builder("s", "write").turnId("t").build());
            assertTrue(worker.processNextTurnOnce());
            var turn = cluster.turnStore().getTurn("t").orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, turn.status());
            worker.resumeApproval(USER, "t", turn.checkpoint().activeApprovalId(), ApprovalDecision.approveOnce());
            assertTrue(worker.processNextTurnOnce());
            assertEquals("orders", cluster.sessionStore().getHeader("s").orElseThrow().agentId());
            assertEquals(List.of(new ContentBlock.TextBlock("invoices")),
                    cluster.toolExecutionJournal().listByTurn("t").get(0).resultPayload().content());
        }
    }

    @Test
    void independentAgentsCanReuseSessionTurnAndRequestIdsInSeparateNamespaces() {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "namespaces");
        var request = TurnSubmission.builder("s", "write").turnId("t").idempotencyKey("same-request").build();
        try (var orders = JdbcCluster.builder(ds).tablePrefix("orders_").sessionTablePrefix("os_").schemaAutoInit(true).build();
             var orderAgent = businessAgent("orders", orders);
             var orderWorker = DurableTurnRuntime.builder(orderAgent).autoStart(false).build()) {
            orderWorker.submit(USER, request);
            try (var invoices = JdbcCluster.builder(ds).tablePrefix("invoices_").sessionTablePrefix("is_").schemaAutoInit(true).build();
                 var invoiceAgent = businessAgent("invoices", invoices);
                 var invoiceWorker = DurableTurnRuntime.builder(invoiceAgent).autoStart(false).build()) {
                assertFalse(invoiceWorker.processNextTurnOnce());
                assertTrue(invoices.turnStore().getTurn("t").isEmpty());
                invoiceWorker.submit(USER, request);
                assertTrue(invoiceWorker.processNextTurnOnce());
                assertEquals(TurnStatus.QUEUED, orders.turnStore().getTurn("t").orElseThrow().status());
                assertTrue(orders.sessionStore().getHeader("s").isEmpty());
                assertTrue(orderWorker.processNextTurnOnce());
                var approval = invoices.turnStore().getTurn("t").orElseThrow().checkpoint().activeApprovalId();
                invoiceWorker.resumeApproval(USER, "t", approval, ApprovalDecision.approveOnce());
                assertTrue(invoiceWorker.processNextTurnOnce());
                assertBusinessResult(invoices, "invoices");
                assertTrue(orders.approvalStore().listByTurn("t").isEmpty());
                assertTrue(orders.toolExecutionJournal().listByTurn("t").isEmpty());
            }
            var pending = orderWorker.getTurn(USER, "t").orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, pending.status());
            orderWorker.resumeApproval(USER, "t", pending.checkpoint().activeApprovalId(), ApprovalDecision.approveOnce());
            assertTrue(orderWorker.processNextTurnOnce());
            assertBusinessResult(orders, "orders");
        }
    }

    private static AgentRuntime businessAgent(String id, JdbcCluster cluster) {
        var definition = AgentDefinition.builder(id).model(MODEL).tool(writeTool(id))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write").build()).build();
        return AgentRuntime.builder(definition).provider(writeProvider()).approvalMode(ApprovalMode.SUSPEND)
                .infrastructure(cluster.durableInfrastructure()).build();
    }

    private static AgentTool writeTool(String result) {
        return new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("write", "write", emptySchema()); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok(result); }
        };
    }

    private static void assertBusinessResult(JdbcCluster cluster, String id) {
        assertEquals(id, cluster.sessionStore().getHeader("s").orElseThrow().agentId());
        assertEquals(TurnStatus.COMPLETED, cluster.turnStore().getTurn("t").orElseThrow().status());
        var approvals = cluster.approvalStore().listByTurn("t");
        assertEquals(1, approvals.size());
        var journal = cluster.toolExecutionJournal().listByTurn("t");
        assertEquals(1, journal.size());
        assertEquals(approvals.get(0).approvalId(), journal.get(0).approvalId());
        assertEquals(List.of(new ContentBlock.TextBlock(id)), journal.get(0).resultPayload().content());
    }

    @Test
    void failedRuntimeBuildLeavesClusterUsableAndAccessorsRejectClosedCluster() {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "failed_build");
        var cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
        try (cluster) {
            var infra = cluster.durableInfrastructure();
            var definition = AgentDefinition.builder("bad").model(MODEL)
                    .profile(AgentProfile.builder("unbound").description("Unbound")
                            .model(new ModelSpec("other", "vendor", ModelSpec.Protocol.OPENAI_RESPONSES,
                                    4096, 512, null, null)).build()).build();
            var builder = AgentRuntime.builder(definition).infrastructure(infra);
            assertTrue(assertThrows(IllegalStateException.class, builder::build).getMessage().contains("unbound"));
            assertSame(cluster.controlPlane(), infra.runtime().controlPlane());
            assertSame(cluster.approvalStore(), infra.runtime().approvalStore());
            assertSame(cluster.turnStore(), infra.turnStore());
            assertSame(cluster.toolExecutionJournal(), infra.toolExecutionJournal());
            try (var runtime = AgentRuntime.builder().infrastructure(cluster.infrastructure()).build()) {
                assertSame(cluster.sessionStore(), runtime.sessionStore());
                assertSame(cluster.leaseManager(), runtime.leaseManager());
                assertNull(runtime.turnStore());
            }
        }
        assertThrows(IllegalStateException.class, cluster::infrastructure);
        assertThrows(IllegalStateException.class, cluster::durableInfrastructure);
    }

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
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void purgedCommandsCannotReachReplacement(boolean jdbc) {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "purge_commands");
        LlmProvider provider = (req, signal, sink) -> new ChatResponse(Message.AssistantMessage.text("done"),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        try (var cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             var rt = jdbc ? buildRuntime("pod", cluster, provider, List.of(), PermissionPolicy.allowAll())
                     : AgentRuntime.builder().provider(provider).model(MODEL)
                     .infrastructure(DurableInfrastructure.inMemory()).build();
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            var submission = TurnSubmission.builder("s", "first").turnId("t").build();
            var first = worker.submit(USER, submission);
            worker.steerTurn(USER, "t", "stale steer");
            worker.injectTurn(USER, "t", "stale inject", "test", Map.of(), false);
            assertEquals(TurnStatus.CANCELLED, worker.cancelTurn(USER, "t", "cancel").status());
            var cp = rt.controlPlane();
            String old = first.executionIncarnation();
            assertTrue(cp.pollAbort("s", "t", old).isEmpty());
            assertEquals(1, worker.turnStore().purgeTerminalBefore(Instant.now().plusSeconds(1), 1));
            assertTrue(cp.claimSteerInFlight("s", "t", old, 1).isEmpty());
            assertTrue(cp.claimInjectInFlight("s", "t", old, 1).isEmpty());
            var replacement = worker.submit(USER, submission);
            assertNotEquals(old, replacement.executionIncarnation());
            cp.publish(new RunControlPlane.Command.Abort("late1", "s", "t", "stale", "user", Instant.now(), old));
            cp.publish(new RunControlPlane.Command.Steer("late2", "s", "stale", "user", Instant.now(), "t", old));
            cp.publish(new RunControlPlane.Command.Inject("late3", "s", "stale", "test", Map.of(),
                    true, "user", Instant.now(), "t", old));
            assertTrue(worker.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, worker.getTurn(USER, "t").orElseThrow().status());
            assertFalse(rt.sessionStore().getAllEntries("s").toString().contains("stale"));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void inlineCollisionCannotWriteOrFinishQueuedDurableStream(boolean jdbc) {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "collision");
        var calls = new AtomicInteger();
        try (var cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             var rt = buildRuntime("pod", cluster, (req, signal, listener) -> {
                 calls.incrementAndGet();
                 listener.accept(new StreamEvent.TextDelta("foreign"));
                 return new ChatResponse(Message.AssistantMessage.text("foreign"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
             }, List.of(), PermissionPolicy.allowAll());
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var sql = JdbcEventStreamLog.builder(ds).build();
             var ui = AgUiRunner.builder(rt).durableTurnRuntime(worker)
                     .eventStreamLog(jdbc ? sql : new InMemoryEventStreamLog()).build()) {
            ui.submitTurn(USER, TurnSubmission.builder("s", "queued").turnId("shared").build());
            var log = ui.eventStreamLog();
            var before = log.streamMetadata("shared").orElseThrow();
            var input = new AgUiRunInput("other", "shared", Map.of(),
                    List.of(new AgUiRunInput.InputMessage(null, "user", "foreign")), List.of(), List.of(), Map.of());
            assertThrows(SecurityException.class, () -> ui.run(input, Principal.of("bob", "b"),
                    AbortSignal.none(), ignored -> fail("foreign event")));
            assertEquals(0, calls.get());
            assertEquals(before, log.streamMetadata("shared").orElseThrow());
            assertTrue(log.readAfter("shared", 0, 10).isEmpty());
            assertFalse(log.isTerminal("shared"));
        }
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
                        .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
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

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void cancellingFirstAdmissionDoesNotTransferSessionOwnershipToNextSubmitter(JdbcDialect mode) {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "owner");
        LlmProvider provider = (req, sig, listener) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        try (var cluster = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(true).build();
             var rt = buildRuntime("pod", cluster, provider, List.of(), PermissionPolicy.allowAll());
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            var first = worker.submit(USER, TurnSubmission.text("s", "first"));
            worker.submit(OPS, TurnSubmission.text("s", "next"));
            worker.cancelTurn(USER, first.turnId(), "stop");
            assertTrue(worker.processNextTurnOnce());
            assertEquals(USER, cluster.turnStore().getSessionOwner("s").orElseThrow());
            assertEquals(USER.id(), cluster.sessionStore().getHeader("s").orElseThrow().principalId());
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void reusedTurnIdAfterPurgeInvokesModelAgain(JdbcDialect mode) {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "reuse");
        var clock = new MutableClock(Instant.parse("2026-12-12T12:00:00Z"));
        var calls = new AtomicInteger();
        LlmProvider provider = (req, sig, listener) -> {
            String answer = "answer-" + calls.incrementAndGet();
            listener.accept(new StreamEvent.TextDelta(answer));
            return new ChatResponse(Message.AssistantMessage.text(answer), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        try (var cluster = JdbcCluster.builder(ds).dialect(mode).schemaAutoInit(true).clock(clock).build();
             var rt = buildRuntime("pod", cluster, provider, List.of(), PermissionPolicy.allowAll());
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).clock(clock).build();
             var log = JdbcEventStreamLog.builder(ds).dialect(mode).clock(clock).build();
             var ui = AgUiRunner.builder(rt).durableTurnRuntime(worker).eventStreamLog(log).build()) {
            var first = worker.submit(USER, TurnSubmission.builder("s", "first").turnId("t").build());
            assertTrue(worker.processNextTurnOnce());
            assertEquals("answer-1", worker.getTurn(USER, "t").orElseThrow().finalOutputText());
            var output = new java.util.ArrayList<String>();
            ui.streamTurn("t", USER, 0, AbortSignal.none(), e -> {
                if (e.event() instanceof AgUiEvent.TextMessageContent text) output.add(text.delta());
            });
            assertEquals(List.of("answer-1"), output);
            clock.advance(Duration.ofSeconds(1));
            assertEquals(1, cluster.turnStore().purgeTerminalBefore(clock.instant(), 1));
            assertTrue(log.streamMetadata("t").isEmpty());
            // 模拟另一套保留策略留下的旧流。
            log.claimWriterGeneration("t", "s", 9);
            log.appendFenced("t", 9, new AgUiEvent.TextMessageContent("m", "old", 1, Map.of()));
            log.markTerminalFenced("t", 9);
            var second = worker.submit(USER, TurnSubmission.builder("s", "second").turnId("t").build());
            assertNotEquals(first.executionIncarnation(), second.executionIncarnation());
            assertEquals(second.executionIncarnation(), cluster.turnStore().getTurn("t").orElseThrow().executionIncarnation());
            assertTrue(worker.processNextTurnOnce());
            assertEquals("answer-2", worker.getTurn(USER, "t").orElseThrow().finalOutputText());
            output.clear();
            ui.streamRun("t", "s", USER, 0, AbortSignal.none(), e -> {
                if (e.event() instanceof AgUiEvent.TextMessageContent text) output.add(text.delta());
            });
            assertEquals(List.of("answer-2"), output);
            assertEquals(2, calls.get());
            java.util.UUID.fromString(second.executionIncarnation());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,SUSPEND_FOR_RECONCILIATION", "true,SUSPEND_FOR_RECONCILIATION",
            "false,FAIL_TO_MODEL", "true,FAIL_TO_MODEL"})
    void timeoutBeforeDispatchInsertPreservesEvidence(boolean jdbc, ToolRecoveryPolicy policy) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var executions = new AtomicInteger();
        AgentTool tool = new AgentTool() {
            public ToolSpec spec() { return new ToolSpec("write", "write", emptySchema()); }
            public ToolRecoveryPolicy recoveryPolicy() { return policy; }
            public ToolExecutionMode executionMode() {
                return policy == ToolRecoveryPolicy.FAIL_TO_MODEL ? ToolExecutionMode.PARALLEL_SAFE : ToolExecutionMode.SEQUENTIAL;
            }
            public Duration timeout() { return Duration.ofMillis(300); }
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                executions.incrementAndGet();
                return ToolResult.ok("executed");
            }
        };
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "delayed");
        try (var cluster = jdbc ? JdbcCluster.builder(ds).schemaAutoInit(true).build() : null) {
            var infra = jdbc ? cluster.durableInfrastructure() : DurableInfrastructure.inMemory();
            var journal = infra.toolExecutionJournal();
            var delayed = (ToolExecutionJournal) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{ToolExecutionJournal.class}, (proxy, method, args) -> {
                        boolean dispatch = method.getName().equals("recordDispatched");
                        try {
                            if (dispatch) {
                                entered.countDown();
                                // 模拟尚未进入数据库且不能中断的写入。
                                while (release.getCount() > 0) {
                                    try {
                                        assertTrue(release.await(5, TimeUnit.SECONDS));
                                    } catch (InterruptedException ignored) {
                                        // 超时中断后仍需等待测试放行。
                                    }
                                }
                            }
                            return method.invoke(journal, args);
                        } catch (java.lang.reflect.InvocationTargetException ex) {
                            throw ex.getCause();
                        } finally {
                            if (dispatch) finished.countDown();
                        }
                    });
            var intercepted = new DurableInfrastructure(infra.runtime(), infra.turnStore(), delayed);
            try (var rt = AgentRuntime.builder().provider(writeProvider()).model(MODEL).tool(tool)
                         .permissionPolicy(PermissionPolicy.allowAll()).infrastructure(intercepted).build();
                 var worker = DurableTurnRuntime.builder(rt).autoStart(false)
                         .reconciliationPolicy((op, t, u, r) -> OPS.equals(op)).build()) {
                var turn = worker.submit(USER, TurnSubmission.text("s", "write"));
                assertTrue(worker.processNextTurnOnce());
                assertEquals(0, entered.getCount());
                boolean suspend = policy == ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION;
                assertEquals(suspend ? TurnStatus.SUSPENDED_UNKNOWN_EFFECT : TurnStatus.COMPLETED,
                        worker.getTurn(USER, turn.turnId()).orElseThrow().status());
                var rows = journal.listByTurn(turn.turnId());
                assertEquals(1, rows.size());
                var row = rows.get(0);
                assertEquals(JournalEntryStatus.UNKNOWN, row.status());
                assertEquals("{}", row.effectiveArgumentsJson());
                assertEquals(ToolInvocationId.sha256LowerHex("{}"), row.effectiveArgsDigest());
                assertEquals(policy, row.recoveryPolicySnapshot());
                if (suspend) {
                    assertTrue(worker.reconcileUnknownEffect(OPS, turn.turnId(), row.invocationId(),
                            ReconciliationResolution.supplyResult(JournalResultPayload.okText("verified"), "checked")).turnResumed());
                }
                release.countDown();
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                if (suspend) {
                    assertTrue(worker.processNextTurnOnce());
                }
                assertEquals(TurnStatus.COMPLETED, worker.getTurn(USER, turn.turnId()).orElseThrow().status());
                assertEquals(suspend ? JournalEntryStatus.RECONCILED : JournalEntryStatus.UNKNOWN,
                        journal.get(row.invocationId()).orElseThrow().status());
                assertEquals(0, executions.get());
            } finally {
                release.countDown();
            }
        }
    }

    private static LlmProvider writeProvider() {
        var first = new AtomicBoolean(true);
        return (req, sig, listener) -> first.getAndSet(false)
                ? new ChatResponse(new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock("c", "write", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id())
                : new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }

    @Test
    void parallelToolFailureDoesNotPersistCredentials() {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "redact");
        AgentTool tool = new AgentTool() {
            public ToolSpec spec() { return new ToolSpec("write", "write", emptySchema()); }
            public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                throw new IllegalStateException("write rejected Authorization: Bearer sampleBearer api_key=sampleKey "
                        + "jdbc:mysql://host/privateDb?password=samplePwd");
            }
        };
        try (var cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             var rt = buildRuntime("pod", cluster, writeProvider(), List.of(tool), PermissionPolicy.allowAll());
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            var turn = worker.submit(USER, TurnSubmission.text("s", "write"));
            assertTrue(worker.processNextTurnOnce());
            String journal = cluster.toolExecutionJournal().listByTurn(turn.turnId()).toString();
            String history = cluster.sessionStore().getAllEntries("s").toString();
            assertTrue(journal.contains("write rejected"));
            assertTrue(history.contains("write rejected"));
            for (String surface : List.of(journal, history, worker.getTurnView(USER, turn.turnId()).orElseThrow().toString())) {
                for (String secret : List.of("sampleBearer", "sampleKey", "privateDb", "samplePwd")) {
                    assertFalse(surface.contains(secret));
                }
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
