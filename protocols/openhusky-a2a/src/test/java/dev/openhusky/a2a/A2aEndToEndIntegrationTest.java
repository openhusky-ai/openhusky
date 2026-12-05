package dev.openhusky.a2a;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.a2a.client.A2aClient;
import dev.openhusky.a2a.client.A2aRemoteConfig;
import dev.openhusky.a2a.client.A2aToolkit;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentSkill;
import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.a2a.server.A2aJdkHttpHandler;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full offline end-to-end integration tests for {@code extensions/openhusky-a2a} using real JDK
 * {@link HttpServer}, {@link A2aJdkHttpHandler}, {@link A2aTaskRunner}, {@link A2aClient}, and {@link A2aToolkit}.
 */
class A2aEndToEndIntegrationTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-a2a-model", 32_000, 2048);

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (AgentRuntime runtime : runtimes) {
            runtime.close();
        }
        runtimes.clear();
        for (HttpServer server : servers) {
            server.stop(0);
        }
        servers.clear();
        for (ExecutorService exec : executors) {
            HuskyExecutors.close(exec);
        }
        executors.clear();
    }

    private URI startA2aServer(A2aJdkHttpHandler handler) throws Exception {
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(exec);
        server.createContext("/", handler);
        server.start();
        servers.add(server);
        executors.add(exec);
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private AgentRuntime trackRuntime(AgentRuntime runtime) {
        runtimes.add(runtime);
        return runtime;
    }

    // -------------------------------------------------------------------------
    // 1. AgentCard discovery (canonical + legacy /.well-known/agent.json fallback)
    // -------------------------------------------------------------------------

    @Test
    void discoversCanonicalAgentCardAndFallsBackToLegacyWellKnownAlias() throws Exception {
        AgentRuntime runtime = trackRuntime(AgentRuntime.builder()
                .provider(echoProvider("billing"))
                .model(MODEL)
                .build());
        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("billing-agent")
                .description("Billing specialist")
                .url("/a2a")
                .skill(AgentSkill.of("invoice", "Invoice Lookup", "Look up customer invoices"))
                .build();
        URI baseUri = startA2aServer(A2aJdkHttpHandler.of(runner));

        A2aClient client = A2aClient.create();
        AgentCard canonical = client.fetchAgentCard(baseUri);
        assertEquals("billing-agent", canonical.name());
        assertEquals("Billing specialist", canonical.description());
        assertEquals("/a2a", canonical.effectiveRpcUrl());
        assertEquals(1, canonical.skills().size());

        // Legacy-only server serving ONLY /.well-known/agent.json (404 on /.well-known/agent-card.json)
        ExecutorService legacyExec = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer legacyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        legacyServer.setExecutor(legacyExec);
        legacyServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/.well-known/agent.json".equals(path)) {
                byte[] body = A2aJsonRpcCodec.toJson(AgentCard.builder("legacy-agent", "/").build())
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        legacyServer.start();
        servers.add(legacyServer);
        executors.add(legacyExec);

        URI legacyUri = URI.create("http://127.0.0.1:" + legacyServer.getAddress().getPort());
        AgentCard legacyCard = client.fetchAgentCard(legacyUri);
        assertEquals("legacy-agent", legacyCard.name());
    }

    // -------------------------------------------------------------------------
    // 2. Synchronous message/send + tasks/get + multi-turn contextId continuity
    // -------------------------------------------------------------------------

    @Test
    void synchronousSendGetAndMultiTurnContextContinuity() throws Exception {
        LlmProvider memoryProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            long userMessageCount = req.messages().stream()
                    .filter(m -> m instanceof Message.UserMessage)
                    .count();
            String lastUser = req.messages().stream()
                    .filter(m -> m instanceof Message.UserMessage)
                    .map(m -> ((Message.UserMessage) m).plainText())
                    .reduce((a, b) -> b)
                    .orElse("");
            String reply = "turn#" + userMessageCount + ":" + lastUser;
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN,
                    new TokenUsage(10, 5, 0, 0),
                    MODEL.id()
            );
        };

        AgentRuntime runtime = trackRuntime(AgentRuntime.builder()
                .provider(memoryProvider)
                .model(MODEL)
                .build());
        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("memory-agent")
                .url("/a2a")
                .build();
        URI baseUri = startA2aServer(A2aJdkHttpHandler.of(runner));
        URI rpcUri = baseUri.resolve("/a2a");
        A2aClient client = A2aClient.create();

        // Turn 1
        A2aTask t1 = client.sendMessage(rpcUri, A2aSendParams.text("remember alpha", "ctx-multi-1", null), AbortSignal.none());
        assertEquals(A2aTaskState.COMPLETED, t1.status().state());
        assertEquals("ctx-multi-1", t1.contextId());
        assertEquals("turn#1:remember alpha", t1.plainText());

        // Turn 2 on same contextId sees turn 1 in SessionStore
        A2aTask t2 = client.sendMessage(rpcUri, A2aSendParams.text("what did I say?", "ctx-multi-1", null), AbortSignal.none());
        assertEquals(A2aTaskState.COMPLETED, t2.status().state());
        assertEquals("ctx-multi-1", t2.contextId());
        assertEquals("turn#2:what did I say?", t2.plainText());

        // tasks/get full and with historyLength=1
        A2aTask fetchedFull = client.getTask(rpcUri, t2.id(), null, Map.of(), AbortSignal.none());
        assertEquals(t2.id(), fetchedFull.id());
        assertTrue(fetchedFull.history().size() >= 2);

        A2aTask fetchedTrimmed = client.getTask(rpcUri, t2.id(), 1, Map.of(), AbortSignal.none());
        assertEquals(1, fetchedTrimmed.history().size());

        // Unknown task returns -32001 Task not found
        A2aException notFound = assertThrows(A2aException.class,
                () -> client.getTask(rpcUri, "task-does-not-exist", null, Map.of(), AbortSignal.none()));
        assertEquals(A2aJsonRpcError.TASK_NOT_FOUND, notFound.errorCode());
    }

    // -------------------------------------------------------------------------
    // 3. Streaming message/stream SSE + progress propagation + W3C traceparent
    // -------------------------------------------------------------------------

    @Test
    void streamsSseUpdatesAndPropagatesProgressAndTraceparent() throws Exception {
        AtomicReference<String> receivedTraceparent = new AtomicReference<>();
        LlmProvider streamingProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("Hello "));
            onEvent.accept(new StreamEvent.TextDelta("from "));
            onEvent.accept(new StreamEvent.TextDelta("Agent B!"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Hello from Agent B!"),
                    StopReason.END_TURN,
                    new TokenUsage(8, 6, 0, 0),
                    MODEL.id()
            );
        };

        AgentRuntime runtime = trackRuntime(AgentRuntime.builder()
                .provider(streamingProvider)
                .model(MODEL)
                .build());
        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("stream-agent")
                .url("/a2a")
                .build();

        A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(runner)
                .principalResolver(exchange -> {
                    String tp = exchange.getRequestHeaders().getFirst("traceparent");
                    if (tp != null) {
                        receivedTraceparent.set(tp);
                    }
                    return Principal.of("caller-1", "tenant-a");
                })
                .build();
        URI baseUri = startA2aServer(handler);

        // Verify SSE HTTP headers directly
        HttpClient rawHttp = HttpClient.newHttpClient();
        String rpcReq = A2aJsonRpcCodec.writeRequest(1, "message/stream", A2aSendParams.text("stream test"));
        HttpResponse<String> rawResp = rawHttp.send(
                HttpRequest.newBuilder(baseUri.resolve("/a2a"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(rpcReq))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rawResp.statusCode());
        assertTrue(rawResp.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));
        assertEquals("no", rawResp.headers().firstValue("X-Accel-Buffering").orElse(""));
        assertEquals("no-cache", rawResp.headers().firstValue("Cache-Control").orElse(""));

        // Verify A2aToolkit tool streams progress into ToolContext.emitProgress + forwards traceparent
        try (A2aToolkit toolkit = A2aToolkit.builder()
                .addAgent("streamer", baseUri)
                .streaming(true)
                .build()) {
            AgentTool tool = toolkit.tool("streamer").orElseThrow();
            List<String> progressEvents = new CopyOnWriteArrayList<>();
            ToolContext ctx = new ToolContext(
                    "parent-sess",
                    "parent-run",
                    "tc-stream",
                    Principal.of("caller-1", "tenant-a"),
                    AbortSignal.none(),
                    progressEvents::add,
                    Map.of("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
            );

            ToolResult result = tool.execute(ctx, Map.of("message", "say hello"));
            assertFalse(result.isError());
            assertEquals("Hello from Agent B!", result.plainText());
            assertEquals("completed", result.details().get("state"));
            assertNotNull(result.details().get("taskId"));
            assertNotNull(result.details().get("contextId"));
            assertTrue(progressEvents.stream().anyMatch(p -> p.contains("working")));
            assertTrue(progressEvents.stream().anyMatch(p -> p.contains("Hello")));
            assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", receivedTraceparent.get());
        }
    }

    // -------------------------------------------------------------------------
    // 4. End-to-end HITL input-required suspend -> DataPart modified-args resume
    // -------------------------------------------------------------------------

    @Test
    void hitlInputRequiredSuspendAndResumeWithModifiedArgsAndPlainText() throws Exception {
        AtomicReference<Map<String, Object>> executedWireArgs = new AtomicReference<>();
        AgentTool wireTransferTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("wire_transfer", "Send a wire transfer", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                executedWireArgs.set(Map.copyOf(arguments));
                return ToolResult.ok("Transferred $" + arguments.get("amount") + " to " + arguments.get("to"));
            }
        };

        LlmProvider agentBProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            // Check if the last message is a ToolMessage
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.ToolMessage tm) {
                String toolOutput = tm.toolResults().stream()
                        .map(tr -> tr.plainText())
                        .reduce((a, b) -> a + "\n" + b)
                        .orElse("");
                String summary = "Wire complete: " + toolOutput;
                onEvent.accept(new StreamEvent.TextDelta(summary));
                return new ChatResponse(
                        Message.AssistantMessage.text(summary),
                        StopReason.END_TURN,
                        new TokenUsage(12, 8, 0, 0),
                        MODEL.id()
                );
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock(
                                    "tc-wire-1", "wire_transfer", "{\"to\":\"alice\",\"amount\":1000}")),
                            StopReason.TOOL_USE,
                            new TokenUsage(10, 6, 0, 0),
                            Map.of()
                    ),
                    StopReason.TOOL_USE,
                    new TokenUsage(10, 6, 0, 0),
                    MODEL.id()
            );
        };

        AgentRuntime agentB = trackRuntime(AgentRuntime.builder()
                .provider(agentBProvider)
                .model(MODEL)
                .tool(wireTransferTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("wire_transfer").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build());

        A2aTaskRunner runner = A2aTaskRunner.builder(agentB)
                .name("treasury-agent")
                .url("/a2a")
                .build();
        URI baseUri = startA2aServer(A2aJdkHttpHandler.of(runner));
        URI rpcUri = baseUri.resolve("/a2a");
        A2aClient client = A2aClient.create();

        // Step 1: Streaming send hits wire_transfer -> suspends in INPUT_REQUIRED with approval DataPart
        List<A2aStreamEvent> step1Events = new CopyOnWriteArrayList<>();
        A2aTask suspended = client.streamMessage(
                rpcUri,
                A2aSendParams.text("Transfer $1000 to alice", "ctx-hitl-1", null),
                AbortSignal.none(),
                step1Events::add
        );
        assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());
        assertNull(executedWireArgs.get(), "Tool must not execute before approval");
        assertTrue(step1Events.stream().anyMatch(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent su
                && su.status().state() == A2aTaskState.INPUT_REQUIRED && su.isFinal()));

        List<A2aPart.DataPart> dataParts = suspended.allDataParts();
        assertFalse(dataParts.isEmpty());
        Map<String, Object> approvalMeta = dataParts.get(0).data();
        String approvalId = String.valueOf(approvalMeta.get("approvalId"));
        assertNotNull(approvalId);
        assertEquals("wire_transfer", approvalMeta.get("toolName"));
        assertEquals("tc-wire-1", approvalMeta.get("toolCallId"));
        assertInstanceOf(Map.class, approvalMeta.get("arguments"));

        // Step 2: Resume via message/stream with DataPart APPROVE_ONCE + modifiedArguments (lower amount to 250)
        A2aMessage approvalMsg = A2aMessage.user(
                List.of(A2aPart.data(Map.of(
                        "approvalId", approvalId,
                        "kind", "APPROVE_ONCE",
                        "modifiedArguments", Map.of("to", "alice", "amount", 250)
                ))),
                suspended.contextId(),
                suspended.id()
        );
        A2aTask resumed = client.streamMessage(
                rpcUri,
                A2aSendParams.of(approvalMsg),
                AbortSignal.none(),
                ignored -> {}
        );
        assertEquals(suspended.id(), resumed.id());
        assertEquals(A2aTaskState.COMPLETED, resumed.status().state());
        assertEquals(250, executedWireArgs.get().get("amount"));
        assertEquals("alice", executedWireArgs.get().get("to"));
        assertTrue(resumed.plainText().contains("Transferred $250 to alice"));

        // Step 3: Verify plain-text "approve" shorthand on a fresh INPUT_REQUIRED task
        executedWireArgs.set(null);
        A2aTask suspended2 = client.sendMessage(
                rpcUri, A2aSendParams.text("Transfer again", "ctx-hitl-2", null), AbortSignal.none());
        assertEquals(A2aTaskState.INPUT_REQUIRED, suspended2.status().state());

        A2aTask resumedByText = client.sendMessage(
                rpcUri,
                A2aSendParams.text("approve", suspended2.contextId(), suspended2.id()),
                AbortSignal.none()
        );
        assertEquals(A2aTaskState.COMPLETED, resumedByText.status().state());
        assertEquals(1000, executedWireArgs.get().get("amount"));
    }

    // -------------------------------------------------------------------------
    // 5. Cooperative cancellation (AbortSignal -> tasks/cancel) + -32002 on terminal
    // -------------------------------------------------------------------------

    @Test
    void cooperativeAbortSignalCancelsRemoteTaskAndTerminalCancelReturns32002() throws Exception {
        CountDownLatch remoteStarted = new CountDownLatch(1);
        CountDownLatch remoteAborted = new CountDownLatch(1);
        AtomicReference<Boolean> controlPlaneAbortPublished = new AtomicReference<>(false);

        InMemoryRunControlPlane delegateControlPlane = new InMemoryRunControlPlane();
        RunControlPlane recordingControlPlane = new RunControlPlane() {
            @Override
            public void publish(Command command) {
                if (command instanceof Command.Abort) {
                    controlPlaneAbortPublished.set(true);
                }
                delegateControlPlane.publish(command);
            }

            @Override
            public List<Command.Steer> drainSteer(String sessionId) {
                return delegateControlPlane.drainSteer(sessionId);
            }

            @Override
            public java.util.Optional<Command.FollowUp> pollFollowUp(String sessionId) {
                return delegateControlPlane.pollFollowUp(sessionId);
            }

            @Override
            public java.util.Optional<Command.Abort> pollAbort(String sessionId, String runId) {
                return delegateControlPlane.pollAbort(sessionId, runId);
            }

            @Override
            public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
                return delegateControlPlane.tryClaimApproval(sessionId, approvalId, ownerId);
            }

            @Override
            public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
                return delegateControlPlane.subscribeNudge(sessionId, onNudge);
            }
        };

        LlmProvider slowOrFastProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            String prompt = ((Message.UserMessage) req.messages().get(req.messages().size() - 1)).plainText();
            if (prompt.contains("fast")) {
                return new ChatResponse(Message.AssistantMessage.text("fast-done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            remoteStarted.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                if (signal.isAborted()) {
                    remoteAborted.countDown();
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    remoteAborted.countDown();
                    throw new AbortSignal.AbortedException("Interrupted");
                }
            }
            return new ChatResponse(Message.AssistantMessage.text("too-late"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime runtime = trackRuntime(AgentRuntime.builder()
                .provider(slowOrFastProvider)
                .model(MODEL)
                .controlPlane(recordingControlPlane)
                .build());
        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("slow-agent")
                .url("/a2a")
                .build();
        URI baseUri = startA2aServer(A2aJdkHttpHandler.of(runner));
        URI rpcUri = baseUri.resolve("/a2a");
        A2aClient client = A2aClient.create();

        // 5a. Start streaming slow task and abort via parent AbortSignal once WORKING status is observed
        AtomicReference<String> observedTaskId = new AtomicReference<>();
        CountDownLatch observedIdLatch = new CountDownLatch(1);
        ExecutorService callerExec = HuskyExecutors.newVirtualOrCachedExecutor();
        executors.add(callerExec);

        try (AbortSignal.Controller controller = AbortSignal.create()) {
            Future<A2aTask> future = callerExec.submit(() -> client.streamMessage(
                    rpcUri,
                    A2aSendParams.text("slow work", "ctx-cancel-1", null),
                    controller.signal(),
                    event -> {
                        if (event.taskId() != null) {
                            observedTaskId.set(event.taskId());
                            observedIdLatch.countDown();
                        }
                    }
            ));

            assertTrue(remoteStarted.await(5, TimeUnit.SECONDS), "Remote agent should start");
            assertTrue(observedIdLatch.await(5, TimeUnit.SECONDS), "Client should observe taskId from WORKING SSE frame");

            controller.abort("Parent timed out");

            Throwable thrown = assertThrows(Exception.class, () -> future.get(5, TimeUnit.SECONDS));
            assertInstanceOf(AbortSignal.AbortedException.class, thrown.getCause());
            assertTrue(remoteAborted.await(5, TimeUnit.SECONDS), "Remote agent run should receive AbortSignal");
            assertTrue(controlPlaneAbortPublished.get(), "RunControlPlane.Command.Abort should be published");

            // Remote task must now be CANCELED
            A2aTask canceled = client.getTask(rpcUri, observedTaskId.get(), null, Map.of(), AbortSignal.none());
            assertEquals(A2aTaskState.CANCELED, canceled.status().state());
        }

        // 5b. Cancelling a completed task returns JSON-RPC error -32002 (TASK_NOT_CANCELABLE)
        A2aTask completed = client.sendMessage(rpcUri, A2aSendParams.text("fast task"), AbortSignal.none());
        assertEquals(A2aTaskState.COMPLETED, completed.status().state());

        A2aException notCancelable = assertThrows(A2aException.class,
                () -> client.cancelTask(rpcUri, completed.id(), Map.of()));
        assertEquals(A2aJsonRpcError.TASK_NOT_CANCELABLE, notCancelable.errorCode());
    }

    // -------------------------------------------------------------------------
    // 6. Security: fail-closed auth (401/403), cross-tenant isolation, PermissionPolicy gating
    // -------------------------------------------------------------------------

    @Test
    void enforcesFailClosedAuthTenantIsolationAndPermissionPolicy() throws Exception {
        AgentRuntime runtime = trackRuntime(AgentRuntime.builder()
                .provider(echoProvider("secure"))
                .model(MODEL)
                .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                .build());
        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("secure-agent")
                .url("/a2a")
                .build();

        A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(runner)
                .publicAgentCard(false)
                .principalResolver(exchange -> {
                    String auth = exchange.getRequestHeaders().getFirst("Authorization");
                    if ("Bearer token-alpha".equals(auth)) {
                        return Principal.of("alice", "tenant-alpha");
                    }
                    if ("Bearer token-beta".equals(auth)) {
                        return Principal.of("bob", "tenant-beta");
                    }
                    if ("Bearer token-banned".equals(auth)) {
                        throw A2aAuthException.forbidden("Account suspended");
                    }
                    return null; // Fail-closed 401
                })
                .build();
        URI baseUri = startA2aServer(handler);
        URI rpcUri = baseUri.resolve("/a2a");
        A2aClient client = A2aClient.create();

        // Unauthenticated AgentCard when publicAgentCard=false -> 401
        A2aException cardUnauth = assertThrows(A2aException.class, () -> client.fetchAgentCard(baseUri));
        assertEquals(401, cardUnauth.httpStatus());

        // Banned token -> 403
        A2aException banned = assertThrows(A2aException.class,
                () -> client.sendMessage(rpcUri, A2aSendParams.text("hi"),
                        Map.of("Authorization", "Bearer token-banned"), AbortSignal.none()));
        assertEquals(403, banned.httpStatus());

        // Missing token -> 401
        A2aException unauth = assertThrows(A2aException.class,
                () -> client.sendMessage(rpcUri, A2aSendParams.text("hi"), Map.of(), AbortSignal.none()));
        assertEquals(401, unauth.httpStatus());

        // Tenant alpha creates a task
        Map<String, String> alphaHeaders = Map.of("Authorization", "Bearer token-alpha");
        Map<String, String> betaHeaders = Map.of("Authorization", "Bearer token-beta");
        A2aTask alphaTask = client.sendMessage(rpcUri, A2aSendParams.text("secret alpha data", "ctx-alpha-1", null),
                alphaHeaders, AbortSignal.none());
        assertEquals(A2aTaskState.COMPLETED, alphaTask.status().state());

        // Tenant beta cannot read alpha's task via tasks/get -> 403
        A2aException crossGet = assertThrows(A2aException.class,
                () -> client.getTask(rpcUri, alphaTask.id(), null, betaHeaders, AbortSignal.none()));
        assertEquals(403, crossGet.httpStatus());

        // Tenant beta cannot cancel alpha's task via tasks/cancel -> 403
        A2aException crossCancel = assertThrows(A2aException.class,
                () -> client.cancelTask(rpcUri, alphaTask.id(), betaHeaders));
        assertEquals(403, crossCancel.httpStatus());

        // Parent AgentRuntime PermissionPolicy gating a2a__secure tool calls
        try (A2aToolkit toolkit = A2aToolkit.builder()
                .addAgent(A2aRemoteConfig.builder("secure", baseUri).bearerToken("token-alpha").build())
                .build()) {
            LlmProvider parentCallsRemote = parentCallingToolProvider("a2a__secure", "{\"message\":\"ping\"}");
            AgentRuntime parentDenied = trackRuntime(AgentRuntime.builder()
                    .provider(parentCallsRemote)
                    .model(MODEL)
                    .tools(toolkit.tools())
                    .permissionPolicy(PermissionPolicy.failClosed().build()) // a2a__secure NOT allowed
                    .build());

            List<AgentEvent> deniedEvents = new CopyOnWriteArrayList<>();
            RunResult deniedResult = parentDenied.openSession().prompt("call secure agent", deniedEvents::add);
            assertEquals(RunTerminationReason.COMPLETED, deniedResult.terminationReason());
            assertTrue(deniedEvents.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tcf
                    && "a2a__secure".equals(tcf.toolName()) && tcf.isError()),
                    "Fail-closed PermissionPolicy must block unapproved a2a__secure tool");
        }
    }

    // -------------------------------------------------------------------------
    // 7. Full multi-agent loop: Parent Agent A -> A2aToolkit -> Remote Agent B
    // -------------------------------------------------------------------------

    @Test
    void parentAgentRuntimeCallsRemoteAgentViaA2aToolkitInFullToolLoop() throws Exception {
        AgentRuntime agentB = trackRuntime(AgentRuntime.builder()
                .provider(echoProvider("research"))
                .model(MODEL)
                .build());
        A2aTaskRunner runnerB = A2aTaskRunner.builder(agentB)
                .name("research-agent")
                .description("Researches topics")
                .url("/a2a")
                .build();
        URI uriB = startA2aServer(A2aJdkHttpHandler.of(runnerB));

        try (A2aToolkit toolkit = A2aToolkit.builder()
                .addAgent("research", uriB)
                .streaming(true)
                .build()) {
            assertEquals(1, toolkit.tools().size());
            assertEquals("a2a__research", toolkit.tools().get(0).spec().name());
            assertTrue(toolkit.agentCard("research").isPresent());

            AgentRuntime parentA = trackRuntime(AgentRuntime.builder()
                    .provider(parentCallingToolProvider("a2a__research", "{\"message\":\"quantum computing\"}"))
                    .model(MODEL)
                    .tools(toolkit.tools())
                    .permissionPolicy(PermissionPolicy.failClosed().allow("a2a__research").build())
                    .build());

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            AgentSession sessionA = parentA.openSession("parent-a2a-loop", Principal.of("user-1"));
            RunResult result = sessionA.prompt("Ask research agent about quantum computing", events::add);

            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertTrue(result.finalText().contains("[research] quantum computing"),
                    "Parent final text should include remote agent reply, got: " + result.finalText());

            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallProgress tcp
                    && "a2a__research".equals(tcp.toolName())));
            AgentEvent.ToolCallFinished finished = events.stream()
                    .filter(e -> e instanceof AgentEvent.ToolCallFinished)
                    .map(e -> (AgentEvent.ToolCallFinished) e)
                    .findFirst()
                    .orElseThrow();
            assertFalse(finished.isError());
            assertEquals("completed", finished.details().get("state"));
            assertNotNull(finished.details().get("taskId"));
            assertNotNull(finished.details().get("contextId"));
        }
    }

    @Test
    void parentAgentAbortViaA2aToolkitDispatchesRemoteTasksCancelEvenWhenWorkerInterrupted() throws Exception {
        CountDownLatch remoteStarted = new CountDownLatch(1);
        CountDownLatch remoteAborted = new CountDownLatch(1);
        CountDownLatch controlPlaneAbortLatch = new CountDownLatch(1);

        InMemoryRunControlPlane delegatePlane = new InMemoryRunControlPlane();
        RunControlPlane recordingControlPlane = new RunControlPlane() {
            @Override
            public void publish(Command command) {
                if (command instanceof Command.Abort) {
                    controlPlaneAbortLatch.countDown();
                }
                delegatePlane.publish(command);
            }

            @Override
            public List<Command.Steer> drainSteer(String sessionId) {
                return delegatePlane.drainSteer(sessionId);
            }

            @Override
            public java.util.Optional<Command.FollowUp> pollFollowUp(String sessionId) {
                return delegatePlane.pollFollowUp(sessionId);
            }

            @Override
            public java.util.Optional<Command.Abort> pollAbort(String sessionId, String runId) {
                return delegatePlane.pollAbort(sessionId, runId);
            }

            @Override
            public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
                return delegatePlane.tryClaimApproval(sessionId, approvalId, ownerId);
            }

            @Override
            public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
                return delegatePlane.subscribeNudge(sessionId, onNudge);
            }
        };

        LlmProvider slowRemoteProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            remoteStarted.countDown();
            onEvent.accept(new StreamEvent.TextDelta("slow-started "));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                if (signal.isAborted()) {
                    remoteAborted.countDown();
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    remoteAborted.countDown();
                    throw new AbortSignal.AbortedException("Interrupted");
                }
            }
            return new ChatResponse(Message.AssistantMessage.text("too-late"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime remoteRuntime = trackRuntime(AgentRuntime.builder()
                .provider(slowRemoteProvider)
                .model(MODEL)
                .controlPlane(recordingControlPlane)
                .build());
        A2aTaskRunner remoteRunner = A2aTaskRunner.builder(remoteRuntime)
                .name("slow-worker-agent")
                .url("/a2a")
                .build();
        URI remoteBaseUri = startA2aServer(A2aJdkHttpHandler.of(remoteRunner));

        try (A2aToolkit toolkit = A2aToolkit.builder()
                .addAgent("slow", remoteBaseUri)
                .streaming(true)
                .build()) {
            AgentRuntime parentRuntime = trackRuntime(AgentRuntime.builder()
                    .provider(parentCallingToolProvider("a2a__slow", "{\"message\":\"run slow job\"}"))
                    .model(MODEL)
                    .tools(toolkit.tools())
                    .permissionPolicy(PermissionPolicy.failClosed().allow("a2a__slow").build())
                    .build());

            CountDownLatch sawProgress = new CountDownLatch(1);
            ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            executors.add(exec);
            try (AbortSignal.Controller controller = AbortSignal.create()) {
                AgentSession parentSession = parentRuntime.openSession("parent-abort-a2a", Principal.of("user-1"));
                Future<RunResult> fut = exec.submit(() -> parentSession.promptWithParentSignal(
                        new Message.UserMessage(List.of(new ContentBlock.TextBlock("start slow job")), Map.of()),
                        dev.openhusky.core.runtime.RunOptions.empty(),
                        controller.signal(),
                        Map.of(),
                        event -> {
                            if (event instanceof AgentEvent.ToolCallProgress tcp
                                    && "a2a__slow".equals(tcp.toolName())
                                    && tcp.message().contains("slow-started")) {
                                sawProgress.countDown();
                            }
                        }
                ));

                assertTrue(remoteStarted.await(5, TimeUnit.SECONDS), "Remote agent should start");
                assertTrue(sawProgress.await(5, TimeUnit.SECONDS), "Parent should observe streamed progress");

                controller.abort("Parent canceled");

                RunResult result = fut.get(5, TimeUnit.SECONDS);
                assertEquals(RunTerminationReason.ABORTED, result.terminationReason());
                assertTrue(controlPlaneAbortLatch.await(5, TimeUnit.SECONDS),
                        "A2aClient must dispatch remote tasks/cancel even when ToolInvocationRunner interrupts the tool thread");
                assertTrue(remoteAborted.await(5, TimeUnit.SECONDS), "Remote agent must abort promptly");
            }
        }
    }

    // -------------------------------------------------------------------------
    // 8. RunOptionsResolver (BYOK), CORS preflight, -32601/-32004, bounded store
    // -------------------------------------------------------------------------

    @Test
    void supportsByokRunOptionsCorsProtocolErrorsAndBoundedTaskStore() throws Exception {
        AgentRuntime runtime = trackRuntime(AgentRuntime.builder()
                .provider(echoProvider("default"))
                .model(MODEL)
                .build());
        dev.openhusky.a2a.server.InMemoryA2aTaskStore boundedStore =
                new dev.openhusky.a2a.server.InMemoryA2aTaskStore(2);
        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("non-streaming-byok-agent")
                .url("/a2a")
                .streaming(false)
                .taskStore(boundedStore)
                .build();

        A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(runner)
                .runOptionsResolver((exchange, params, principal) -> {
                    String tenantOverride = exchange.getRequestHeaders().getFirst("X-Byok-Tag");
                    if (tenantOverride != null && !tenantOverride.isBlank()) {
                        return dev.openhusky.core.runtime.RunOptions.builder()
                                .llmClient(dev.openhusky.ai.provider.LlmClient.of(echoProvider("byok-" + tenantOverride)))
                                .model(MODEL)
                                .build();
                    }
                    return dev.openhusky.core.runtime.RunOptions.empty();
                })
                .build();
        URI baseUri = startA2aServer(handler);
        URI rpcUri = baseUri.resolve("/a2a");
        A2aClient client = A2aClient.create();

        // CORS preflight OPTIONS -> 204
        HttpClient rawHttp = HttpClient.newHttpClient();
        HttpResponse<Void> optionsResp = rawHttp.send(
                HttpRequest.newBuilder(rpcUri).method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(204, optionsResp.statusCode());
        assertEquals("*", optionsResp.headers().firstValue("Access-Control-Allow-Origin").orElse(""));

        // BYOK RunOptionsResolver override via custom header
        A2aTask byokTask = client.sendMessage(
                rpcUri,
                A2aSendParams.text("hello"),
                Map.of("X-Byok-Tag", "acme"),
                AbortSignal.none()
        );
        assertEquals("[byok-acme] hello", byokTask.plainText());

        // Streaming disabled -> -32004 UNSUPPORTED_OPERATION
        A2aException noStream = assertThrows(A2aException.class,
                () -> client.streamMessage(rpcUri, A2aSendParams.text("stream?"), AbortSignal.none(), ignored -> {}));
        assertEquals(A2aJsonRpcError.UNSUPPORTED_OPERATION, noStream.errorCode());

        // Unknown JSON-RPC method -> -32601 METHOD_NOT_FOUND
        String unknownMethodPayload = A2aJsonRpcCodec.writeRequest(5, "tasks/unknown", Map.of());
        HttpResponse<String> unknownResp = rawHttp.send(
                HttpRequest.newBuilder(rpcUri)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(unknownMethodPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, unknownResp.statusCode());
        assertEquals(A2aJsonRpcError.METHOD_NOT_FOUND,
                A2aJsonRpcCodec.parseResponse(unknownResp.body()).error().code());

        // Bounded task store evicts oldest when exceeding capacity=2
        client.sendMessage(rpcUri, A2aSendParams.text("second"), AbortSignal.none());
        client.sendMessage(rpcUri, A2aSendParams.text("third"), AbortSignal.none());
        assertEquals(2, boundedStore.size());
    }

    private static LlmProvider echoProvider(String prefix) {
        return (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            String lastUser = req.messages().stream()
                    .filter(m -> m instanceof Message.UserMessage)
                    .map(m -> ((Message.UserMessage) m).plainText())
                    .reduce((a, b) -> b)
                    .orElse("");
            String reply = "[" + prefix + "] " + lastUser;
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN,
                    new TokenUsage(10, 5, 0, 0),
                    MODEL.id()
            );
        };
    }

    private static LlmProvider parentCallingToolProvider(String toolName, String argsJson) {
        AtomicInteger step = new AtomicInteger();
        return (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-parent-1", toolName, argsJson)),
                                StopReason.TOOL_USE,
                                new TokenUsage(10, 5, 0, 0),
                                Map.of()
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(10, 5, 0, 0),
                        MODEL.id()
                );
            }
            Message last = req.messages().get(req.messages().size() - 1);
            String toolOutput = (last instanceof Message.ToolMessage tm)
                    ? tm.toolResults().stream().map(ContentBlock.ToolResultBlock::plainText).reduce((a, b) -> a + "\n" + b).orElse("")
                    : "";
            String finalReply = "Parent synthesized: " + toolOutput;
            onEvent.accept(new StreamEvent.TextDelta(finalReply));
            return new ChatResponse(
                    Message.AssistantMessage.text(finalReply),
                    StopReason.END_TURN,
                    new TokenUsage(12, 6, 0, 0),
                    MODEL.id()
            );
        };
    }
}
