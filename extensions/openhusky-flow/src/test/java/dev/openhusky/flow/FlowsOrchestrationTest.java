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
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FlowsOrchestrationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("flow-model", 64_000, 4_096);

    @Test
    void isolatedChildrenBelongToExecutingAgentWithOrWithoutParentHistory() {
        var store = new InMemorySessionStore();
        var principal = Principal.of("alice", "tenant");
        LlmProvider provider = (req, sig, sink) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        try (var parent = AgentRuntime.builder().agentId("support").sessionStore(store).provider(provider).model(MODEL).build();
             var child = AgentRuntime.builder().agentId("billing").sessionStore(store).provider(provider).model(MODEL).build()) {
            parent.openSession("parent", principal).prompt("history");
            for (boolean inherit : List.of(false, true)) {
                var node = Flows.agent("child" + inherit, child).sessionIsolation(SessionIsolation.ISOLATED)
                        .inheritParentHistory(inherit).build();
                assertTrue(Flows.run(node, FlowContext.builder("parent").principal(principal).input("child").build()).isCompleted());
            }
            var parents = store.list(SessionQuery.builder().agentId("support").build());
            assertEquals(1, parents.size());
            assertEquals("parent", parents.get(0).id());
            var children = store.list(SessionQuery.builder().agentId("billing").build());
            assertEquals(2, children.size());
            assertEquals(1, children.stream().filter(c -> "parent".equals(c.parentSessionId())).count());
            for (var summary : children) {
                var header = store.getHeader(summary.id()).orElseThrow();
                assertEquals("billing", header.agentId());
                assertEquals("tenant", header.tenantId());
                assertEquals("alice", header.principalId());
                var history = store.getActiveBranch(summary.id()).stream().map(SessionEntry.MessageEntry.class::cast)
                        .map(entry -> entry.message().plainText()).toList();
                assertEquals(header.parentSessionId() == null ? List.of("child", "ok")
                        : List.of("history", "ok", "child", "ok"), history);
            }
        }
    }

    @Test
    void sequentialMixesStepsAndAgentsWithTemplateInterpolationOutputsAndTokenUsage() {
        List<String> seenPrompts = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            String lastUser = req.messages().get(req.messages().size() - 1).plainText();
            seenPrompts.add(lastUser);
            return new ChatResponse(
                    Message.AssistantMessage.text("agent-out:" + lastUser),
                    StopReason.END_TURN,
                    new TokenUsage(10, 5, 0, 0),
                    MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build()) {

            FlowNode pipeline = Flows.sequential(
                    "main-pipeline",
                    Flows.step("normalize", "normalized", ctx -> ctx.input().trim().toUpperCase()),
                    Flows.agent("writer", runtime)
                            .inputTemplate("Topic={{normalized}}|$raw={{input}}|prev={{lastOutput}}")
                            .outputKey("draft")
                            .build(),
                    Flows.step("finalize", "final", ctx -> "DONE:" + ctx.getString("draft"))
            );

            FlowContext ctx = FlowContext.builder("flow-seq-1")
                    .input("  hello $world  ")
                    .build();
            FlowResult result = Flows.run(pipeline, ctx);

            assertTrue(result.isCompleted());
            assertEquals("DONE:agent-out:Topic=HELLO $WORLD|$raw=  hello $world  |prev=HELLO $WORLD", result.output());
            assertEquals(new TokenUsage(10, 5, 0, 0), result.totalUsage());
            assertEquals("HELLO $WORLD", ctx.getString("normalized"));
            assertEquals("agent-out:Topic=HELLO $WORLD|$raw=  hello $world  |prev=HELLO $WORLD", ctx.getString("draft"));
            assertEquals(result.output(), ctx.getString("final"));
            assertEquals(1, seenPrompts.size());

            // Strict template fails cleanly when variable is missing
            FlowNode strictBad = Flows.agent("strict-agent", runtime)
                    .inputTemplate("Missing={{unknown_var}}")
                    .strictTemplate(true)
                    .build();
            FlowResult strictRes = Flows.run(strictBad, FlowContext.of("flow-seq-strict", "hi"));
            assertTrue(strictRes.isFailed());
            assertInstanceOf(IllegalArgumentException.class, strictRes.error());
        }
    }

    @Test
    void routerMatchesRouteUsesFallbackAndFailsClosedWhenUnmatchedWithoutFallback() {
        FlowNode billingNode = Flows.step("billing", ctx -> "handled-billing");
        FlowNode defaultNode = Flows.step("default", ctx -> "handled-default");

        FlowNode routerWithFallback = Flows.route(
                "intent-router",
                ctx -> ctx.getString("intent"),
                Map.of("billing", billingNode),
                defaultNode
        );

        FlowResult matched = Flows.run(routerWithFallback,
                FlowContext.builder("flow-rt-1").variable("intent", "billing").build());
        assertTrue(matched.isCompleted());
        assertEquals("handled-billing", matched.output());

        FlowResult fallback = Flows.run(routerWithFallback,
                FlowContext.builder("flow-rt-2").variable("intent", "other").build());
        assertTrue(fallback.isCompleted());
        assertEquals("handled-default", fallback.output());

        FlowNode failClosedRouter = Flows.route(
                "strict-router",
                ctx -> "unknown",
                Map.of("billing", billingNode),
                null
        );
        FlowResult unmatched = Flows.run(failClosedRouter, FlowContext.of("flow-rt-3", "hi"));
        assertTrue(unmatched.isFailed());
        assertInstanceOf(IllegalStateException.class, unmatched.error());
        assertTrue(unmatched.error().getMessage().contains("no route"));
    }

    @Test
    void loopAndWhileLoopEnforceBoundsAndRestoreNestedLoopIterations() {
        assertThrows(IllegalArgumentException.class,
                () -> Flows.loop("bad-loop", Flows.step("s", c -> "x"), c -> true, 0));
        assertThrows(IllegalArgumentException.class,
                () -> Flows.whileLoop("bad-while", c -> true, Flows.step("s", c -> "x"), -1));

        // Post-condition loop stops when condition becomes false
        AtomicInteger draftCount = new AtomicInteger();
        List<Integer> observedIterations = new ArrayList<>();
        FlowNode postLoop = Flows.loop(
                "refine-loop",
                Flows.step("draft", ctx -> {
                    observedIterations.add(ctx.loopIteration());
                    return "v" + draftCount.incrementAndGet();
                }),
                ctx -> draftCount.get() < 3,
                10
        );
        FlowResult postRes = Flows.run(postLoop, FlowContext.of("flow-loop-1", "init"));
        assertTrue(postRes.isCompleted());
        assertEquals("v3", postRes.output());
        assertEquals(List.of(1, 2, 3), observedIterations);

        // Post-condition loop caps cleanly at maxIterations without throwing
        AtomicInteger cappedCount = new AtomicInteger();
        FlowNode cappedLoop = Flows.loop(
                "capped-loop",
                Flows.step("work", ctx -> "iter-" + cappedCount.incrementAndGet()),
                ctx -> true,
                2
        );
        FlowResult cappedRes = Flows.run(cappedLoop, FlowContext.of("flow-loop-2", "init"));
        assertTrue(cappedRes.isCompleted());
        assertEquals("iter-2", cappedRes.output());
        assertEquals(2, cappedCount.get());

        // Pre-condition whileLoop skips body when initially false, and nested loop restores outer iteration
        FlowNode skippedWhile = Flows.whileLoop(
                "skipped-while",
                ctx -> false,
                Flows.step("never", ctx -> {
                    throw new AssertionError("Should not run");
                }),
                3
        );
        FlowResult skippedRes = Flows.run(skippedWhile, FlowContext.of("flow-while-1", "unchanged"));
        assertTrue(skippedRes.isCompleted());
        assertEquals("unchanged", skippedRes.output());

        List<String> nestedTrace = new ArrayList<>();
        FlowNode inner = Flows.loop(
                "inner",
                Flows.step("inner-step", ctx -> {
                    nestedTrace.add("inner:" + ctx.loopIteration());
                    return "ok";
                }),
                ctx -> ctx.loopIteration() < 2,
                2
        );
        FlowNode outer = Flows.loop(
                "outer",
                Flows.sequential("outer-seq",
                        Flows.step("before-inner", ctx -> {
                            nestedTrace.add("before:" + ctx.loopIteration());
                            return "b";
                        }),
                        inner,
                        Flows.step("after-inner", ctx -> {
                            nestedTrace.add("after:" + ctx.loopIteration());
                            return "a";
                        })),
                ctx -> ctx.loopIteration() < 2,
                2
        );
        FlowResult nestedRes = Flows.run(outer, FlowContext.of("flow-nested-loop", "start"));
        assertTrue(nestedRes.isCompleted());
        assertEquals(List.of(
                "before:1", "inner:1", "inner:2", "after:1",
                "before:2", "inner:1", "inner:2", "after:2"
        ), nestedTrace);
    }

    @Test
    void sequentialPropagatesSuspendedApprovalAndResumesCleanly() {
        SessionStore store = new InMemorySessionStore();
        AgentTool approveTool = simpleTool("charge_card", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("charged:" + args.get("amount")));
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "charge_card", "{\"amount\":50}")),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Payment complete"),
                    StopReason.END_TURN, new TokenUsage(8, 4, 0, 0), MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tool(approveTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("charge_card").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {

            FlowNode flow = Flows.sequential(
                    "checkout-flow",
                    Flows.agent("pay-agent", runtime)
                            .sessionIsolation(SessionIsolation.ISOLATED)
                            .outputKey("pay")
                            .build(),
                    Flows.step("after-pay", ctx -> "never-reached-until-resume")
            );

            FlowResult suspended = Flows.run(flow, FlowContext.of("flow-suspend-seq", "pay $50"));
            assertTrue(suspended.isSuspended());
            assertNotNull(suspended.pendingApproval());
            assertNotNull(suspended.suspendedSessionId());
            assertNotEquals("flow-suspend-seq", suspended.suspendedSessionId());
            assertEquals("pay-agent", suspended.suspendedNodeName());

            RunResult resumed = runtime.openSession(suspended.suspendedSessionId(), Principal.anonymous())
                    .resumeApproval(suspended.pendingApproval().approvalId(), ApprovalDecision.approveOnce());
            assertEquals("Payment complete", resumed.finalText());
        }
    }

    @Test
    void flowObserverReceivesOrderedLifecycleEventsAndIsolatesObserverExceptions() {
        List<String> log = new CopyOnWriteArrayList<>();
        FlowObserver flakyObserver = new FlowObserver() {
            @Override
            public void onFlowStarted(FlowEvent.FlowStarted event) {
                log.add("FlowStarted:" + event.rootNodeName());
                throw new RuntimeException("observer boom 1");
            }

            @Override
            public void onNodeStarted(FlowEvent.NodeStarted event) {
                log.add("NodeStarted:" + event.nodeKind() + ":" + event.nodeName());
                throw new RuntimeException("observer boom 2");
            }

            @Override
            public void onNodeFinished(FlowEvent.NodeFinished event) {
                log.add("NodeFinished:" + event.nodeKind() + ":" + event.nodeName() + ":" + event.status());
                throw new RuntimeException("observer boom 3");
            }

            @Override
            public void onFlowFinished(FlowEvent.FlowFinished event) {
                log.add("FlowFinished:" + event.rootNodeName() + ":" + event.status());
                throw new RuntimeException("observer boom 4");
            }
        };

        FlowNode flow = Flows.sequential("pipe",
                Flows.step("s1", ctx -> "a"),
                Flows.step("s2", ctx -> "b"));
        FlowResult res = Flows.run(flow, FlowContext.builder("flow-obs-1")
                .observer(flakyObserver)
                .build());
        assertTrue(res.isCompleted());
        assertEquals("b", res.output());
        assertEquals(List.of(
                "FlowStarted:pipe",
                "NodeStarted:sequential:pipe",
                "NodeStarted:step:s1",
                "NodeFinished:step:s1:COMPLETED",
                "NodeStarted:step:s2",
                "NodeFinished:step:s2:COMPLETED",
                "NodeFinished:sequential:pipe:COMPLETED",
                "FlowFinished:pipe:COMPLETED"
        ), log);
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
