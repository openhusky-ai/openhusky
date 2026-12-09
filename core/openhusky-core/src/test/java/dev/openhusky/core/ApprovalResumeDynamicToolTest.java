package dev.openhusky.core;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ApprovalResumeDynamicToolTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    private static ToolSpec noArgsSpec(String name, String desc) {
        return new ToolSpec(name, desc, ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
    }

    @Test
    void crossPodSuspendResumeReResolvesDynamicToolAndExecutesRemainingCalls() {
        InMemorySessionStore sharedStore = new InMemorySessionStore();
        AtomicBoolean deployExecuted = new AtomicBoolean(false);
        AtomicBoolean notifyExecuted = new AtomicBoolean(false);

        AgentTool dynDeploy = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("dyn_deploy", "deploy"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                deployExecuted.set(true);
                return ToolResult.ok("deployed-v2");
            }
        };
        AgentTool dynNotify = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("dyn_notify", "notify"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                notifyExecuted.set(true);
                return ToolResult.ok("notified");
            }
        };

        // Pod 1: emits 2 dynamic tool calls; dyn_deploy suspends for HITL approval
        LlmProvider pod1Llm = (req, sig, onEvent) -> {
            var am = new Message.AssistantMessage(
                    List.of(
                            new ContentBlock.ToolCallBlock("c1", "dyn_deploy", "{}"),
                            new ContentBlock.ToolCallBlock("c2", "dyn_notify", "{}")
                    ),
                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
            return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .requireApproval("dyn_deploy")
                .allow("dyn_notify")
                .build();

        AgentRuntime pod1 = AgentRuntime.builder()
                .provider(pod1Llm)
                .model(MODEL)
                .sessionStore(sharedStore)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(policy)
                .toolProvider(ctx -> List.of(dynDeploy, dynNotify))
                .build();

        RunResult suspended = pod1.openSession("s-hitl-1", Principal.of("alice")).prompt("deploy now");
        assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
        assertTrue(suspended.pendingApproval().isPresent());
        assertFalse(deployExecuted.get());
        assertFalse(notifyExecuted.get());

        // Pod 2: brand new AgentRuntime sharing only SessionStore; resumes approval cleanly
        LlmProvider pod2Llm = (req, sig, onEvent) -> {
            List<ContentBlock.ToolResultBlock> toolResults = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .toList();
            assertEquals(2, toolResults.size());
            assertEquals("deployed-v2", toolResults.get(0).plainText());
            assertEquals("notified", toolResults.get(1).plainText());
            return new ChatResponse(Message.AssistantMessage.text("Deployment complete"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime pod2 = AgentRuntime.builder()
                .provider(pod2Llm)
                .model(MODEL)
                .sessionStore(sharedStore)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(policy)
                .toolProvider(ctx -> List.of(dynDeploy, dynNotify))
                .build();

        AgentSession pod2Session = pod2.openSession("s-hitl-1", Principal.of("alice"));
        RunResult resumed = pod2Session.resumeApproval(
                suspended.pendingApproval().orElseThrow().approvalId(), ApprovalDecision.approveOnce());

        assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
        assertEquals("Deployment complete", resumed.finalText());
        assertTrue(deployExecuted.get());
        assertTrue(notifyExecuted.get());
    }

    @Test
    void crossPodSuspendResumeDegradesGracefullyWhenDynamicToolGoesOffline() {
        InMemorySessionStore sharedStore = new InMemorySessionStore();
        AtomicBoolean remainingExecuted = new AtomicBoolean(false);

        AgentTool dynEphemeral = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("ephemeral_tool", "ephemeral"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                fail("Offline tool must never execute");
                return ToolResult.ok("nope");
            }
        };
        AgentTool staticFollowup = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("static_followup", "followup"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                remainingExecuted.set(true);
                return ToolResult.ok("followup-ok");
            }
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .requireApproval("ephemeral_tool")
                .allow("static_followup")
                .build();

        LlmProvider pod1Llm = (req, sig, onEvent) -> {
            var am = new Message.AssistantMessage(
                    List.of(
                            new ContentBlock.ToolCallBlock("c1", "ephemeral_tool", "{}"),
                            new ContentBlock.ToolCallBlock("c2", "static_followup", "{}")
                    ),
                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
            return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime pod1 = AgentRuntime.builder()
                .provider(pod1Llm)
                .model(MODEL)
                .sessionStore(sharedStore)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(policy)
                .tool(staticFollowup)
                .build();

        RunResult suspended = pod1.openSession("s-hitl-offline", Principal.of("alice"))
                .prompt("run both", RunOptions.builder().extraTool(dynEphemeral).build(), null);
        assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());

        // Pod 2 resumes WITHOUT ephemeral_tool (e.g., MCP disconnected or extraTool omitted on resume)
        AtomicInteger pod2Step = new AtomicInteger();
        List<ContentBlock.ToolResultBlock> sawToolResults = new ArrayList<>();
        LlmProvider pod2Llm = (req, sig, onEvent) -> {
            pod2Step.incrementAndGet();
            req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .forEach(sawToolResults::add);
            return new ChatResponse(Message.AssistantMessage.text("Handled offline tool"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime pod2 = AgentRuntime.builder()
                .provider(pod2Llm)
                .model(MODEL)
                .sessionStore(sharedStore)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(policy)
                .tool(staticFollowup)
                .build();

        List<AgentEvent> events = new ArrayList<>();
        AgentSession pod2Session = pod2.openSession("s-hitl-offline", Principal.of("alice"));
        RunResult resumed = pod2Session.resumeApproval(
                suspended.pendingApproval().orElseThrow().approvalId(),
                ApprovalDecision.approveOnce(),
                RunOptions.empty(),
                null,
                events::add);

        assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
        assertEquals("Handled offline tool", resumed.finalText());
        assertEquals(1, pod2Step.get());
        assertTrue(remainingExecuted.get(), "Remaining tool calls must still execute to preserve tool pairing");
        assertTrue(sharedStore.loadHead("s-hitl-offline").orElseThrow().snapshot().activePendingApproval().isEmpty(),
                "PendingApprovalEntry must transition to RESOLVED");

        // Verify ApprovalResolved(approved=false) event emitted
        AgentEvent.ApprovalResolved resolvedEvt = events.stream()
                .filter(AgentEvent.ApprovalResolved.class::isInstance)
                .map(AgentEvent.ApprovalResolved.class::cast)
                .findFirst()
                .orElseThrow();
        assertFalse(resolvedEvt.approved());
        assertTrue(resolvedEvt.reason().contains("no longer available upon approval resume"));

        // Verify exact ToolCallBlock/ToolResultBlock pairing
        assertEquals(2, sawToolResults.size());
        assertEquals("c1", sawToolResults.get(0).toolCallId());
        assertTrue(sawToolResults.get(0).isError());
        assertTrue(sawToolResults.get(0).plainText().contains("no longer available upon approval resume"));
        assertEquals("c2", sawToolResults.get(1).toolCallId());
        assertFalse(sawToolResults.get(1).isError());
        assertEquals("followup-ok", sawToolResults.get(1).plainText());
    }
}
