package dev.openhusky.cluster.jdbc.a2a;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.a2a.client.A2aClient;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.server.A2aHttpPrincipalResolver;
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
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full dual-pod HTTP integration test suite for stateless multi-pod A2A servers backed by
 * {@link JdbcSessionStore}, {@link JdbcSessionLeaseManager}, {@link JdbcRunControlPlane},
 * and {@link JdbcA2aTaskStore}.
 *
 * <p>Spins up TWO completely independent pods ({@code podA} and {@code podB}) sharing ONLY ONE
 * H2 {@link DataSource} (ZERO shared in-memory stores, runners, or runtimes) in both PostgreSQL
 * and MySQL compatibility modes.</p>
 */
class JdbcMultiPodA2aIntegrationTest {

    private static final ModelSpec MODEL = ModelSpec.custom("jdbc-a2a-model", 64_000, 4_096);

    private final List<AutoCloseable> cleanup = new ArrayList<>();

    private record A2aPod(
            String name,
            JdbcSessionStore sessionStore,
            JdbcSessionLeaseManager leaseManager,
            JdbcRunControlPlane controlPlane,
            JdbcA2aTaskStore taskStore,
            AgentRuntime runtime,
            A2aTaskRunner runner,
            HttpServer server,
            ExecutorService executor,
            URI rpcUri
    ) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
            runtime.close();
            controlPlane.close();
            HuskyExecutors.close(executor);
        }
    }

    @AfterEach
    void tearDown() {
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            try {
                cleanup.get(i).close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
        cleanup.clear();
    }

    private A2aPod startIndependentPod(
            String podId,
            DataSource sharedDataSource,
            LlmProvider provider,
            PermissionPolicy policy,
            ApprovalMode approvalMode,
            SessionAccessPolicy accessPolicy,
            A2aHttpPrincipalResolver principalResolver,
            AgentTool... tools
    ) throws Exception {
        JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(sharedDataSource)
                .schemaAutoInit(true)
                .build();
        JdbcSessionStore sessionStore = JdbcSessionStore.builder(sharedDataSource)
                .schemaAutoInit(true)
                .fencingGuard(leaseManager.fencingGuard())
                .build();
        JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(sharedDataSource)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofMillis(20))
                .build();
        JdbcA2aTaskStore taskStore = JdbcA2aTaskStore.builder(sharedDataSource)
                .schemaAutoInit(true)
                .build();

        AgentRuntime.Builder rtBuilder = AgentRuntime.builder()
                .instanceId(podId)
                .provider(provider)
                .model(MODEL)
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane);
        if (policy != null) {
            rtBuilder.permissionPolicy(policy);
        }
        if (approvalMode != null) {
            rtBuilder.approvalMode(approvalMode);
        }
        if (accessPolicy != null) {
            rtBuilder.sessionAccessPolicy(accessPolicy);
        }
        if (tools != null && tools.length > 0) {
            rtBuilder.tools(tools);
        }
        AgentRuntime runtime = rtBuilder.build();

        A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                .name("stateless-a2a-" + podId)
                .url("/a2a")
                .streaming(true)
                .taskStore(taskStore)
                .build();

        A2aJdkHttpHandler.Builder handlerBuilder = A2aJdkHttpHandler.builder(runner)
                .rpcPath("/a2a")
                .heartbeatInterval(Duration.ofMillis(50));
        if (principalResolver != null) {
            handlerBuilder.principalResolver(principalResolver);
        }
        A2aJdkHttpHandler handler = handlerBuilder.build();

        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", handler);
        server.start();

        URI rpcUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a");
        A2aPod pod = new A2aPod(podId, sessionStore, leaseManager, controlPlane, taskStore,
                runtime, runner, server, executor, rpcUri);
        cleanup.add(pod);
        return pod;
    }

    // -------------------------------------------------------------------------
    // Scenarios 1 & 2:
    //   1. message/send on Pod A suspends with INPUT_REQUIRED -> tasks/get on Pod B returns INPUT_REQUIRED + approvalId
    //   2. Follow-up message/stream with DataPart modifiedArguments hits Pod B -> completes -> tasks/get on Pod A returns COMPLETED + full artifact
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenarios1And2SuspendOnPodAInspectAndResumeWithModifiedArgsOnPodBAndReadArtifactOnPodA(JdbcDialect mode)
            throws Exception {
        DataSource sharedDs = JdbcA2aTaskStoreTest.createDataSource(mode, "a2a_mp_hitl");

        AtomicReference<Map<String, Object>> executedWireArgs = new AtomicReference<>();
        AgentTool wireTransferTool = simpleTool("wire_transfer", (ctx, args) -> {
            executedWireArgs.set(Map.copyOf(args));
            return ToolResult.ok("Transferred $" + args.get("amount") + " to " + args.get("to"));
        });

        LlmProvider provider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.ToolMessage tm) {
                String toolOutput = tm.toolResults().stream()
                        .map(tr -> tr.plainText())
                        .reduce((a, b) -> a + "\n" + b)
                        .orElse("");
                String part1 = "Wire complete on Pod B: ";
                String full = part1 + toolOutput;
                onEvent.accept(new StreamEvent.TextDelta(part1));
                onEvent.accept(new StreamEvent.TextDelta(toolOutput));
                return new ChatResponse(
                        Message.AssistantMessage.text(full),
                        StopReason.END_TURN,
                        new TokenUsage(12, 8, 0, 0),
                        MODEL.id()
                );
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock(
                                    "tc-wire-mp", "wire_transfer", "{\"to\":\"alice\",\"amount\":1000}")),
                            StopReason.TOOL_USE,
                            new TokenUsage(10, 6, 0, 0),
                            Map.of()),
                    StopReason.TOOL_USE,
                    new TokenUsage(10, 6, 0, 0),
                    MODEL.id()
            );
        };

        PermissionPolicy policy = PermissionPolicy.failClosed().requireApproval("wire_transfer").build();
        A2aPod podA = startIndependentPod("a2a-pod-a", sharedDs, provider, policy, ApprovalMode.SUSPEND,
                null, null, wireTransferTool);
        A2aPod podB = startIndependentPod("a2a-pod-b", sharedDs, provider, policy, ApprovalMode.SUSPEND,
                null, null, wireTransferTool);

        A2aClient client = A2aClient.create();

        // Scenario 1: message/send on Pod A suspends with INPUT_REQUIRED
        A2aTask suspendedOnA = client.sendMessage(
                podA.rpcUri(),
                A2aSendParams.text("Transfer $1000 to alice", "ctx-mp-hitl-1", null),
                AbortSignal.none()
        );
        assertEquals(A2aTaskState.INPUT_REQUIRED, suspendedOnA.status().state());
        assertNull(executedWireArgs.get(), "Tool must not execute prior to approval");

        // tasks/get on Pod B reads suspended state + approvalId from shared SQL store
        A2aTask fetchedOnB = client.getTask(podB.rpcUri(), suspendedOnA.id(), null, Map.of(), AbortSignal.none());
        assertEquals(suspendedOnA.id(), fetchedOnB.id());
        assertEquals("ctx-mp-hitl-1", fetchedOnB.contextId());
        assertEquals(A2aTaskState.INPUT_REQUIRED, fetchedOnB.status().state());
        assertFalse(fetchedOnB.allDataParts().isEmpty());
        Map<String, Object> approvalData = fetchedOnB.allDataParts().get(0).data();
        String approvalId = String.valueOf(approvalData.get("approvalId"));
        assertNotNull(approvalId);
        assertFalse(approvalId.isBlank());
        assertEquals("wire_transfer", approvalData.get("toolName"));
        assertEquals(approvalId, fetchedOnB.metadata().get("pendingApprovalId"));

        // Scenario 2: Follow-up message/stream with DataPart modifiedArguments hits Pod B
        A2aMessage approvalMsg = A2aMessage.user(
                List.of(A2aPart.data(Map.of(
                        "approvalId", approvalId,
                        "kind", "APPROVE_ONCE",
                        "modifiedArguments", Map.of("to", "alice", "amount", 250)
                ))),
                fetchedOnB.contextId(),
                fetchedOnB.id()
        );
        List<A2aStreamEvent> podBStreamEvents = new CopyOnWriteArrayList<>();
        A2aTask resumedOnB = client.streamMessage(
                podB.rpcUri(),
                A2aSendParams.of(approvalMsg),
                AbortSignal.none(),
                podBStreamEvents::add
        );
        assertEquals(suspendedOnA.id(), resumedOnB.id());
        assertEquals(A2aTaskState.COMPLETED, resumedOnB.status().state());
        assertNotNull(executedWireArgs.get());
        assertEquals(250, ((Number) executedWireArgs.get().get("amount")).intValue());
        assertEquals("alice", executedWireArgs.get().get("to"));
        assertTrue(resumedOnB.plainText().contains("Transferred $250 to alice"));
        assertTrue(podBStreamEvents.stream().anyMatch(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent su
                && su.status().state() == A2aTaskState.WORKING));
        assertTrue(podBStreamEvents.stream().anyMatch(e -> e instanceof A2aStreamEvent.TaskArtifactUpdateEvent));
        assertTrue(podBStreamEvents.stream().anyMatch(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent su
                && su.status().state() == A2aTaskState.COMPLETED && su.isFinal()));

        // tasks/get on Pod A returns COMPLETED with full persisted artifact!
        A2aTask completedOnA = client.getTask(podA.rpcUri(), suspendedOnA.id(), null, Map.of(), AbortSignal.none());
        assertEquals(A2aTaskState.COMPLETED, completedOnA.status().state());
        assertFalse(completedOnA.artifacts().isEmpty(), "Pod A must observe full artifact written by Pod B");
        assertTrue(completedOnA.plainText().contains("Wire complete on Pod B:"));
        assertTrue(completedOnA.plainText().contains("Transferred $250 to alice"));
    }

    // -------------------------------------------------------------------------
    // Scenario 3: Active slow message/stream on Pod A -> tasks/cancel hits Pod B
    //             -> cancels Pod A via JdbcRunControlPlane -> subsequent cancel on Pod A returns -32002
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario3CrossPodCancelOnPodBAbortsSlowStreamOnPodAAndSubsequentCancelReturns32002(JdbcDialect mode)
            throws Exception {
        DataSource sharedDs = JdbcA2aTaskStoreTest.createDataSource(mode, "a2a_mp_cancel");

        CountDownLatch podAEnteredLlm = new CountDownLatch(1);
        CountDownLatch podAAborted = new CountDownLatch(1);

        LlmProvider slowProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            podAEnteredLlm.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                if (sig.isAborted()) {
                    podAAborted.countDown();
                    throw new AbortSignal.AbortedException(sig.reason());
                }
                try {
                    Thread.sleep(15);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    podAAborted.countDown();
                    throw new AbortSignal.AbortedException("Interrupted");
                }
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("should-never-finish"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    MODEL.id()
            );
        };

        A2aPod podA = startIndependentPod("a2a-cancel-a", sharedDs, slowProvider, null, null, null, null);
        A2aPod podB = startIndependentPod("a2a-cancel-b", sharedDs, slowProvider, null, null, null, null);

        A2aClient client = A2aClient.create();
        AtomicReference<String> observedTaskId = new AtomicReference<>();
        CountDownLatch taskIdLatch = new CountDownLatch(1);

        ExecutorService callerExec = HuskyExecutors.newVirtualOrCachedExecutor();
        cleanup.add(() -> HuskyExecutors.close(callerExec));

        Future<A2aTask> streamFuture = callerExec.submit(() -> client.streamMessage(
                podA.rpcUri(),
                A2aSendParams.text("long running job", "ctx-mp-cancel-1", null),
                AbortSignal.none(),
                event -> {
                    if (event.taskId() != null && !event.taskId().isBlank()) {
                        observedTaskId.set(event.taskId());
                        taskIdLatch.countDown();
                    }
                }
        ));

        assertTrue(podAEnteredLlm.await(5, TimeUnit.SECONDS), "Pod A should start executing LLM call");
        assertTrue(taskIdLatch.await(5, TimeUnit.SECONDS), "Client should receive taskId from WORKING SSE frame");

        String taskId = observedTaskId.get();
        assertNotNull(taskId);

        // tasks/cancel hits Pod B while Pod A holds the lease and runs the stream
        A2aTask canceledByB = client.cancelTask(podB.rpcUri(), taskId, Map.of());
        assertEquals(A2aTaskState.CANCELED, canceledByB.status().state());

        // Pod A receives Abort command via JdbcRunControlPlane and aborts promptly
        assertTrue(podAAborted.await(5, TimeUnit.SECONDS), "Pod A must be aborted via JdbcRunControlPlane");

        A2aTask streamResult = streamFuture.get(5, TimeUnit.SECONDS);
        assertEquals(A2aTaskState.CANCELED, streamResult.status().state());

        // tasks/get on Pod A confirms CANCELED
        A2aTask fetchedOnA = client.getTask(podA.rpcUri(), taskId, null, Map.of(), AbortSignal.none());
        assertEquals(A2aTaskState.CANCELED, fetchedOnA.status().state());

        // Subsequent tasks/cancel on Pod A returns JSON-RPC error -32002 (TASK_NOT_CANCELABLE)
        A2aException notCancelable = assertThrows(A2aException.class,
                () -> client.cancelTask(podA.rpcUri(), taskId, Map.of()));
        assertEquals(A2aJsonRpcError.TASK_NOT_CANCELABLE, notCancelable.errorCode());
    }

    // -------------------------------------------------------------------------
    // Scenario 4: Cross-tenant tasks/get & tasks/cancel on Pod B blocked by SessionAccessPolicy
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario4CrossTenantGetAndCancelOnPodBBlockedBySessionAccessPolicy(JdbcDialect mode) throws Exception {
        DataSource sharedDs = JdbcA2aTaskStoreTest.createDataSource(mode, "a2a_mp_tenant");

        AgentTool sensitiveTool = simpleTool("delete_records", (ctx, args) -> ToolResult.ok("deleted"));
        LlmProvider suspendingProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) ->
                new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-del", "delete_records", "{\"id\":1}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

        A2aHttpPrincipalResolver principalResolver = exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if ("Bearer token-alpha".equals(auth)) {
                return Principal.of("alice", "tenant-alpha");
            }
            if ("Bearer token-beta".equals(auth)) {
                return Principal.of("bob", "tenant-beta");
            }
            return null;
        };

        PermissionPolicy policy = PermissionPolicy.failClosed().requireApproval("delete_records").build();
        A2aPod podA = startIndependentPod("a2a-sec-a", sharedDs, suspendingProvider, policy, ApprovalMode.SUSPEND,
                SessionAccessPolicy.TENANT_ISOLATED, principalResolver, sensitiveTool);
        A2aPod podB = startIndependentPod("a2a-sec-b", sharedDs, suspendingProvider, policy, ApprovalMode.SUSPEND,
                SessionAccessPolicy.TENANT_ISOLATED, principalResolver, sensitiveTool);

        A2aClient client = A2aClient.create();
        Map<String, String> alphaHeaders = Map.of("Authorization", "Bearer token-alpha");
        Map<String, String> betaHeaders = Map.of("Authorization", "Bearer token-beta");

        // Tenant alpha creates a non-terminal INPUT_REQUIRED task on Pod A
        A2aTask alphaTask = client.sendMessage(
                podA.rpcUri(),
                A2aSendParams.text("delete record 1", "ctx-tenant-alpha-1", null),
                alphaHeaders,
                AbortSignal.none()
        );
        assertEquals(A2aTaskState.INPUT_REQUIRED, alphaTask.status().state());

        // Same tenant (alpha) can inspect the task on Pod B
        A2aTask alphaReadOnB = client.getTask(podB.rpcUri(), alphaTask.id(), null, alphaHeaders, AbortSignal.none());
        assertEquals(alphaTask.id(), alphaReadOnB.id());
        assertEquals(A2aTaskState.INPUT_REQUIRED, alphaReadOnB.status().state());

        // Cross-tenant (beta) tasks/get on Pod B is blocked with HTTP 403
        A2aException crossGet = assertThrows(A2aException.class,
                () -> client.getTask(podB.rpcUri(), alphaTask.id(), null, betaHeaders, AbortSignal.none()));
        assertEquals(403, crossGet.httpStatus());

        // Cross-tenant (beta) tasks/cancel on Pod B is blocked with HTTP 403
        A2aException crossCancel = assertThrows(A2aException.class,
                () -> client.cancelTask(podB.rpcUri(), alphaTask.id(), betaHeaders));
        assertEquals(403, crossCancel.httpStatus());

        // Task remains untouched in INPUT_REQUIRED
        A2aTask stillPending = client.getTask(podA.rpcUri(), alphaTask.id(), null, alphaHeaders, AbortSignal.none());
        assertEquals(A2aTaskState.INPUT_REQUIRED, stillPending.status().state());
    }

    private static AgentTool simpleTool(String name, BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec(name, name, JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
