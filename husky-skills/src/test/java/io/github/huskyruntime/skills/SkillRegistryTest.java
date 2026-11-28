package io.github.huskyruntime.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SkillRegistryTest {

    @Test
    void multiDirectoryLastWinsOverrideAndHotReload(@TempDir Path tempDir) throws IOException {
        Path globalDir = tempDir.resolve("global-skills");
        Path projectDir = tempDir.resolve("project-skills");

        writeSkill(globalDir, "alpha", "Global alpha desc", "# Global Alpha", Map.of("references/a.md", "global-a"));
        writeSkill(globalDir, "shared", "Global shared desc", "# Global Shared", Map.of("references/info.md", "from-global"));
        writeSkill(projectDir, "shared", "Project shared desc", "# Project Shared", Map.of("references/info.md", "from-project"));

        SkillRegistry registry = SkillRegistry.builder()
                .addDirectory(tempDir.resolve("non-existent-ignored"))
                .addDirectory(globalDir)
                .addDirectory(projectDir)
                .build();

        List<SkillMetadata> list = registry.listMetadata();
        assertEquals(List.of("alpha", "shared"), list.stream().map(SkillMetadata::name).toList());
        assertEquals("Project shared desc", registry.findMetadata("shared").orElseThrow().description());
        assertEquals("from-project", registry.readResourceText("shared", "references/info.md"));

        // Export bundle includes SKILL.md + resources
        Map<String, byte[]> exported = registry.exportFiles("shared");
        assertTrue(exported.containsKey("SKILL.md"));
        assertEquals("from-project", new String(exported.get("references/info.md"), StandardCharsets.UTF_8));
        assertEquals(2, registry.exportAllFiles().size());

        // Hot reload picks up newly added skill
        writeSkill(projectDir, "beta", "Beta desc", "# Beta", Map.of());
        registry.reload();
        assertEquals(List.of("alpha", "beta", "shared"),
                registry.listMetadata().stream().map(SkillMetadata::name).toList());
    }

    @Test
    void supportsInMemoryAndClasspathFileAndJarSources(@TempDir Path tempDir) throws Exception {
        // 1. InMemory + exploded classpath (test-resources/test-skills)
        SkillRegistry registry = SkillRegistry.builder()
                .addClasspath("test-skills")
                .addSkill("""
                        ---
                        name: custom-sop
                        description: Custom in-memory SOP.
                        ---
                        # SOP
                        Follow step 1.
                        """, Map.of("references/rules.txt", "rule-1"))
                .build();

        assertEquals(List.of("custom-sop", "return-policy"),
                registry.listMetadata().stream().map(SkillMetadata::name).toList());
        assertTrue(registry.readResourceText("return-policy", "references/refund-matrix.md").contains("Footwear"));
        assertEquals("rule-1", registry.readResourceText("custom-sop", "references/rules.txt"));

        // 2. Packaged JAR URL via URLClassLoader
        Path jarPath = tempDir.resolve("skills-bundle.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry("META-INF/"));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/skills/"));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/skills/jar-skill/"));
            jos.closeEntry();
            putJarEntry(jos, "META-INF/skills/jar-skill/SKILL.md", """
                    ---
                    name: jar-skill
                    description: Loaded directly from a JAR archive.
                    ---
                    # JAR Skill
                    Use `scripts/run.py`.
                    """);
            putJarEntry(jos, "META-INF/skills/jar-skill/scripts/run.py", "print('hello from jar')\n");
        }

        try (URLClassLoader cl = new URLClassLoader(new URL[]{jarPath.toUri().toURL()}, null)) {
            SkillRegistry jarRegistry = SkillRegistry.builder()
                    .addClasspath(cl, "META-INF/skills")
                    .build();
            assertEquals(List.of("jar-skill"), jarRegistry.listMetadata().stream().map(SkillMetadata::name).toList());
            assertEquals("print('hello from jar')\n",
                    jarRegistry.readResourceText("jar-skill", "scripts/run.py"));
            Map<String, byte[]> jarExport = jarRegistry.exportFiles("jar-skill");
            assertTrue(jarExport.containsKey("SKILL.md"));
            assertTrue(jarExport.containsKey("scripts/run.py"));
        }
    }

    @Test
    void lenientModeCollectsErrorsWhileStrictModeThrows(@TempDir Path tempDir) throws IOException {
        Path skillsRoot = tempDir.resolve("skills");
        writeSkill(skillsRoot, "good-skill", "Valid skill", "# Good", Map.of());

        // Folder name mismatch
        Path mismatched = skillsRoot.resolve("wrong-folder");
        Files.createDirectories(mismatched);
        Files.writeString(mismatched.resolve("SKILL.md"), "---\nname: right-name\ndescription: mismatch\n---\n");

        // Invalid frontmatter
        Path badYaml = skillsRoot.resolve("bad-skill");
        Files.createDirectories(badYaml);
        Files.writeString(badYaml.resolve("SKILL.md"), "---\nname: BAD_NAME\ndescription: invalid\n---\n");

        SkillRegistry lenient = SkillRegistry.builder().addDirectory(skillsRoot).build();
        assertEquals(List.of("good-skill"), lenient.listMetadata().stream().map(SkillMetadata::name).toList());
        assertEquals(2, lenient.loadErrors().size());

        assertThrows(SkillException.class, () ->
                SkillRegistry.builder().addDirectory(skillsRoot).strict(true).build());
        assertThrows(SkillException.class, () ->
                SkillRegistry.builder().addDirectory(tempDir.resolve("missing")).strict(true).build());
    }

    @Test
    void blocksPathTraversalSymlinkEscapeBinaryContentAndOversizedResources(@TempDir Path tempDir) throws IOException {
        Path outsideSecret = tempDir.resolve("secret.txt");
        Files.writeString(outsideSecret, "TOP_SECRET_CREDENTIAL");

        Path skillsRoot = tempDir.resolve("skills");
        Path skillDir = writeSkill(skillsRoot, "sec-skill", "Security test skill", "# Sec",
                Map.of("references/ok.txt", "safe-text"));

        // Create symlink escaping skillDir
        Path refsDir = skillDir.resolve("references");
        Path escapingLink = refsDir.resolve("escape.txt");
        Files.createSymbolicLink(escapingLink, outsideSecret);

        // Create binary resource and oversized resource
        Files.write(refsDir.resolve("image.bin"), new byte[]{0x48, 0x00, 0x49});
        Files.writeString(refsDir.resolve("huge.txt"), "A".repeat(200));

        SkillRegistry registry = SkillRegistry.builder()
                .addDirectory(skillsRoot)
                .maxResourceBytes(128)
                .build();

        // Escaping symlink must NOT be enumerated in SkillDefinition.resources()
        SkillDefinition def = registry.loadDefinition("sec-skill").orElseThrow();
        List<String> resourcePaths = def.resources().stream().map(SkillResource::relativePath).toList();
        assertFalse(resourcePaths.contains("references/escape.txt"), "Escaping symlink must not be listed");
        assertTrue(resourcePaths.contains("references/ok.txt"));

        // Direct path traversal / absolute / null-byte / backslash / symlink escape attempts must throw
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "../secret.txt"));
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "references/../../secret.txt"));
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "/etc/passwd"));
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "references\\ok.txt"));
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "references/ok.txt\0.png"));
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "references/escape.txt"));
        assertThrows(SkillException.class, () -> registry.readResourceBytes("sec-skill", "references/escape.txt"));

        // Binary & oversized checks
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "references/image.bin"));
        assertThrows(SkillException.class, () -> registry.readResourceText("sec-skill", "references/huge.txt"));
        assertEquals("safe-text", registry.readResourceText("sec-skill", "references/ok.txt"));

        // InMemorySkillSource also rejects unsafe keys
        assertThrows(SkillException.class, () ->
                InMemorySkillSource.of("---\nname: mem\ndescription: d\n---\n", Map.of("../evil.txt", "x")));
        assertThrows(SkillException.class, () ->
                InMemorySkillSource.of("---\nname: mem\ndescription: d\n---\n", Map.of("SKILL.md", "x")));
    }

    private static Path writeSkill(Path root, String name, String desc, String body, Map<String, String> resources)
            throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"),
                "---\nname: " + name + "\ndescription: " + desc + "\n---\n\n" + body + "\n");
        for (Map.Entry<String, String> entry : resources.entrySet()) {
            Path target = dir.resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, entry.getValue());
        }
        return dir;
    }

    private static void putJarEntry(JarOutputStream jos, String name, String content) throws IOException {
        jos.putNextEntry(new JarEntry(name));
        jos.write(content.getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
    }
}
