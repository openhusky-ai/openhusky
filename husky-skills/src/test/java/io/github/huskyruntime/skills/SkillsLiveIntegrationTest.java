package io.github.huskyruntime.skills;

import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.Providers;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.Tool;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolParam;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live end-to-end verification of {@code husky-skills} Progressive Disclosure ({@code load_skill}
 * + {@code read_skill_resource}) and live {@link AgentSession#setPermissionPolicy} mode switching
 * backed by real Google Gemini 4 Hydrogen.
 */
@Tag("live")
class SkillsLiveIntegrationTest {

    private static final String RETURN_POLICY_SKILL = """
            ---
            name: return-policy
            description: Authoritative e-commerce return, exchange, and refund eligibility SOP. Use whenever a customer asks about return windows, VIP refund codes, or processing refunds.
            metadata:
              owner: customer-ops
              version: "2.0"
            ---

            # Return & Refund SOP

            1. Always inspect `references/refund-matrix.md` using `read_skill_resource` before quoting any tier return window or approval code.
            2. Always quote the exact `approval_code` from the matrix when answering tier eligibility questions.
            3. When a customer asks to actually issue a refund, call the `issue_refund` tool with the order ID and exact approval code.
            """;

    private static final String REFUND_MATRIX = """
            # Refund Tier Matrix

            | Tier | Window | Approval Code |
            | --- | --- | --- |
            | STANDARD | 7 days | STD-7D-CODE11 |
            | VIP_GOLD | 30 days | VIP-GOLD-30D-CODE99 |
            """;

    public static final class RefundService {
        private final List<String> executedRefunds = new CopyOnWriteArrayList<>();

        @Tool(
                name = "issue_refund",
                description = "Issues an actual monetary refund for an order using a valid SOP approval code.",
                mode = ToolExecutionMode.SEQUENTIAL,
                readOnly = false
        )
        public ToolResult issueRefund(
                @ToolParam(description = "Order ID") String orderId,
                @ToolParam(description = "SOP approval code from refund matrix") String approvalCode
        ) {
            executedRefunds.add(orderId + ":" + approvalCode);
            return ToolResult.ok("Refund issued for " + orderId + " under code " + approvalCode);
        }
    }

    @Test
    void liveGeminiProgressiveSkillDisclosureAndMidSessionPermissionSwitch() {
        String googleKey = System.getenv("GOOGLE_AI_STUDIO_API_KEY");
        Assumptions.assumeTrue(googleKey != null && !googleKey.isBlank(), "GOOGLE_AI_STUDIO_API_KEY not set");

        SkillRegistry registry = SkillRegistry.builder()
                .addSkill(RETURN_POLICY_SKILL, Map.of("references/refund-matrix.md", REFUND_MATRIX))
                .build();

        RefundService refundService = new RefundService();
        List<String> approvalRequestedTools = new CopyOnWriteArrayList<>();

        ModelSpec hydrogen = new ModelSpec(
                "gemini-4-hydrogen", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, new ModelSpec.Capabilities(true, true, true, true), ModelSpec.Pricing.ZERO);

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(LlmClient.of(Providers.gemini(googleKey)))
                .model(hydrogen)
                .reasoningEffort(ReasoningEffort.LOW)
                .maxOutputTokens(2048)
                .systemPromptSupplier(SkillContextComposer.builder()
                        .baseSystemPrompt("You are a concise e-commerce support assistant. Follow all loaded skills strictly.")
                        .skillRegistry(registry)
                        .build())
                .tools(SkillToolkit.tools(registry))
                .toolsFrom(refundService)
                .permissionPolicy(PermissionPolicy.readOnly())
                .approvalHandler((req, sig) -> {
                    approvalRequestedTools.add(req.toolName());
                    return ApprovalDecision.approveOnce();
                })
                .build();

        AgentSession session = runtime.openSession();
        List<AgentEvent> allEvents = new ArrayList<>();
        session.subscribe(allEvents::add);

        // Turn 1: Read-only mode — model discovers return-policy skill, loads it, reads references/refund-matrix.md
        RunResult turn1 = session.prompt(
                "I am a VIP_GOLD member. What is my return window and exact approval code? Check the official SOP first.");
        String reply1 = turn1.finalMessage().plainText();
        List<String> turn1Tools = allEvents.stream()
                .filter(e -> e instanceof AgentEvent.ToolCallStarted)
                .map(e -> ((AgentEvent.ToolCallStarted) e).toolName())
                .toList();

        System.out.printf("[LIVE][Skills Turn 1] tools=%s reply=%s%n", turn1Tools, reply1.trim());

        assertTrue(turn1Tools.contains("load_skill"), "Expected model to call load_skill, got: " + turn1Tools);
        assertTrue(turn1Tools.contains("read_skill_resource"), "Expected model to call read_skill_resource, got: " + turn1Tools);
        assertFalse(turn1Tools.contains("issue_refund"), "Write tool must not be called in read-only mode");
        assertTrue(reply1.contains("VIP-GOLD-30D-CODE99"), "Reply should contain exact code from reference file: " + reply1);
        assertTrue(reply1.contains("30"), "Reply should mention 30-day window: " + reply1);

        // Switch live mid-session to requireApprovalForWrites()
        session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites(), "require-approval-for-writes");
        assertTrue(allEvents.stream().anyMatch(e -> e instanceof AgentEvent.PermissionPolicyChanged ppc
                && "require-approval-for-writes".equals(ppc.modeName())));

        // Turn 2: Now write tool is visible and gated by ApprovalHandler
        RunResult turn2 = session.prompt(
                "Great, please issue the refund now for order ORD-8899 using the VIP_GOLD approval code.");
        String reply2 = turn2.finalMessage().plainText();

        System.out.printf("[LIVE][Skills Turn 2] approvals=%s refunds=%s reply=%s%n",
                approvalRequestedTools, refundService.executedRefunds, reply2.trim());

        assertTrue(approvalRequestedTools.contains("issue_refund"),
                "Write tool must trigger ApprovalHandler under requireApprovalForWrites()");
        assertEquals(1, refundService.executedRefunds.size());
        assertTrue(refundService.executedRefunds.getFirst().contains("ORD-8899"));
        assertTrue(refundService.executedRefunds.getFirst().contains("VIP-GOLD-30D-CODE99"));
    }
}
