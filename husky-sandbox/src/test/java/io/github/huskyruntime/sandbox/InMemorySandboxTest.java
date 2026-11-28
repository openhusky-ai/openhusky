package io.github.huskyruntime.sandbox;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class InMemorySandboxTest {

    @Test
    void metadataAndExecUnsupported() {
        try (InMemorySandbox sandbox = InMemorySandbox.create()) {
            assertEquals("in-memory", sandbox.backendType());
            assertEquals(".", sandbox.workspaceRoot());
            assertFalse(sandbox.supportsExec());
            assertTrue(sandbox.id().startsWith("mem-"));

            SandboxException ex = assertThrows(SandboxException.class,
                    () -> sandbox.exec(ExecRequest.of("echo hi")));
            assertTrue(ex.getMessage().contains("does not support command execution"));
        }
    }

    @Test
    void readWriteDefensiveCopyMaxBytesExistsDeleteAndClose() {
        InMemorySandbox sandbox = InMemorySandbox.of("mem-test");
        byte[] original = "hello".getBytes(StandardCharsets.UTF_8);
        sandbox.writeBytes("notes/hello.txt", original);
        original[0] = 'X'; // Mutating input array must not affect stored bytes

        byte[] read = sandbox.readBytes("notes/hello.txt", 1024);
        assertEquals("hello", new String(read, StandardCharsets.UTF_8));
        read[0] = 'Y'; // Mutating output array must not affect stored bytes
        assertEquals("hello", new String(sandbox.readBytes("notes/hello.txt", 1024), StandardCharsets.UTF_8));

        assertThrows(SandboxException.class, () -> sandbox.readBytes("notes/hello.txt", 4));
        assertThrows(SandboxException.class, () -> sandbox.readBytes("missing.txt", 100));

        assertTrue(sandbox.exists("."));
        assertTrue(sandbox.exists("notes"));
        assertTrue(sandbox.exists("notes/hello.txt"));
        assertFalse(sandbox.exists("notes/other.txt"));

        // Write another file under notes/ and test directory-prefix delete
        sandbox.writeBytes("notes/sub/two.txt", "two".getBytes(StandardCharsets.UTF_8));
        assertTrue(sandbox.delete("notes"));
        assertFalse(sandbox.exists("notes"));
        assertFalse(sandbox.exists("notes/hello.txt"));
        assertFalse(sandbox.delete("notes"));

        sandbox.writeBytes("temp.txt", "x".getBytes(StandardCharsets.UTF_8));
        sandbox.close();
        assertFalse(sandbox.exists("temp.txt"));
    }

    @Test
    void listGlobAndGrepBehavior() {
        try (InMemorySandbox sandbox = InMemorySandbox.create()) {
            sandbox.mountBundles(".skills", Map.of(
                    "pricing", Map.of(
                            "SKILL.md", "---\nname: pricing\n---\nUse calc".getBytes(StandardCharsets.UTF_8),
                            "scripts/calc.sh", "#!/bin/sh\necho 42".getBytes(StandardCharsets.UTF_8)
                    )
            ));
            sandbox.writeBytes("root.txt", "hello world\nneedle line".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("src/App.java", "public class App {\n  String k = \"needle\";\n}".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("target/generated.txt", "needle in target".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("assets/logo.bin", new byte[]{1, 2, 0, 3, 'n', 'e', 'e', 'd', 'l', 'e'});
            sandbox.writeBytes("assets/bad.txt", new byte[]{(byte) 0xFF, (byte) 0xFE, 'n', 'e', 'e', 'd', 'l', 'e'});

            // Non-recursive list synthesizes directories cleanly
            List<FileEntry> rootEntries = sandbox.list(".", false, 100);
            assertEquals(List.of(".skills", "assets", "root.txt", "src", "target"),
                    rootEntries.stream().map(FileEntry::relativePath).toList());

            // Recursive list includes nested files
            List<FileEntry> skillEntries = sandbox.list(".skills", true, 100);
            assertTrue(skillEntries.stream().anyMatch(e -> e.relativePath().equals(".skills/pricing/scripts/calc.sh") && !e.directory()));

            // Glob matches root-level files for "**/*.txt" AND ignores target/
            List<String> txtFiles = sandbox.glob("**/*.txt", ".", 50);
            assertEquals(List.of("assets/bad.txt", "root.txt"), txtFiles);

            // Grep skips binary, invalid UTF-8, and target/
            List<GrepMatch> matches = sandbox.grep("needle", ".", null, 50);
            assertEquals(2, matches.size());
            assertEquals("root.txt", matches.get(0).relativePath());
            assertEquals(2, matches.get(0).lineNumber());
            assertEquals("src/App.java", matches.get(1).relativePath());
            assertEquals(2, matches.get(1).lineNumber());

            // Grep with fileGlob filter
            List<GrepMatch> javaMatches = sandbox.grep("needle", ".", "*.java", 50);
            assertEquals(1, javaMatches.size());
            assertEquals("src/App.java", javaMatches.getFirst().relativePath());

            // Grep targeting a single file directly
            List<GrepMatch> singleMatches = sandbox.grep("echo", ".skills/pricing/scripts/calc.sh", null, 50);
            assertEquals(1, singleMatches.size());
            assertEquals(2, singleMatches.getFirst().lineNumber());
        }
    }

    @Test
    void rejectsPathTraversalAndIllegalPaths() {
        try (InMemorySandbox sandbox = InMemorySandbox.create()) {
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("../escape.txt", new byte[0]));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("/abs/path.txt", new byte[0]));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("a\\b.txt", new byte[0]));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("bad\0.txt", new byte[0]));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("   ", new byte[0]));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes(".", new byte[0]));
            assertThrows(SandboxException.class, () -> sandbox.glob("../**/*.txt", ".", 10));
        }
    }
}
