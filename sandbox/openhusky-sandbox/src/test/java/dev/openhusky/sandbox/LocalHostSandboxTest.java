package dev.openhusky.sandbox;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class LocalHostSandboxTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path tempDir;

    @Test
    void pathTraversalAndSymlinkEscapeAreBlockedOnReadWriteExistsDeleteAndList() throws Exception {
        Path outsideDir = Files.createDirectory(tempDir.resolve("outside"));
        Path outsideFile = Files.writeString(outsideDir.resolve("secret.txt"), "top-secret");
        Path workspace = Files.createDirectory(tempDir.resolve("workspace"));

        try (LocalHostSandbox sandbox = LocalHostSandbox.of(workspace)) {
            assertThrows(SandboxException.class, () -> sandbox.readBytes("../outside/secret.txt", 1024));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("../outside/pwn.txt", "x".getBytes(StandardCharsets.UTF_8)));
            assertThrows(SandboxException.class, () -> sandbox.exists("../outside/secret.txt"));
            assertThrows(SandboxException.class, () -> sandbox.exec(ExecRequest.builder("pwd").workingDirectory("../outside").build()));

            // Symlink escape checks on POSIX
            if (!IS_WINDOWS) {
                Path escapeFileLink = workspace.resolve("leak.txt");
                Files.createSymbolicLink(escapeFileLink, outsideFile);
                assertThrows(SandboxException.class, () -> sandbox.readBytes("leak.txt", 1024));
                assertThrows(SandboxException.class, () -> sandbox.writeBytes("leak.txt", "overwrite".getBytes(StandardCharsets.UTF_8)));
                assertThrows(SandboxException.class, () -> sandbox.exists("leak.txt"));
                assertEquals("top-secret", Files.readString(outsideFile));

                Path escapeDirLink = workspace.resolve("escape-dir");
                Files.createSymbolicLink(escapeDirLink, outsideDir);
                assertThrows(SandboxException.class, () -> sandbox.writeBytes("escape-dir/new.txt", "bad".getBytes(StandardCharsets.UTF_8)));
                assertFalse(Files.exists(outsideDir.resolve("new.txt")));

                // Valid internal file alongside escaping symlink: list() skips escaping symlinks
                sandbox.writeBytes("safe.txt", "ok".getBytes(StandardCharsets.UTF_8));
                List<FileEntry> entries = sandbox.list(".", true, 100);
                assertEquals(List.of("safe.txt"), entries.stream().map(FileEntry::relativePath).toList());

                // Deleting the symlink itself removes the link without touching outside target
                assertTrue(sandbox.delete("leak.txt"));
                assertTrue(Files.exists(outsideFile));
            }
        }
        assertTrue(Files.exists(workspace));
    }

    @Test
    void readFilePaginationBinaryRejectionAndEditFileSemantics() {
        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= 10; i++) {
                sb.append("line-").append(i).append('\n');
            }
            sandbox.writeBytes("doc.txt", sb.toString().getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("bin.dat", new byte[]{0x01, 0x00, 0x02});
            sandbox.writeBytes("dup.txt", "alpha\nbeta\nalpha\n".getBytes(StandardCharsets.UTF_8));

            Map<String, AgentTool> tools = SandboxToolkit.tools(sandbox).stream()
                    .collect(java.util.stream.Collectors.toMap(t -> t.spec().name(), t -> t));
            ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

            // read_file pagination (backward-compatible start_line + Pi continuation notice)
            ToolResult page1 = tools.get("read_file").execute(ctx, Map.of("path", "doc.txt", "start_line", 2, "limit", 3));
            assertFalse(page1.isError());
            assertTrue(page1.plainText().contains("2 | line-2"));
            assertTrue(page1.plainText().contains("4 | line-4"));
            assertTrue(page1.plainText().contains("[6 more lines in file. Use offset=5 to continue.]"));
            assertEquals(false, page1.details().get("truncated"));
            assertEquals(2, page1.details().get("startLine"));
            assertEquals(4, page1.details().get("endLine"));
            assertEquals(10, page1.details().get("totalLines"));

            // read_file offset alias
            ToolResult page2 = tools.get("read_file").execute(ctx, Map.of("path", "doc.txt", "offset", 5, "limit", 6));
            assertFalse(page2.isError());
            assertTrue(page2.plainText().contains("10 | line-10"));
            assertFalse(page2.plainText().contains("more lines in file"));

            // read_file binary rejection
            ToolResult binRes = tools.get("read_file").execute(ctx, Map.of("path", "bin.dat"));
            assertTrue(binRes.isError());
            assertTrue(binRes.plainText().toLowerCase(Locale.ROOT).contains("binary"));

            // edit_file: 0 matches
            ToolResult notFound = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "dup.txt", "old_text", "gamma", "new_text", "delta"));
            assertTrue(notFound.isError());
            assertTrue(notFound.plainText().contains("Could not find"));

            // edit_file: >1 matches with replace_all=false
            ToolResult ambiguous = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "dup.txt", "old_text", "alpha", "new_text", "omega"));
            assertTrue(ambiguous.isError());
            assertTrue(ambiguous.plainText().contains("2 occurrences"));

            // edit_file: replace_all=true + special regex chars ($1) treated literally
            ToolResult replacedAll = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "dup.txt", "old_text", "alpha", "new_text", "$1\\omega", "replace_all", true));
            assertFalse(replacedAll.isError());
            assertEquals("$1\\omega\nbeta\n$1\\omega\n",
                    new String(sandbox.readBytes("dup.txt", 4096), StandardCharsets.UTF_8));
            assertNotNull(replacedAll.details().get("diff"));
            assertEquals(1, replacedAll.details().get("firstChangedLine"));
        }
    }

    @Test
    void readFileStreamsHugeFileAndReportsFirstLineExceedsLimit() {
        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            // > 500 KiB file (12,000 lines * ~55 bytes = ~660 KiB)
            StringBuilder big = new StringBuilder();
            for (int i = 1; i <= 12_000; i++) {
                big.append("entry-").append(i).append("-payload-0123456789abcdefghijklmnopqrstuvwxyz\n");
            }
            sandbox.writeBytes("huge.log", big.toString().getBytes(StandardCharsets.UTF_8));

            // Single over-long line > 50 KiB
            sandbox.writeBytes("wide.txt", ("w".repeat(60_000) + "\nnext\n").getBytes(StandardCharsets.UTF_8));

            Map<String, AgentTool> tools = SandboxToolkit.tools(sandbox).stream()
                    .collect(java.util.stream.Collectors.toMap(t -> t.spec().name(), t -> t));
            ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

            // Default read hits 50KB byte limit and offers offset= continuation
            ToolResult headPage = tools.get("read_file").execute(ctx, Map.of("path", "huge.log"));
            assertFalse(headPage.isError());
            assertEquals(true, headPage.details().get("truncated"));
            assertEquals("bytes", headPage.details().get("truncatedBy"));
            assertEquals(12_000, headPage.details().get("totalLines"));
            assertTrue(headPage.plainText().contains("50.0KB limit). Use offset="));

            // Streaming slice near the end of huge file works cleanly
            ToolResult tailSlice = tools.get("read_file").execute(ctx, Map.of("path", "huge.log", "offset", 11_998, "limit", 5));
            assertFalse(tailSlice.isError());
            assertTrue(tailSlice.plainText().contains("11998 | entry-11998"));
            assertTrue(tailSlice.plainText().contains("12000 | entry-12000"));

            // Over-long first line notice
            ToolResult wide = tools.get("read_file").execute(ctx, Map.of("path", "wide.txt"));
            assertFalse(wide.isError());
            assertEquals(true, wide.details().get("firstLineExceedsLimit"));
            assertTrue(wide.plainText().contains("exceeds 50.0KB limit. Use shell_exec or a narrower slice"));
        }
    }

    @Test
    void editFileSupportsBatchJsonStringAndSingleObjectAndAtomicWriteLeavesNoTempFiles() throws Exception {
        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            sandbox.writeBytes("app.txt", "\uFEFFone\r\ntwo\r\nthree\r\nfour\r\n".getBytes(StandardCharsets.UTF_8));

            Map<String, AgentTool> tools = SandboxToolkit.tools(sandbox).stream()
                    .collect(java.util.stream.Collectors.toMap(t -> t.spec().name(), t -> t));
            ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

            // Batch edits as List<Map>
            ToolResult batchRes = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "app.txt",
                    "edits", List.of(
                            Map.of("old_text", "one", "new_text", "ONE"),
                            Map.of("oldText", "three", "newText", "THREE")
                    )
            ));
            assertFalse(batchRes.isError());
            assertEquals("\uFEFFONE\r\ntwo\r\nTHREE\r\nfour\r\n",
                    new String(sandbox.readBytes("app.txt", 4096), StandardCharsets.UTF_8));
            assertEquals(2, batchRes.details().get("replacements"));

            // edits sent as JSON string by LLM
            ToolResult strRes = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "app.txt",
                    "edits", "[{\"oldText\":\"two\",\"newText\":\"TWO\"}]"
            ));
            assertFalse(strRes.isError());
            assertEquals("\uFEFFONE\r\nTWO\r\nTHREE\r\nfour\r\n",
                    new String(sandbox.readBytes("app.txt", 4096), StandardCharsets.UTF_8));

            // edits sent as single object
            ToolResult objRes = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "app.txt",
                    "edits", Map.of("old_text", "four", "new_text", "FOUR")
            ));
            assertFalse(objRes.isError());
            assertEquals("\uFEFFONE\r\nTWO\r\nTHREE\r\nFOUR\r\n",
                    new String(sandbox.readBytes("app.txt", 4096), StandardCharsets.UTF_8));

            // Atomic write_file leaves zero .openhusky-write-*.tmp files
            ToolResult writeRes = tools.get("write_file").execute(ctx, Map.of(
                    "path", "nested/atomic.txt", "content", "atomic-ok\n"));
            assertFalse(writeRes.isError());
            try (Stream<Path> files = Files.walk(Path.of(sandbox.workspaceRoot()))) {
                assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".openhusky-write-")));
            }
        }
    }

    @Test
    void grepAndGlobParitySemanticsWithContextLimitsAndMtimeSort() throws Exception {
        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            Path root = Path.of(sandbox.workspaceRoot());
            sandbox.writeBytes("src/Alpha.java", "class Alpha {\n  String a = \"HitOne\";\n  String b = \"tail\";\n}\n".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("src/nested/Beta.java", "class Beta {\n  String c = \"hitTwo\";\n  String d = \"HITTHREE\";\n}\n".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("long.txt", ("prefix " + "x".repeat(600) + " hitLong\n").getBytes(StandardCharsets.UTF_8));

            // Set deterministic distinct mtimes: nested/Beta.java newest, Alpha.java older, long.txt oldest
            Instant now = Instant.now();
            Files.setLastModifiedTime(root.resolve("long.txt"), FileTime.from(now.minusSeconds(30)));
            Files.setLastModifiedTime(root.resolve("src/Alpha.java"), FileTime.from(now.minusSeconds(20)));
            Files.setLastModifiedTime(root.resolve("src/nested/Beta.java"), FileTime.from(now.minusSeconds(5)));

            Map<String, AgentTool> tools = SandboxToolkit.tools(sandbox).stream()
                    .collect(java.util.stream.Collectors.toMap(t -> t.spec().name(), t -> t));
            ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

            // glob_files: pattern without '/' matches at any depth, sorted mtime descending
            ToolResult anyDepth = tools.get("glob_files").execute(ctx, Map.of("pattern", "*.java"));
            assertFalse(anyDepth.isError());
            assertEquals("src/nested/Beta.java\nsrc/Alpha.java", anyDepth.plainText());

            // glob_files: anchored pattern with '/' (and leading ./ stripped)
            ToolResult anchored = tools.get("glob_files").execute(ctx, Map.of("pattern", "./src/*.java"));
            assertFalse(anchored.isError());
            assertEquals("src/Alpha.java", anchored.plainText());

            // glob_files: limit notice
            ToolResult globLimited = tools.get("glob_files").execute(ctx, Map.of("pattern", "*.java", "limit", 1));
            assertFalse(globLimited.isError());
            assertTrue(globLimited.plainText().contains("1 results limit reached. Use limit=2 for more"));

            // grep_files: ignore_case + context + limit notice
            ToolResult grepCtx = tools.get("grep_files").execute(ctx, Map.of(
                    "pattern", "hit",
                    "glob", "*.java",
                    "ignore_case", true,
                    "context", 1,
                    "limit", 2
            ));
            assertFalse(grepCtx.isError());
            assertTrue(grepCtx.plainText().contains("src/Alpha.java-1- class Alpha {"));
            assertTrue(grepCtx.plainText().contains("src/Alpha.java:2:   String a = \"HitOne\";"));
            assertTrue(grepCtx.plainText().contains("src/Alpha.java-3-   String b = \"tail\";"));
            assertTrue(grepCtx.plainText().contains("2 matches limit reached. Use limit=4 for more, or refine pattern"));

            // grep_files: 500-char line truncation notice
            ToolResult grepLong = tools.get("grep_files").execute(ctx, Map.of("pattern", "hitLong"));
            assertFalse(grepLong.isError());
            assertTrue(grepLong.plainText().contains("... [truncated]"));
            assertTrue(grepLong.plainText().contains("Some lines truncated to 500 chars. Use read_file tool to see full lines"));
        }
    }

    @Test
    void shellExecToolPreservesTailOnLargeOutputAndEmitsThrottledProgress() {
        Assumptions.assumeFalse(IS_WINDOWS, "POSIX shell subprocess tests");

        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            List<AgentTool> tools = SandboxToolkit.builder(sandbox)
                    .maxOutputBytes(4096)
                    .build();
            AgentTool shellExec = tools.stream()
                    .filter(t -> "shell_exec".equals(t.spec().name()))
                    .findFirst()
                    .orElseThrow();

            List<String> progress = new CopyOnWriteArrayList<>();
            ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(),
                    AbortSignal.none(), progress::add, Map.of());

            // Produce > 16 KiB of lines ending with FINAL_ERROR_TAIL
            ToolResult res = shellExec.execute(ctx, Map.of(
                    "command", "i=1; while [ $i -le 400 ]; do echo \"log-line-$i-0123456789abcdef0123456789abcdef\"; i=$((i+1)); done; echo \"FINAL_ERROR_TAIL\""
            ));
            assertFalse(res.isError());
            assertEquals(true, res.details().get("truncated"));
            assertTrue(res.plainText().contains("FINAL_ERROR_TAIL"),
                    "Tail-preserving shell_exec must keep the last output lines: " + res.plainText());
            assertFalse(res.plainText().contains("log-line-1-0123"),
                    "Old head lines should be dropped when tail-truncated");
            assertFalse(progress.isEmpty(), "Expected at least one throttled progress update");
        }
    }

    @Test
    void realSubprocessExecTimeoutOutputTruncationAndAbortSignal() {
        Assumptions.assumeFalse(IS_WINDOWS, "POSIX shell subprocess tests");

        Path ephemeralDir;
        try (LocalHostSandbox sandbox = LocalHostSandbox.ephemeral()) {
            ephemeralDir = Path.of(sandbox.workspaceRoot());
            assertTrue(Files.isDirectory(ephemeralDir));

            sandbox.writeBytes("sub/data.txt", "hello-sub\n".getBytes(StandardCharsets.UTF_8));

            // Basic exec with cwd, env, and live output callback
            List<String> lines = new CopyOnWriteArrayList<>();
            ExecResult ok = sandbox.exec(ExecRequest.builder("pwd && cat data.txt && echo \"$MY_VAR\"")
                    .workingDirectory("sub")
                    .putEnv("MY_VAR", "husky-42")
                    .onOutputLine(lines::add)
                    .build());
            assertEquals(0, ok.exitCode());
            assertFalse(ok.timedOut());
            assertFalse(ok.truncated());
            assertTrue(ok.stdout().contains("hello-sub"));
            assertTrue(ok.stdout().contains("husky-42"));
            assertTrue(lines.contains("husky-42"));

            // Tail-preserving output truncation without deadlock on large output
            ExecResult truncated = sandbox.exec(ExecRequest.builder(
                            "i=0; while [ $i -lt 500 ]; do echo \"0123456789abcdef0123456789abcdef\"; i=$((i+1)); done; echo \"TAIL_MARKER\"")
                    .maxOutputBytes(256)
                    .timeout(Duration.ofSeconds(10))
                    .build());
            assertEquals(0, truncated.exitCode());
            assertTrue(truncated.truncated());
            assertTrue(truncated.stdout().getBytes(StandardCharsets.UTF_8).length <= 256);
            assertTrue(truncated.stdout().contains("TAIL_MARKER"));

            // Timeout returns timedOut=true with partial output
            ExecResult timedOut = sandbox.exec(ExecRequest.builder("echo partial-out; sleep 10")
                    .timeout(Duration.ofMillis(250))
                    .build());
            assertTrue(timedOut.timedOut());
            assertTrue(timedOut.stdout().contains("partial-out"));

            // AbortSignal kills process tree (parent + descendant) and throws AbortedException
            AbortSignal.Controller controller = AbortSignal.create();
            Thread aborter = HuskyExecutors.startThread(() -> {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
                controller.abort("User cancelled");
            });
            AbortSignal.AbortedException aborted = assertThrows(AbortSignal.AbortedException.class,
                    () -> sandbox.exec(ExecRequest.builder("sh -c 'sleep 30' & wait")
                            .abortSignal(controller.signal())
                            .timeout(Duration.ofSeconds(15))
                            .build()));
            assertTrue(aborted.getMessage().contains("User cancelled"));
            aborter.interrupt();
        }
        assertFalse(Files.exists(ephemeralDir), "ephemeral() must delete temp dir on close()");
    }
}
