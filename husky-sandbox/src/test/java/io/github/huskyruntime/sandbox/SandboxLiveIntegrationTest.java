package io.github.huskyruntime.sandbox;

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
import io.github.huskyruntime.skills.SkillContextComposer;
import io.github.huskyruntime.skills.SkillRegistry;
import io.github.huskyruntime.skills.SkillToolkit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live end-to-end verification combining {@code husky-skills} (Control Plane) and
 * {@code husky-sandbox} (Execution Plane) inside {@code husky-core} backed by real
 * Google Gemini 4 Hydrogen:
 * <ol>
 *   <li>Mounts an in-memory skill bundle (including {@code scripts/calc_quote.sh}) into an ephemeral sandbox</li>
 *   <li>Model discovers &amp; activates the skill via {@code load_skill} (read-only, zero approval)</li>
 *   <li>Model runs the mounted script via {@code shell_exec}, writes {@code quote.txt} via {@code write_file},
 *       and updates {@code DRAFT -> FINAL} via {@code edit_file} under {@code PermissionPolicy.requireApprovalForWrites()}</li>
 * </ol>
 */
@Tag("live")
class SandboxLiveIntegrationTest {

    private static final String QUOTE_SKILL = """
            ---
            name: quote-calculator
            description: Computes deterministic enterprise quotes by running the bundled shell script. Use whenever asked to calculate a quote.
            ---

            # Quote Calculator SOP

            1. Run `sh .skills/quote-calculator/scripts/calc_quote.sh <quantity>` using `shell_exec` to compute the authoritative quote total. Never compute it in your head.
            2. Write the result to `quote.txt` using `write_file` in the exact format:
               ```
               STATUS=DRAFT
               TOTAL=<number>
               ```
            3. If the user asks to finalize the quote, use `edit_file` on `quote.txt` to change `STATUS=DRAFT` to `STATUS=FINAL`.
            """;

    private static final String CALC_SCRIPT = """
            #!/bin/sh
            QTY="$1"
            TOTAL=$((QTY * 17 + 42))
            echo "QUOTE_TOTAL=${TOTAL}"
            """;

    @Test
    void liveGeminiRunsMountedSkillScriptAndEditsWorkspaceFileUnderApprovalPolicy() {
        String googleKey = System.getenv("GOOGLE_AI_STUDIO_API_KEY");
        Assumptions.assumeTrue(googleKey != null && !googleKey.isBlank(), "GOOGLE_AI_STUDIO_API_KEY not set");

        SkillRegistry skills = SkillRegistry.builder()
                .addSkill(QUOTE_SKILL, Map.of("scripts/calc_quote.sh", CALC_SCRIPT))
                .build();

        ModelSpec hydrogen = new ModelSpec(
                "gemini-4-hydrogen", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, new ModelSpec.Capabilities(true, true, true, true), ModelSpec.Pricing.ZERO);

        List<String> approvedTools = new CopyOnWriteArrayList<>();

        try (AgentSandbox sandbox = LocalHostSandbox.ephemeral()) {
            // Mount skill bundle (SKILL.md + scripts/calc_quote.sh) into sandbox .skills/
            sandbox.mountBundles(".skills", skills.exportAllFiles());

            AgentRuntime runtime = AgentRuntime.builder()
                    .llmClient(LlmClient.of(Providers.gemini(googleKey)))
                    .model(hydrogen)
                    .reasoningEffort(ReasoningEffort.LOW)
                    .maxOutputTokens(2048)
                    .systemPromptSupplier(SkillContextComposer.builder()
                            .baseSystemPrompt("You are a precise enterprise operations agent. Always follow loaded skills exactly.")
                            .skillRegistry(skills)
                            .build())
                    .tools(SkillToolkit.builder(skills)
                            .workspacePathResolver(meta -> ".skills/" + meta.name())
                            .build())
                    .tools(SandboxToolkit.tools(sandbox))
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalHandler((req, sig) -> {
                        approvedTools.add(req.toolName());
                        return ApprovalDecision.approveOnce();
                    })
                    .build();

            AgentSession session = runtime.openSession();
            List<AgentEvent> events = new ArrayList<>();
            session.subscribe(events::add);

            RunResult result = session.prompt(
                    "Use the quote-calculator skill to calculate the quote for quantity 23, write the draft quote to quote.txt, and then finalize quote.txt by changing STATUS=DRAFT to STATUS=FINAL.");

            List<String> toolsCalled = events.stream()
                    .filter(e -> e instanceof AgentEvent.ToolCallStarted)
                    .map(e -> ((AgentEvent.ToolCallStarted) e).toolName())
                    .toList();

            String finalQuote = new String(sandbox.readBytes("quote.txt", 4096), StandardCharsets.UTF_8);

            System.out.printf("[LIVE][Skills+Sandbox] toolsCalled=%s approved=%s quote.txt=%s reply=%s%n",
                    toolsCalled, approvedTools, finalQuote.replace("\n", "\\n"),
                    result.finalMessage().plainText().trim());

            assertTrue(toolsCalled.contains("load_skill"), "Expected load_skill: " + toolsCalled);
            assertTrue(toolsCalled.contains("shell_exec"), "Expected shell_exec: " + toolsCalled);
            assertTrue(toolsCalled.contains("write_file"), "Expected write_file: " + toolsCalled);
            assertTrue(toolsCalled.contains("edit_file"), "Expected edit_file: " + toolsCalled);

            // Read-only load_skill must NOT require approval; write/exec tools MUST require approval
            assertFalse(approvedTools.contains("load_skill"), "Read-only load_skill should not need approval");
            assertTrue(approvedTools.contains("shell_exec"), "shell_exec must require approval");
            assertTrue(approvedTools.contains("write_file"), "write_file must require approval");
            assertTrue(approvedTools.contains("edit_file"), "edit_file must require approval");

            // 23 * 17 + 42 = 433
            assertTrue(finalQuote.contains("433"), "Expected computed total 433 in quote.txt: " + finalQuote);
            assertTrue(finalQuote.contains("STATUS=FINAL"), "Expected STATUS=FINAL in quote.txt: " + finalQuote);
            assertFalse(finalQuote.contains("STATUS=DRAFT"), "STATUS=DRAFT should have been replaced: " + finalQuote);
        }
    }
}
