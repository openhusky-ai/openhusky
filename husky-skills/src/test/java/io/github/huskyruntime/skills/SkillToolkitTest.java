package io.github.huskyruntime.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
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

class SkillToolkitTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void toolsAreReadOnlyParallelSafeAndSupportOptionalWorkspaceLocation() {
        SkillRegistry registry = SkillRegistry.builder()
                .addClasspath("test-skills")
                .build();

        List<AgentTool> defaultTools = SkillToolkit.tools(registry);
        assertEquals(2, defaultTools.size());
        for (AgentTool tool : defaultTools) {
            assertTrue(tool.readOnly(), tool.spec().name() + " must be readOnly");
            assertEquals(ToolExecutionMode.PARALLEL_SAFE, tool.executionMode());
        }

        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());
        AgentTool loadSkill = defaultTools.get(0);
        AgentTool readResource = defaultTools.get(1);

        // Default mode omits <skill_location>
        ToolResult loaded = loadSkill.execute(ctx, Map.of("name", "return-policy"));
        assertFalse(loaded.isError());
        assertFalse(loaded.plainText().contains("<skill_location>"));
        assertTrue(loaded.plainText().contains("Return & Refund SOP"));
        assertTrue(loaded.plainText().contains("references/refund-matrix.md"));
        assertEquals("return-policy", loaded.details().get("skillName"));
        assertEquals(1, loaded.details().get("resourceCount"));

        // Unknown skill returns clean error listing available skills
        ToolResult unknown = loadSkill.execute(ctx, Map.of("name", "missing-skill"));
        assertTrue(unknown.isError());
        assertTrue(unknown.plainText().contains("return-policy"));

        // read_skill_resource reads nested file and blocks traversal cleanly
        ToolResult ref = readResource.execute(ctx, Map.of(
                "skill_name", "return-policy",
                "path", "references/refund-matrix.md"
        ));
        assertFalse(ref.isError());
        assertTrue(ref.plainText().contains("Electronics"));

        ToolResult traversal = readResource.execute(ctx, Map.of(
                "skill_name", "return-policy",
                "path", "../secret.txt"
        ));
        assertTrue(traversal.isError());

        // Configured workspacePathResolver emits <skill_location>
        AgentTool mountedLoad = SkillToolkit.builder(registry)
                .workspacePathResolver(meta -> "/skills/" + meta.name())
                .build()
                .get(0);
        ToolResult mountedRes = mountedLoad.execute(ctx, Map.of("name", "return-policy"));
        assertTrue(mountedRes.plainText().contains("<skill_location>/skills/return-policy</skill_location>"));
        assertEquals("/skills/return-policy", mountedRes.details().get("workspaceLocation"));
    }

    @Test
    void progressiveDisclosureEndToEndWithLivePermissionModeSwitching() {
        SkillRegistry registry = SkillRegistry.builder()
                .addClasspath("test-skills")
                .build();

        AtomicInteger step = new AtomicInteger();
        AtomicInteger refundExecCount = new AtomicInteger();
        AtomicInteger approvalCount = new AtomicInteger();
        List<List<String>> visibleToolsPerStep = new ArrayList<>();

        LlmProvider scriptedLlm = (req, sig, onEvent) -> {
            visibleToolsPerStep.add(req.tools().stream().map(ToolSpec::name).sorted().toList());
            int n = step.incrementAndGet();
            return switch (n) {
                case 1 -> {
                    assertTrue(req.systemPrompt().contains("<available_skills>"));
                    assertTrue(req.systemPrompt().contains("<name>return-policy</name>"));
                    yield toolCall("c1", "load_skill", "{\"name\":\"return-policy\"}");
                }
                case 2 -> toolCall("c2", "read_skill_resource",
                        "{\"skill_name\":\"return-policy\",\"path\":\"references/refund-matrix.md\"}");
                case 3 -> {
                    boolean sawMatrix = req.messages().stream()
                            .filter(Message.ToolMessage.class::isInstance)
                            .map(Message.ToolMessage.class::cast)
                            .flatMap(tm -> tm.toolResults().stream())
                            .anyMatch(tr -> tr.plainText().contains("Footwear"));
                    assertTrue(sawMatrix);
                    yield textReply("Footwear returns have 30 days and 0% fee.");
                }
                case 4 -> toolCall("c3", "issue_refund", "{\"orderId\":\"ORD-1\"}");
                case 5 -> textReply("Refund processed after approval.");
                default -> textReply("unexpected");
            };
        };

        AgentTool issueRefund = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("issue_refund", "Issues refund",
                    MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                refundExecCount.incrementAndGet();
                return ToolResult.ok("REFUND-OK");
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scriptedLlm)
                .model(TEST_MODEL)
                .systemPromptSupplier(SkillContextComposer.builder()
                        .baseSystemPrompt("You are a customer support agent.")
                        .skillRegistry(registry)
                        .build())
                .tools(SkillToolkit.tools(registry))
                .tool(issueRefund)
                .permissionPolicy(PermissionPolicy.readOnly())
                .approvalHandler((req, sig) -> {
                    approvalCount.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .build();

        AgentSession session = runtime.openSession("s-skills-e2e", Principal.of("buyer-1"));
        List<AgentEvent> events = new ArrayList<>();
        session.subscribe(events::add);

        // Turn 1 under PermissionPolicy.readOnly(): issue_refund hidden, load_skill & read_skill_resource allowed
        RunResult r1 = session.prompt("What is the return policy for shoes?");
        assertEquals("Footwear returns have 30 days and 0% fee.", r1.finalText());
        assertEquals(List.of("load_skill", "read_skill_resource"), visibleToolsPerStep.get(0));
        assertEquals(0, refundExecCount.get());

        // Live switch to requireApprovalForWrites -> issue_refund becomes visible and asks approval
        session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites(), "require_approval_for_writes");
        RunResult r2 = session.prompt("Please refund ORD-1");
        assertEquals("Refund processed after approval.", r2.finalText());
        assertEquals(List.of("issue_refund", "load_skill", "read_skill_resource"), visibleToolsPerStep.get(3));
        assertEquals(1, approvalCount.get());
        assertEquals(1, refundExecCount.get());
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.PermissionPolicyChanged ppc
                && "require_approval_for_writes".equals(ppc.modeName())));
    }

    private static ChatResponse toolCall(String callId, String name, String argsJson) {
        var msg = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock(callId, name, argsJson)),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
    }

    private static ChatResponse textReply(String text) {
        return new ChatResponse(Message.AssistantMessage.text(text), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
    }
}
