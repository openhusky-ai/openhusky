package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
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
import dev.openhusky.core.interaction.InteractionResultDisclosurePolicy;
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
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;
import static org.junit.jupiter.api.Assertions.*;

class ArgumentPolicyCrossWorkerH2Test {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    private static JdbcDataSource newH2(String name, String mode) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + ";MODE=" + mode + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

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

    private static PermissionPolicy refundPolicy(String ruleId) {
        return PermissionPolicy.failClosed()
                .allow("refund", "refund_async")
                .argumentPolicy("refund", ruleId, r -> {
                    long cents = r.requireLong("amountInCents");
                    if (cents <= 0 || cents > 1_000_000L) return DENY;
                    return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
                })
                .argumentPolicy("refund_async", ruleId + "-async", r -> {
                    long cents = r.requireLong("amountInCents");
                    if (cents <= 0 || cents > 1_000_000L) return DENY;
                    return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
                })
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "MySQL"})
    void crossWorkerControlledApprovalSingleExecutionAndExternalRevoke(String h2Mode) throws Exception {
        JdbcDataSource ds = newH2("argpol_" + h2Mode + "_" + System.nanoTime(), h2Mode);
        JdbcDialect dialect = "MySQL".equals(h2Mode) ? JdbcDialect.MYSQL : JdbcDialect.POSTGRESQL;
        String prefix = "ap_";

        AtomicInteger refundExecs = new AtomicInteger();
        AtomicInteger dispatchCalls = new AtomicInteger();
        AtomicBoolean allowAsync = new AtomicBoolean(true);
        AtomicBoolean allowDisclosure = new AtomicBoolean(true);
        AtomicBoolean adapterUncertain = new AtomicBoolean(false);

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
            dispatchCalls.incrementAndGet();
            if (adapterUncertain.get()) {
                return ExternalJobAdapter.DispatchOutcome.uncertain("TEMP", "timeout");
            }
            return ExternalJobAdapter.DispatchOutcome.accepted();
        };

        PermissionPolicy v1 = refundPolicy("v1");
        PermissionPolicy v1DenyAsync = PermissionPolicy.failClosed()
                .allow("refund", "refund_async")
                .argumentPolicy("refund", "v1", r -> DENY)
                .argumentPolicy("refund_async", "v1-async", r -> DENY)
                .build();

        Queue<ChatResponse> llmA = new ConcurrentLinkedQueue<>(List.of(
                toolCall("c1", "refund", "{\"amountInCents\":50000}")
        ));
        Queue<ChatResponse> llmB = new ConcurrentLinkedQueue<>(List.of(
                endText("worker-b-completed"),
                toolCall("c2", "refund", "{\"amountInCents\":50000}"),
                toolCall("c3", "refund_async", "{\"amountInCents\":5000}"),
                endText("async-revoked-before-call"),
                toolCall("c4", "refund_async", "{\"amountInCents\":5000}"),
                endText("async-after-cb")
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
                     .instanceId("worker-a").llmClient(clientA).model(MODEL)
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
                             .resultDisclosurePolicy((p, ctx) -> allowDisclosure.get()
                                     ? InteractionResultDisclosurePolicy.DisclosureDecision.allow()
                                     : InteractionResultDisclosurePolicy.DisclosureDecision.deny("hidden"))
                             .build())
                     .tool(refund).tool(refundAsync).build();
             AgentRuntime rtB = AgentRuntime.builder()
                     .instanceId("worker-b").llmClient(clientB).model(MODEL)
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
                             .resultDisclosurePolicy((p, ctx) -> allowDisclosure.get()
                                     ? InteractionResultDisclosurePolicy.DisclosureDecision.allow()
                                     : InteractionResultDisclosurePolicy.DisclosureDecision.deny("hidden"))
                             .build())
                     .tool(refund).tool(refundAsync).build();
             DurableTurnRuntime dtrA = DurableTurnRuntime.builder(rtA).workerEnabled(false).build();
             DurableTurnRuntime dtrB = DurableTurnRuntime.builder(rtB)
                     .workerEnabled(false)
                     .observer(new dev.openhusky.core.durable.DurableTurnObserver() {
                         @Override
                         public void onTurnSuspendedWaitingInteraction(TurnRecord t,
                                 dev.openhusky.core.durable.DurableOwnership o,
                                 dev.openhusky.core.durable.InteractionRecord i) {
                             if ("refund_async".equals(i.adapterId()) || "refund-gw".equals(i.adapterId())) {
                                 // Revoke right after parking for the pre-dispatch revoke test turn
                                 if (!adapterUncertain.get()) {
                                     allowAsync.set(false);
                                 }
                             }
                         }
                     })
                     .build()) {

            Principal alice = Principal.of("alice", "t1");

            // 1. Worker A suspends controlled approval; APPROVE_SESSION submitted; Worker B executes ONCE
            TurnRecord t1 = dtrA.submit(alice, TurnSubmission.builder("s-cw-" + h2Mode, "refund 500").build());
            assertTrue(dtrA.processNextTurnOnce());
            String apr1 = dtrA.getTurn(alice, t1.turnId()).orElseThrow().checkpoint().activeApprovalId();
            assertNotNull(apr1);

            dtrA.resumeApproval(alice, t1.turnId(), apr1, ApprovalDecision.approveForSession());
            assertTrue(dtrB.processNextTurnOnce());
            assertEquals(1, refundExecs.get());
            assertEquals(TurnStatus.COMPLETED, dtrB.getTurn(alice, t1.turnId()).orElseThrow().status());

            // 2. Second large refund in same session MUST STILL require approval (no session grant persisted)
            TurnRecord t2 = dtrB.submit(alice, TurnSubmission.builder("s-cw-" + h2Mode, "refund 500 again").build());
            assertTrue(dtrB.processNextTurnOnce());
            TurnRecord t2Paused = dtrB.getTurn(alice, t2.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, t2Paused.status());
            assertEquals(1, refundExecs.get());
            dtrB.cancelTurn(alice, t2.turnId(), "cleanup");
            assertTrue(dtrB.processNextTurnOnce());

            // 3. External job parked; revoked BEFORE first dispatch -> 0 external calls
            TurnRecord t3 = dtrB.submit(alice, TurnSubmission.builder("s-cw-" + h2Mode, "async 1").build());
            assertTrue(dtrB.processNextTurnOnce());
            long deadline3 = System.currentTimeMillis() + 3000;
            while (dtrB.getTurn(alice, t3.turnId()).orElseThrow().status() == TurnStatus.SUSPENDED_WAITING_INTERACTION
                    && System.currentTimeMillis() < deadline3) {
                dtrB.runInteractionMaintenanceOnce();
                Thread.yield();
            }
            assertEquals(0, dispatchCalls.get());
            assertEquals(TurnStatus.QUEUED, dtrB.getTurn(alice, t3.turnId()).orElseThrow().status());
            assertTrue(dtrB.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, dtrB.getTurn(alice, t3.turnId()).orElseThrow().status());

            // 4. External job uncertain attempt 1 -> revoke stops retry -> callback dedup -> disclosure denied
            allowAsync.set(true);
            allowDisclosure.set(false);
            adapterUncertain.set(true);
            TurnRecord t4 = dtrB.submit(alice, TurnSubmission.builder("s-cw-" + h2Mode, "async 2").build());
            assertTrue(dtrB.processNextTurnOnce());
            String intId = clusterB.turnStore().findOpenInteraction(t4.turnId(), t4.executionIncarnation())
                    .orElseThrow().interactionId();
            dtrB.runInteractionMaintenanceOnce();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!"TEMP".equals(clusterB.turnStore().getInteraction(intId).orElseThrow().reasonCode())
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertNotNull(clusterB.turnStore().getInteraction(intId).orElseThrow().nextDispatchAt());
            assertEquals(1, dispatchCalls.get());
            allowAsync.set(false);
            do {
                dtrB.runInteractionMaintenanceOnce();
                if (clusterB.turnStore().getInteraction(intId).orElseThrow().nextDispatchAt() == null) break;
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
            var revoked = clusterB.turnStore().getInteraction(intId).orElseThrow();
            assertEquals(InteractionErrorCodes.PERMISSION_REVOKED, revoked.reasonCode());
            assertNull(revoked.nextDispatchAt());
            assertEquals(1, dispatchCalls.get());

            Principal svc = Principal.of("gw-svc", "t1");
            InteractionReceipt r1 = dtrB.completeExternal(svc, t4.turnId(), intId, "cb-key", ExternalJobResult.ok("HIDDEN-OK"));
            InteractionReceipt r2 = dtrB.completeExternal(svc, t4.turnId(), intId, "cb-key", ExternalJobResult.ok("HIDDEN-OK"));
            assertEquals(r1.requestId(), r2.requestId());
            assertEquals(r1.interactionId(), r2.interactionId());
            assertTrue(dtrB.processNextTurnOnce());
            boolean leaked = clusterB.sessionStore().getBranch("s-cw-" + h2Mode, null).stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage)
                    .anyMatch(e -> ((SessionEntry.MessageEntry) e).message().toString().contains("HIDDEN-OK"));
            assertFalse(leaked);
            boolean sawDenied = clusterB.sessionStore().getBranch("s-cw-" + h2Mode, null).stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage)
                    .anyMatch(e -> ((SessionEntry.MessageEntry) e).message().toString().contains(InteractionErrorCodes.DISCLOSURE_DENIED));
            assertTrue(sawDenied);
        }
    }
}
