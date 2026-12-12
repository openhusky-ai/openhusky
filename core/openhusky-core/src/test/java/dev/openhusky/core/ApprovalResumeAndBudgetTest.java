package dev.openhusky.core;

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
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ApprovalResumeAndBudgetTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void r12MaxStepsPerTurnOneRunsResumedToolCommitsToolMessageAndStopsWithoutExtraLlmCall() {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int call = llmCalls.incrementAndGet();
            if (call == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "sensitive_op", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("fresh-turn-answer"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
        };

        AgentTool sensitiveTool = simpleTool("sensitive_op", (ctx, args) -> {
            toolExecutions.incrementAndGet();
            return ToolResult.ok("tool-done");
        });

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tool(sensitiveTool)
                .sessionStore(store)
                .maxStepsPerTurn(1)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("sensitive_op").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            AgentSession session = runtime.openSession("s-r12-1", Principal.of("u1", "t1"));

            RunResult suspended = session.prompt("run op");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            assertEquals(1, llmCalls.get());
            assertEquals(0, toolExecutions.get());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();
            assertEquals(1, store.loadHead("s-r12-1").orElseThrow().snapshot().activePendingApproval().orElseThrow().stepInTurn());

            RunResult resumed = session.resumeApproval(approvalId, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.MAX_STEPS, resumed.terminationReason());
            assertEquals(1, toolExecutions.get(), "Approved tool must execute once");
            assertEquals(1, llmCalls.get(), "Resume must not execute a 2nd LLM step when maxStepsPerTurn=1");
            assertEquals(0, resumed.stepsExecuted());
            boolean hasCommittedToolMessage = session.history().stream()
                    .anyMatch(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.ToolMessage tm
                            && tm.toolResults().size() == 1
                            && "tool-done".equals(tm.toolResults().get(0).plainText()));
            assertTrue(hasCommittedToolMessage, "ToolMessage must be committed before MAX_STEPS exit");

            // New user turn gets a fresh step budget
            RunResult nextTurn = session.prompt("summarize");
            assertEquals(RunTerminationReason.COMPLETED, nextTurn.terminationReason());
            assertEquals("fresh-turn-answer", nextTurn.finalText());
            assertEquals(2, llmCalls.get());
        }
    }

    @Test
    void r12MaxStepsPerTurnTwoEnforcesBudgetAcrossRepeatedApprovals() {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger toolACount = new AtomicInteger();
        AtomicInteger toolBCount = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int call = llmCalls.incrementAndGet();
            if (call == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-a", "tool_a", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            if (call == 2) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-b", "tool_b", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("should-not-run"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(
                        simpleTool("tool_a", (ctx, args) -> {
                            toolACount.incrementAndGet();
                            return ToolResult.ok("a-ok");
                        }),
                        simpleTool("tool_b", (ctx, args) -> {
                            toolBCount.incrementAndGet();
                            return ToolResult.ok("b-ok");
                        })
                )
                .sessionStore(store)
                .maxStepsPerTurn(2)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .requireApproval("tool_a")
                        .requireApproval("tool_b")
                        .build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            AgentSession session = runtime.openSession("s-r12-2", Principal.of("u1", "t1"));

            RunResult susp1 = session.prompt("run chain");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp1.terminationReason());
            String appr1 = susp1.pendingApproval().orElseThrow().approvalId();
            assertEquals(1, store.loadHead("s-r12-2").orElseThrow().snapshot().activePendingApproval().orElseThrow().stepInTurn());

            RunResult susp2 = session.resumeApproval(appr1, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp2.terminationReason());
            assertEquals(1, toolACount.get());
            assertEquals(2, llmCalls.get());
            String appr2 = susp2.pendingApproval().orElseThrow().approvalId();
            assertEquals(2, store.loadHead("s-r12-2").orElseThrow().snapshot().activePendingApproval().orElseThrow().stepInTurn());

            RunResult finalRes = session.resumeApproval(appr2, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.MAX_STEPS, finalRes.terminationReason());
            assertEquals(1, toolBCount.get());
            assertEquals(2, llmCalls.get(), "Must not invoke 3rd LLM step when maxStepsPerTurn=2");
        }
    }

    @Test
    void r12ChainedSuspensionsInSameBatchKeepStepInTurnOne() {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger toolACount = new AtomicInteger();
        AtomicInteger toolBCount = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int call = llmCalls.incrementAndGet();
            if (call == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("tc-1", "tool_a", "{}"),
                                        new ContentBlock.ToolCallBlock("tc-2", "tool_b", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("both-approved-done"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(
                        simpleTool("tool_a", (ctx, args) -> {
                            toolACount.incrementAndGet();
                            return ToolResult.ok("a-ok");
                        }),
                        simpleTool("tool_b", (ctx, args) -> {
                            toolBCount.incrementAndGet();
                            return ToolResult.ok("b-ok");
                        })
                )
                .sessionStore(store)
                .maxStepsPerTurn(2)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .requireApproval("tool_a")
                        .requireApproval("tool_b")
                        .build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            AgentSession session = runtime.openSession("s-r12-batch", Principal.of("u1", "t1"));

            RunResult susp1 = session.prompt("run two tools");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp1.terminationReason());
            String appr1 = susp1.pendingApproval().orElseThrow().approvalId();
            assertEquals(1, store.loadHead("s-r12-batch").orElseThrow().snapshot().activePendingApproval().orElseThrow().stepInTurn());

            // Resuming tool_a suspends immediately on tool_b in the same step (stepInTurn remains 1)
            RunResult susp2 = session.resumeApproval(appr1, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp2.terminationReason());
            assertEquals(1, toolACount.get());
            assertEquals(0, toolBCount.get());
            assertEquals(1, llmCalls.get());
            String appr2 = susp2.pendingApproval().orElseThrow().approvalId();
            assertEquals(1, store.loadHead("s-r12-batch").orElseThrow().snapshot().activePendingApproval().orElseThrow().stepInTurn());

            // Resuming tool_b completes step 1 and uses step 2 for final answer
            RunResult done = session.resumeApproval(appr2, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.COMPLETED, done.terminationReason());
            assertEquals("both-approved-done", done.finalText());
            assertEquals(1, toolBCount.get());
            assertEquals(2, llmCalls.get());
        }
    }

    @Test
    void r03QuotaRejectionOnResumeLeavesApprovalUnclaimedAndRetryable() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T06:00:00Z"));
        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .requestsPerMinute(1)
                .clock(clock)
                .build();

        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int call = llmCalls.incrementAndGet();
            if (call == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "pay", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("paid-ok"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tool(simpleTool("pay", (ctx, args) -> {
                    toolExecutions.incrementAndGet();
                    return ToolResult.ok("receipt-1");
                }))
                .sessionStore(store)
                .quotaPolicy(quotaPolicy)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("pay").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            Principal principal = Principal.of("u1", "tenant-r03");
            AgentSession session = runtime.openSession("s-r03-rpm", principal);

            // Prompt consumes the 1 RPM slot and suspends
            RunResult suspended = session.prompt("pay invoice");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            // Immediate resumeApproval is rejected by RPM=1 BEFORE claiming approval
            List<AgentEvent> rejectedEvents = new CopyOnWriteArrayList<>();
            assertThrows(QuotaExceededException.class, () ->
                    session.resumeApproval(approvalId, ApprovalDecision.approveOnce(), rejectedEvents::add));
            assertEquals(0, toolExecutions.get(), "Tool must not execute when quota rejects resumeApproval");
            assertTrue(rejectedEvents.isEmpty(), "No RunStarted/RunFinished events on pre-run QuotaExceededException");
            SessionHead headAfterReject = store.loadHead("s-r03-rpm").orElseThrow();
            assertTrue(headAfterReject.snapshot().activePendingApproval().isPresent(),
                    "Pending approval must remain STATUS_PENDING after quota rejection");
            assertEquals(approvalId, headAfterReject.snapshot().activePendingApproval().get().approvalId());

            // Advance clock past the 60s RPM window -> retry succeeds and executes tool strictly once
            clock.advance(Duration.ofSeconds(61));
            RunResult resumed = session.resumeApproval(approvalId, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
            assertEquals("paid-ok", resumed.finalText());
            assertEquals(1, toolExecutions.get());
            assertEquals(0, quotaPolicy.snapshot("tenant-r03").activeRuns());
        }
    }

    @Test
    void r03PreClaimedApprovalRejectionReleasesQuotaConcurrencySlotWithoutRunEvents() {
        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .maxConcurrentRuns(1)
                .build();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        InMemorySessionStore store = new InMemorySessionStore();

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "pay", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tool(simpleTool("pay", (ctx, args) -> ToolResult.ok("ok")))
                .sessionStore(store)
                .controlPlane(controlPlane)
                .quotaPolicy(quotaPolicy)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("pay").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            Principal principal = Principal.of("u1", "tenant-slot");
            AgentSession session = runtime.openSession("s-r03-claim", principal);
            RunResult suspended = session.prompt("pay");
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            // Simulate another pod claiming the approval first
            assertTrue(controlPlane.tryClaimApproval("s-r03-claim", approvalId, "other-pod"));

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            assertThrows(IllegalStateException.class, () ->
                    session.resumeApproval(approvalId, ApprovalDecision.approveOnce(), events::add));
            assertTrue(events.isEmpty(), "Failed preStartCommit must not emit RunStarted/RunError/RunFinished");
            assertEquals(0, quotaPolicy.snapshot("tenant-slot").activeRuns(),
                    "Quota concurrency slot must be released when preStartCommit throws");
        }
    }

    @Test
    void r04CancelPendingApprovalClosesBatchAndPreventsResume() {
        AtomicInteger toolExecutions = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "wire_transfer", "{\"amount\":500}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tool(simpleTool("wire_transfer", (ctx, args) -> {
                    toolExecutions.incrementAndGet();
                    return ToolResult.ok("sent");
                }))
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("wire_transfer").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            AgentSession session = runtime.openSession("s-r04-cancel", Principal.of("u1", "t1"));
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            session.subscribe(events::add);

            RunResult suspended = session.prompt("transfer");
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            // Wrong approvalId returns false and leaves checkpoint intact
            assertFalse(session.cancelPendingApproval("wrong-id", "nope"));
            assertTrue(store.loadHead("s-r04-cancel").orElseThrow().snapshot().activePendingApproval().isPresent());

            // Matching approvalId cancels cleanly
            assertTrue(session.cancelPendingApproval(approvalId, "client canceled"));
            assertFalse(session.cancelPendingApproval(approvalId, "duplicate cancel"));
            assertTrue(store.loadHead("s-r04-cancel").orElseThrow().snapshot().activePendingApproval().isEmpty());
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalResolved ar
                    && approvalId.equals(ar.approvalId()) && !ar.approved()));

            // Closing ToolMessage was persisted
            boolean hasCancelToolMsg = session.history().stream()
                    .anyMatch(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.ToolMessage tm
                            && tm.toolResults().size() == 1
                            && tm.toolResults().get(0).isError()
                            && tm.toolResults().get(0).plainText().contains("Approval cancelled: client canceled"));
            assertTrue(hasCancelToolMsg);

            // Late resumeApproval is rejected and tool never runs
            assertThrows(IllegalStateException.class, () ->
                    session.resumeApproval(approvalId, ApprovalDecision.approveOnce()));
            assertEquals(0, toolExecutions.get());
        }
    }

    private static AgentTool simpleTool(String name, ToolFn fn) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        ToolSpec spec = new ToolSpec(name, name, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    @FunctionalInterface
    private interface ToolFn {
        ToolResult apply(ToolContext ctx, Map<String, Object> args);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            now.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
