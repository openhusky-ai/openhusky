package io.github.huskyruntime.sandbox;

import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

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

            // read_file pagination
            ToolResult page1 = tools.get("read_file").execute(ctx, Map.of("path", "doc.txt", "start_line", 2, "limit", 3));
            assertFalse(page1.isError());
            assertTrue(page1.plainText().contains("2 | line-2"));
            assertTrue(page1.plainText().contains("4 | line-4"));
            assertTrue(page1.plainText().contains("Showing lines 2-4 of 10. Call read_file with start_line=5 to continue."));
            assertEquals(true, page1.details().get("truncated"));

            // read_file binary rejection
            ToolResult binRes = tools.get("read_file").execute(ctx, Map.of("path", "bin.dat"));
            assertTrue(binRes.isError());
            assertTrue(binRes.plainText().toLowerCase(Locale.ROOT).contains("binary"));

            // edit_file: 0 matches
            ToolResult notFound = tools.get("edit_file").execute(ctx, Map.of(
                    "path", "dup.txt", "old_text", "gamma", "new_text", "delta"));
            assertTrue(notFound.isError());
            assertTrue(notFound.plainText().contains("not found"));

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

            // Output truncation without deadlock on large output
            ExecResult truncated = sandbox.exec(ExecRequest.builder(
                            "i=0; while [ $i -lt 500 ]; do echo \"0123456789abcdef0123456789abcdef\"; i=$((i+1)); done")
                    .maxOutputBytes(256)
                    .timeout(Duration.ofSeconds(10))
                    .build());
            assertEquals(0, truncated.exitCode());
            assertTrue(truncated.truncated());
            assertTrue(truncated.stdout().getBytes(StandardCharsets.UTF_8).length <= 256);

            // Timeout returns timedOut=true with partial output
            ExecResult timedOut = sandbox.exec(ExecRequest.builder("echo partial-out; sleep 10")
                    .timeout(Duration.ofMillis(250))
                    .build());
            assertTrue(timedOut.timedOut());
            assertTrue(timedOut.stdout().contains("partial-out"));

            // AbortSignal kills process tree (parent + descendant) and throws AbortedException
            AbortSignal.Controller controller = AbortSignal.create();
            Thread aborter = Thread.startVirtualThread(() -> {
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
