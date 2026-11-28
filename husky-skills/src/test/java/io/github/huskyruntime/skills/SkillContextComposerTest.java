package io.github.huskyruntime.skills;

import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.tool.Principal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SkillContextComposerTest {

    private static final AgentRuntime.SessionContext CTX = new AgentRuntime.SessionContext(
            "s-1", Principal.anonymous(), ModelSpec.custom("m", 10_000, 1_000), java.util.Map.of());

    @Test
    void omitsEmptyBlocksAndProducesZeroNoiseWhenEmpty() {
        SkillRegistry emptyRegistry = SkillRegistry.builder().build();
        SkillContextComposer emptyComposer = SkillContextComposer.builder()
                .skillRegistry(emptyRegistry)
                .build();
        assertEquals("", emptyComposer.apply(CTX));

        SkillContextComposer baseOnly = SkillContextComposer.builder()
                .baseSystemPrompt("Base prompt")
                .skillRegistry(emptyRegistry)
                .build();
        String prompt = baseOnly.apply(CTX);
        assertEquals("Base prompt", prompt);
        assertFalse(prompt.contains("<available_skills>"));
        assertFalse(prompt.contains("<project_instructions>"));
    }

    @Test
    void escapesXmlAndReflectsRegistryReloadDynamically(@TempDir Path tempDir) throws IOException {
        Path skillsDir = tempDir.resolve("skills");
        Path s1 = skillsDir.resolve("xml-test");
        Files.createDirectories(s1);
        Files.writeString(s1.resolve("SKILL.md"), """
                ---
                name: xml-test
                description: "Handles <tags> & 'quotes' and \\"double\\""
                ---
                Body
                """);

        SkillRegistry registry = SkillRegistry.builder().addDirectory(skillsDir).build();
        SkillContextComposer composer = SkillContextComposer.builder()
                .baseSystemPrompt("System base")
                .instructionsText("Always verify inputs.")
                .skillRegistry(registry)
                .build();

        String first = composer.apply(CTX);
        int baseIdx = first.indexOf("System base");
        int instrIdx = first.indexOf("<project_instructions>");
        int skillsIdx = first.indexOf("<available_skills>");
        assertTrue(baseIdx >= 0 && baseIdx < instrIdx && instrIdx < skillsIdx);
        assertTrue(first.contains("More specific instructions take precedence over broader ones."));
        assertTrue(first.contains("They do not override system, developer, or direct user instructions."));
        assertTrue(first.contains("&lt;tags&gt; &amp; &apos;quotes&apos; and &quot;double&quot;"));
        assertTrue(first.contains("Call `load_skill` with the exact `<name>` before acting on a task that names or clearly matches a skill's `<description>`."));

        // Add another skill and reload() -> composer reflects it immediately without rebuilding
        Path s2 = skillsDir.resolve("second-skill");
        Files.createDirectories(s2);
        Files.writeString(s2.resolve("SKILL.md"), "---\nname: second-skill\ndescription: Dynamically reloaded\n---\n");
        registry.reload();

        String second = composer.apply(CTX);
        assertTrue(second.contains("<name>second-skill</name>"));
    }
}
