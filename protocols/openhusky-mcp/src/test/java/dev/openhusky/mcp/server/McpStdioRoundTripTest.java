package dev.openhusky.mcp.server;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.McpClient;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.McpProtocol;
import dev.openhusky.mcp.StdioMcpTransport;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class McpStdioRoundTripTest {

    public static final class ChildStdioServerMain {
        public static void main(String[] args) {
            InputStream realIn = System.in;
            PrintStream realOut = System.out;
            // Keep protocol stdout 100% pure by redirecting System.out -> System.err before SLF4J initializes.
            System.setOut(System.err);

            String pngB64 = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4});
            String pdfB64 = Base64.getEncoder().encodeToString("%PDF-1.4".getBytes(StandardCharsets.UTF_8));

            AgentTool richTool = simpleTool("rich_output", (ctx, arguments) -> {
                ctx.emitProgress("step-1");
                ctx.emitProgress("step-2");
                if (Boolean.TRUE.equals(arguments.get("fail"))) {
                    return ToolResult.error("Requested failure");
                }
                return ToolResult.ok(List.of(
                        new ContentBlock.TextBlock("hello:" + arguments.getOrDefault("name", "")),
                        ContentBlock.ImageBlock.fromBase64("image/png", pngB64),
                        ContentBlock.DocumentBlock.fromBase64("application/pdf", "spec.pdf", pdfB64)
                ));
            });

            AgentTool fastTool = simpleTool("fast_echo", (ctx, arguments) ->
                    ToolResult.ok("fast:" + arguments.getOrDefault("v", "")));

            AgentTool cancelableTool = simpleTool("slow_cancelable", (ctx, arguments) -> {
                CountDownLatch abortedLatch = new CountDownLatch(1);
                AutoCloseable reg = ctx.abortSignal().onAbort(abortedLatch::countDown);
                try {
                    ctx.emitProgress("started");
                    try {
                        abortedLatch.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    ctx.abortSignal().throwIfAborted();
                    return ToolResult.ok("finished-without-cancel");
                } finally {
                    try {
                        reg.close();
                    } catch (Exception ignored) {
                    }
                }
            });

            try (McpServer server = McpServer.builder()
                    .serverInfo("child-stdio-srv", "2.0.0")
                    .instructions("Use fast_echo for quick checks.")
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .tool(richTool)
                    .tool(fastTool)
                    .tool(cancelableTool)
                    .resource(McpServerResource.text(
                            "stdio://guide", "guide", "Stdio Guide", "text/plain", () -> "Stdio Guide Body"))
                    .prompt(McpServerPrompt.of("greet", "Greet user",
                            List.of(new McpModels.PromptArgument("user", "User name", true)),
                            (pArgs, ctx) -> new McpModels.PromptResult("Greeting", List.of(
                                    new McpModels.PromptMessage("user",
                                            new McpModels.TextItem("Hi " + pArgs.get("user")))))))
                    .build();
                 StdioMcpServerTransport transport = StdioMcpServerTransport.builder(server)
                         .input(realIn)
                         .output((OutputStream) realOut)
                         .build()) {
                transport.runBlocking();
            }
        }

        private static AgentTool simpleTool(
                String name,
                java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
        ) {
            ToolSpec spec = new ToolSpec(name, name, McpProtocol.objectNode().put("type", "object"));
            return new AgentTool() {
                @Override
                public ToolSpec spec() {
                    return spec;
                }

                @Override
                public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                    return fn.apply(context, arguments);
                }
            };
        }
    }

    private static List<String> childServerCommand() {
        String javaBin = ProcessHandle.current().info().command()
                .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String classpath = System.getProperty("java.class.path");
        return List.of(javaBin, "-cp", classpath, ChildStdioServerMain.class.getName());
    }

    @Test
    void fullStdioRoundTripWithProgressConcurrentCancelResourcesPromptsAndCleanEof() throws Exception {
        try (McpClient client = McpClient.builder("child-stdio",
                        StdioMcpTransport.builder(childServerCommand()).build())
                .build()) {

            McpModels.ServerInfo info = client.initialize();
            assertEquals("child-stdio-srv", info.name());
            assertEquals("2.0.0", info.version());
            assertEquals("Use fast_echo for quick checks.", info.instructions());
            assertTrue(info.capabilities().tools());
            assertTrue(info.capabilities().resources());
            assertTrue(info.capabilities().prompts());

            client.ping();

            List<McpModels.ToolDefinition> tools = client.listTools();
            assertEquals(3, tools.size());

            // Text + Image + Document + live notifications/progress
            List<String> progressMsgs = new CopyOnWriteArrayList<>();
            McpModels.CallToolResult rich = client.callTool(
                    "rich_output",
                    Map.of("name", "world"),
                    Duration.ofSeconds(10),
                    AbortSignal.none(),
                    p -> progressMsgs.add(p.message())
            );
            assertFalse(rich.isError());
            assertEquals(List.of("step-1", "step-2"), progressMsgs);
            assertEquals(3, rich.content().size());
            assertEquals("hello:world", assertInstanceOf(McpModels.TextItem.class, rich.content().get(0)).text());
            assertInstanceOf(McpModels.ImageItem.class, rich.content().get(1));
            McpModels.EmbeddedResourceItem docRes = assertInstanceOf(
                    McpModels.EmbeddedResourceItem.class, rich.content().get(2));
            assertEquals("application/pdf", docRes.mimeType());

            // isError=true propagation
            McpModels.CallToolResult errRes = client.callTool("rich_output", Map.of("fail", true));
            assertTrue(errRes.isError());
            assertEquals("Requested failure", assertInstanceOf(McpModels.TextItem.class, errRes.content().get(0)).text());

            // Resources & Prompts
            List<McpModels.ResourceInfo> resources = client.listResources();
            assertEquals(1, resources.size());
            assertEquals("stdio://guide", resources.get(0).uri());
            List<McpModels.ResourceContent> contents = client.readResource("stdio://guide");
            assertEquals("Stdio Guide Body", contents.get(0).text());

            List<McpModels.PromptInfo> prompts = client.listPrompts();
            assertEquals(1, prompts.size());
            McpModels.PromptResult prompt = client.getPrompt("greet", Map.of("user", "Grace"));
            assertEquals("Hi Grace", assertInstanceOf(McpModels.TextItem.class,
                    prompt.messages().get(0).content()).text());

            // Deterministic concurrent tools/call + AbortSignal -> notifications/cancelled
            AbortSignal.Controller abortCtrl = AbortSignal.create();
            CountDownLatch slowStarted = new CountDownLatch(1);
            ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                Future<McpModels.CallToolResult> slowFuture = exec.submit(() -> client.callTool(
                        "slow_cancelable",
                        Map.of(),
                        Duration.ofSeconds(10),
                        abortCtrl.signal(),
                        p -> {
                            if ("started".equals(p.message())) {
                                slowStarted.countDown();
                            }
                        }
                ));

                assertTrue(slowStarted.await(5, TimeUnit.SECONDS), "slow tool did not emit started progress");
                // Fast tool completes while slow tool is blocked in-flight
                McpModels.CallToolResult fast = client.callTool("fast_echo", Map.of("v", "ok"));
                assertEquals("fast:ok", assertInstanceOf(McpModels.TextItem.class, fast.content().get(0)).text());

                abortCtrl.abort("test-cancel");
                var ex = assertThrows(Exception.class, () -> slowFuture.get(5, TimeUnit.SECONDS));
                assertInstanceOf(AbortSignal.AbortedException.class, ex.getCause());
            } finally {
                HuskyExecutors.close(exec);
            }
        }
    }
}
