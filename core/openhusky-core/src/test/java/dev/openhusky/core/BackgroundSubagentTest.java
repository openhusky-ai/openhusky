package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.InMemoryBackgroundTaskStore;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentControlToolkit;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BackgroundSubagentTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void waitSecondsZeroDispatchesImmediatelyAsyncAndWakesIdleParent() throws Exception {
        CountDownLatch allowChildFinish = new CountDownLatch(1);
        CountDownLatch parentWoken = new CountDownLatch(1);
        AtomicReference<String> wokenMessage = new AtomicReference<>();

        LlmProvider childProvider = (req, sig, onEvent) -> {
            try {
                allowChildFinish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("Async research complete"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        LlmProvider parentProvider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.UserMessage um && um.plainText().contains("<subagent-result")) {
                wokenMessage.set(um.plainText());
                parentWoken.countDown();
                return new ChatResponse(Message.AssistantMessage.text("Synthesized async report"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Parent idle"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(TEST_MODEL)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider(childProvider)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ZERO)
                     .build()) {

            SubagentTool tool = SubagentTool.builder("researcher", "Async researcher", childRuntime)
                    .backgroundManager(manager)
                    .defaultWaitSeconds(0)
                    .build();

            assertEquals(ToolExecutionMode.SEQUENTIAL, tool.executionMode());

            ensureSession(parentRuntime, "p-async-0", Principal.of("u1"));
            ToolContext ctx = toolContext("p-async-0", Principal.of("u1"), AbortSignal.none());
            ToolResult launchRes = tool.execute(ctx, Map.of("task", "Investigate logs", "wait_seconds", 0));

            assertFalse(launchRes.isError());
            assertEquals("RUNNING", launchRes.details().get("status"));
            assertEquals(false, launchRes.details().get("transitionedToBackground"));
            String taskId = (String) launchRes.details().get("taskId");
            assertNotNull(taskId);

            // Release child -> parent is idle and should automatically wake up
            allowChildFinish.countDown();
            assertTrue(parentWoken.await(5, TimeUnit.SECONDS), "Idle parent must wake up on child completion");
            assertTrue(wokenMessage.get().contains("Async research complete"));
            assertTrue(wokenMessage.get().contains(taskId));

            Optional<BackgroundTaskRecord> rec = manager.getTask("p-async-0", Principal.of("u1"), taskId);
            assertTrue(rec.isPresent());
            assertEquals(BackgroundTaskStatus.COMPLETED, rec.get().status());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitSecondsPositiveFastCompletionReturnsDirectSyncResultWithoutDuplicateInject(boolean inheritHistory) throws Exception {
        InMemoryRunControlPlane parentCp = new InMemoryRunControlPlane();
        LlmProvider fastChild = (req, sig, onEvent) ->
                new ChatResponse(Message.AssistantMessage.text("Fast sync answer"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("unused"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .controlPlane(parentCp)
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .agentId("specialist")
                     .provider(fastChild)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ZERO)
                     .build()) {

            SubagentTool tool = SubagentTool.builder("fast_worker", "Fast worker", childRuntime)
                    .backgroundManager(manager)
                    .inheritHistory(inheritHistory)
                    .defaultWaitSeconds(5)
                    .build();

            ToolContext ctx = toolContext("p-fast-sync", Principal.of("u1"), AbortSignal.none());
            ensureSession(childRuntime, ctx.sessionId(), ctx.principal());
            ToolResult res = tool.execute(ctx, Map.of("task", "Quick check", "wait_seconds", 5));

            assertFalse(res.isError());
            assertEquals("COMPLETED", res.details().get("status"));
            assertEquals(false, res.details().get("transitionedToBackground"));
            String childId = (String) res.details().get("childSessionId");
            assertEquals(childRuntime.agentId(), childRuntime.sessionStore().getHeader(childId).orElseThrow().agentId());
            assertTrue(res.plainText().contains("Fast sync answer"));

            // Ensure NO redundant Command.Inject was published!
            Thread.sleep(50);
            assertTrue(parentCp.drainInject("p-fast-sync").isEmpty(),
                    "Fast sync completion MUST suppress redundant completion inject");
        }
    }

    @Test
    void waitSecondsPositiveTimeoutTransitionsSeamlesslyToBackgroundAndInjectsOnCompletion() throws Exception {
        CountDownLatch releaseChild = new CountDownLatch(1);
        CountDownLatch parentNotified = new CountDownLatch(1);
        AtomicReference<String> injectedText = new AtomicReference<>();

        LlmProvider slowChild = (req, sig, onEvent) -> {
            try {
                releaseChild.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("Slow deep analysis done"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        LlmProvider parentProvider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            injectedText.set(last.plainText());
            parentNotified.countDown();
            return new ChatResponse(Message.AssistantMessage.text("Got slow report"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(TEST_MODEL)
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider(slowChild)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ZERO)
                     .build()) {

            SubagentTool tool = SubagentTool.builder("analyst", "Deep analyst", childRuntime)
                    .backgroundManager(manager)
                    .build();

            ensureSession(parentRuntime, "p-timeout-bg", Principal.of("u1"));
            ToolContext ctx = toolContext("p-timeout-bg", Principal.of("u1"), AbortSignal.none());
            // Wait 1 second while child is blocked -> transitions smoothly to background
            ToolResult res = tool.execute(ctx, Map.of("task", "Deep audit", "wait_seconds", 1));

            assertFalse(res.isError());
            assertEquals("RUNNING", res.details().get("status"));
            assertEquals(true, res.details().get("transitionedToBackground"));

            // Now release child -> completion inject arrives and wakes parent
            releaseChild.countDown();
            assertTrue(parentNotified.await(5, TimeUnit.SECONDS));
            assertTrue(injectedText.get().contains("Slow deep analysis done"));
        }
    }

    @Test
    void collectWindowCoalescesRapidSiblingCompletionsIntoSingleInject() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch releaseBoth = new CountDownLatch(1);
        AtomicInteger injectCount = new AtomicInteger();
        CountDownLatch injectArrived = new CountDownLatch(1);
        AtomicReference<RunControlPlane.Command.Inject> capturedInject = new AtomicReference<>();

        LlmProvider childProvider = (req, sig, onEvent) -> {
            String task = req.messages().get(req.messages().size() - 1).plainText();
            bothStarted.countDown();
            try {
                releaseBoth.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("Result for " + task),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("Ack"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider(childProvider)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ofMillis(200))
                     .allowCompletionWakeups(false)
                     .build()) {

            parentRuntime.addInjectListener(inj -> {
                injectCount.incrementAndGet();
                capturedInject.set(inj);
                injectArrived.countDown();
            });

            SubagentTool tool = SubagentTool.builder("worker", "Worker", childRuntime)
                    .backgroundManager(manager)
                    .build();

            ensureSession(parentRuntime, "p-coalesce", Principal.of("u1"));
            ToolContext ctx = toolContext("p-coalesce", Principal.of("u1"), AbortSignal.none());
            tool.execute(ctx, Map.of("task", "Alpha", "wait_seconds", 0));
            tool.execute(ctx, Map.of("task", "Beta", "wait_seconds", 0));

            assertTrue(bothStarted.await(5, TimeUnit.SECONDS));
            releaseBoth.countDown();

            assertTrue(injectArrived.await(5, TimeUnit.SECONDS));
            Thread.sleep(250); // Ensure no second flush happens

            assertEquals(1, injectCount.get(), "Sibling completions within collectWindow MUST coalesce into 1 Command.Inject");
            assertTrue(capturedInject.get().text().contains("Result for Alpha"));
            assertTrue(capturedInject.get().text().contains("Result for Beta"));
            assertEquals(2, capturedInject.get().metadata().get("subagentCount"));
        }
    }

    @Test
    void quietModeStoresResultWithoutInjectingAndControlToolkitRetrievesContinuesAndStops() throws Exception {
        InMemoryRunControlPlane parentCp = new InMemoryRunControlPlane();
        CountDownLatch slowBlock = new CountDownLatch(1);
        CountDownLatch slowStarted = new CountDownLatch(1);

        LlmProvider childProvider = (req, sig, onEvent) -> {
            String last = req.messages().get(req.messages().size() - 1).plainText();
            if (last.contains("HANG")) {
                slowStarted.countDown();
                try {
                    slowBlock.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                sig.throwIfAborted();
            }
            return new ChatResponse(Message.AssistantMessage.text("Echo: " + last + " (msgs=" + req.messages().size() + ")"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .controlPlane(parentCp)
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider(childProvider)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ZERO)
                     .build()) {

            SubagentTool workerTool = SubagentTool.builder("worker", "Worker", childRuntime)
                    .backgroundManager(manager)
                    .build();
            List<AgentTool> controlTools = SubagentControlToolkit.tools(manager);
            AgentTool sendTool = findTool(controlTools, "send_subagent");
            AgentTool listTool = findTool(controlTools, "list_subagents");
            AgentTool getResultTool = findTool(controlTools, "get_subagent_result");
            AgentTool stopTool = findTool(controlTools, "stop_subagent");

            Principal p1 = new Principal("u1", "t1", Map.of());
            ToolContext ctx = toolContext("p-quiet", p1, AbortSignal.none());

            // 1. Quiet async launch -> no inject
            ToolResult launched = workerTool.execute(ctx, Map.of(
                    "task", "Quiet job",
                    "wait_seconds", 0,
                    "report_delivery", "quiet"
            ));
            String taskId = (String) launched.details().get("taskId");

            // Wait briefly for quiet child to finish
            long deadline = System.currentTimeMillis() + 5_000;
            while (System.currentTimeMillis() < deadline) {
                if (manager.getTask("p-quiet", p1, taskId).map(r -> r.status() == BackgroundTaskStatus.COMPLETED).orElse(false)) {
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue(parentCp.drainInject("p-quiet").isEmpty(), "QUIET mode must NOT publish Command.Inject");

            ToolResult fetched = getResultTool.execute(ctx, Map.of("task_id", taskId));
            assertFalse(fetched.isError());
            assertTrue(fetched.plainText().contains("Echo: Quiet job"));

            // 2. Continue conversation with send_subagent (sync wait)
            ToolResult continued = sendTool.execute(ctx, Map.of(
                    "task_id", taskId,
                    "message", "Follow up question",
                    "wait_seconds", 5
            ));
            assertFalse(continued.isError());
            assertTrue(continued.plainText().contains("Echo: Follow up question (msgs=3)"),
                    "send_subagent must preserve prior child session history");

            // 3. Cross-tenant / cross-principal isolation check
            Principal otherTenant = new Principal("u1", "t2", Map.of());
            ToolContext otherCtx = toolContext("p-quiet", otherTenant, AbortSignal.none());
            assertTrue(getResultTool.execute(otherCtx, Map.of("task_id", taskId)).isError(),
                    "Cross-tenant get_subagent_result must be denied");
            assertTrue(manager.listTasks("p-quiet", otherTenant).isEmpty(),
                    "Cross-tenant list_subagents must return empty");

            // 4. Stop a running task
            ToolResult hanging = workerTool.execute(ctx, Map.of("task", "HANG forever", "wait_seconds", 0));
            String hangTaskId = (String) hanging.details().get("taskId");
            assertTrue(slowStarted.await(5, TimeUnit.SECONDS));

            ToolResult stopped = stopTool.execute(ctx, Map.of("task_id", hangTaskId, "reason", "No longer needed"));
            assertFalse(stopped.isError());
            slowBlock.countDown();

            assertEquals(BackgroundTaskStatus.CANCELLED,
                    manager.getTask("p-quiet", p1, hangTaskId).orElseThrow().status());

            ToolResult listed = listTool.execute(ctx, Map.of());
            assertEquals(2, listed.details().get("count"));
        }
    }

    @Test
    void cancelOnParentAbortCascadesWhileDetachSurvives() throws Exception {
        CountDownLatch childrenStarted = new CountDownLatch(2);
        CountDownLatch parentBlocked = new CountDownLatch(1);
        CountDownLatch releaseDetach = new CountDownLatch(1);
        CountDownLatch cancelChildAborted = new CountDownLatch(1);

        LlmProvider childProvider = (req, sig, onEvent) -> {
            String prompt = req.messages().get(req.messages().size() - 1).plainText();
            childrenStarted.countDown();
            if (prompt.contains("CANCEL_ME")) {
                AutoCloseable hook = sig.onAbort(cancelChildAborted::countDown);
                try {
                    cancelChildAborted.await(5, TimeUnit.SECONDS);
                    sig.throwIfAborted();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    try { hook.close(); } catch (Exception ignored) {}
                }
            } else {
                try {
                    releaseDetach.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            return new ChatResponse(Message.AssistantMessage.text("Finished " + prompt),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AtomicReference<AgentTool> spawnToolRef = new AtomicReference<>();
        AtomicReference<String> cancelTaskId = new AtomicReference<>();
        AtomicReference<String> detachTaskId = new AtomicReference<>();

        LlmProvider parentProvider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "run_parent_step", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());

        AgentTool parentStepTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("run_parent_step", "step", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                ToolResult r1 = spawnToolRef.get().execute(context, Map.of(
                        "task", "CANCEL_ME", "wait_seconds", 0, "parent_close_policy", "cancel_on_parent_abort"));
                ToolResult r2 = spawnToolRef.get().execute(context, Map.of(
                        "task", "SURVIVE", "wait_seconds", 0, "parent_close_policy", "detach", "report_delivery", "quiet"));
                cancelTaskId.set((String) r1.details().get("taskId"));
                detachTaskId.set((String) r2.details().get("taskId"));
                parentBlocked.countDown();
                // Wait until parent is aborted
                CountDownLatch abortedLatch = new CountDownLatch(1);
                AutoCloseable hook = context.abortSignal().onAbort(abortedLatch::countDown);
                try {
                    abortedLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    try { hook.close(); } catch (Exception ignored) {}
                }
                context.abortSignal().throwIfAborted();
                return ToolResult.ok("unreachable");
            }
        };

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(TEST_MODEL)
                .tools(parentStepTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider(childProvider)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ZERO)
                     .build()) {

            spawnToolRef.set(SubagentTool.builder("worker", "Worker", childRuntime)
                    .backgroundManager(manager)
                    .build());

            AgentSession parentSession = parentRuntime.openSession("p-abort-cascade", Principal.of("u1"));
            CountDownLatch parentDone = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try {
                    parentSession.prompt("Launch children");
                } finally {
                    parentDone.countDown();
                }
            });
            t.start();

            assertTrue(parentBlocked.await(5, TimeUnit.SECONDS));
            assertTrue(childrenStarted.await(5, TimeUnit.SECONDS));

            // Abort parent -> CANCEL_ON_PARENT_ABORT child must be cancelled, DETACH child must survive!
            parentSession.abort("User hit stop");
            assertTrue(parentDone.await(5, TimeUnit.SECONDS));
            assertTrue(cancelChildAborted.await(5, TimeUnit.SECONDS),
                    "CANCEL_ON_PARENT_ABORT child must be aborted when parent aborts");

            assertEquals(BackgroundTaskStatus.CANCELLED,
                    manager.getTask("p-abort-cascade", Principal.of("u1"), cancelTaskId.get()).orElseThrow().status());
            assertEquals(BackgroundTaskStatus.RUNNING,
                    manager.getTask("p-abort-cascade", Principal.of("u1"), detachTaskId.get()).orElseThrow().status(),
                    "DETACH child must remain RUNNING after parent aborts");

            releaseDetach.countDown();
            long deadline = System.currentTimeMillis() + 5_000;
            while (System.currentTimeMillis() < deadline) {
                if (manager.getTask("p-abort-cascade", Principal.of("u1"), detachTaskId.get())
                        .map(r -> r.status() == BackgroundTaskStatus.COMPLETED).orElse(false)) {
                    break;
                }
                Thread.sleep(20);
            }
            assertEquals(BackgroundTaskStatus.COMPLETED,
                    manager.getTask("p-abort-cascade", Principal.of("u1"), detachTaskId.get()).orElseThrow().status());
        }
    }

    @Test
    void maxConcurrentPerSessionAndOrphanReaperAndSuspendedChildApproval() throws Exception {
        // 1. maxConcurrentPerSession
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        LlmProvider blockingChild = (req, sig, onEvent) -> {
            try { releaseWorkers.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        Instant t0 = Instant.parse("2026-05-01T10:00:00Z");
        AtomicReference<Instant> currentTime = new AtomicReference<>(t0);
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return currentTime.get(); }
        };

        InMemoryBackgroundTaskStore taskStore = new InMemoryBackgroundTaskStore();
        InMemoryRunControlPlane parentCp = new InMemoryRunControlPlane();

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .controlPlane(parentCp)
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider(blockingChild)
                     .model(TEST_MODEL)
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .taskStore(taskStore)
                     .maxConcurrentPerSession(2)
                     .orphanTimeout(Duration.ofSeconds(60))
                     .collectWindow(Duration.ZERO)
                     .allowCompletionWakeups(false)
                     .clock(mutableClock)
                     .build()) {

            SubagentTool tool = SubagentTool.builder("worker", "Worker", childRuntime)
                    .backgroundManager(manager)
                    .build();
            ToolContext ctx = toolContext("p-cap", Principal.of("u1"), AbortSignal.none());

            assertFalse(tool.execute(ctx, Map.of("task", "job-1", "wait_seconds", 0)).isError());
            assertFalse(tool.execute(ctx, Map.of("task", "job-2", "wait_seconds", 0)).isError());
            ToolResult third = tool.execute(ctx, Map.of("task", "job-3", "wait_seconds", 0));
            assertTrue(third.isError(), "3rd concurrent subagent must be rejected when maxConcurrentPerSession=2");
            assertTrue(third.plainText().contains("Maximum concurrent background subagents"));

            releaseWorkers.countDown();

            // 2. Orphan reaper: simulate a stale RUNNING task owned by a dead pod
            ensureSession(parentRuntime, "p-orphan", Principal.of("u1"));
            BackgroundTaskRecord stalePodTask = new BackgroundTaskRecord(
                    "task-dead-pod", "p-orphan", "p-orphan-sub-1", "worker",
                    "default", "u1", "Lost work",
                    BackgroundTaskStatus.RUNNING, SubagentDeliveryMode.WAKEUP, ParentClosePolicy.CANCEL_ON_PARENT_ABORT,
                    null, null, Map.of(), "dead-pod-99",
                    t0, t0, t0, null, 1
            );
            taskStore.create(stalePodTask);

            // Advance clock 90 seconds past orphanTimeout (60s)
            currentTime.set(t0.plusSeconds(90));
            int reaped = manager.reapOrphansNow();
            assertEquals(1, reaped);
            assertEquals(BackgroundTaskStatus.ORPHANED, taskStore.get("task-dead-pod").orElseThrow().status());
            List<RunControlPlane.Command.Inject> orphanInjects = parentCp.drainInject("p-orphan");
            assertEquals(1, orphanInjects.size());
            assertTrue(orphanInjects.get(0).text().contains("ORPHANED"));
        }

        // 3. Background child suspended on HITL approval notifies parent with <subagent-approval-required>
        InMemoryRunControlPlane approvalParentCp = new InMemoryRunControlPlane();
        CountDownLatch approvalInjected = new CountDownLatch(1);
        AtomicReference<String> approvalInjectText = new AtomicReference<>();

        AgentTool gatedTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("deploy_prod", "Deploy", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("deployed"); }
        };

        try (AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .controlPlane(approvalParentCp)
                .build();
             AgentRuntime childRuntime = AgentRuntime.builder()
                     .provider((req, sig, onEvent) -> new ChatResponse(
                             new Message.AssistantMessage(
                                     List.of(new ContentBlock.ToolCallBlock("c-dep", "deploy_prod", "{}")),
                                     StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                             StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id()))
                     .model(TEST_MODEL)
                     .tools(gatedTool)
                     .approvalMode(ApprovalMode.SUSPEND)
                     .permissionPolicy(PermissionPolicy.failClosed().requireApproval("deploy_prod").build())
                     .build();
             BackgroundSubagentManager manager = BackgroundSubagentManager.builder(parentRuntime)
                     .collectWindow(Duration.ZERO)
                     .allowCompletionWakeups(false)
                     .build()) {

            parentRuntime.addInjectListener(inj -> {
                approvalInjectText.set(inj.text());
                approvalInjected.countDown();
            });

            SubagentTool tool = SubagentTool.builder("deployer", "Deployer", childRuntime)
                    .backgroundManager(manager)
                    .build();
            ensureSession(parentRuntime, "p-child-hitl", Principal.of("u1"));
            ToolResult launched = tool.execute(
                    toolContext("p-child-hitl", Principal.of("u1"), AbortSignal.none()),
                    Map.of("task", "Deploy to prod", "wait_seconds", 0));
            String taskId = (String) launched.details().get("taskId");

            assertTrue(approvalInjected.await(5, TimeUnit.SECONDS));
            assertTrue(approvalInjectText.get().contains("<subagent-approval-required"));
            assertTrue(approvalInjectText.get().contains("deploy_prod"));
            assertEquals(BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL,
                    manager.getTask("p-child-hitl", Principal.of("u1"), taskId).orElseThrow().status());
        }
    }

    @Test
    void subagentToolWithoutBackgroundManagerRemainsPureSyncAndParallelSafe() {
        try (AgentRuntime childRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("Pure sync result"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .build()) {

            SubagentTool syncTool = SubagentTool.builder("sync_helper", "Pure sync helper", childRuntime).build();
            assertEquals(ToolExecutionMode.PARALLEL_SAFE, syncTool.executionMode());
            assertNull(syncTool.spec().inputSchema().get("properties").get("wait_seconds"),
                    "Pure sync SubagentTool must retain exact original schema");

            ToolResult res = syncTool.execute(
                    toolContext("p-pure-sync", Principal.of("u1"), AbortSignal.none()),
                    Map.of("task", "Hello"));
            assertFalse(res.isError());
            assertTrue(res.plainText().contains("Pure sync result"));
        }
    }

    private static void ensureSession(AgentRuntime runtime, String sessionId, Principal principal) {
        if (runtime.sessionStore().getHeader(sessionId).isEmpty()) {
            runtime.sessionStore().create(SessionHeader.builder(sessionId)
                    .tenantId(principal.tenantId())
                    .principalId(principal.id())
                    .build());
        }
    }

    private static ToolContext toolContext(String sessionId, Principal principal, AbortSignal signal) {
        return new ToolContext(sessionId, "run-test", "tc-test", principal, signal, msg -> {}, Map.of());
    }

    private static AgentTool findTool(List<AgentTool> tools, String name) {
        return tools.stream()
                .filter(t -> name.equals(t.spec().name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Tool not found: " + name));
    }
}
