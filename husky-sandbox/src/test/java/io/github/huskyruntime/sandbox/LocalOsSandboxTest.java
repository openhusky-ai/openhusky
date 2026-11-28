package io.github.huskyruntime.sandbox;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LocalOsSandboxTest {

    @TempDir
    Path tempDir;

    @Test
    void buildBwrapCommandMatchesExpectedIsolationFlags() {
        Path ws = Path.of("/var/workspaces/demo");
        Path cwd = Path.of("/var/workspaces/demo/sub");
        List<Path> extras = List.of(Path.of("/opt/tools"), Path.of("/etc/ssl/certs"));

        List<String> isolated = LocalOsSandbox.buildBwrapCommand(ws, cwd, extras, false, "echo hello");
        assertEquals(List.of(
                "bwrap",
                "--ro-bind", "/", "/",
                "--dev", "/dev",
                "--proc", "/proc",
                "--tmpfs", "/tmp",
                "--ro-bind", "/opt/tools", "/opt/tools",
                "--ro-bind", "/etc/ssl/certs", "/etc/ssl/certs",
                "--bind", "/var/workspaces/demo", "/var/workspaces/demo",
                "--unshare-net",
                "--die-with-parent",
                "--chdir", "/var/workspaces/demo/sub",
                "--", "/bin/sh", "-c", "echo hello"
        ), isolated);

        List<String> networked = LocalOsSandbox.buildBwrapCommand(ws, ws, List.of(), true, "curl example.com");
        assertFalse(networked.contains("--unshare-net"));
        assertTrue(networked.contains("--die-with-parent"));
    }

    @Test
    void buildSeatbeltProfileEscapesSbplPathsAndTogglesNetwork() {
        Path ws = Path.of("/tmp/ws-\"quoted\"\\dir");
        Path tmp = Path.of("/private/tmp");
        Path extra = Path.of("/opt/custom\"path");

        String denyNet = LocalOsSandbox.buildSeatbeltProfile(ws, tmp, List.of(extra), false);
        assertTrue(denyNet.contains("(version 1)"));
        assertTrue(denyNet.contains("(deny default)"));
        assertTrue(denyNet.contains("(subpath \"/tmp/ws-\\\"quoted\\\"\\\\dir\")"));
        assertTrue(denyNet.contains("(subpath \"/opt/custom\\\"path\")"));
        assertTrue(denyNet.contains("(subpath \"/private/tmp\")"));
        assertTrue(denyNet.contains("(deny network*)"));
        assertFalse(denyNet.contains("(allow network*)"));

        String allowNet = LocalOsSandbox.buildSeatbeltProfile(ws, tmp, List.of(), true);
        assertTrue(allowNet.contains("(allow network*)"));
        assertFalse(allowNet.contains("(deny network*)"));
    }

    @Test
    void failClosedByDefaultAndOptionalHostFallbackWhenUnavailable() throws Exception {
        Path ws = Files.createDirectory(tempDir.resolve("ws"));

        try (LocalOsSandbox failClosed = LocalOsSandbox.builder(ws)
                .capabilityOverride(LocalOsSandbox.Capability.UNAVAILABLE)
                .build()) {
            assertEquals(LocalOsSandbox.FallbackPolicy.FAIL_CLOSED, failClosed.fallbackPolicy());
            assertEquals(LocalOsSandbox.Capability.UNAVAILABLE, failClosed.capability());

            // File I/O still works cleanly through internal LocalHostSandbox jail
            failClosed.writeBytes("hello.txt", "hi".getBytes(StandardCharsets.UTF_8));
            assertEquals("hi", new String(failClosed.readBytes("hello.txt", 100), StandardCharsets.UTF_8));
            assertThrows(SandboxException.class, () -> failClosed.readBytes("../escape", 100));

            SandboxException ex = assertThrows(SandboxException.class,
                    () -> failClosed.exec(ExecRequest.of("echo should-fail")));
            assertTrue(ex.getMessage().contains("FAIL_CLOSED"));
        }

        try (LocalOsSandbox fallback = LocalOsSandbox.builder(ws)
                .capabilityOverride(LocalOsSandbox.Capability.UNAVAILABLE)
                .fallbackPolicy(LocalOsSandbox.FallbackPolicy.ALLOW_HOST_FALLBACK)
                .build()) {
            ExecResult res = fallback.exec(ExecRequest.of("echo fallback-ok"));
            assertEquals(0, res.exitCode());
            assertTrue(res.stdout().contains("fallback-ok"));
        }
    }

    @Test
    void conditionalRealOsSandboxSmokeTest() {
        LocalOsSandbox.Capability cap = LocalOsSandbox.detectCapability();
        Assumptions.assumeTrue(cap != LocalOsSandbox.Capability.UNAVAILABLE,
                "No bwrap or sandbox-exec available on host");

        try (LocalOsSandbox sandbox = LocalOsSandbox.ephemeral()) {
            ExecResult probe = sandbox.exec(ExecRequest.builder("echo os-sandbox-ok && pwd")
                    .timeout(Duration.ofSeconds(10))
                    .build());
            if (cap == LocalOsSandbox.Capability.BUBBLEWRAP && probe.exitCode() != 0) {
                Assumptions.abort("Host kernel/container does not permit unprivileged bwrap namespaces: " + probe.stderr());
            }
            assertEquals(0, probe.exitCode());
            assertTrue(probe.stdout().contains("os-sandbox-ok"));
        }
    }
}
