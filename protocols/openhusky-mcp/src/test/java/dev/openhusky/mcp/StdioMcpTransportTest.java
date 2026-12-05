package dev.openhusky.mcp;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class StdioMcpTransportTest {

    private static List<String> mockServerCommand(String... extraArgs) {
        String javaBin = ProcessHandle.current().info().command()
                .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String classpath = System.getProperty("java.class.path");
        var cmd = new java.util.ArrayList<String>(List.of(
                javaBin, "-cp", classpath, MockStdioMcpServer.class.getName()
        ));
        cmd.addAll(List.of(extraArgs));
        return List.copyOf(cmd);
    }

    @Test
    void initializePingPaginatedToolsResourcesPromptsAndListChanged() throws Exception {
        CountDownLatch toolsChangedLatch = new CountDownLatch(1);
        try (McpClient client = McpClient.builder("mock-stdio",
                        StdioMcpTransport.builder(mockServerCommand()).build())
                .onToolsChanged(toolsChangedLatch::countDown)
                .build()) {

            McpModels.ServerInfo info = client.initialize();
            assertEquals("mock-stdio", info.name());
            assertEquals("1.0.0", info.version());
            assertEquals("2025-11-25", info.protocolVersion());
            assertTrue(info.capabilities().tools());
            assertTrue(info.capabilities().toolsListChanged());

            client.ping();

            List<McpModels.ToolDefinition> tools = client.listTools();
            assertEquals(3, tools.size());
            assertEquals("echo", tools.get(0).name());
            assertTrue(tools.get(0).annotations().isReadOnly());
            assertEquals("slow_op", tools.get(1).name());
            assertEquals("fast", tools.get(2).name());

            McpModels.CallToolResult echoRes = client.callTool("echo", Map.of("text", "hello"));
            assertFalse(echoRes.isError());
            assertInstanceOf(McpModels.TextItem.class, echoRes.content().get(0));
            assertEquals("echo:hello", ((McpModels.TextItem) echoRes.content().get(0)).text());
            assertEquals("hello", echoRes.structuredContent().path("echoed").asText());

            List<McpModels.ResourceInfo> resources = client.listResources();
            assertEquals(1, resources.size());
            assertEquals("mem://doc/1", resources.get(0).uri());

            List<McpModels.ResourceTemplate> templates = client.listResourceTemplates();
            assertEquals(1, templates.size());
            assertEquals("mem://doc/{id}", templates.get(0).uriTemplate());

            List<McpModels.ResourceContent> contents = client.readResource("mem://doc/1");
            assertEquals(1, contents.size());
            assertEquals("contents-of-mem://doc/1", contents.get(0).text());

            List<McpModels.PromptInfo> prompts = client.listPrompts();
            assertEquals(1, prompts.size());
            assertEquals("greet", prompts.get(0).name());

            McpModels.PromptResult prompt = client.getPrompt("greet", Map.of("user", "Ada"));
            assertEquals(1, prompt.messages().size());
            assertEquals("Hello Ada", ((McpModels.TextItem) prompt.messages().get(0).content()).text());

            client.callTool("emit_tools_changed", Map.of());
            assertTrue(toolsChangedLatch.await(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentOutOfOrderCallsServerPingAndProgressNotifications() throws Exception {
        try (McpClient client = McpClient.stdio("mock-stdio", mockServerCommand())) {
            client.initialize();

            List<String> completionOrder = new CopyOnWriteArrayList<>();
            List<McpModels.ProgressNotification> progressEvents = new CopyOnWriteArrayList<>();
            CountDownLatch slowStarted = new CountDownLatch(1);

            ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                Future<McpModels.CallToolResult> slowFuture = executor.submit(() ->
                        client.callTool("slow_op", Map.of("delayMs", 300, "pingClient", true),
                                Duration.ofSeconds(5), AbortSignal.none(), p -> {
                                    progressEvents.add(p);
                                    slowStarted.countDown();
                                }));

                assertTrue(slowStarted.await(3, TimeUnit.SECONDS), "Expected initial progress notification");

                Future<McpModels.CallToolResult> fastFuture = executor.submit(() -> {
                    McpModels.CallToolResult r = client.callTool("fast", Map.of());
                    completionOrder.add("fast");
                    return r;
                });

                McpModels.CallToolResult fastRes = fastFuture.get(3, TimeUnit.SECONDS);
                assertEquals("fast-ok", ((McpModels.TextItem) fastRes.content().get(0)).text());

                McpModels.CallToolResult slowRes = slowFuture.get(5, TimeUnit.SECONDS);
                completionOrder.add("slow");
                assertEquals("slow-done", ((McpModels.TextItem) slowRes.content().get(0)).text());
            } finally {
                HuskyExecutors.close(executor);
            }

            assertEquals(List.of("fast", "slow"), completionOrder);
            assertEquals(2, progressEvents.size());
            assertEquals("halfway", progressEvents.get(0).message());
            assertEquals("done", progressEvents.get(1).message());
        }
    }

    @Test
    void abortSignalSendsCancelledNotificationAndAbortsQuickly() throws Exception {
        try (McpClient client = McpClient.stdio("mock-stdio", mockServerCommand())) {
            client.initialize();

            AbortSignal.Controller controller = AbortSignal.create();
            CountDownLatch started = new CountDownLatch(1);
            HuskyExecutors.startThread(() -> {
                try {
                    started.await(3, TimeUnit.SECONDS);
                    Thread.sleep(40);
                } catch (InterruptedException ignored) {
                }
                controller.abort("user cancelled");
            });

            long t0 = System.nanoTime();
            assertThrows(AbortSignal.AbortedException.class, () ->
                    client.callTool("slow_op", Map.of("delayMs", 5000),
                            Duration.ofSeconds(10), controller.signal(), p -> started.countDown()));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 2000, "Expected rapid abort, took " + elapsedMs + "ms");

            // Give the virtual thread carrying notifications/cancelled a moment to land.
            String cancelledStatus = "";
            for (int i = 0; i < 20; i++) {
                McpModels.CallToolResult check = client.callTool("check_cancelled", Map.of());
                cancelledStatus = ((McpModels.TextItem) check.content().get(0)).text();
                if (cancelledStatus.startsWith("cancelled:")) {
                    break;
                }
                Thread.sleep(25);
            }
            assertTrue(cancelledStatus.startsWith("cancelled:"), "Expected server to receive notifications/cancelled");
        }
    }

    @Test
    void unexpectedProcessExitCapturesExitCodeAndStderr() {
        try (McpClient client = McpClient.stdio("crash-server", mockServerCommand("--crash"))) {
            McpException ex = assertThrows(McpException.class, client::initialize);
            assertTrue(ex.getMessage().contains("42"), "Expected exit code 42 in: " + ex.getMessage());
            assertTrue(ex.getMessage().contains("fatal boot failure"), "Expected stderr in: " + ex.getMessage());
        }
    }
}
