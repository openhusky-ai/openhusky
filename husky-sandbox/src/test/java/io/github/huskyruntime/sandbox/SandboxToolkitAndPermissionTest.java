package io.github.huskyruntime.sandbox;

import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.skills.SkillContextComposer;
import io.github.huskyruntime.skills.SkillRegistry;
import io.github.huskyruntime.skills.SkillToolkit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class SandboxToolkitAndPermissionTest {

    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @Test
    void toolMetadataReadOnlyFlagsAndPolicies() {
        try (InMemorySandbox mem = InMemorySandbox.create();
             LocalHostSandbox host = LocalHostSandbox.ephemeral()) {

            // InMemorySandbox omits shell_exec automatically
            List<AgentTool> memTools = SandboxToolkit.tools(mem);
            assertEquals(List.of("edit_file", "glob_files", "grep_files", "read_file", "write_file"),
                    memTools.stream().map(t -> t.spec().name()).sorted().toList());

            // LocalHostSandbox exposes all 6 tools
            List<AgentTool> hostTools = SandboxToolkit.tools(host);
            assertEquals(6, hostTools.size());
            Map<String, AgentTool> byName = hostTools.stream()
                    .collect(Collectors.toMap(t -> t.spec().name(), t -> t));

            for (String ro : List.of("read_file", "glob_files", "grep_files")) {
                assertTrue(byName.get(ro).readOnly(), ro + " must be readOnly");
                assertEquals(ToolExecutionMode.PARALLEL_SAFE, byName.get(ro).executionMode());
            }
            for (String rw : List.of("write_file", "edit_file", "shell_exec")) {
                assertFalse(byName.get(rw).readOnly(), rw + " must not be readOnly");
                assertEquals(ToolExecutionMode.SEQUENTIAL, byName.get(rw).executionMode());
            }

            // readOnlyTools helper omits write/edit/exec
            List<AgentTool> roTools = SandboxToolkit.readOnlyTools(host);
            assertEquals(List.of("glob_files", "grep_files", "read_file"),
                    roTools.stream().map(t -> t.spec().name()).sorted().toList());

            // PermissionPolicy.readOnly()
            PermissionPolicy readOnlyPolicy = PermissionPolicy.readOnly();
            assertEquals(PermissionPolicy.Decision.ALLOW, readOnlyPolicy.evaluate(byName.get("read_file")));
            assertEquals(PermissionPolicy.Decision.ALLOW, readOnlyPolicy.evaluate(byName.get("glob_files")));
            assertEquals(PermissionPolicy.Decision.ALLOW, readOnlyPolicy.evaluate(byName.get("grep_files")));
            assertEquals(PermissionPolicy.Decision.DENY, readOnlyPolicy.evaluate(byName.get("write_file")));
            assertEquals(PermissionPolicy.Decision.DENY, readOnlyPolicy.evaluate(byName.get("edit_file")));
            assertEquals(PermissionPolicy.Decision.DENY, readOnlyPolicy.evaluate(byName.get("shell_exec")));

            // PermissionPolicy.requireApprovalForWrites()
            PermissionPolicy approvalPolicy = PermissionPolicy.requireApprovalForWrites();
            assertEquals(PermissionPolicy.Decision.ALLOW, approvalPolicy.evaluate(byName.get("read_file")));
            assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, approvalPolicy.evaluate(byName.get("write_file")));
            assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, approvalPolicy.evaluate(byName.get("edit_file")));
            assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, approvalPolicy.evaluate(byName.get("shell_exec")));

            // Custom autoAcceptEdits policy: allow file edits, require approval for shell_exec
            PermissionPolicy autoAcceptEdits = PermissionPolicy.failClosed()
                    .allowReadOnlyTools()
                    .allow("write_file", "edit_file")
                    .requireApproval("shell_exec")
                    .build();
            assertEquals(PermissionPolicy.Decision.ALLOW, autoAcceptEdits.evaluate(byName.get("read_file")));
            assertEquals(PermissionPolicy.Decision.ALLOW, autoAcceptEdits.evaluate(byName.get("write_file")));
            assertEquals(PermissionPolicy.Decision.ALLOW, autoAcceptEdits.evaluate(byName.get("edit_file")));
            assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL, autoAcceptEdits.evaluate(byName.get("shell_exec")));
        }
    }

    @Test
    void endToEndSkillRegistryExportMountedIntoSandboxWithMockAgentRuntime() {
        Assumptions.assumeFalse(IS_WINDOWS, "POSIX shell script skill test");

        String skillMd = """
                ---
                name: quote-calculator
                description: Calculates hardware quotes using bundled shell script.
                ---
                Run `scripts/calc_quote.sh <qty>` from the skill location to compute the total.
                """;
        String script = """
                #!/bin/sh
                qty="$1"
                echo "TOTAL=$((qty * 25))"
                """;

        SkillRegistry skills = SkillRegistry.builder()
                .addSkill(skillMd, Map.of("scripts/calc_quote.sh", script))
                .build();

        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            sandbox.mountBundles(".skills", skills.exportAllFiles());

            AtomicInteger step = new AtomicInteger();
            List<String> approvedTools = new ArrayList<>();

            LlmProvider scriptedLlm = (req, sig, onEvent) -> {
                int n = step.incrementAndGet();
                return switch (n) {
                    case 1 -> {
                        // Turn 1: under PermissionPolicy.readOnly(), only read-only tools are visible
                        List<String> visible = req.tools().stream().map(ToolSpec::name).sorted().toList();
                        assertEquals(List.of("glob_files", "grep_files", "load_skill", "read_file", "read_skill_resource"), visible);
                        yield toolCall("c1", "load_skill", "{\"name\":\"quote-calculator\"}");
                    }
                    case 2 -> {
                        boolean hasSkillLoc = req.messages().stream()
                                .filter(Message.ToolMessage.class::isInstance)
                                .map(Message.ToolMessage.class::cast)
                                .flatMap(tm -> tm.toolResults().stream())
                                .anyMatch(tr -> tr.plainText().contains("<skill_location>.skills/quote-calculator</skill_location>"));
                        assertTrue(hasSkillLoc);
                        yield textReply("Loaded quote-calculator instructions.");
                    }
                    case 3 -> toolCall("c2", "shell_exec",
                            "{\"command\":\"sh .skills/quote-calculator/scripts/calc_quote.sh 4\"}");
                    case 4 -> {
                        boolean sawTotal = req.messages().stream()
                                .filter(Message.ToolMessage.class::isInstance)
                                .map(Message.ToolMessage.class::cast)
                                .flatMap(tm -> tm.toolResults().stream())
                                .anyMatch(tr -> tr.plainText().contains("TOTAL=100"));
                        assertTrue(sawTotal);
                        yield toolCall("c3", "write_file",
                                "{\"path\":\"quote.txt\",\"content\":\"Customer Quote\\nTotal: DRAFT\\n\"}");
                    }
                    case 5 -> toolCall("c4", "edit_file",
                            "{\"path\":\"quote.txt\",\"old_text\":\"Total: DRAFT\",\"new_text\":\"Total: $100\"}");
                    case 6 -> textReply("Quote written and finalized at $100.");
                    default -> textReply("unexpected");
                };
            };

            AgentRuntime runtime = AgentRuntime.builder()
                    .provider(scriptedLlm)
                    .model(TEST_MODEL)
                    .systemPromptSupplier(SkillContextComposer.builder()
                            .baseSystemPrompt("You are a quoting assistant.")
                            .skillRegistry(skills)
                            .build())
                    .tools(SkillToolkit.builder(skills)
                            .workspacePathResolver(meta -> ".skills/" + meta.name())
                            .build())
                    .tools(SandboxToolkit.tools(sandbox))
                    .permissionPolicy(PermissionPolicy.readOnly())
                    .approvalHandler((req, sig) -> {
                        approvedTools.add(req.toolName());
                        return ApprovalDecision.approveOnce();
                    })
                    .build();

            AgentSession session = runtime.openSession("s-e2e", Principal.of("sales-1"));

            // Turn 1: read-only discovery
            RunResult r1 = session.prompt("Load the quote calculator skill.");
            assertEquals("Loaded quote-calculator instructions.", r1.finalText());
            assertTrue(approvedTools.isEmpty());

            // Turn 2: switch to requireApprovalForWrites() -> run script, write file, edit file
            session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites(), "require_approval_for_writes");
            RunResult r2 = session.prompt("Calculate quote for 4 units and save quote.txt.");
            assertEquals("Quote written and finalized at $100.", r2.finalText());
            assertEquals(List.of("shell_exec", "write_file", "edit_file"), approvedTools);
            assertEquals("Customer Quote\nTotal: $100\n",
                    new String(sandbox.readBytes("quote.txt", 4096), StandardCharsets.UTF_8));
        }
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
