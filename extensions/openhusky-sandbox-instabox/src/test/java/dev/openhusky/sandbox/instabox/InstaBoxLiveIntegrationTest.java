package dev.openhusky.sandbox.instabox;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.sandbox.ExecRequest;
import dev.openhusky.sandbox.ExecResult;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxToolkit;
import dev.openhusky.sandbox.remote.SandboxHandle;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live end-to-end integration test against the real InstaBox cloud API ({@code https://api.instabox.sh}).
 *
 * <p>Requires environment variables {@code INSTABOX_API_KEY} and {@code INSTABOX_MACHINE_ID}.
 * Operates inside an isolated temporary subdirectory {@code /data/home/openhusky-live-test-<uuid>}
 * that is cleaned up in {@code finally}, and restores the machine's initial suspended state so it
 * works safely on a 1-machine Free tier account.</p>
 */
@Tag("live")
class InstaBoxLiveIntegrationTest {

    @Test
    void liveAttachFileExecToolkitSuspendAndCrossPodReattach() {
        String apiKey = System.getenv("INSTABOX_API_KEY");
        String machineId = System.getenv("INSTABOX_MACHINE_ID");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank()
                        && machineId != null && !machineId.isBlank(),
                "INSTABOX_API_KEY and INSTABOX_MACHINE_ID must be set for live InstaBox tests");

        String baseUrl = System.getenv("INSTABOX_BASE_URL");
        String tempDirName = "openhusky-live-test-" + UUID.randomUUID().toString().substring(0, 8);
        String isolatedWorkspace = "/data/home/" + tempDirName;

        InstaBoxSandboxProvider.Builder probeBuilder = InstaBoxSandboxProvider.builder()
                .apiKey(apiKey)
                .autoWakeOnAttach(false);
        if (baseUrl != null && !baseUrl.isBlank()) {
            probeBuilder.baseUrl(baseUrl);
        }
        InstaBoxSandboxProvider probeProvider = probeBuilder.build();

        SandboxHandle rootHandle = new SandboxHandle(
                InstaBoxSandboxProvider.PROVIDER_ID,
                machineId.trim(),
                "/data/home",
                probeProvider.baseUrl(),
                null,
                Map.of()
        );
        final boolean wasInitiallyRunning;
        try (InstaBoxSandbox probe = probeProvider.attach(rootHandle)) {
            wasInitiallyRunning = probe.isRunning();
        }

        InstaBoxSandboxProvider.Builder podABuilder = InstaBoxSandboxProvider.builder()
                .apiKey(apiKey)
                .autoWakeOnAttach(true);
        if (baseUrl != null && !baseUrl.isBlank()) {
            podABuilder.baseUrl(baseUrl);
        }
        InstaBoxSandboxProvider podAProvider = podABuilder.build();

        SandboxHandle workspaceHandle = new SandboxHandle(
                InstaBoxSandboxProvider.PROVIDER_ID,
                machineId.trim(),
                isolatedWorkspace,
                podAProvider.baseUrl(),
                null,
                Map.of("suite", "openhusky-live-test")
        );

        try {
            // ---- Pod A: attach/wake -> file ops -> exec -> SandboxToolkit -> suspend ----
            try (InstaBoxSandbox sandboxA = podAProvider.attach(workspaceHandle)) {
                assertTrue(sandboxA.isRunning(), "Machine should be running after attach(autoWakeOnAttach=true)");

                sandboxA.writeBytes("notes/status.txt", "STATE=DRAFT\nSOURCE=openhusky\n"
                        .getBytes(StandardCharsets.UTF_8));
                assertTrue(sandboxA.exists("notes/status.txt"));

                String readBack = new String(sandboxA.readBytes("notes/status.txt", 4096), StandardCharsets.UTF_8);
                assertTrue(readBack.contains("STATE=DRAFT"));

                List<FileEntry> listed = sandboxA.list(".", true, 100);
                assertTrue(listed.stream().anyMatch(e -> "notes/status.txt".equals(e.relativePath())),
                        "Expected notes/status.txt in list: " + listed);

                ExecResult exec = sandboxA.exec(ExecRequest.builder("echo OPENHUSKY_L4_OK && pwd")
                        .timeout(Duration.ofSeconds(30))
                        .build());
                assertEquals(0, exec.exitCode(), "stderr: " + exec.stderr());
                assertTrue(exec.stdout().contains("OPENHUSKY_L4_OK"), exec.stdout());
                assertTrue(exec.stdout().contains(isolatedWorkspace), exec.stdout());

                // SandboxToolkit edit_file + grep_files
                Map<String, AgentTool> tools = new LinkedHashMap<>();
                for (AgentTool tool : SandboxToolkit.tools(sandboxA)) {
                    tools.put(tool.spec().name(), tool);
                }
                ToolContext ctx = new ToolContext("live-sess", "live-run", "live-call",
                        Principal.anonymous(), AbortSignal.none(), null, Map.of());

                ToolResult editRes = tools.get("edit_file").execute(ctx,
                        Map.of("path", "notes/status.txt", "old_text", "STATE=DRAFT", "new_text", "STATE=FINAL"));
                assertFalse(editRes.isError(), editRes.plainText());

                ToolResult grepRes = tools.get("grep_files").execute(ctx,
                        Map.of("pattern", "STATE=FINAL"));
                assertFalse(grepRes.isError(), grepRes.plainText());
                assertTrue(grepRes.plainText().contains("notes/status.txt"));

                // Suspend machine before handing off SandboxHandle to Pod B
                sandboxA.suspend();
                assertFalse(sandboxA.isRunning(), "Machine should be suspended after suspend()");
            }

            // Serialize & restore handle without any API key
            String serialized = workspaceHandle.toJson();
            assertFalse(serialized.contains(apiKey), "SandboxHandle must never leak INSTABOX_API_KEY");
            SandboxHandle restoredHandle = SandboxHandle.fromJson(serialized);

            // ---- Pod B: independent provider re-attaches, wakes, and reads persisted file ----
            InstaBoxSandboxProvider.Builder podBBuilder = InstaBoxSandboxProvider.builder()
                    .apiKey(apiKey)
                    .autoWakeOnAttach(true);
            if (baseUrl != null && !baseUrl.isBlank()) {
                podBBuilder.baseUrl(baseUrl);
            }
            InstaBoxSandboxProvider podBProvider = podBBuilder.build();

            try (InstaBoxSandbox sandboxB = podBProvider.attach(restoredHandle)) {
                assertTrue(sandboxB.isRunning(), "Pod B attach should wake suspended machine");
                String persisted = new String(sandboxB.readBytes("notes/status.txt", 4096), StandardCharsets.UTF_8);
                assertTrue(persisted.contains("STATE=FINAL"), "Persisted edit should survive suspend/resume: " + persisted);
            }
        } finally {
            // Cleanup isolated temp directory & restore initial suspended state
            try (InstaBoxSandbox cleanup = podAProvider.attach(rootHandle)) {
                cleanup.delete(tempDirName);
                if (!wasInitiallyRunning) {
                    cleanup.suspend();
                }
            } catch (Exception e) {
                System.err.println("[WARN] Best-effort live InstaBox cleanup failed: " + e.getMessage());
            }
        }
    }
}
