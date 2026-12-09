package dev.openhusky.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ParallelFlowIsolationAndAbortTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("parallel-model", 64_000, 4_096);

    @Test
    void parallelDerivesDistinctBoundedChildSessionsAndHasZeroParentContentionUnderStress() {
        SessionStore store = new InMemorySessionStore();
        Set<String> seenSessionIds = ConcurrentHashMap.newKeySet();

        LlmProvider provider = (req, sig, onEvent) -> {
            String last = req.messages().get(req.messages().size() - 1).plainText();
            return new ChatResponse(
                    Message.AssistantMessage.text("ok:" + last),
                    StopReason.END_TURN,
                    new TokenUsage(5, 3, 0, 0),
                    MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .build()) {

            List<FlowNode> branches = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int idx = i;
                branches.add(Flows.sequential(
                        "branch-" + idx,
                        Flows.step("capture-" + idx, ctx -> {
                            seenSessionIds.add(ctx.sessionId());
                            return "input-" + idx;
                        }),
                        Flows.agent("agent-" + idx, runtime)
                                .outputKey("out_" + idx)
                                .build()
                ));
            }

            FlowNode parallel = Flows.parallelBuilder("fanout")
                    .failurePolicy(FailurePolicy.COLLECT_ALL)
                    .branches(branches)
                    .build();

            String parentSid = "parent-session-with-very-long-prefix-"
                    + "0123456789abcdef0123456789abcdef0123456789abcdef";
            FlowResult res = Flows.run(parallel, FlowContext.of(parentSid, "go"));

            assertTrue(res.isCompleted());
            assertEquals(12, seenSessionIds.size());
            for (String childSid : seenSessionIds) {
                assertNotEquals(parentSid, childSid);
                assertTrue(childSid.length() <= 128, "Derived child sessionId exceeded 128 chars: " + childSid.length());
                SessionHeader.requireSafeSessionId(childSid);
                assertFalse(childSid.contains(":"));
            }
            // Parent session itself was NEVER written to by parallel branches!
            assertTrue(store.getHeader(parentSid).isEmpty());
            assertEquals(new TokenUsage(60, 36, 0, 0), res.totalUsage());
        }
    }

    @Test
    void parallelRejectsCollidingOutputKeysAtBuildTimeAndDynamicJoin() {
        LlmProvider noop = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        try (AgentRuntime runtime = AgentRuntime.builder().provider(noop).model(MODEL).build()) {
            // Static agent outputKey collision
            assertThrows(IllegalArgumentException.class, () -> Flows.parallel(
                    "dup-agent-keys",
                    Flows.agent("a", runtime).outputKey("sharedKey").build(),
                    Flows.agent("b", runtime).outputKey("sharedKey").build()
            ));

            // Static step outputKey collision
            assertThrows(IllegalArgumentException.class, () -> Flows.parallel(
                    "dup-step-keys",
                    Flows.step("s1", "sharedKey", ctx -> "1"),
                    Flows.step("s2", "sharedKey", ctx -> "2")
            ));

            // Duplicate branch names
            assertThrows(IllegalArgumentException.class, () -> Flows.parallel(
                    "dup-names",
                    Flows.step("same", ctx -> "1"),
                    Flows.step("same", ctx -> "2")
            ));
        }

        // Dynamic blackboard write collision on join fails cleanly
        FlowNode dynamicCollision = Flows.parallel(
                "dyn-collision",
                FailurePolicy.COLLECT_ALL,
                Flows.step("b1", ctx -> {
                    ctx.put("dyn", "v1");
                    return "1";
                }),
                Flows.step("b2", ctx -> {
                    ctx.put("dyn", "v2");
                    return "2";
                })
        );
        FlowResult res = Flows.run(dynamicCollision, FlowContext.of("flow-dyn-col", "go"));
        assertTrue(res.isFailed());
        assertInstanceOf(IllegalArgumentException.class, res.error());
    }

    @Test
    void failFastAbortsSiblingBranchesCooperativelyAndPreservesTriggeringStatus() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch slowAborted = new CountDownLatch(1);
        CountDownLatch failTriggerGate = new CountDownLatch(1);

        FlowNode slowSibling = new FlowNode() {
            @Override
            public String name() { return "slow-sibling"; }

            @Override
            public FlowResult execute(FlowContext context) {
                slowEntered.countDown();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!context.abortSignal().isAborted() && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                } finally {
                    if (context.abortSignal().isAborted()) {
                        slowAborted.countDown();
                    }
                }
                context.abortSignal().throwIfAborted();
                return FlowResult.completed(name(), "should-not-complete", Map.of(), TokenUsage.ZERO, 0L, null);
            }
        };

        FlowNode failingBranch = new FlowNode() {
            @Override
            public String name() { return "failing-branch"; }

            @Override
            public FlowResult execute(FlowContext context) {
                try {
                    assertTrue(slowEntered.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                failTriggerGate.countDown();
                throw new IllegalStateException("boom in branch");
            }
        };

        FlowNode parallel = Flows.parallel("ff-parallel", FailurePolicy.FAIL_FAST, slowSibling, failingBranch);
        FlowResult res = Flows.run(parallel, FlowContext.of("flow-ff-1", "go"));

        assertTrue(failTriggerGate.await(2, TimeUnit.SECONDS));
        assertTrue(slowAborted.await(2, TimeUnit.SECONDS), "Sibling must receive linked AbortSignal");
        assertEquals(FlowStatus.FAILED, res.status());
        assertInstanceOf(IllegalStateException.class, res.error());
        assertEquals(2, res.branchResults().size());
        assertEquals(FlowStatus.ABORTED, res.branchResults().get("slow-sibling").status());
        assertEquals(FlowStatus.FAILED, res.branchResults().get("failing-branch").status());
    }

    @Test
    void collectAllAggregatesFailuresAndSuspensionsAndExposesSuspendedSessionId() {
        SessionStore store = new InMemorySessionStore();
        AgentTool approveTool = simpleTool("approve_me", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("approved"));
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "approve_me", "{}")),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Resumed branch done"),
                    StopReason.END_TURN, new TokenUsage(6, 3, 0, 0), MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tool(approveTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("approve_me").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {

            FlowNode parallelSuspend = Flows.parallel(
                    "par-suspend",
                    FailurePolicy.COLLECT_ALL,
                    Flows.step("fast-ok", "fastKey", ctx -> "fast-done"),
                    Flows.agent("needs-hitl", runtime).build()
            );

            FlowContext parentCtx = FlowContext.of("flow-par-susp", "run");
            FlowResult res = Flows.run(parallelSuspend, parentCtx);

            assertTrue(res.isSuspended());
            assertEquals("needs-hitl", res.suspendedNodeName());
            assertNotNull(res.suspendedSessionId());
            assertNotEquals("flow-par-susp", res.suspendedSessionId());
            assertNotNull(res.pendingApproval());
            assertEquals("fast-done", parentCtx.getString("fastKey"));
            assertEquals(FlowStatus.COMPLETED, res.branchResults().get("fast-ok").status());
            assertEquals(FlowStatus.SUSPENDED_WAITING_APPROVAL, res.branchResults().get("needs-hitl").status());

            // Caller can resume the suspended child branch session cleanly!
            RunResult resumed = runtime.openSession(res.suspendedSessionId(), Principal.anonymous())
                    .resumeApproval(res.pendingApproval().approvalId(), ApprovalDecision.approveOnce());
            assertEquals("Resumed branch done", resumed.finalText());
        }

        // COLLECT_ALL lets all siblings finish even when one fails, and merges COMPLETED writes
        FlowNode collectFail = Flows.parallel(
                "par-collect-fail",
                FailurePolicy.COLLECT_ALL,
                Flows.step("ok-branch", "okKey", ctx -> "ok-val"),
                Flows.step("bad-branch", ctx -> {
                    throw new IllegalStateException("branch failed");
                })
        );
        FlowContext failCtx = FlowContext.of("flow-collect-fail", "go");
        FlowResult failRes = Flows.run(collectFail, failCtx);
        assertTrue(failRes.isFailed());
        assertEquals("ok-val", failCtx.getString("okKey"));
        assertEquals(FlowStatus.COMPLETED, failRes.branchResults().get("ok-branch").status());
        assertEquals(FlowStatus.FAILED, failRes.branchResults().get("bad-branch").status());

        // Parent AbortSignal propagates cleanly
        AbortSignal.Controller parentAbort = AbortSignal.create();
        parentAbort.abort("user cancelled flow");
        FlowResult preAborted = Flows.run(
                Flows.parallel("pre-aborted", Flows.step("s", c -> "x")),
                FlowContext.builder("flow-pre-abort").abortSignal(parentAbort.signal()).build()
        );
        assertTrue(preAborted.isAborted());
    }

    private static AgentTool simpleTool(String name,
                                        ToolExecutionMode mode,
                                        java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec(name, name, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() { return spec; }

            @Override
            public ToolExecutionMode executionMode() { return mode; }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
