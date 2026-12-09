package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolResolutionContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class McpToolkitHotRefreshTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    /**
     * In-memory transport simulating StdioMcpTransport's single reader-thread constraint:
     * if tools/list is invoked synchronously on the thread emitting notifications/tools/list_changed,
     * it fails immediately to prove deadlock-free async virtual-thread refresh!
     */
    private static final class MockNotificationTransport implements McpTransport {
        private volatile Consumer<JsonNode> notificationHandler;
        private volatile List<String> toolNames;
        private final AtomicBoolean failListTools = new AtomicBoolean(false);
        private final AtomicInteger listToolsCount = new AtomicInteger(0);
        private final AtomicReference<Thread> notifierThread = new AtomicReference<>();
        private final AtomicReference<CountDownLatch> listToolsLatch = new AtomicReference<>();
        private volatile long listToolsDelayMs = 0L;

        MockNotificationTransport(List<String> initialTools) {
            this.toolNames = List.copyOf(initialTools);
        }

        void setToolNames(List<String> nextTools) {
            this.toolNames = List.copyOf(nextTools);
        }

        void emitToolsListChanged() {
            Consumer<JsonNode> handler = this.notificationHandler;
            if (handler != null) {
                notifierThread.set(Thread.currentThread());
                try {
                    ObjectNode notif = McpProtocol.objectNode();
                    notif.put("jsonrpc", "2.0");
                    notif.put("method", "notifications/tools/list_changed");
                    handler.accept(notif);
                } finally {
                    notifierThread.set(null);
                }
            }
        }

        @Override
        public void start() {}

        @Override
        public Response sendRequest(long requestId,
                                    String method,
                                    JsonNode params,
                                    Duration timeout,
                                    AbortSignal signal,
                                    Consumer<JsonNode> onNotification) {
            if ("initialize".equals(method)) {
                ObjectNode res = McpProtocol.objectNode();
                res.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
                res.putObject("capabilities").putObject("tools").put("listChanged", true);
                res.putObject("serverInfo").put("name", "mock").put("version", "1.0");
                return new Response(res, null);
            }
            if ("tools/list".equals(method)) {
                if (Thread.currentThread() == notifierThread.get()) {
                    throw new IllegalStateException("DEADLOCK: tools/list invoked synchronously on notification reader thread!");
                }
                if (listToolsDelayMs > 0) {
                    try {
                        Thread.sleep(listToolsDelayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                listToolsCount.incrementAndGet();
                CountDownLatch latch = listToolsLatch.get();
                try {
                    if (failListTools.get()) {
                        throw new McpException("Simulated transient tools/list RPC failure");
                    }
                    ObjectNode res = McpProtocol.objectNode();
                    ArrayNode tools = res.putArray("tools");
                    for (String name : toolNames) {
                        ObjectNode t = tools.addObject();
                        t.put("name", name);
                        t.put("description", "Tool " + name);
                        t.putObject("inputSchema").put("type", "object");
                    }
                    return new Response(res, null);
                } finally {
                    if (latch != null) {
                        latch.countDown();
                    }
                }
            }
            return new Response(McpProtocol.objectNode(), null);
        }

        @Override
        public void sendNotification(String method, JsonNode params) {}

        @Override
        public void setNotificationHandler(Consumer<JsonNode> handler) {
            this.notificationHandler = handler;
        }

        @Override
        public void close() {}
    }

    @Test
    void preservesDeterministicServerOrderDebouncesBurstRefreshesAsynchronouslyAndPreservesStaleOnError() throws Exception {
        MockNotificationTransport transportZ = new MockNotificationTransport(List.of("alpha"));
        MockNotificationTransport transportA = new MockNotificationTransport(List.of("beta"));

        McpClient clientZ = McpClient.builder("z_server", transportZ).build();
        McpClient clientA = McpClient.builder("a_server", transportA).build();

        try (McpToolkit toolkit = McpToolkit.builder()
                .client(clientZ)
                .client(clientA)
                .autoRefreshOnToolsChanged(true)
                .refreshDebounce(Duration.ofMillis(60))
                .build()) {

            // Deterministic server registration order
            assertEquals(List.of("z_server", "a_server"), List.copyOf(toolkit.clients().keySet()));
            assertEquals(List.of("mcp__z_server__alpha", "mcp__a_server__beta"),
                    toolkit.tools().stream().map(t -> t.spec().name()).toList());
            assertEquals(1, transportZ.listToolsCount.get());
            assertEquals(1, transportA.listToolsCount.get());

            // Register toolkit as AgentRuntime.Builder.toolProvider(toolkit)
            List<List<String>> llmSawTools = new CopyOnWriteArrayList<>();
            LlmProvider spyLlm = (req, sig, onEvent) -> {
                llmSawTools.add(req.tools().stream().map(ToolSpec::name).toList());
                return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };
            AgentRuntime runtime = AgentRuntime.builder()
                    .provider(spyLlm)
                    .model(MODEL)
                    .toolProvider(toolkit)
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build();

            runtime.openSession("s-hot-1", Principal.of("alice")).prompt("step 1");
            // Dynamic tools are sorted lexicographically in ResolvedToolCatalog
            assertEquals(List.of("mcp__a_server__beta", "mcp__z_server__alpha"), llmSawTools.get(0));

            // Burst 5 rapid notifications/tools/list_changed on z_server -> debounced into 1 RPC on virtual thread!
            transportZ.setToolNames(List.of("gamma", "delta"));
            CountDownLatch refreshed = new CountDownLatch(1);
            transportZ.listToolsLatch.set(refreshed);
            for (int i = 0; i < 5; i++) {
                transportZ.emitToolsListChanged();
            }
            assertTrue(refreshed.await(5, TimeUnit.SECONDS), "Debounced refresh must complete asynchronously");
            // Allow rebuildCachedTools() to publish right after sendRequest returns
            waitUntil(() -> toolkit.tools().stream().anyMatch(t -> "mcp__z_server__gamma".equals(t.spec().name())), 2000);

            assertEquals(2, transportZ.listToolsCount.get(), "Burst of 5 notifications must debounce into 1 tools/list RPC");
            assertEquals(1, transportA.listToolsCount.get(), "Other server must NOT be refreshed unnecessarily");

            runtime.openSession("s-hot-2", Principal.of("alice")).prompt("step 2");
            assertEquals(List.of("mcp__a_server__beta", "mcp__z_server__delta", "mcp__z_server__gamma"), llmSawTools.get(1));

            // Failure during auto-refresh MUST preserve previous healthy tool snapshot
            transportZ.failListTools.set(true);
            CountDownLatch failedAttempt = new CountDownLatch(1);
            transportZ.listToolsLatch.set(failedAttempt);
            transportZ.emitToolsListChanged();
            assertTrue(failedAttempt.await(5, TimeUnit.SECONDS));
            Thread.sleep(30);
            assertEquals(List.of("mcp__z_server__gamma", "mcp__z_server__delta", "mcp__a_server__beta"),
                    toolkit.tools().stream().map(t -> t.spec().name()).toList(),
                    "Failed refresh must preserve previous cached tools");
        }
    }

    @Test
    void lazyRefreshTtlUsesNonBlockingStaleWhileRevalidate() throws Exception {
        MockNotificationTransport transport = new MockNotificationTransport(List.of("v1_tool"));
        McpClient client = McpClient.builder("srv", transport).build();

        try (McpToolkit toolkit = McpToolkit.builder()
                .client(client)
                .autoRefreshOnToolsChanged(false)
                .refreshTtl(Duration.ofMillis(40))
                .build()) {

            ToolResolutionContext ctx = new ToolResolutionContext("s1", Principal.anonymous(), MODEL, Map.of(), Map.of());
            assertEquals(List.of("mcp__srv__v1_tool"),
                    toolkit.resolve(ctx).stream().map(t -> t.spec().name()).toList());

            // Server updates its tools and takes 80ms to respond; wait past TTL
            transport.setToolNames(List.of("v2_tool"));
            transport.listToolsDelayMs = 80L;
            CountDownLatch bgDone = new CountDownLatch(1);
            transport.listToolsLatch.set(bgDone);

            Thread.sleep(60);

            // resolve() must return immediately (Stale-While-Revalidate) with v1_tool without blocking for 80ms!
            long t0 = System.nanoTime();
            List<AgentTool> immediate = toolkit.resolve(ctx);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertEquals(List.of("mcp__srv__v1_tool"), immediate.stream().map(t -> t.spec().name()).toList());
            assertTrue(elapsedMs < 60, "Stale-While-Revalidate resolve() must not block on background refresh (" + elapsedMs + "ms)");

            assertTrue(bgDone.await(5, TimeUnit.SECONDS));
            waitUntil(() -> toolkit.resolve(ctx).stream().anyMatch(t -> "mcp__srv__v2_tool".equals(t.spec().name())), 2000);
            assertEquals(List.of("mcp__srv__v2_tool"),
                    toolkit.resolve(ctx).stream().map(t -> t.spec().name()).toList());
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Condition not satisfied within " + timeoutMs + "ms");
    }
}
