package dev.openhusky.sandbox;

import dev.openhusky.ai.provider.AbortSignal;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DockerSandboxTest {

    @Test
    void fullLifecycleAndFileOperationsViaCommandExecutorSeam() {
        List<RecordedCall> calls = new ArrayList<>();
        byte[] binaryPayload = new byte[]{0x00, 0x01, 0x7F, (byte) 0x80, (byte) 0xFF};

        DockerSandbox.CommandExecutor executor = (cmd, env, timeout, signal, maxOut, onLine, stdin) -> {
            calls.add(new RecordedCall(cmd, stdin));
            if (cmd.size() >= 2 && "run".equals(cmd.get(1))) {
                return rawOk("cid-123456\n");
            }
            if (cmd.size() >= 2 && "rm".equals(cmd.get(1))) {
                return rawOk("");
            }
            if (cmd.size() >= 2 && "exec".equals(cmd.get(1))) {
                String joined = String.join(" ", cmd);
                if (joined.contains("mkdir -p \"$1\"") && stdin == null) {
                    return rawOk("");
                }
                if (joined.contains("cat > \"$1\"")) {
                    return rawOk("");
                }
                if (joined.contains("head -c \"$2\" \"$1\"")) {
                    String target = cmd.get(cmd.size() - 2);
                    if (target.endsWith("/missing.txt")) {
                        return new ProcessRunner.RawResult(44, new byte[0], new byte[0], 1, false, false);
                    }
                    if (target.endsWith("/too-big.bin")) {
                        return new ProcessRunner.RawResult(0, new byte[11], new byte[0], 1, false, false);
                    }
                    return new ProcessRunner.RawResult(0, binaryPayload, new byte[0], 1, false, false);
                }
                if (cmd.contains("test") && cmd.contains("-e")) {
                    String target = cmd.get(cmd.size() - 1);
                    int code = target.endsWith("/exists.txt") ? 0 : 1;
                    return new ProcessRunner.RawResult(code, new byte[0], new byte[0], 1, false, false);
                }
                if (joined.contains("rm -rf -- \"$1\"")) {
                    String target = cmd.get(cmd.size() - 1);
                    int code = target.endsWith("/old.txt") ? 0 : 44;
                    return new ProcessRunner.RawResult(code, new byte[0], new byte[0], 1, false, false);
                }
                if (joined.contains("find \"$1\" -mindepth 1")) {
                    return rawOk("d\t0\t/workspace/src\nf\t42\t/workspace/src/Main.java\nf\t5\t/workspace/README.md\n");
                }
                if (joined.contains("echo hello")) {
                    return rawOk("hello-docker\n");
                }
            }
            return rawOk("");
        };

        DockerSandbox sandbox = DockerSandbox.builder("python:3.12-slim")
                .extraEnv(Map.of("PYTHONDONTWRITEBYTECODE", "1"))
                .commandExecutor(executor)
                .build();

        assertEquals("docker", sandbox.backendType());
        assertEquals("/workspace", sandbox.workspaceRoot());
        assertTrue(sandbox.supportsExec());
        assertNull(sandbox.containerId());

        // Trigger lazy start via writeBytes
        sandbox.writeBytes("bin/data.bin", binaryPayload);
        assertEquals("cid-123456", sandbox.containerId());

        // Verify docker run hardening flags
        List<String> runCmd = calls.get(0).command();
        assertEquals("docker", runCmd.get(0));
        assertEquals("run", runCmd.get(1));
        assertTrue(runCmd.containsAll(List.of(
                "-d", "--rm", "--init",
                "--network", "none",
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges",
                "--memory", "512m",
                "--cpus", "1",
                "--pids-limit", "128",
                "-e", "PYTHONDONTWRITEBYTECODE=1",
                "-w", "/workspace",
                "python:3.12-slim", "sleep", "infinity"
        )));

        // Verify binary-safe writeBytes stdin payload and target arg
        RecordedCall writeCall = calls.get(2);
        assertTrue(writeCall.command().contains("-i"));
        assertEquals("/workspace/bin/data.bin", writeCall.command().get(writeCall.command().size() - 1));
        assertArrayEquals(binaryPayload, writeCall.stdin());

        // Binary-safe readBytes + missing (44) + maxBytes exceeded
        assertArrayEquals(binaryPayload, sandbox.readBytes("bin/data.bin", 64));
        assertThrows(SandboxException.class, () -> sandbox.readBytes("missing.txt", 64));
        assertThrows(SandboxException.class, () -> sandbox.readBytes("too-big.bin", 10));

        // exists & delete
        assertTrue(sandbox.exists("exists.txt"));
        assertFalse(sandbox.exists("nope.txt"));
        assertTrue(sandbox.delete("old.txt"));
        assertFalse(sandbox.delete("missing.txt"));

        // list parses relative paths cleanly
        List<FileEntry> entries = sandbox.list(".", true, 50);
        assertEquals(List.of("README.md", "src", "src/Main.java"),
                entries.stream().map(FileEntry::relativePath).toList());
        assertEquals(42L, entries.get(2).sizeBytes());

        // exec passes -w and -e flags
        ExecResult execRes = sandbox.exec(ExecRequest.builder("echo hello")
                .workingDirectory("src")
                .putEnv("FOO", "bar")
                .timeout(Duration.ofSeconds(15))
                .abortSignal(AbortSignal.none())
                .build());
        assertEquals(0, execRes.exitCode());
        assertEquals("hello-docker\n", execRes.stdout());
        List<String> execCmd = calls.get(calls.size() - 1).command();
        assertTrue(Arrays.asList("-w", "/workspace/src").stream().allMatch(execCmd::contains));
        assertTrue(execCmd.contains("FOO=bar"));
        assertTrue(execCmd.contains("echo hello"));

        // Idempotent close() invokes docker rm -f once
        sandbox.close();
        sandbox.close();
        long rmCount = calls.stream()
                .filter(c -> c.command().size() >= 3 && "rm".equals(c.command().get(1)) && "-f".equals(c.command().get(2)))
                .count();
        assertEquals(1, rmCount);
        assertThrows(SandboxException.class, () -> sandbox.exists("after-close.txt"));
    }

    @Test
    void buildRunCommandSupportsNetworkAndReadOnlyRootFs() {
        DockerSandbox custom = DockerSandbox.builder("alpine:3.20")
                .dockerBinary("/usr/local/bin/docker")
                .workspaceDir("/app")
                .networkAccess(true)
                .memoryLimit("1g")
                .cpuLimit("2")
                .pidsLimit(256)
                .readOnlyRootFs(true)
                .build();

        List<String> cmd = custom.buildRunCommand();
        assertEquals("/usr/local/bin/docker", cmd.get(0));
        assertFalse(cmd.contains("--network"));
        assertTrue(cmd.contains("--read-only"));
        assertTrue(cmd.contains("/app"));
        assertTrue(cmd.contains("1g"));
        assertTrue(cmd.contains("2"));
        assertTrue(cmd.contains("256"));
    }

    private static ProcessRunner.RawResult rawOk(String stdout) {
        return new ProcessRunner.RawResult(0, stdout.getBytes(StandardCharsets.UTF_8), new byte[0], 1, false, false);
    }

    private record RecordedCall(List<String> command, byte[] stdin) {}
}
