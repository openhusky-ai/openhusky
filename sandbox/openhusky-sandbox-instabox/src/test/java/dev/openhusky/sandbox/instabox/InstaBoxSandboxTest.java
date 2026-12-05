package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.sandbox.ExecRequest;
import dev.openhusky.sandbox.ExecResult;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxToolkit;
import dev.openhusky.sandbox.remote.RemoteSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;
import dev.openhusky.sandbox.remote.SandboxHandle;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 100% offline wire &amp; contract tests for L4 {@link SandboxHandle}, {@link RemoteSandboxProvider},
 * {@link InstaBoxSandboxProvider}, and {@link InstaBoxSandbox} against a local JDK {@link HttpServer}
 * implementing InstaBox OpenAPI 3.1 endpoints.
 */
class InstaBoxSandboxTest {

    private static final String TEST_API_KEY = "ibk_test_secret_key_must_never_leak_987654";
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private MockInstaBoxServer mockServer;
    private InstaBoxSandboxProvider provider;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockInstaBoxServer(TEST_API_KEY);
        mockServer.start();
        provider = InstaBoxSandboxProvider.builder()
                .baseUrl(mockServer.baseUrl())
                .apiKey(TEST_API_KEY)
                .operationPollWaitSeconds(2)
                .operationTimeout(Duration.ofSeconds(10))
                .build();
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop();
        }
    }

    @Test
    void fullAgentSandboxContractAndSandboxToolkit() {
        RemoteSandboxSpec spec = RemoteSandboxSpec.builder()
                .name("agent-box-1")
                .image("agent-browser")
                .workspaceRoot("/data/home/project")
                .vcpus(4)
                .memoryMb(8192)
                .autoSuspendAfterSeconds(1800)
                .putEnv("APP_ENV", "test")
                .putMetadata("tenant", "acme")
                .build();

        try (InstaBoxSandbox sandbox = provider.create(spec)) {
            assertEquals("l4-instabox", sandbox.backendType());
            assertEquals("/data/home/project", sandbox.workspaceRoot());
            assertTrue(sandbox.supportsExec());
            assertTrue(sandbox.isRunning());
            assertEquals("instabox", sandbox.handle().provider());
            assertEquals("acme", sandbox.handle().metadata().get("tenant"));

            // Verify POST /v1/machines sent exact OpenAPI fields
            JsonNode createReq = mockServer.lastCreateRequest.get();
            assertNotNull(createReq);
            assertEquals("agent-box-1", createReq.path("name").asText());
            assertEquals("agent-browser", createReq.path("templateId").asText());
            assertEquals(4, createReq.path("vcpus").asInt());
            assertEquals(8192, createReq.path("memMiB").asInt());
            assertEquals(1800, createReq.path("autoSuspendAfterSeconds").asInt());
            assertEquals("test", createReq.path("env").path("APP_ENV").asText());
            assertTrue(mockServer.operationPollCount.get() >= 2, "Expected async 202 operation polling");

            // writeBytes + readBytes + Range truncation + empty file (416 -> byte[0])
            sandbox.writeBytes("src/App.java", "public class App {\n    String msg = \"hello world\";\n}\n"
                    .getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("empty.txt", new byte[0]);
            sandbox.writeBytes(".git/HEAD", "ref: refs/heads/main\n".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("node_modules/pkg/index.js", "module.exports = 1;\n".getBytes(StandardCharsets.UTF_8));
            sandbox.writeBytes("docs/readme.md", "# Readme\nhello from docs\n".getBytes(StandardCharsets.UTF_8));

            assertTrue(sandbox.exists("src/App.java"));
            assertTrue(sandbox.exists("src"));
            assertFalse(sandbox.exists("does-not-exist.txt"));

            byte[] full = sandbox.readBytes("src/App.java", 4096);
            assertTrue(new String(full, StandardCharsets.UTF_8).contains("hello world"));

            // Range truncation: maxBytes = 6 -> "public"
            byte[] truncated = sandbox.readBytes("src/App.java", 6);
            assertEquals("public", new String(truncated, StandardCharsets.UTF_8));
            assertEquals("bytes=0-5", mockServer.lastRangeHeader.get());

            // Empty 0-byte file via 416 Content-Range: bytes */0
            assertEquals(0, sandbox.readBytes("empty.txt", 1024).length);

            // Missing file throws SandboxException
            assertThrows(SandboxException.class, () -> sandbox.readBytes("missing.txt", 100));

            // list non-recursive vs recursive (respecting DEFAULT_IGNORED_DIRS & maxEntries)
            List<FileEntry> topLevel = sandbox.list(".", false, 100);
            List<String> topNames = topLevel.stream().map(FileEntry::relativePath).toList();
            assertTrue(topNames.contains("src"));
            assertTrue(topNames.contains("empty.txt"));
            assertTrue(topNames.contains(".git"));

            List<FileEntry> recursive = sandbox.list(".", true, 100);
            List<String> recPaths = recursive.stream().map(FileEntry::relativePath).toList();
            assertTrue(recPaths.contains("src/App.java"));
            assertTrue(recPaths.contains("docs/readme.md"));
            assertFalse(recPaths.stream().anyMatch(p -> p.startsWith(".git")),
                    "Recursive listing must skip .git: " + recPaths);
            assertFalse(recPaths.stream().anyMatch(p -> p.startsWith("node_modules")),
                    "Recursive listing must skip node_modules: " + recPaths);

            List<FileEntry> capped = sandbox.list(".", true, 2);
            assertEquals(2, capped.size());

            // delete uses shell-free argv ["rm", "-rf", "--", absPath]
            assertTrue(sandbox.delete("empty.txt"));
            assertFalse(sandbox.exists("empty.txt"));
            assertFalse(sandbox.delete("empty.txt"));
            JsonNode deleteExec = mockServer.lastExecRequest.get();
            assertNotNull(deleteExec);
            assertTrue(deleteExec.has("argv"));
            assertFalse(deleteExec.has("cmd"));
            assertEquals("rm", deleteExec.path("argv").get(0).asText());
            assertEquals("-rf", deleteExec.path("argv").get(1).asText());
            assertEquals("--", deleteExec.path("argv").get(2).asText());
            assertEquals("/data/home/project/empty.txt", deleteExec.path("argv").get(3).asText());

            // exec SSE streaming (with stdout, stderr, : ping, onOutputLine, cwd, envs)
            List<String> streamedLines = new CopyOnWriteArrayList<>();
            ExecResult sseResult = sandbox.exec(ExecRequest.builder("echo_sse")
                    .workingDirectory("src")
                    .putEnv("MY_VAR", "42")
                    .timeout(Duration.ofSeconds(15))
                    .onOutputLine(streamedLines::add)
                    .build());
            assertEquals(0, sseResult.exitCode());
            assertFalse(sseResult.timedOut());
            assertFalse(sseResult.truncated());
            assertEquals("line-1\nline-2\n", sseResult.stdout());
            assertEquals("warn-1\n", sseResult.stderr());
            assertEquals(List.of("line-1", "line-2", "warn-1"), streamedLines);
            JsonNode sseExecReq = mockServer.lastExecRequest.get();
            assertEquals("/data/home/project/src", sseExecReq.path("cwd").asText());
            assertEquals("42", sseExecReq.path("envs").path("MY_VAR").asText());
            assertEquals(15, sseExecReq.path("timeoutSeconds").asInt());

            // exec JSON fallback + maxOutputBytes truncation
            mockServer.forceJsonExec.set(true);
            ExecResult jsonResult = sandbox.exec(ExecRequest.builder("echo_json_long")
                    .maxOutputBytes(10)
                    .build());
            mockServer.forceJsonExec.set(false);
            assertEquals(0, jsonResult.exitCode());
            assertTrue(jsonResult.truncated());
            assertEquals(10, jsonResult.stdout().getBytes(StandardCharsets.UTF_8).length);
            assertEquals("0123456789", jsonResult.stdout());

            // Activity lease acquire & release
            Instant leaseExpiry = sandbox.acquireActivityLease("agent-turn-1", 300);
            assertNotNull(leaseExpiry);
            assertTrue(mockServer.activeLeases.containsKey(sandbox.id() + ":agent-turn-1"));
            sandbox.releaseActivityLease("agent-turn-1");
            assertFalse(mockServer.activeLeases.containsKey(sandbox.id() + ":agent-turn-1"));

            // All 6 SandboxToolkit tools work cleanly against InstaBoxSandbox
            Map<String, AgentTool> tools = new LinkedHashMap<>();
            for (AgentTool t : SandboxToolkit.tools(sandbox)) {
                tools.put(t.spec().name(), t);
            }
            assertEquals(Set.of("read_file", "glob_files", "grep_files", "write_file", "edit_file", "shell_exec"),
                    tools.keySet());

            ToolContext ctx = new ToolContext("sess-1", "run-1", "call-1",
                    Principal.anonymous(), AbortSignal.none(), null, Map.of());

            ToolResult writeRes = tools.get("write_file").execute(ctx,
                    Map.of("path", "notes/todo.txt", "content", "STATUS=DRAFT\nITEM=remote-l4\n"));
            assertFalse(writeRes.isError(), writeRes.plainText());

            ToolResult editRes = tools.get("edit_file").execute(ctx,
                    Map.of("path", "notes/todo.txt", "old_text", "STATUS=DRAFT", "new_text", "STATUS=FINAL"));
            assertFalse(editRes.isError(), editRes.plainText());

            ToolResult readRes = tools.get("read_file").execute(ctx, Map.of("path", "notes/todo.txt"));
            assertFalse(readRes.isError(), readRes.plainText());
            assertTrue(readRes.plainText().contains("STATUS=FINAL"));

            ToolResult globRes = tools.get("glob_files").execute(ctx, Map.of("pattern", "**/*.txt"));
            assertFalse(globRes.isError(), globRes.plainText());
            assertTrue(globRes.plainText().contains("notes/todo.txt"));

            ToolResult grepRes = tools.get("grep_files").execute(ctx, Map.of("pattern", "STATUS=FINAL"));
            assertFalse(grepRes.isError(), grepRes.plainText());
            assertTrue(grepRes.plainText().contains("notes/todo.txt"));

            ToolResult execRes = tools.get("shell_exec").execute(ctx, Map.of("command", "echo_sse"));
            assertFalse(execRes.isError(), execRes.plainText());
            assertTrue(execRes.plainText().contains("line-1"));

            // close() must NOT destroy the remote machine
            SandboxHandle handle = sandbox.handle();
            sandbox.close();
            assertTrue(mockServer.machines.containsKey(handle.sandboxId()),
                    "close() must not destroy the remote sandbox");

            // Explicit destroy() sends DELETE with X-Confirm-Delete
            provider.destroy(handle);
            assertFalse(mockServer.machines.containsKey(handle.sandboxId()));
            assertEquals(handle.sandboxId(), mockServer.lastConfirmDeleteHeader.get());
        }
    }

    @Test
    void autoWakeAndRetryOn409MachineNotRunning() {
        try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.defaults())) {
            sandbox.writeBytes("hello.txt", "before-sleep".getBytes(StandardCharsets.UTF_8));

            // Case 1: Idle auto-suspend -> 409 machine_not_running -> /wake -> single retry succeeds!
            MockMachine machine = mockServer.machines.get(sandbox.id());
            machine.state = "suspended";
            machine.autoSuspendedAt = Instant.now().toString();

            byte[] read = sandbox.readBytes("hello.txt", 1024);
            assertEquals("before-sleep", new String(read, StandardCharsets.UTF_8));
            assertEquals("running", machine.state);
            assertTrue(mockServer.wakeCalls.get() >= 1, "Expected /wake call for idle-suspended machine");

            // Case 2: Manual suspend -> 409 machine_not_running on exec -> /resume + poll -> single retry succeeds!
            machine.state = "suspended";
            machine.autoSuspendedAt = null;
            int resumeBefore = mockServer.resumeCalls.get();

            ExecResult res = sandbox.exec(ExecRequest.of("echo_sse"));
            assertEquals(0, res.exitCode());
            assertTrue(res.stdout().contains("line-1"));
            assertEquals("running", machine.state);
            assertEquals(resumeBefore + 1, mockServer.resumeCalls.get(),
                    "Expected /resume call for manually-suspended machine");
        }
    }

    @Test
    void abortSignalCooperativelyCancelsSlowSseExec() throws Exception {
        try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.defaults())) {
            AbortSignal.Controller controller = AbortSignal.create();
            List<String> received = new CopyOnWriteArrayList<>();

            // Trigger abort shortly after the first SSE chunk arrives
            Thread aborter = HuskyExecutors.startThread("test-aborter", () -> {
                try {
                    assertTrue(mockServer.slowExecStarted.await(5, TimeUnit.SECONDS));
                    Thread.sleep(80);
                    controller.abort("user-cancelled");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            long startNanos = System.nanoTime();
            AbortSignal.AbortedException ex = assertThrows(AbortSignal.AbortedException.class, () ->
                    sandbox.exec(ExecRequest.builder("slow_sse")
                            .timeout(Duration.ofSeconds(30))
                            .abortSignal(controller.signal())
                            .onOutputLine(received::add)
                            .build()));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            aborter.join(2000);

            assertEquals("user-cancelled", ex.getMessage());
            assertTrue(elapsedMs < 3000, "Expected fast cancellation, took " + elapsedMs + "ms");
            assertTrue(received.contains("tick-0"), "Should have received initial SSE line before abort");
        }
    }

    @Test
    void strictSandboxPathsConfinementRejectsTraversalAndSymlinkEscape() {
        try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
                .workspaceRoot("/data/home/ws")
                .build())) {

            // Client-side path traversal / absolute / backslash / null-byte / root rejections
            assertThrows(SandboxException.class, () -> sandbox.readBytes("../etc/passwd", 1024));
            assertThrows(SandboxException.class, () -> sandbox.readBytes("/etc/passwd", 1024));
            assertThrows(SandboxException.class, () -> sandbox.readBytes("a\0b.txt", 1024));
            assertThrows(SandboxException.class, () -> sandbox.readBytes("a\\b.txt", 1024));
            assertThrows(SandboxException.class, () -> sandbox.readBytes(".", 1024));

            assertThrows(SandboxException.class, () -> sandbox.writeBytes("../escape.txt", new byte[]{1}));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("/etc/evil", new byte[]{1}));
            assertThrows(SandboxException.class, () -> sandbox.writeBytes("sub/../../outside", new byte[]{1}));

            assertThrows(SandboxException.class, () -> sandbox.exists("../etc/passwd"));
            assertThrows(SandboxException.class, () -> sandbox.exists("/etc/passwd"));
            assertThrows(SandboxException.class, () -> sandbox.exists("foo\0bar"));

            assertThrows(SandboxException.class, () -> sandbox.delete("."));
            assertThrows(SandboxException.class, () -> sandbox.delete("../outside"));
            assertThrows(SandboxException.class, () -> sandbox.delete("/etc/passwd"));

            assertThrows(SandboxException.class, () -> sandbox.list("../etc", false, 10));
            assertThrows(SandboxException.class, () -> sandbox.list("/etc", false, 10));

            assertThrows(SandboxException.class, () -> ExecRequest.builder("pwd").workingDirectory("../etc").build());
            assertThrows(SandboxException.class, () -> ExecRequest.builder("pwd").workingDirectory("/etc").build());

            // Server-reported symlink resolution escape via X-Instabox-File-Path header
            sandbox.writeBytes("symlink-escape.txt", "secret".getBytes(StandardCharsets.UTF_8));
            mockServer.overrideResolvedFilePath.put("/data/home/ws/symlink-escape.txt", "/etc/passwd");
            SandboxException escapeEx = assertThrows(SandboxException.class,
                    () -> sandbox.readBytes("symlink-escape.txt", 1024));
            assertTrue(escapeEx.getMessage().contains("escapes workspace root"), escapeEx.getMessage());
        }
    }

    @Test
    void statelessBrainPodHandoffViaSessionStoreWithoutApiKeyLeakage(@TempDir Path tempDir) throws IOException {
        JsonlSessionStore sessionStore = JsonlSessionStore.open(tempDir);
        String sessionId = "handoff-session-1";
        sessionStore.create(SessionHeader.defaults(sessionId));

        // ---- Brain Pod A ----
        InstaBoxSandboxProvider podAProvider = InstaBoxSandboxProvider.builder()
                .baseUrl(mockServer.baseUrl())
                .apiKey(TEST_API_KEY)
                .operationPollWaitSeconds(2)
                .build();

        SandboxHandle handleFromPodA;
        try (InstaBoxSandbox podASandbox = podAProvider.create(RemoteSandboxSpec.builder()
                .workspaceRoot("/data/home/pod-handoff")
                .putMetadata("sessionId", sessionId)
                .build())) {

            podASandbox.writeBytes("state/checkpoint.txt", "written-by-pod-a".getBytes(StandardCharsets.UTF_8));
            podASandbox.suspend();
            assertFalse(podASandbox.isRunning());

            handleFromPodA = podASandbox.handle();
            // Persist SandboxHandle in SessionStore via StatePatchEntry
            sessionStore.appendToLeaf(sessionId, parentId -> new SessionEntry.StatePatchEntry(
                    "entry-handle-1",
                    parentId,
                    Instant.now(),
                    "sandbox",
                    Map.of(SandboxHandle.DEFAULT_STATE_KEY, handleFromPodA.toStateMap())
            ));
        } // Pod A closes its local sandbox handle; remote machine remains intact & suspended!

        // Security assertion: ZERO API key leakage in serialized SandboxHandle JSON or JSONL SessionStore on disk!
        String handleJson = handleFromPodA.toJson();
        assertFalse(handleJson.contains(TEST_API_KEY), "SandboxHandle JSON must never contain API key");
        assertEquals(handleFromPodA, SandboxHandle.fromJson(handleJson));

        Path sessionFile = tempDir.resolve(sessionId + ".jsonl");
        String persistedJsonl = Files.readString(sessionFile, StandardCharsets.UTF_8);
        assertFalse(persistedJsonl.contains(TEST_API_KEY), "SessionStore JSONL must never contain API key");
        assertTrue(persistedJsonl.contains(handleFromPodA.sandboxId()));

        // ---- Brain Pod B (fresh SessionStore reader + fresh provider instance) ----
        JsonlSessionStore podBStore = JsonlSessionStore.open(tempDir);
        SessionProjection projection = SessionProjector.project(podBStore.getActiveBranch(sessionId));
        @SuppressWarnings("unchecked")
        Map<String, Object> restoredMap = (Map<String, Object>) projection.state()
                .get("sandbox")
                .get(SandboxHandle.DEFAULT_STATE_KEY);
        SandboxHandle restoredHandle = SandboxHandle.fromStateMap(restoredMap);
        assertEquals(handleFromPodA, restoredHandle);

        InstaBoxSandboxProvider podBProvider = InstaBoxSandboxProvider.builder()
                .baseUrl(mockServer.baseUrl())
                .apiKey(TEST_API_KEY)
                .operationPollWaitSeconds(2)
                .autoWakeOnAttach(true)
                .build();

        try (InstaBoxSandbox podBSandbox = podBProvider.attach(restoredHandle)) {
            assertTrue(podBSandbox.isRunning(), "Pod B attach should auto-resume suspended machine");
            String content = new String(podBSandbox.readBytes("state/checkpoint.txt", 4096), StandardCharsets.UTF_8);
            assertEquals("written-by-pod-a", content);

            ExecResult execResult = podBSandbox.exec(ExecRequest.of("echo_sse"));
            assertEquals(0, execResult.exitCode());
            assertTrue(execResult.stdout().contains("line-1"));
        }
    }

    @Test
    void handlesStoppedMachineStartSseErrorAndValidationEdgeCases() {
        // SandboxHandle & RemoteSandboxSpec validation + provider mismatch
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxHandle(" ", "m_1", "/data/home", null, null, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxHandle("instabox", "", "/data/home", null, null, Map.of()));
        assertThrows(SandboxException.class,
                () -> new SandboxHandle("instabox", "m_1", "relative/path", null, null, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RemoteSandboxSpec.builder().vcpus(0).build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteSandboxSpec.builder().autoSuspendAfterSeconds(-1).build());

        SandboxHandle otherProvider = new SandboxHandle("e2b", "sbx_1", "/workspace", null,
                Instant.parse("2030-01-01T00:00:00Z"), Map.of("k", "v"));
        assertEquals(otherProvider, SandboxHandle.fromJson(otherProvider.toJson()));
        assertThrows(IllegalArgumentException.class, () -> provider.attach(otherProvider));
        assertThrows(IllegalArgumentException.class, () -> provider.destroy(otherProvider));

        // Stopped machine auto-starts on attach
        InstaBoxSandbox created = provider.create(RemoteSandboxSpec.defaults());
        SandboxHandle handle = created.handle();
        created.writeBytes("dir/file.txt", "ok".getBytes(StandardCharsets.UTF_8));
        created.close();
        assertThrows(SandboxException.class, () -> created.readBytes("dir/file.txt", 64));

        MockMachine machine = mockServer.machines.get(handle.sandboxId());
        machine.state = "stopped";
        int wakesBefore = mockServer.wakeCalls.get();

        try (InstaBoxSandbox reattached = provider.attach(handle)) {
            assertTrue(reattached.isRunning());
            assertEquals("running", machine.state);
            assertEquals(wakesBefore, mockServer.wakeCalls.get(), "Stopped machine should use /start, not /wake");

            // 409 not_a_file must fail fast without triggering auto-wake
            SandboxException dirEx = assertThrows(SandboxException.class, () -> reattached.readBytes("dir", 64));
            assertTrue(dirEx.getMessage().contains("Not a regular file"), dirEx.getMessage());

            // SSE timeout result
            ExecResult timeoutRes = reattached.exec(ExecRequest.of("timeout_sse"));
            assertTrue(timeoutRes.timedOut());
            assertEquals(124, timeoutRes.exitCode());

            // SSE error event throws SandboxException
            SandboxException sseErr = assertThrows(SandboxException.class,
                    () -> reattached.exec(ExecRequest.of("error_sse")));
            assertTrue(sseErr.getMessage().contains("host_unavailable"), sseErr.getMessage());

            // Already-aborted AbortSignal throws before network call
            AbortSignal.Controller preAborted = AbortSignal.create();
            preAborted.abort("already-stopped");
            assertThrows(AbortSignal.AbortedException.class,
                    () -> reattached.exec(ExecRequest.builder("echo_sse").abortSignal(preAborted.signal()).build()));
        }
    }

    // =========================================================================
    // Offline JDK HttpServer mock faithful to InstaBox OpenAPI 3.1
    // =========================================================================

    private static final class MockMachine {
        final String id;
        final String name;
        volatile String state;
        volatile String operationId;
        volatile String autoSuspendedAt;
        final Map<String, String> metadata = new ConcurrentHashMap<>();
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        final Map<String, Instant> mtimes = new ConcurrentHashMap<>();

        MockMachine(String id, String name, String state) {
            this.id = id;
            this.name = name;
            this.state = state;
        }
    }

    private static final class MockOperation {
        final String id;
        final String machineId;
        final String type;
        final Runnable onComplete;
        final AtomicInteger polls = new AtomicInteger(0);
        volatile String state = "queued";

        MockOperation(String id, String machineId, String type, Runnable onComplete) {
            this.id = id;
            this.machineId = machineId;
            this.type = type;
            this.onComplete = onComplete;
        }
    }

    private static final class MockInstaBoxServer {
        private final String expectedApiKey;
        private final HttpServer server;
        private final ExecutorService executor;

        final Map<String, MockMachine> machines = new ConcurrentHashMap<>();
        final Map<String, MockOperation> operations = new ConcurrentHashMap<>();
        final Map<String, Instant> activeLeases = new ConcurrentHashMap<>();
        final Map<String, String> overrideResolvedFilePath = new ConcurrentHashMap<>();

        final AtomicReference<JsonNode> lastCreateRequest = new AtomicReference<>();
        final AtomicReference<JsonNode> lastExecRequest = new AtomicReference<>();
        final AtomicReference<String> lastRangeHeader = new AtomicReference<>();
        final AtomicReference<String> lastConfirmDeleteHeader = new AtomicReference<>();
        final AtomicInteger operationPollCount = new AtomicInteger();
        final AtomicInteger wakeCalls = new AtomicInteger();
        final AtomicInteger resumeCalls = new AtomicInteger();
        final AtomicBoolean forceJsonExec = new AtomicBoolean(false);
        final CountDownLatch slowExecStarted = new CountDownLatch(1);

        MockInstaBoxServer(String expectedApiKey) throws IOException {
            this.expectedApiKey = expectedApiKey;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.executor = HuskyExecutors.newVirtualOrCachedExecutor("mock-instabox-");
            this.server.setExecutor(executor);
            this.server.createContext("/v1/", this::handle);
        }

        void start() {
            server.start();
        }

        void stop() {
            server.stop(0);
            HuskyExecutors.close(executor);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange ex) throws IOException {
            try {
                String apiKey = ex.getRequestHeaders().getFirst("X-API-Key");
                if (!expectedApiKey.equals(apiKey)) {
                    sendError(ex, 401, "invalid_key", "Invalid API key", null);
                    return;
                }

                String method = ex.getRequestMethod();
                String path = ex.getRequestURI().getRawPath();
                Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

                if ("/v1/machines".equals(path) && "POST".equals(method)) {
                    handleCreateMachine(ex);
                    return;
                }
                if (path.startsWith("/v1/operations/") && "GET".equals(method)) {
                    String opId = decode(path.substring("/v1/operations/".length()));
                    handleGetOperation(ex, opId);
                    return;
                }
                if (path.startsWith("/v1/machines/")) {
                    String rest = path.substring("/v1/machines/".length());
                    int slash = rest.indexOf('/');
                    String machineId = decode(slash < 0 ? rest : rest.substring(0, slash));
                    String sub = slash < 0 ? "" : rest.substring(slash);

                    if (sub.isEmpty()) {
                        if ("GET".equals(method)) {
                            handleGetMachine(ex, machineId);
                            return;
                        }
                        if ("DELETE".equals(method)) {
                            handleDeleteMachine(ex, machineId);
                            return;
                        }
                    } else if ("/suspend".equals(sub) && "POST".equals(method)) {
                        handleSuspend(ex, machineId);
                        return;
                    } else if ("/resume".equals(sub) && "POST".equals(method)) {
                        handleResume(ex, machineId);
                        return;
                    } else if ("/wake".equals(sub) && "POST".equals(method)) {
                        handleWake(ex, machineId);
                        return;
                    } else if ("/start".equals(sub) && "POST".equals(method)) {
                        handleStart(ex, machineId);
                        return;
                    } else if ("/files".equals(sub)) {
                        if ("PUT".equals(method)) {
                            handlePutFile(ex, machineId, query);
                            return;
                        }
                        if ("GET".equals(method)) {
                            handleGetFiles(ex, machineId, query);
                            return;
                        }
                    } else if ("/files/content".equals(sub) && "GET".equals(method)) {
                        handleGetFileContent(ex, machineId, query);
                        return;
                    } else if ("/exec".equals(sub) && "POST".equals(method)) {
                        handleExec(ex, machineId);
                        return;
                    } else if (sub.startsWith("/activity-leases/")) {
                        String leaseId = decode(sub.substring("/activity-leases/".length()));
                        handleActivityLease(ex, method, machineId, leaseId);
                        return;
                    }
                }
                sendError(ex, 404, "not_found", "Unknown route: " + method + " " + path, null);
            } catch (Exception e) {
                try {
                    sendError(ex, 500, "internal", e.getMessage(), null);
                } catch (IOException ignored) {
                    // Connection already closed.
                }
            }
        }

        private void handleCreateMachine(HttpExchange ex) throws IOException {
            if (isBlank(ex.getRequestHeaders().getFirst("Idempotency-Key"))) {
                sendError(ex, 400, "bad_request", "Missing Idempotency-Key", null);
                return;
            }
            String body = readBodyString(ex);
            JsonNode req = MAPPER.readTree(body);
            lastCreateRequest.set(req);

            String machineId = "m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
            String name = req.path("name").asText("sandbox-" + machineId.substring(2, 8));
            MockMachine machine = new MockMachine(machineId, name, "creating");
            if (req.has("metadata") && req.get("metadata").isObject()) {
                req.get("metadata").fields().forEachRemaining(e -> machine.metadata.put(e.getKey(), e.getValue().asText()));
            }
            machines.put(machineId, machine);

            String opId = "op_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            machine.operationId = opId;
            MockOperation op = new MockOperation(opId, machineId, "create", () -> {
                machine.state = "running";
                machine.operationId = null;
            });
            operations.put(opId, op);
            sendJson(ex, 202, operationJson(op, false));
        }

        private void handleGetOperation(HttpExchange ex, String opId) throws IOException {
            MockOperation op = operations.get(opId);
            if (op == null) {
                sendError(ex, 404, "not_found", "Operation not found", null);
                return;
            }
            int poll = op.polls.incrementAndGet();
            operationPollCount.incrementAndGet();
            if (poll == 1) {
                op.state = "running";
                sendJson(ex, 200, operationJson(op, false));
                return;
            }
            if (!"succeeded".equals(op.state)) {
                op.onComplete.run();
                op.state = "succeeded";
            }
            sendJson(ex, 200, operationJson(op, true));
        }

        private void handleGetMachine(HttpExchange ex, String machineId) throws IOException {
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            sendJson(ex, 200, machineJson(machine));
        }

        private void handleDeleteMachine(HttpExchange ex, String machineId) throws IOException {
            if (isBlank(ex.getRequestHeaders().getFirst("Idempotency-Key"))) {
                sendError(ex, 400, "bad_request", "Missing Idempotency-Key", null);
                return;
            }
            String confirm = ex.getRequestHeaders().getFirst("X-Confirm-Delete");
            lastConfirmDeleteHeader.set(confirm);
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            if (!machineId.equals(confirm) && !machine.name.equals(confirm)) {
                sendError(ex, 409, "delete_confirmation_required", "X-Confirm-Delete mismatch", null);
                return;
            }
            String opId = "op_del_" + UUID.randomUUID().toString().substring(0, 8);
            MockOperation op = new MockOperation(opId, machineId, "delete", () -> machines.remove(machineId));
            operations.put(opId, op);
            sendJson(ex, 202, operationJson(op, false));
        }

        private void handleSuspend(HttpExchange ex, String machineId) throws IOException {
            if (isBlank(ex.getRequestHeaders().getFirst("Idempotency-Key"))) {
                sendError(ex, 400, "bad_request", "Missing Idempotency-Key", null);
                return;
            }
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            String opId = "op_sus_" + UUID.randomUUID().toString().substring(0, 8);
            machine.state = "suspending";
            machine.operationId = opId;
            MockOperation op = new MockOperation(opId, machineId, "suspend", () -> {
                machine.state = "suspended";
                machine.autoSuspendedAt = null;
                machine.operationId = null;
            });
            operations.put(opId, op);
            sendJson(ex, 202, operationJson(op, false));
        }

        private void handleResume(HttpExchange ex, String machineId) throws IOException {
            if (isBlank(ex.getRequestHeaders().getFirst("Idempotency-Key"))) {
                sendError(ex, 400, "bad_request", "Missing Idempotency-Key", null);
                return;
            }
            resumeCalls.incrementAndGet();
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            String opId = "op_res_" + UUID.randomUUID().toString().substring(0, 8);
            machine.state = "resuming";
            machine.operationId = opId;
            MockOperation op = new MockOperation(opId, machineId, "resume", () -> {
                machine.state = "running";
                machine.autoSuspendedAt = null;
                machine.operationId = null;
            });
            operations.put(opId, op);
            sendJson(ex, 202, operationJson(op, false));
        }

        private void handleWake(HttpExchange ex, String machineId) throws IOException {
            wakeCalls.incrementAndGet();
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            if ("running".equals(machine.state)) {
                sendJson(ex, 200, machineJson(machine));
                return;
            }
            if ("suspended".equals(machine.state) && machine.autoSuspendedAt != null) {
                machine.state = "running";
                machine.autoSuspendedAt = null;
                sendJson(ex, 200, machineJson(machine));
                return;
            }
            sendError(ex, 409, "machine_not_running", "Manual suspend is not undone by /wake", null);
        }

        private void handleStart(HttpExchange ex, String machineId) throws IOException {
            if (isBlank(ex.getRequestHeaders().getFirst("Idempotency-Key"))) {
                sendError(ex, 400, "bad_request", "Missing Idempotency-Key", null);
                return;
            }
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            String opId = "op_start_" + UUID.randomUUID().toString().substring(0, 8);
            machine.state = "starting";
            machine.operationId = opId;
            MockOperation op = new MockOperation(opId, machineId, "start", () -> {
                machine.state = "running";
                machine.operationId = null;
            });
            operations.put(opId, op);
            sendJson(ex, 202, operationJson(op, false));
        }

        private void handleActivityLease(HttpExchange ex, String method, String machineId, String leaseId)
                throws IOException {
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            String key = machineId + ":" + leaseId;
            if ("PUT".equals(method)) {
                if (!"running".equals(machine.state)) {
                    sendError(ex, 409, "machine_not_running", "Machine is not running", null);
                    return;
                }
                JsonNode req = MAPPER.readTree(readBodyString(ex));
                int ttl = req.path("ttlSeconds").asInt(300);
                Instant expiresAt = Instant.now().plusSeconds(ttl == 0 ? 300 : ttl);
                activeLeases.put(key, expiresAt);
                ObjectNode resp = MAPPER.createObjectNode();
                resp.put("id", leaseId);
                resp.put("machineId", machineId);
                resp.put("expiresAt", expiresAt.toString());
                sendJson(ex, 200, resp);
                return;
            }
            if ("DELETE".equals(method)) {
                activeLeases.remove(key);
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            sendError(ex, 405, "bad_request", "Method not allowed", null);
        }

        private void handlePutFile(HttpExchange ex, String machineId, Map<String, String> query) throws IOException {
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            if (!"running".equals(machine.state)) {
                sendError(ex, 409, "machine_not_running", "Machine is not running", null);
                return;
            }
            String filePath = query.get("path");
            byte[] content = ex.getRequestBody().readAllBytes();
            boolean existed = machine.files.containsKey(filePath);
            machine.files.put(filePath, content);
            machine.mtimes.put(filePath, Instant.now());

            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("path", filePath);
            resp.put("size", content.length);
            resp.put("sha256", "mocksha256");
            resp.put("mode", "0644");
            resp.put("created", !existed);
            sendJson(ex, existed ? 200 : 201, resp);
        }

        private void handleGetFiles(HttpExchange ex, String machineId, Map<String, String> query) throws IOException {
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            if (!"running".equals(machine.state)) {
                sendError(ex, 409, "machine_not_running", "Machine is not running", null);
                return;
            }
            String target = query.getOrDefault("path", "/");
            if (machine.files.containsKey(target)) {
                byte[] content = machine.files.get(target);
                ObjectNode resp = MAPPER.createObjectNode();
                resp.put("path", overrideResolvedFilePath.getOrDefault(target, target));
                resp.put("type", "file");
                resp.put("size", content.length);
                resp.put("mode", "-rw-r--r--");
                resp.put("modTime", machine.mtimes.getOrDefault(target, Instant.now()).toString());
                resp.put("content", new String(content, StandardCharsets.UTF_8));
                sendJson(ex, 200, resp);
                return;
            }

            String dirPrefix = "/".equals(target) ? "/" : target + "/";
            Map<String, ObjectNode> entries = new TreeMap<>();
            boolean foundAny = false;
            for (Map.Entry<String, byte[]> entry : machine.files.entrySet()) {
                String p = entry.getKey();
                if (!p.startsWith(dirPrefix)) {
                    continue;
                }
                foundAny = true;
                String rem = p.substring(dirPrefix.length());
                int slash = rem.indexOf('/');
                if (slash < 0) {
                    ObjectNode item = MAPPER.createObjectNode();
                    item.put("name", rem);
                    item.put("type", "file");
                    item.put("size", entry.getValue().length);
                    item.put("mode", "-rw-r--r--");
                    item.put("modTime", machine.mtimes.getOrDefault(p, Instant.now()).toString());
                    entries.put(rem, item);
                } else {
                    String dirName = rem.substring(0, slash);
                    entries.computeIfAbsent(dirName, name -> {
                        ObjectNode item = MAPPER.createObjectNode();
                        item.put("name", name);
                        item.put("type", "dir");
                        item.put("size", 0);
                        item.put("mode", "drwxr-xr-x");
                        item.put("modTime", Instant.now().toString());
                        return item;
                    });
                }
            }
            if (!foundAny) {
                sendError(ex, 404, "not_found", "Path not found: " + target, null);
                return;
            }
            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("path", target);
            resp.put("type", "dir");
            resp.put("size", 0);
            resp.put("mode", "drwxr-xr-x");
            resp.put("modTime", Instant.now().toString());
            ArrayNode arr = resp.putArray("entries");
            List<ObjectNode> sorted = new ArrayList<>(entries.values());
            sorted.sort(Comparator.comparing((ObjectNode n) -> !"dir".equals(n.path("type").asText()))
                    .thenComparing(n -> n.path("name").asText()));
            sorted.forEach(arr::add);
            sendJson(ex, 200, resp);
        }

        private void handleGetFileContent(HttpExchange ex, String machineId, Map<String, String> query)
                throws IOException {
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            if (!"running".equals(machine.state)) {
                sendError(ex, 409, "machine_not_running", "Machine is not running", null);
                return;
            }
            String target = query.get("path");
            byte[] data = machine.files.get(target);
            if (data == null) {
                String dirPrefix = target + "/";
                boolean isDir = machine.files.keySet().stream().anyMatch(k -> k.startsWith(dirPrefix));
                if (isDir) {
                    sendError(ex, 409, "not_a_file", "Path is a directory", null);
                } else {
                    sendError(ex, 404, "not_found", "File not found: " + target, null);
                }
                return;
            }

            String resolvedPath = overrideResolvedFilePath.getOrDefault(target, target);
            ex.getResponseHeaders().set("X-Instabox-File-Path",
                    URLEncoder.encode(resolvedPath, StandardCharsets.UTF_8).replace("+", "%20"));
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");

            String range = ex.getRequestHeaders().getFirst("Range");
            lastRangeHeader.set(range);
            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring("bytes=".length());
                String[] parts = spec.split("-", 2);
                int start = Integer.parseInt(parts[0]);
                int end = parts.length > 1 && !parts[1].isEmpty()
                        ? Integer.parseInt(parts[1])
                        : data.length - 1;
                if (data.length == 0 || start >= data.length) {
                    ex.getResponseHeaders().set("Content-Range", "bytes */" + data.length);
                    sendError(ex, 416, "bad_request", "Range not satisfiable", null);
                    return;
                }
                int clampedEnd = Math.min(end, data.length - 1);
                byte[] slice = Arrays.copyOfRange(data, start, clampedEnd + 1);
                ex.getResponseHeaders().set("Content-Range",
                        "bytes " + start + "-" + clampedEnd + "/" + data.length);
                ex.sendResponseHeaders(206, slice.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(slice);
                }
                return;
            }

            ex.sendResponseHeaders(200, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        }

        private void handleExec(HttpExchange ex, String machineId) throws IOException {
            MockMachine machine = machines.get(machineId);
            if (machine == null) {
                sendError(ex, 404, "not_found", "Machine not found", null);
                return;
            }
            if (!"running".equals(machine.state)) {
                sendError(ex, 409, "machine_not_running", "Machine is not running", null);
                return;
            }

            JsonNode req = MAPPER.readTree(readBodyString(ex));
            lastExecRequest.set(req);

            // Handle shell-free rm -rf -- <path>
            if (req.has("argv") && req.get("argv").isArray()) {
                ArrayNode argv = (ArrayNode) req.get("argv");
                if (argv.size() >= 4 && "rm".equals(argv.get(0).asText())) {
                    String target = argv.get(3).asText();
                    machine.files.remove(target);
                    String prefix = target + "/";
                    Set<String> toRemove = new TreeSet<>();
                    for (String k : machine.files.keySet()) {
                        if (k.startsWith(prefix)) {
                            toRemove.add(k);
                        }
                    }
                    toRemove.forEach(machine.files::remove);
                }
                sendExecJson(ex, 0, "", "", false, false);
                return;
            }

            String cmd = req.path("cmd").asText("");
            String accept = ex.getRequestHeaders().getFirst("Accept");
            boolean wantsSse = !forceJsonExec.get()
                    && accept != null
                    && accept.contains("text/event-stream");

            if ("slow_sse".equals(cmd) && wantsSse) {
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write("event: stdout\ndata: {\"data\":\"tick-0\\n\"}\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    slowExecStarted.countDown();
                    for (int i = 1; i < 60; i++) {
                        Thread.sleep(100);
                        String chunk = "event: stdout\ndata: {\"data\":\"tick-" + i + "\\n\"}\n\n";
                        os.write(chunk.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                    os.write("event: exit\ndata: {\"stdout\":\"\",\"stderr\":\"\",\"exitCode\":0,\"timedOut\":false,\"truncated\":false}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // Client closed stream on AbortSignal -> command killed!
                }
                return;
            }

            if ("timeout_sse".equals(cmd) && wantsSse) {
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    String sse = "event: exit\n"
                            + "data: {\"stdout\":\"\",\"stderr\":\"killed\",\"exitCode\":124,\"timedOut\":true,\"truncated\":false}\n\n";
                    os.write(sse.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                return;
            }

            if ("error_sse".equals(cmd) && wantsSse) {
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    String sse = "event: error\n"
                            + "data: {\"error\":{\"code\":\"host_unavailable\",\"message\":\"sandbox connection lost\",\"requestId\":\"req_1\",\"retryable\":false,\"operationId\":null}}\n\n";
                    os.write(sse.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                return;
            }

            if ("echo_json_long".equals(cmd) || !wantsSse) {
                String out = "echo_json_long".equals(cmd) ? "XXXX0123456789" : "json-ok\n";
                sendExecJson(ex, 0, out, "", false, false);
                return;
            }

            // Default SSE streaming response
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                String sse = ": ping\n\n"
                        + "event: stdout\n"
                        + "data: {\"data\":\"line-1\\n\"}\n\n"
                        + "event: stdout\n"
                        + "data: {\"data\":\"line-2\\n\"}\n\n"
                        + "event: stderr\n"
                        + "data: {\"data\":\"warn-1\\n\"}\n\n"
                        + "event: exit\n"
                        + "data: {\"stdout\":\"\",\"stderr\":\"\",\"exitCode\":0,\"timedOut\":false,\"truncated\":false}\n\n";
                os.write(sse.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        }

        private void sendExecJson(
                HttpExchange ex,
                int exitCode,
                String stdout,
                String stderr,
                boolean timedOut,
                boolean truncated
        ) throws IOException {
            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("exitCode", exitCode);
            resp.put("stdout", stdout);
            resp.put("stderr", stderr);
            resp.put("timedOut", timedOut);
            resp.put("truncated", truncated);
            sendJson(ex, 200, resp);
        }

        private ObjectNode machineJson(MockMachine m) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", m.id);
            node.put("name", m.name);
            node.put("desiredState", m.state);
            node.put("state", m.state);
            if (m.operationId != null) {
                node.put("operationId", m.operationId);
            } else {
                node.putNull("operationId");
            }
            if (m.autoSuspendedAt != null) {
                node.put("autoSuspendedAt", m.autoSuspendedAt);
            }
            ObjectNode meta = node.putObject("metadata");
            m.metadata.forEach(meta::put);
            node.put("createdAt", Instant.now().toString());
            node.put("updatedAt", Instant.now().toString());
            return node;
        }

        private ObjectNode operationJson(MockOperation op, boolean includeMachine) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", op.id);
            node.put("machineId", op.machineId);
            node.put("type", op.type);
            node.put("state", op.state);
            node.putNull("error");
            node.put("createdAt", Instant.now().toString());
            node.put("updatedAt", Instant.now().toString());
            if (includeMachine) {
                MockMachine m = machines.get(op.machineId);
                if (m != null) {
                    node.set("machine", machineJson(m));
                }
            }
            return node;
        }

        private void sendJson(HttpExchange ex, int status, ObjectNode body) throws IOException {
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        private void sendError(HttpExchange ex, int status, String code, String message, String opId)
                throws IOException {
            ObjectNode root = MAPPER.createObjectNode();
            ObjectNode err = root.putObject("error");
            err.put("code", code);
            err.put("message", message != null ? message : code);
            err.put("requestId", "req_mock");
            err.put("retryable", false);
            if (opId != null) {
                err.put("operationId", opId);
            } else {
                err.putNull("operationId");
            }
            sendJson(ex, status, root);
        }

        private static String readBodyString(HttpExchange ex) throws IOException {
            return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static Map<String, String> parseQuery(String rawQuery) {
            Map<String, String> map = new LinkedHashMap<>();
            if (rawQuery == null || rawQuery.isBlank()) {
                return map;
            }
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                if (eq < 0) {
                    map.put(decode(pair), "");
                } else {
                    map.put(decode(pair.substring(0, eq)), decode(pair.substring(eq + 1)));
                }
            }
            return map;
        }

        private static String decode(String s) {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        }

        private static boolean isBlank(String s) {
            return s == null || s.isBlank();
        }
    }
}
