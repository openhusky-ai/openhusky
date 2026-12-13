package dev.openhusky.agui;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AgUiWakeupBridgeTest {

    private static final ModelSpec MODEL = ModelSpec.custom("agui-wakeup-model", 128_000, 4_096);

    @Test
    void idleWakeupViaDeliverInjectRecordsAgUiEventsThreadStatusAndTerminalState() throws Exception {
        CountDownLatch wakeupLlmEntered = new CountDownLatch(1);
        CountDownLatch releaseWakeupLlm = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int call = callCount.incrementAndGet();
            if (call == 1) {
                onEvent.accept(new StreamEvent.TextDelta("Initial reply"));
                return new ChatResponse(
                        Message.AssistantMessage.text("Initial reply"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            wakeupLlmEntered.countDown();
            try {
                assertTrue(releaseWakeupLlm.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onEvent.accept(new StreamEvent.TextDelta("Wakeup handled"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Wakeup handled"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        RecordingEventStreamLog spyLog = new RecordingEventStreamLog();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build();
             AgUiRunner runner = AgUiRunner.builder(runtime)
                     .eventStreamLog(spyLog)
                     .build()) {

            // Seed the session with an initial turn and durable state so initialState is non-empty on wakeup
            String threadId = "thread-wakeup-1";
            runtime.openSession(threadId, Principal.anonymous())
                    .prompt("Initial setup");
            SessionHead head = runtime.sessionStore().loadHead(threadId).orElseThrow();
            runtime.sessionStore().append(threadId, new SessionEntry.StatePatchEntry(
                    UUID.randomUUID().toString(),
                    head.activeLeafId(),
                    Instant.now(),
                    "deploy",
                    Map.of("env", "staging")));

            // Clear recorded spy tracking before wakeup
            spyLog.registeredRuns.clear();
            spyLog.appendedRuns.clear();

            // Trigger an IDLE wakeup via AgentRuntime.deliverInjectAsync(...)
            RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                    "sched:s1:1",
                    threadId,
                    "Check deployment status",
                    "SCHEDULE",
                    Map.of("scheduleId", "s1"),
                    false,
                    "scheduler",
                    Instant.now());
            CompletableFuture<WakeupOutcome> wakeupFuture =
                    runtime.deliverInjectAsync(threadId, Principal.anonymous(), inject, true);

            assertTrue(wakeupLlmEntered.await(5, TimeUnit.SECONDS), "Wakeup LLM step should start");

            // While wakeup is running, getThreadStatus(threadId) must report RUNNING with non-null activeRunId
            ThreadStatus runningStatus = runner.getThreadStatus(threadId);
            assertEquals(ThreadStatus.State.RUNNING, runningStatus.state());
            assertNotNull(runningStatus.activeRunId(), "activeRunId must be populated for active wakeup run");
            String wakeupRunId = runningStatus.activeRunId();
            assertEquals(Optional.of(threadId), spyLog.threadIdForRun(wakeupRunId));
            assertFalse(spyLog.isTerminal(wakeupRunId));

            // Allow wakeup turn to complete
            releaseWakeupLlm.countDown();
            WakeupOutcome outcome = wakeupFuture.get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, outcome.status());

            // Stream must now be marked terminal and thread status back to IDLE
            assertTrue(spyLog.isTerminal(wakeupRunId), "Wakeup stream must be marked terminal on completion");
            ThreadStatus idleStatus = runner.getThreadStatus(threadId);
            assertEquals(ThreadStatus.State.IDLE, idleStatus.state());
            assertNull(idleStatus.activeRunId());

            // Verify AG-UI event sequence recorded in EventStreamLog (including initial STATE_SNAPSHOT)
            List<EventStreamLog.SequencedEvent> recorded = spyLog.readAfter(wakeupRunId, 0L, 100);
            List<AgUiEventType> types = recorded.stream().map(se -> se.event().type()).toList();
            assertEquals(AgUiEventType.RUN_STARTED, types.get(0));
            assertEquals(AgUiEventType.STATE_SNAPSHOT, types.get(1));
            AgUiEvent.StateSnapshot snapshot = assertInstanceOf(AgUiEvent.StateSnapshot.class, recorded.get(1).event());
            assertEquals(Map.of("env", "staging"), snapshot.snapshot().get("deploy"));
            assertTrue(types.contains(AgUiEventType.TEXT_MESSAGE_START), "Expected TEXT_MESSAGE_START in " + types);
            assertTrue(types.contains(AgUiEventType.TEXT_MESSAGE_CONTENT), "Expected TEXT_MESSAGE_CONTENT in " + types);
            assertTrue(types.contains(AgUiEventType.TEXT_MESSAGE_END), "Expected TEXT_MESSAGE_END in " + types);
            assertEquals(AgUiEventType.RUN_FINISHED, types.get(types.size() - 1));

            // Verify custom openhusky:context_injected event was also mapped cleanly
            boolean hasContextInjected = recorded.stream()
                    .map(EventStreamLog.SequencedEvent::event)
                    .filter(AgUiEvent.Custom.class::isInstance)
                    .map(AgUiEvent.Custom.class::cast)
                    .anyMatch(c -> "openhusky:context_injected".equals(c.name()));
            assertTrue(hasContextInjected, "Expected openhusky:context_injected in wakeup stream");

            // Verify streamRun can replay the completed wakeup run cleanly
            List<EventStreamLog.SequencedEvent> replayed = new ArrayList<>();
            runner.streamRun(wakeupRunId, threadId, Principal.anonymous(), 0L, AbortSignal.none(), replayed::add);
            assertEquals(recorded.size(), replayed.size());
        }
    }

    @Test
    void httpDrivenAgUiRunIsNotDoubleRecordedInEventStreamLog() {
        LlmProvider provider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("Hello HTTP"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Hello HTTP"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        RecordingEventStreamLog spyLog = new RecordingEventStreamLog();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build();
             AgUiRunner runner = AgUiRunner.builder(runtime)
                     .eventStreamLog(spyLog)
                     .build()) {

            AgUiRunInput input = new AgUiRunInput(
                    "thread-http-1",
                    "http-run-1",
                    Map.of(),
                    List.of(new AgUiRunInput.InputMessage("u1", "user", "hi")),
                    List.of(),
                    List.of(),
                    Map.of());

            List<AgUiEvent> streamed = new CopyOnWriteArrayList<>();
            RunResult result = runner.run(input, AbortSignal.none(), streamed::add);
            assertEquals("Hello HTTP", result.finalText());

            // ONLY the HTTP runId must have been registered and appended to EventStreamLog (zero double-recording!)
            assertEquals(Set.of("http-run-1"), spyLog.registeredRuns);
            assertEquals(Set.of("http-run-1"), spyLog.appendedRuns);
            assertTrue(spyLog.isTerminal("http-run-1"));

            List<EventStreamLog.SequencedEvent> logged = spyLog.readAfter("http-run-1", 0L, 100);
            assertEquals(streamed.size(), logged.size());
            long runStartedCount = logged.stream()
                    .filter(se -> se.event().type() == AgUiEventType.RUN_STARTED)
                    .count();
            long runFinishedCount = logged.stream()
                    .filter(se -> se.event().type() == AgUiEventType.RUN_FINISHED)
                    .count();
            assertEquals(1L, runStartedCount);
            assertEquals(1L, runFinishedCount);
        }
    }

    @Test
    void midTurnCommandInjectDuringHttpRunEmitsContextInjectedWithoutBreakingBracketing() {
        AtomicInteger stepCounter = new AtomicInteger();
        AgentRuntime[] runtimeHolder = new AgentRuntime[1];

        AgentTool slowTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("check_ci", "Check CI", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                // Inject non-destructive context mid-turn while this tool is executing
                runtimeHolder[0].deliverInject(
                        context.sessionId(),
                        context.principal(),
                        new RunControlPlane.Command.Inject(
                                "bg-task-1",
                                context.sessionId(),
                                "Background worker finished with summary: green",
                                "SUBAGENT",
                                Map.of("taskId", "t-1"),
                                false,
                                "subagent",
                                Instant.now()),
                        true);
                return ToolResult.ok("CI build #42 passed");
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            int step = stepCounter.incrementAndGet();
            if (step == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "check_ci", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            boolean sawInjected = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .anyMatch(m -> m.plainText().contains("Background worker finished"));
            String reply = sawInjected ? "Combined CI + worker result" : "Only CI result";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        RecordingEventStreamLog spyLog = new RecordingEventStreamLog();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             AgUiRunner runner = AgUiRunner.builder(runtime)
                     .eventStreamLog(spyLog)
                     .build()) {
            runtimeHolder[0] = runtime;

            AgUiRunInput input = new AgUiRunInput(
                    "thread-midturn-1",
                    "run-midturn-1",
                    Map.of(),
                    List.of(new AgUiRunInput.InputMessage("u1", "user", "Check CI")),
                    List.of(),
                    List.of(),
                    Map.of());

            List<AgUiEvent> emitted = new CopyOnWriteArrayList<>();
            RunResult result = runner.run(input, AbortSignal.none(), emitted::add);
            assertEquals("Combined CI + worker result", result.finalText());

            // Verify openhusky:context_injected was emitted cleanly in the HTTP run stream
            List<AgUiEvent.Custom> contextEvents = emitted.stream()
                    .filter(AgUiEvent.Custom.class::isInstance)
                    .map(AgUiEvent.Custom.class::cast)
                    .filter(c -> "openhusky:context_injected".equals(c.name()))
                    .toList();
            assertEquals(1, contextEvents.size(), "Expected exactly one openhusky:context_injected event");
            @SuppressWarnings("unchecked")
            Map<String, Object> val = (Map<String, Object>) contextEvents.get(0).value();
            assertEquals("SUBAGENT", val.get("source"));
            assertEquals(1, val.get("injectedCount"));
            assertEquals("run-midturn-1", val.get("runId"));

            // No double-recording into EventStreamLog
            assertEquals(Set.of("run-midturn-1"), spyLog.registeredRuns);
            assertEquals(Set.of("run-midturn-1"), spyLog.appendedRuns);
            assertEquals(AgUiEventType.RUN_STARTED, emitted.get(0).type());
            assertEquals(AgUiEventType.RUN_FINISHED, emitted.get(emitted.size() - 1).type());
        }
    }

    @Test
    void closeUnregistersRuntimeEventListenerIdempotently() throws Exception {
        LlmProvider provider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("ok"));
            return new ChatResponse(
                    Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        RecordingEventStreamLog spyLog = new RecordingEventStreamLog();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .eventStreamLog(spyLog)
                    .build();

            // Seed session
            String threadId = "thread-close-1";
            runtime.openSession(threadId, Principal.anonymous()).prompt("seed");
            assertFalse(spyLog.registeredRuns.isEmpty());

            // Close runner (twice to verify idempotency)
            runner.close();
            runner.close();

            spyLog.registeredRuns.clear();
            spyLog.appendedRuns.clear();

            // Subsequent IDLE wakeup MUST NOT record into EventStreamLog
            RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                    UUID.randomUUID().toString(),
                    threadId,
                    "After close wakeup",
                    "SCHEDULE",
                    Map.of(),
                    false,
                    "scheduler",
                    Instant.now());
            WakeupOutcome outcome = runtime.deliverInjectAsync(threadId, Principal.anonymous(), inject, true)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, outcome.status());

            assertTrue(spyLog.registeredRuns.isEmpty(), "Closed runner must not register new wakeup runs");
            assertTrue(spyLog.appendedRuns.isEmpty(), "Closed runner must not append events after close()");
        }
    }

    @Test
    void wakeupRunErrorRecordsRunErrorAndMarksStreamTerminal() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (calls.incrementAndGet() == 1) {
                return new ChatResponse(Message.AssistantMessage.text("seeded"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            throw new IllegalStateException("wakeup provider failure");
        };

        RecordingEventStreamLog spyLog = new RecordingEventStreamLog();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build();
             AgUiRunner runner = AgUiRunner.builder(runtime)
                     .eventStreamLog(spyLog)
                     .build()) {

            String threadId = "thread-wakeup-err";
            runtime.openSession(threadId, Principal.anonymous()).prompt("seed");
            spyLog.registeredRuns.clear();
            spyLog.appendedRuns.clear();

            RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                    "sched:err:1",
                    threadId,
                    "Trigger error",
                    "SCHEDULE",
                    Map.of(),
                    false,
                    "scheduler",
                    Instant.now());
            WakeupOutcome outcome = runtime.deliverInjectAsync(threadId, Principal.anonymous(), inject, true)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, outcome.status());

            assertEquals(1, spyLog.registeredRuns.size());
            String wakeupRunId = spyLog.registeredRuns.iterator().next();
            assertTrue(spyLog.isTerminal(wakeupRunId));

            List<EventStreamLog.SequencedEvent> events = spyLog.readAfter(wakeupRunId, 0L, 100);
            List<AgUiEventType> types = events.stream().map(se -> se.event().type()).toList();
            assertEquals(AgUiEventType.RUN_STARTED, types.get(0));
            assertEquals(AgUiEventType.RUN_ERROR, types.get(types.size() - 1));
        }
    }

    /**
     * Delegating spy around {@link InMemoryEventStreamLog} recording every runId registered or appended.
     */
    private static final class RecordingEventStreamLog implements EventStreamLog {
        private final InMemoryEventStreamLog delegate = new InMemoryEventStreamLog();
        final Set<String> registeredRuns = ConcurrentHashMap.newKeySet();
        final Set<String> appendedRuns = ConcurrentHashMap.newKeySet();

        @Override
        public long append(String runId, AgUiEvent event) {
            appendedRuns.add(runId);
            return delegate.append(runId, event);
        }

        @Override
        public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
            return delegate.readAfter(runId, afterSequenceId, limit);
        }

        @Override
        public void markTerminal(String runId) {
            delegate.markTerminal(runId);
        }

        @Override
        public boolean hasCursor(String runId, long afterSequenceId) {
            return delegate.hasCursor(runId, afterSequenceId);
        }

        @Override
        public boolean isTerminal(String runId) {
            return delegate.isTerminal(runId);
        }

        @Override
        public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
            return delegate.subscribe(runId, listener);
        }

        @Override
        public AutoCloseable onTerminal(String runId, Runnable listener) {
            return delegate.onTerminal(runId, listener);
        }

        @Override
        public void registerRunThread(String runId, String threadId) {
            registeredRuns.add(runId);
            delegate.registerRunThread(runId, threadId);
        }

        @Override
        public Optional<StreamMetadata> streamMetadata(String runId) {
            return delegate.streamMetadata(runId);
        }

        @Override
        public Optional<String> threadIdForRun(String runId) {
            return delegate.threadIdForRun(runId);
        }

        @Override
        public Optional<String> activeRunIdForThread(String threadId) {
            return delegate.activeRunIdForThread(threadId);
        }
    }
}
