package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PermissionModeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void presetsAndPrecedenceRulesEvaluateToolsCorrectly() {
        AgentTool readTool = tool("read_file", true);
        AgentTool writeTool = tool("write_file", false);
        AgentTool defaultTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("legacy_tool", "legacy", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) { return ToolResult.ok("ok"); }
        };
        assertFalse(defaultTool.readOnly(), "AgentTool.readOnly() default must be false");

        PermissionPolicy failClosed = PermissionPolicy.failClosed().build();
        assertEquals(PermissionPolicy.Decision.DENY, failClosed.evaluate(readTool));
        assertEquals(PermissionPolicy.Decision.DENY, failClosed.evaluate(writeTool));
        assertEquals(PermissionPolicy.Decision.DENY, failClosed.evaluate("read_file"));

        PermissionPolicy readOnly = PermissionPolicy.readOnly();
        assertEquals(PermissionPolicy.Decision.ALLOW, readOnly.evaluate(readTool));
        assertEquals(PermissionPolicy.Decision.DENY, readOnly.evaluate(writeTool));
        assertEquals(PermissionPolicy.Decision.DENY, readOnly.evaluate("read_file"));

        PermissionPolicy approvalForWrites = PermissionPolicy.requireApprovalForWrites();
        assertEquals(PermissionPolicy.Decision.ALLOW, approvalForWrites.evaluate(readTool));
        assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, approvalForWrites.evaluate(writeTool));
        assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, approvalForWrites.evaluate("write_file"));

        PermissionPolicy allowAll = PermissionPolicy.allowAll();
        assertEquals(PermissionPolicy.Decision.ALLOW, allowAll.evaluate(readTool));
        assertEquals(PermissionPolicy.Decision.ALLOW, allowAll.evaluate(writeTool));
        assertEquals(PermissionPolicy.Decision.ALLOW, allowAll.evaluate("anything"));

        // Explicit pattern precedence: deny > requireApproval > allow > defaults
        PermissionPolicy custom = PermissionPolicy.failClosed()
                .allowReadOnlyTools()
                .requireApprovalForWrites()
                .allow("write_file")
                .requireApproval("read_file")
                .deny("read_file", "write_file")
                .build();
        assertEquals(PermissionPolicy.Decision.DENY, custom.evaluate(readTool));
        assertEquals(PermissionPolicy.Decision.DENY, custom.evaluate(writeTool));

        PermissionPolicy overrideAllowWrite = PermissionPolicy.failClosed()
                .defaultReadOnlyDecision(PermissionPolicy.Decision.REQUIRE_APPROVAL)
                .defaultWriteDecision(PermissionPolicy.Decision.DENY)
                .allow("write_file")
                .build();
        assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, overrideAllowWrite.evaluate(readTool));
        assertEquals(PermissionPolicy.Decision.ALLOW, overrideAllowWrite.evaluate(writeTool));
    }

    @Test
    void liveSetPermissionPolicyUpdatesVisibleToolsClearsSessionApprovalsAndEmitsEvent() {
        AtomicInteger step = new AtomicInteger();
        AtomicInteger approvalPromptCount = new AtomicInteger();
        AtomicInteger writeExecCount = new AtomicInteger();
        List<List<String>> visibleToolNamesPerStep = new ArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            visibleToolNamesPerStep.add(req.tools().stream().map(ToolSpec::name).sorted().toList());
            int n = step.incrementAndGet();
            if (n == 1) {
                // Run 1 (readOnly): attempt calling both read_doc and write_doc (even though write_doc is hidden)
                return toolUseResponse("c1", "write_doc");
            }
            if (n == 2) {
                return textResponse("denied-in-readonly");
            }
            if (n == 3) {
                // Run 2 (requireApprovalForWrites): call write_doc -> triggers APPROVE_SESSION
                return toolUseResponse("c2", "write_doc");
            }
            if (n == 4) {
                return textResponse("approved-once-for-session");
            }
            if (n == 5) {
                // Run 3 (after setPermissionPolicy reset): call write_doc -> MUST ask approval again!
                return toolUseResponse("c3", "write_doc");
            }
            return textResponse("approved-again-after-switch");
        };

        AgentTool readDoc = tool("read_doc", true);
        AgentTool writeDoc = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("write_doc", "write", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.SEQUENTIAL; }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                writeExecCount.incrementAndGet();
                return ToolResult.ok("written");
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(readDoc, writeDoc)
                .permissionPolicy(PermissionPolicy.readOnly())
                .approvalHandler((req, sig) -> {
                    approvalPromptCount.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .build();

        AgentSession session = runtime.openSession("s-live-perm", Principal.of("u1"));
        List<AgentEvent> events = new ArrayList<>();
        session.subscribe(events::add);

        assertThrows(NullPointerException.class, () -> session.setPermissionPolicy(null));

        // Run 1: readOnly -> write_doc hidden from ToolSpecs & denied if hallucinated
        RunResult r1 = session.prompt("try write");
        assertEquals("denied-in-readonly", r1.finalText());
        assertEquals(List.of("read_doc"), visibleToolNamesPerStep.get(0));
        assertEquals(0, writeExecCount.get());

        // Switch to requireApprovalForWrites
        session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites(), "require_approval_for_writes");
        RunResult r2 = session.prompt("write now");
        assertEquals("approved-once-for-session", r2.finalText());
        assertEquals(List.of("read_doc", "write_doc"), visibleToolNamesPerStep.get(2));
        assertEquals(1, approvalPromptCount.get());
        assertEquals(1, writeExecCount.get());

        // Switch policy again -> sessionApprovedTools MUST be cleared
        session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());
        RunResult r3 = session.prompt("write again");
        assertEquals("approved-again-after-switch", r3.finalText());
        assertEquals(2, approvalPromptCount.get(), "sessionApprovedTools must be cleared on setPermissionPolicy");
        assertEquals(2, writeExecCount.get());

        List<AgentEvent.PermissionPolicyChanged> policyEvents = events.stream()
                .filter(AgentEvent.PermissionPolicyChanged.class::isInstance)
                .map(AgentEvent.PermissionPolicyChanged.class::cast)
                .toList();
        assertEquals(2, policyEvents.size());
        assertEquals("require_approval_for_writes", policyEvents.get(0).modeName());
        assertEquals("custom", policyEvents.get(1).modeName());
    }

    private static ChatResponse toolUseResponse(String callId, String toolName) {
        var msg = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock(callId, toolName, "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(Message.AssistantMessage.text(text), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
    }

    private static AgentTool tool(String name, boolean readOnly) {
        ToolSpec spec = new ToolSpec(name, name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public ToolExecutionMode executionMode() {
                return readOnly ? ToolExecutionMode.PARALLEL_SAFE : ToolExecutionMode.SEQUENTIAL;
            }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok(name);
            }
        };
    }
}
