package io.github.huskyruntime.core;

import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.subagent.SubagentTool;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.InMemorySessionStore;
import io.github.huskyruntime.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SubagentToolTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void freshAndInheritedHistoryLineageAndProgressForwarding() {
        InMemorySessionStore store = new InMemorySessionStore();

        LlmProvider childProvider = (req, sig, onEvent) -> {
            // When inheritHistory=true, child sees parent's earlier message
            boolean sawParentContext = req.messages().stream()
                    .anyMatch(m -> m.plainText().contains("Parent context secret"));
            String reply = sawParentContext ? "saw-parent-history" : "fresh-only";
            return new ChatResponse(Message.AssistantMessage.text(reply),
                    StopReason.END_TURN, new TokenUsage(20, 10, 0, 0), MODEL.id());
        };

        AgentRuntime childRuntime = AgentRuntime.builder()
                .provider(childProvider)
                .model(MODEL)
                .sessionStore(store)
                .build();

        SubagentTool freshSub = SubagentTool.builder("delegate_fresh", "Fresh subagent", childRuntime)
                .inheritHistory(false)
                .build();
        SubagentTool forkSub = SubagentTool.builder("delegate_fork", "Forking subagent", childRuntime)
                .inheritHistory(true)
                .build();

        assertEquals(ToolExecutionMode.PARALLEL_SAFE, freshSub.executionMode());

        AtomicInteger parentStep = new AtomicInteger();
        LlmProvider parentProvider = (req, sig, onEvent) -> {
            int n = parentStep.incrementAndGet();
            if (n == 1) {
                return new ChatResponse(Message.AssistantMessage.text("Noted: Parent context secret"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            if (n == 2) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("t1", "delegate_fresh", "{\"task\":\"do fresh\"}"),
                                new ContentBlock.ToolCallBlock("t2", "delegate_fork", "{\"task\":\"do forked\"}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            String toolText = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .map(ContentBlock.ToolResultBlock::plainText)
                    .reduce("", (a, b) -> a + "|" + b);
            return new ChatResponse(Message.AssistantMessage.text("Parent summary:" + toolText),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(MODEL)
                .sessionStore(store)
                .tools(freshSub, forkSub)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession parent = parentRuntime.openSession("parent-1", Principal.of("user-7"));
        parent.prompt("Remember Parent context secret");

        List<AgentEvent> events = new ArrayList<>();
        RunResult result = parent.prompt("Run both subagents", events::add);

        assertTrue(result.finalText().contains("fresh-only"));
        assertTrue(result.finalText().contains("saw-parent-history"));

        // Verify progress forwarding from child TurnFinished
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallProgress p
                && p.message().contains("finished turn 1")));

        // Verify ToolCallFinished details include childSessionId and token metrics
        List<AgentEvent.ToolCallFinished> finishes = events.stream()
                .filter(AgentEvent.ToolCallFinished.class::isInstance)
                .map(AgentEvent.ToolCallFinished.class::cast)
                .toList();
        assertEquals(2, finishes.size());
        for (AgentEvent.ToolCallFinished fin : finishes) {
            String childId = (String) fin.details().get("childSessionId");
            assertNotNull(childId);
            SessionHeader childHeader = store.getHeader(childId).orElseThrow();
            assertEquals("parent-1", childHeader.parentSessionId());
            assertEquals(20, fin.details().get("inputTokens"));
            assertEquals(10, fin.details().get("outputTokens"));
        }
    }

    @Test
    void parallelSubagentsRunConcurrentlyAndEnforceDepthAndAbortPropagation() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch releaseChildren = new CountDownLatch(1);

        LlmProvider barrierChild = (req, sig, onEvent) -> {
            bothStarted.countDown();
            try {
                // Will fail test if children didn't actually run concurrently on virtual threads!
                assertTrue(bothStarted.await(3, TimeUnit.SECONDS), "Subagents must run concurrently");
                releaseChildren.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("concurrent-ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime childRuntime = AgentRuntime.builder()
                .provider(barrierChild)
                .model(MODEL)
                .sessionStore(store)
                .build();
        SubagentTool sub = SubagentTool.builder("worker", "concurrent worker", childRuntime).build();

        AtomicInteger parentStep = new AtomicInteger();
        LlmProvider parentProvider = (req, sig, onEvent) -> {
            if (parentStep.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("w1", "worker", "{\"task\":\"a\"}"),
                                new ContentBlock.ToolCallBlock("w2", "worker", "{\"task\":\"b\"}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(MODEL)
                .sessionStore(store)
                .tool(sub)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        releaseChildren.countDown();
        RunResult parallelResult = parentRuntime.openSession("p-conc", Principal.anonymous()).prompt("go");
        assertEquals("done", parallelResult.finalText());

        // Max delegation depth guard
        SubagentTool depthLimited = SubagentTool.builder("deep", "deep", childRuntime)
                .maxDelegationDepth(2)
                .build();
        var atLimitCtx = new io.github.huskyruntime.core.tool.ToolContext(
                "s", "r", "c", Principal.anonymous(), null, null,
                Map.of(SubagentTool.ATTR_DELEGATION_DEPTH, 2));
        var depthErr = depthLimited.execute(atLimitCtx, Map.of("task", "nested"));
        assertTrue(depthErr.isError());
        assertTrue(depthErr.plainText().contains("Maximum subagent delegation depth (2) exceeded"));

        // Linked AbortSignal parent-to-child cancellation
        CountDownLatch childEntered = new CountDownLatch(1);
        LlmProvider waitingChild = (req, sig, onEvent) -> {
            childEntered.countDown();
            while (!sig.isAborted()) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            sig.throwIfAborted();
            return new ChatResponse(Message.AssistantMessage.text("never"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime slowChildRuntime = AgentRuntime.builder()
                .provider(waitingChild)
                .model(MODEL)
                .sessionStore(store)
                .build();
        SubagentTool abortableSub = SubagentTool.builder("slow_sub", "slow", slowChildRuntime).build();

        LlmProvider abortParentProvider = (req, sig, onEvent) -> new ChatResponse(new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("s1", "slow_sub", "{\"task\":\"wait\"}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

        AgentRuntime abortParentRuntime = AgentRuntime.builder()
                .provider(abortParentProvider)
                .model(MODEL)
                .sessionStore(store)
                .tool(abortableSub)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession abortSession = abortParentRuntime.openSession("p-abort", Principal.anonymous());
        Thread aborter = Thread.ofVirtual().start(() -> {
            try {
                if (childEntered.await(3, TimeUnit.SECONDS)) {
                    abortSession.abort("stop parent and child");
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        RunResult abortedRun = abortSession.prompt("start");
        aborter.join(2000);
        assertEquals(StopReason.ABORTED, abortedRun.stopReason());
    }

    @Test
    void readOnlyAutoInferenceRespectsChildToolsAndParentReadOnlyPolicy() {
        InMemorySessionStore store = new InMemorySessionStore();
        LlmProvider echoProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        AgentTool roTool = dummyTool("inspect_code", true);
        AgentTool rwTool = dummyTool("edit_code", false);

        AgentRuntime roChildRuntime = AgentRuntime.builder()
                .provider(echoProvider)
                .model(MODEL)
                .sessionStore(store)
                .tool(roTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentRuntime rwChildRuntime = AgentRuntime.builder()
                .provider(echoProvider)
                .model(MODEL)
                .sessionStore(store)
                .tools(roTool, rwTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentRuntime rwDeniedByChildPolicyRuntime = AgentRuntime.builder()
                .provider(echoProvider)
                .model(MODEL)
                .sessionStore(store)
                .tools(roTool, rwTool)
                .permissionPolicy(PermissionPolicy.readOnly())
                .build();

        SubagentTool roSub = SubagentTool.builder("research_sub", "read-only researcher", roChildRuntime).build();
        SubagentTool rwSub = SubagentTool.builder("writer_sub", "writer subagent", rwChildRuntime).build();
        SubagentTool gatedRoSub = SubagentTool.builder("gated_ro_sub", "read-only via policy", rwDeniedByChildPolicyRuntime).build();
        SubagentTool forcedRwSub = SubagentTool.builder("forced_rw_sub", "explicit override", roChildRuntime)
                .readOnly(false)
                .build();

        assertTrue(roSub.readOnly());
        assertFalse(rwSub.readOnly());
        assertTrue(gatedRoSub.readOnly());
        assertFalse(forcedRwSub.readOnly());

        // Under PermissionPolicy.readOnly(), parent sees ONLY read-only subagents
        List<String> visibleTools = new ArrayList<>();
        LlmProvider parentProvider = (req, sig, onEvent) -> {
            visibleTools.clear();
            req.tools().stream().map(ToolSpec::name).sorted().forEach(visibleTools::add);
            return new ChatResponse(Message.AssistantMessage.text("checked"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(MODEL)
                .sessionStore(store)
                .tools(roSub, rwSub, gatedRoSub, forcedRwSub)
                .permissionPolicy(PermissionPolicy.readOnly())
                .build();

        parentRuntime.openSession("p-ro", Principal.anonymous()).prompt("list tools");
        assertEquals(List.of("gated_ro_sub", "research_sub"), visibleTools);
    }

    @Test
    void sessionIdResumePreservesChildConversationAcrossTurnsAndEnforcesLineage() {
        InMemorySessionStore store = new InMemorySessionStore();

        LlmProvider memoryChildProvider = (req, sig, onEvent) -> {
            boolean remembersSecret = req.messages().stream()
                    .anyMatch(m -> m.plainText().contains("CODEWORD_99"));
            String reply = remembersSecret
                    ? "remembered:CODEWORD_99"
                    : "stored:" + req.messages().getLast().plainText();
            return new ChatResponse(Message.AssistantMessage.text(reply),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime childRuntime = AgentRuntime.builder()
                .provider(memoryChildProvider)
                .model(MODEL)
                .sessionStore(store)
                .build();

        SubagentTool worker = SubagentTool.builder("memory_worker", "Stateful worker", childRuntime).build();

        ToolContext parentCtx = new ToolContext(
                "parent-resume", "run-1", "tc-1", Principal.of("alice"), null, null, Map.of());

        // Turn 1: fresh child session
        ToolResult turn1 = worker.execute(parentCtx, Map.of("task", "Remember CODEWORD_99"));
        assertFalse(turn1.isError());
        String childSessionId = (String) turn1.details().get("childSessionId");
        assertNotNull(childSessionId);
        assertEquals(false, turn1.details().get("resumed"));
        assertTrue(turn1.plainText().contains("[childSessionId=" + childSessionId + "]"));

        // Turn 2: resume same child session via session_id
        ToolResult turn2 = worker.execute(parentCtx, Map.of(
                "task", "What was the codeword?",
                "session_id", childSessionId));
        assertFalse(turn2.isError());
        assertEquals(childSessionId, turn2.details().get("childSessionId"));
        assertEquals(true, turn2.details().get("resumed"));
        assertTrue(turn2.plainText().contains("remembered:CODEWORD_99"));

        // Unknown session_id returns clean error
        ToolResult unknown = worker.execute(parentCtx, Map.of(
                "task", "hi", "session_id", "does-not-exist"));
        assertTrue(unknown.isError());
        assertTrue(unknown.plainText().contains("Unknown subagent session_id"));

        // Cross-principal resume is rejected
        ToolContext otherUserCtx = new ToolContext(
                "parent-resume", "run-2", "tc-2", Principal.of("bob"), null, null, Map.of());
        ToolResult wrongPrincipal = worker.execute(otherUserCtx, Map.of(
                "task", "steal", "session_id", childSessionId));
        assertTrue(wrongPrincipal.isError());
        assertTrue(wrongPrincipal.plainText().contains("different principal"));

        // Cross-parent-session resume is rejected
        ToolContext otherParentCtx = new ToolContext(
                "other-parent", "run-3", "tc-3", Principal.of("alice"), null, null, Map.of());
        ToolResult wrongParent = worker.execute(otherParentCtx, Map.of(
                "task", "steal", "session_id", childSessionId));
        assertTrue(wrongParent.isError());
        assertTrue(wrongParent.plainText().contains("different parent session"));

        // Resuming the parent's own root session (parentSessionId == null) is also rejected
        store.create(SessionHeader.builder("parent-resume").principalId("alice").build());
        ToolResult selfResume = worker.execute(parentCtx, Map.of(
                "task", "hijack parent", "session_id", "parent-resume"));
        assertTrue(selfResume.isError());
        assertTrue(selfResume.plainText().contains("different parent session"));
    }

    private static AgentTool dummyTool(String name, boolean readOnly) {
        ToolSpec spec = new ToolSpec(name, name, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("ok");
            }
        };
    }
}
