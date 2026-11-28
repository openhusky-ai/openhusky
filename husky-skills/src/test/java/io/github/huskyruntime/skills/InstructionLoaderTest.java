package io.github.huskyruntime.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InstructionLoaderTest {

    @Test
    void loadsGlobalAndOuterToInnerWithDeduplication(@TempDir Path tempDir) throws IOException {
        Path globalFile = tempDir.resolve("global/AGENTS.md");
        Files.createDirectories(globalFile.getParent());
        Files.writeString(globalFile, "Global rule");

        Path root = tempDir.resolve("repo");
        Path sub = root.resolve("services/orders");
        Files.createDirectories(sub);
        Files.writeString(root.resolve("AGENTS.md"), "Repo root rule");
        Files.writeString(sub.resolve("AGENTS.md"), "Orders service rule");

        // Symlink duplicate pointing to root/AGENTS.md via custom filename
        Path dupLink = root.resolve("AGENTS.local.md");
        Files.createSymbolicLink(dupLink, root.resolve("AGENTS.md"));

        InstructionLoader loader = InstructionLoader.builder()
                .globalFiles(List.of(globalFile, tempDir.resolve("missing.md")))
                .rootDir(root)
                .workingDir(sub)
                .filenames("AGENTS.md", "AGENTS.local.md")
                .build();

        InstructionLoader.LoadedInstructions loaded = loader.load();
        assertFalse(loaded.isEmpty());
        assertEquals(3, loaded.files().size(), "Duplicate symlinked file must be deduplicated by toRealPath()");
        assertEquals("Global rule", loaded.files().get(0).content());
        assertEquals("Repo root rule", loaded.files().get(1).content());
        assertEquals("Orders service rule", loaded.files().get(2).content());

        int idxGlobal = loaded.combinedText().indexOf("Global rule");
        int idxRoot = loaded.combinedText().indexOf("Repo root rule");
        int idxSub = loaded.combinedText().indexOf("Orders service rule");
        assertTrue(idxGlobal < idxRoot && idxRoot < idxSub);
    }

    @Test
    void handlesWorkingDirOutsideRootAndTruncatesSafelyOnUtf8Boundaries(@TempDir Path tempDir) throws IOException {
        Path root = tempDir.resolve("repo-a");
        Path outsideWork = tempDir.resolve("repo-b");
        Files.createDirectories(root);
        Files.createDirectories(outsideWork);
        Files.writeString(root.resolve("AGENTS.md"), "Should not load when workingDir is outside rootDir");
        // Multi-byte UTF-8 characters ("你好世界...")
        String multiByte = "你".repeat(20); // 60 bytes
        Files.writeString(outsideWork.resolve("CLAUDE.md"), multiByte, StandardCharsets.UTF_8);

        InstructionLoader loader = InstructionLoader.builder()
                .rootDir(root)
                .workingDir(outsideWork)
                .filenames("CLAUDE.md")
                .maxFileBytes(17) // Not a multiple of 3 -> must not split UTF-8 codepoint
                .maxTotalBytes(100)
                .build();

        InstructionLoader.LoadedInstructions loaded = loader.load();
        assertEquals(1, loaded.files().size());
        InstructionLoader.InstructionFile file = loaded.files().getFirst();
        assertTrue(file.truncated());
        assertTrue(file.content().contains("[truncated"));
        assertFalse(file.content().contains("\uFFFD"), "UTF-8 truncation must not produce replacement chars");

        // Total budget cap across multiple files
        Path dir2 = tempDir.resolve("budget");
        Files.createDirectories(dir2);
        Files.writeString(dir2.resolve("A.md"), "1234567890");
        Files.writeString(dir2.resolve("B.md"), "ABCDEFGHIJ");
        InstructionLoader totalCapLoader = InstructionLoader.builder()
                .workingDir(dir2)
                .filenames("A.md", "B.md")
                .maxFileBytes(100)
                .maxTotalBytes(14)
                .build();
        InstructionLoader.LoadedInstructions capped = totalCapLoader.load();
        assertEquals(2, capped.files().size());
        assertFalse(capped.files().get(0).truncated());
        assertTrue(capped.files().get(1).truncated());
    }
}
