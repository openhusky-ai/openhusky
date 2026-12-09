package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.StructuredRunResult;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.runtime.WakeupRunOptionsResolver;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CommandInjectAndWakeupTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void nonDestructiveMidTurnInjectExecutesAllToolsWithoutSkipping() {
        AtomicInteger stepCount = new AtomicInteger();
        List<String> executedTools = Collections.synchronizedList(new ArrayList<>());
        List<Message> step2Messages = new ArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int step = stepCount.incrementAndGet();
            if (step == 1) {
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c1", "tool_one", "{}"),
                                new ContentBlock.ToolCallBlock("c2", "tool_two", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            step2Messages.addAll(req.messages());
            var msg = Message.AssistantMessage.text("Merged both tools and injected report");
            return new ChatResponse(msg, StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();
        AgentTool toolOne = simpleTool("tool_one", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            executedTools.add("tool_one");
            // Non-destructive inject arrives while tool_one is executing
            sessionRef.get().inject("<subagent-result>Worker finished</subagent-result>",
                    "SUBAGENT", Map.of("taskId", "t-1"), false, true);
            return ToolResult.ok("res-one");
        });
        AgentTool toolTwo = simpleTool("tool_two", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            executedTools.add("tool_two");
            return ToolResult.ok("res-two");
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(toolOne, toolTwo)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-midturn-inject", Principal.of("u1"));
            sessionRef.set(session);

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = session.prompt("Run tools", events::add);

            assertEquals("Merged both tools and injected report", result.finalText());
            assertEquals(List.of("tool_one", "tool_two"), executedTools,
                    "Command.Inject MUST NOT skip remaining tools in the current batch");
            assertTrue(events.stream().noneMatch(AgentEvent.SteeringApplied.class::isInstance),
                    "SteeringApplied must not be emitted for Command.Inject");
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ContextInjected ci
                            && "SUBAGENT".equals(ci.source())
                            && ci.injectedCount() == 1
                            && ci.textPreview().contains("Worker finished")),
                    "ContextInjected event must be emitted after tool batch commit");
            // Verify ToolMessage with both tool results came BEFORE injected UserMessage
            int toolMsgIdx = -1;
            int injectMsgIdx = -1;
            for (int i = 0; i < step2Messages.size(); i++) {
                Message m = step2Messages.get(i);
                if (m instanceof Message.ToolMessage tm && tm.toolResults().size() == 2) {
                    toolMsgIdx = i;
                } else if (m instanceof Message.UserMessage um
                        && Boolean.TRUE.equals(um.metadata().get("openhusky.injected"))) {
                    injectMsgIdx = i;
                }
            }
            assertTrue(toolMsgIdx >= 0 && injectMsgIdx > toolMsgIdx,
                    "Injected UserMessage must be appended right after committed ToolMessage");
        }
    }

    @Test
    void lateInjectDuringNoToolCallsContinuesInSameTurn() {
        AtomicInteger stepCount = new AtomicInteger();
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int step = stepCount.incrementAndGet();
            if (step == 1) {
                // Inject arrives during LLM generation of a no-tool response
                sessionRef.get().inject("Late notification arrived", "SUBAGENT", Map.of(), false, false);
                return new ChatResponse(Message.AssistantMessage.text("Draft answer"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
            }
            boolean sawLate = req.messages().stream()
                    .anyMatch(m -> m instanceof Message.UserMessage um && um.plainText().contains("Late notification"));
            assertTrue(sawLate, "Step 2 must observe late injected message");
            return new ChatResponse(Message.AssistantMessage.text("Updated with late notification"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .build()) {
            AgentSession session = runtime.openSession("s-late-inject", Principal.of("u1"));
            sessionRef.set(session);

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = session.prompt("Answer me", events::add);

            assertEquals("Updated with late notification", result.finalText());
            assertEquals(1, result.turnsExecuted(), "Late inject should continue in the same turn");
            assertEquals(2, result.stepsExecuted());
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ContextInjected ci
                    && "SUBAGENT".equals(ci.source())));
        }
    }

    @Test
    void idleWakeupUsesWakeupRunOptionsResolverForByokRehydration() throws Exception {
        CountDownLatch wokenLatch = new CountDownLatch(1);
        AtomicReference<WakeupRunOptionsResolver.WakeupContext> capturedWakeupCtx = new AtomicReference<>();
        AtomicReference<String> receivedPrompt = new AtomicReference<>();

        LlmProvider byokProvider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            receivedPrompt.set(last.plainText());
            return new ChatResponse(Message.AssistantMessage.text("Woken with BYOK key"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        List<AgentEvent> runtimeEvents = new CopyOnWriteArrayList<>();
        // Deliberately NO default llmClient or model on AgentRuntime (pure BYOK mode!)
        try (AgentRuntime runtime = AgentRuntime.builder()
                .wakeupRunOptionsResolver(ctx -> {
                    capturedWakeupCtx.set(ctx);
                    return RunOptions.builder()
                            .llmClient(LlmClient.of(byokProvider))
                            .model(TEST_MODEL)
                            .build();
                })
                .eventListener((ctx, ev) -> {
                    runtimeEvents.add(ev);
                    if (ev instanceof AgentEvent.RunFinished) {
                        wokenLatch.countDown();
                    }
                })
                .build()) {

            Principal principal = new Principal("user-byok", "tenant-acme", Map.of());
            runtime.sessionStore().create(SessionHeader.builder("s-idle-byok")
                    .tenantId(principal.tenantId())
                    .principalId(principal.id())
                    .build());
            boolean woke = runtime.deliverInject(
                    "s-idle-byok",
                    principal,
                    new RunControlPlane.Command.Inject(
                            "cmd-1",
                            "s-idle-byok",
                            "<scheduled-wakeup>Check cluster health</scheduled-wakeup>",
                            "SCHEDULE",
                            Map.of("scheduleId", "sched-42"),
                            false,
                            principal.id(),
                            Instant.now()
                    ),
                    true
            );

            assertTrue(woke, "Idle session should schedule wakeup task");
            assertTrue(wokenLatch.await(5, TimeUnit.SECONDS), "Wakeup run must complete");
            assertNotNull(capturedWakeupCtx.get());
            assertEquals("s-idle-byok", capturedWakeupCtx.get().sessionId());
            assertEquals("tenant-acme", capturedWakeupCtx.get().principal().tenantId());
            assertEquals("SCHEDULE", capturedWakeupCtx.get().source());
            assertEquals("sched-42", capturedWakeupCtx.get().metadata().get("scheduleId"));
            assertTrue(receivedPrompt.get().contains("Check cluster health"));
            assertTrue(runtimeEvents.stream().anyMatch(e -> e instanceof AgentEvent.ContextInjected ci
                    && "SCHEDULE".equals(ci.source())));
        }
    }

    @Test
    void hitlSuspendedSessionIsNotWokenAndDrainsInjectAfterResumeApproval() {
        AtomicInteger llmCalls = new AtomicInteger();
        List<Message> postApprovalMessages = new ArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-del", "dangerous_op", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            postApprovalMessages.addAll(req.messages());
            return new ChatResponse(Message.AssistantMessage.text("Done after approval + inject"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AgentTool dangerous = simpleTool("dangerous_op", ToolExecutionMode.SEQUENTIAL, false,
                (ctx, args) -> ToolResult.ok("op-executed"));
        InMemorySessionStore sessionStore = new InMemorySessionStore();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(dangerous)
                .sessionStore(sessionStore)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("dangerous_op").build())
                .build()) {

            Principal principal = Principal.of("u-hitl");
            AgentSession session = runtime.openSession("s-hitl", principal);
            RunResult suspended = session.prompt("Run dangerous op");

            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            assertTrue(suspended.pendingApproval().isPresent());
            String approvalId = suspended.pendingApproval().get().approvalId();

            // Inject arrives while session is suspended waiting for HITL approval
            boolean woke = runtime.deliverInject(
                    "s-hitl",
                    principal,
                    new RunControlPlane.Command.Inject(
                            "cmd-sub", "s-hitl", "Background worker completed", "SUBAGENT",
                            Map.of("taskId", "bg-9"), false, principal.id(), Instant.now()),
                    true
            );

            assertFalse(woke, "CRITICAL HITL GUARD: deliverInject MUST NOT wake a suspended session");
            assertEquals(1, llmCalls.get(), "No extra LLM call may occur while suspended");
            Optional<SessionHead> head = sessionStore.loadHead("s-hitl");
            assertTrue(head.isPresent() && head.get().snapshot().activePendingApproval().isPresent(),
                    "Pending approval MUST remain intact and not superseded");

            // Now user approves the pending tool -> resumeApproval commits tool batch and drains queued inject!
            List<AgentEvent> resumeEvents = new CopyOnWriteArrayList<>();
            RunResult resumed = session.resumeApproval(approvalId, ApprovalDecision.approveOnce(), resumeEvents::add);

            assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
            assertEquals("Done after approval + inject", resumed.finalText());
            assertTrue(resumeEvents.stream().anyMatch(e -> e instanceof AgentEvent.ContextInjected ci
                            && "SUBAGENT".equals(ci.source())),
                    "Queued inject must be drained after resumeApproval commits the tool batch");
            assertTrue(postApprovalMessages.stream().anyMatch(m ->
                    m instanceof Message.UserMessage um && um.plainText().contains("Background worker completed")));
        }
    }

    @Test
    void endsTurnOnSuccessClosesTurnBeforeDrainingInjectAsNextTurn() {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-end", "finish_turn", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            boolean sawInject = req.messages().stream()
                    .anyMatch(m -> m instanceof Message.UserMessage um && um.plainText().contains("Next turn inject"));
            assertTrue(sawInject, "Turn 2 must receive queued inject");
            return new ChatResponse(Message.AssistantMessage.text("Handled in turn 2"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AgentTool finishTool = simpleTool("finish_turn", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
            sessionRef.get().inject("Next turn inject", "SUBAGENT", Map.of(), false, false);
            return ToolResult.ok("finished-turn-1");
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(finishTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-ends-turn", Principal.of("u1"));
            sessionRef.set(session);

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = session.prompt("Start turn 1", events::add);

            assertEquals(2, result.turnsExecuted(), "endsTurnOnSuccess must finish turn 1 and run inject as turn 2");
            assertEquals("Handled in turn 2", result.finalText());
            int turn1FinishedIdx = -1;
            int turn2StartedIdx = -1;
            for (int i = 0; i < events.size(); i++) {
                AgentEvent e = events.get(i);
                if (e instanceof AgentEvent.TurnFinished tf && tf.turnIndex() == 1) {
                    turn1FinishedIdx = i;
                } else if (e instanceof AgentEvent.TurnStarted ts && ts.turnIndex() == 2) {
                    turn2StartedIdx = i;
                }
            }
            assertTrue(turn1FinishedIdx >= 0 && turn2StartedIdx > turn1FinishedIdx,
                    "Turn 1 must close cleanly before Turn 2 starts with the queued inject");
        }
    }

    public record StructuredAnswer(String answer) {}

    @Test
    void structuredOutputDefersInjectUntilAfterDecoding() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // Inject arrives during structured output generation
                sessionRef.get().inject("Deferred async report", "SUBAGENT", Map.of(), false, false);
                return new ChatResponse(Message.AssistantMessage.text("{\"answer\":\"42\"}"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Consumed deferred report"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .controlPlane(cp)
                .build()) {
            AgentSession session = runtime.openSession("s-structured", Principal.of("u1"));
            sessionRef.set(session);

            StructuredRunResult<StructuredAnswer> res = session.promptStructured("Compute", StructuredAnswer.class);
            assertEquals("42", res.value().answer());
            assertEquals(1, calls.get(), "Structured output must NOT drain inject mid-run");

            // The deferred inject must still be waiting in the control plane
            List<RunControlPlane.Command.Inject> remaining = cp.drainInject("s-structured");
            assertEquals(1, remaining.size());
            assertEquals("Deferred async report", remaining.get(0).text());
        }
    }

    @Test
    void abortDiscardsAbortableInjectsButPreservesDurableSubagentInjects() throws Exception {
        CountDownLatch inTool = new CountDownLatch(1);
        CountDownLatch allowExit = new CountDownLatch(1);
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();

        LlmProvider provider = (req, sig, onEvent) -> {
            var msg = new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("tc-slow", "slow_tool", "{}")),
                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
            return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AgentTool slowTool = simpleTool("slow_tool", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            inTool.countDown();
            try {
                allowExit.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ctx.abortSignal().throwIfAborted();
            return ToolResult.ok("done");
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tools(slowTool)
                .controlPlane(cp)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            AgentSession session = runtime.openSession("s-abort-inject", Principal.of("u1"));
            AtomicReference<RunResult> runResultRef = new AtomicReference<>();
            CountDownLatch runDone = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try {
                    runResultRef.set(session.prompt("Do slow work"));
                } finally {
                    runDone.countDown();
                }
            });
            t.start();

            assertTrue(inTool.await(5, TimeUnit.SECONDS));
            // Publish one abortable inject and one durable SUBAGENT inject while running
            cp.publish(new RunControlPlane.Command.Inject(
                    "inj-ephemeral", "s-abort-inject", "Ephemeral ping", "EXTERNAL",
                    Map.of(), true, "u1", Instant.now()));
            cp.publish(new RunControlPlane.Command.Inject(
                    "inj-durable", "s-abort-inject", "Durable subagent report", "SUBAGENT",
                    Map.of("taskId", "t-dur"), false, "u1", Instant.now()));

            session.abort("User cancelled");
            allowExit.countDown();

            assertTrue(runDone.await(5, TimeUnit.SECONDS));
            assertEquals(RunTerminationReason.ABORTED, runResultRef.get().terminationReason());

            List<RunControlPlane.Command.Inject> surviving = cp.drainInject("s-abort-inject");
            assertEquals(1, surviving.size(), "Only durable (discardOnAbort=false) inject must survive abort");
            assertEquals("inj-durable", surviving.get(0).commandId());
            assertEquals("Durable subagent report", surviving.get(0).text());
        }
    }

    @Test
    void tailHandoffPreventsInjectEvaporationWhenPublishedAtEndOfRun() throws Exception {
        CountDownLatch injectProcessed = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = callCount.incrementAndGet();
            boolean sawInject = req.messages().stream()
                    .anyMatch(m -> m instanceof Message.UserMessage um && um.plainText().contains("Tail inject payload"));
            if (sawInject) {
                injectProcessed.countDown();
                return new ChatResponse(Message.AssistantMessage.text("Processed tail inject"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("First response #" + n),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .eventListener((ctx, ev) -> {
                    // Publish inject right as TurnFinished fires (right before final poll / lease release)
                    if (ev instanceof AgentEvent.TurnFinished tf && tf.turnIndex() == 1 && callCount.get() == 1) {
                        runtimeRef.get().deliverInject(
                                ctx.sessionId(),
                                ctx.principal(),
                                new RunControlPlane.Command.Inject(
                                        "inj-tail", ctx.sessionId(), "Tail inject payload", "SUBAGENT",
                                        Map.of(), false, ctx.principal().id(), Instant.now()),
                                true
                        );
                    }
                })
                .build()) {
            runtimeRef.set(runtime);
            AgentSession session = runtime.openSession("s-tail-race", Principal.of("u1"));
            session.prompt("Initial prompt");

            assertTrue(injectProcessed.await(5, TimeUnit.SECONDS),
                    "Inject published right at turn end must NEVER evaporate");
        }
    }

    @Test
    void inMemoryControlPlanePublishIsIdempotentOnCommandId() {
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        AtomicInteger nudges = new AtomicInteger();
        AutoCloseable sub = cp.subscribeNudge("s-idem", nudges::incrementAndGet);
        try {
            RunControlPlane.Command.Inject cmd1 = new RunControlPlane.Command.Inject(
                    "sched:s1:1", "s-idem", "First wakeup", "SCHEDULE",
                    Map.of(), false, "u1", Instant.now());
            RunControlPlane.Command.Inject cmdDup = new RunControlPlane.Command.Inject(
                    "sched:s1:1", "s-idem", "Duplicate wakeup", "SCHEDULE",
                    Map.of(), false, "u1", Instant.now());

            assertTrue(cp.publishIdempotent(cmd1));
            assertFalse(cp.publishIdempotent(cmdDup), "Duplicate commandId must return false");
            cp.publish(cmdDup); // void overload must also be a silent no-op

            assertEquals(1, nudges.get(), "Duplicate commandId must NOT fire duplicate nudges");
            List<RunControlPlane.Command.Inject> drained = cp.drainInject("s-idem");
            assertEquals(1, drained.size(), "Duplicate commandId must NOT enqueue duplicate command");
            assertEquals("First wakeup", drained.get(0).text());
        } finally {
            try { sub.close(); } catch (Exception ignored) {}
        }
    }

    @Test
    void deliverInjectAsyncPreventsDeletedSessionZombieResurrectionAndDeduplicatesListeners() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        AtomicInteger injectListenerCalls = new AtomicInteger();
        AtomicInteger llmCalls = new AtomicInteger();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> {
                    llmCalls.incrementAndGet();
                    return new ChatResponse(Message.AssistantMessage.text("ok"),
                            StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
                })
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .build()) {

            runtime.addInjectListener(inj -> injectListenerCalls.incrementAndGet());
            Principal p = Principal.of("u1");

            // 1. Deleted / non-existent session -> SKIPPED_SESSION_DELETED, never resurrects session!
            WakeupOutcome deletedOutcome = runtime.deliverInjectAsync(
                    "s-deleted",
                    p,
                    new RunControlPlane.Command.Inject(
                            "cmd-del-1", "s-deleted", "Wake ghost", "SCHEDULE",
                            Map.of(), false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);

            assertEquals(WakeupOutcome.Status.SKIPPED_SESSION_DELETED, deletedOutcome.status());
            assertTrue(deletedOutcome.permanentlyFailed());
            assertTrue(sessionStore.getHeader("s-deleted").isEmpty(),
                    "Deleted session MUST NEVER be resurrected as a zombie session");
            assertEquals(0, llmCalls.get());
            assertEquals(0, injectListenerCalls.get());

            // 2. Existing session + duplicate commandId -> DUPLICATE_IGNORED, inject listener only fires once!
            sessionStore.create(SessionHeader.builder("s-dup").tenantId(p.tenantId()).principalId(p.id()).build());
            RunControlPlane.Command.Inject inj = new RunControlPlane.Command.Inject(
                    "cmd-dup-1", "s-dup", "Quiet ping", "SCHEDULE",
                    Map.of(), false, p.id(), Instant.now());
            WakeupOutcome first = runtime.deliverInjectAsync("s-dup", p, inj, false).get(5, TimeUnit.SECONDS);
            WakeupOutcome second = runtime.deliverInjectAsync("s-dup", p, inj, false).get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.DELIVERED_TO_ACTIVE, first.status());
            assertEquals(WakeupOutcome.Status.DUPLICATE_IGNORED, second.status());
            assertEquals(1, injectListenerCalls.get(), "Duplicate commandId must NOT fire inject listeners");
        }
    }

    @Test
    void deliverInjectAsyncClassifiesPermanentVsTransientFailuresAndDetectsNoActionSentinel() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        Principal p = Principal.of("u-cls");
        sessionStore.create(SessionHeader.builder("s-perm").tenantId(p.tenantId()).principalId(p.id()).build());
        sessionStore.create(SessionHeader.builder("s-trans").tenantId(p.tenantId()).principalId(p.id()).build());
        sessionStore.create(SessionHeader.builder("s-quiet").tenantId(p.tenantId()).principalId(p.id()).build());

        // 1. Auth 401 -> FAILED_PERMANENT
        try (AgentRuntime permRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> {
                    throw new AuthException("Invalid API key", "openai", 401, "unauthorized", null);
                })
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .build()) {
            WakeupOutcome outcome = permRuntime.deliverInjectAsync(
                    "s-perm", p,
                    new RunControlPlane.Command.Inject("cmd-auth", "s-perm", "Ping", "SCHEDULE",
                            Map.of(), false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.FAILED_PERMANENT, outcome.status());
            assertTrue(outcome.permanentlyFailed());
        }

        // 2. Transient 503 -> FAILED_TRANSIENT
        try (AgentRuntime transRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> {
                    throw new TransientLlmException("Upstream 503", "openai", 503, "busy", null);
                })
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .build()) {
            WakeupOutcome outcome = transRuntime.deliverInjectAsync(
                    "s-trans", p,
                    new RunControlPlane.Command.Inject("cmd-503", "s-trans", "Ping", "SCHEDULE",
                            Map.of(), false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, outcome.status());
            assertFalse(outcome.permanentlyFailed());
        }

        // 3. quietOnNoAction sentinel detection (HEARTBEAT_OK vs actionable response)
        AtomicInteger callIdx = new AtomicInteger();
        try (AgentRuntime quietRuntime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> {
                    String reply = callIdx.incrementAndGet() == 1
                            ? "All systems healthy. HEARTBEAT_OK"
                            : "Alert: disk usage at 95%!";
                    return new ChatResponse(Message.AssistantMessage.text(reply),
                            StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
                })
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .build()) {
            WakeupOutcome suppressed = quietRuntime.deliverInjectAsync(
                    "s-quiet", p,
                    new RunControlPlane.Command.Inject("cmd-q1", "s-quiet", "Health check", "SCHEDULE",
                            Map.of("quietOnNoAction", true), false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, suppressed.status());
            assertTrue(suppressed.suppressedNoAction(), "HEARTBEAT_OK sentinel must mark suppressedNoAction=true");

            WakeupOutcome actionable = quietRuntime.deliverInjectAsync(
                    "s-quiet", p,
                    new RunControlPlane.Command.Inject("cmd-q2", "s-quiet", "Health check 2", "SCHEDULE",
                            Map.of("quietOnNoAction", true), false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, actionable.status());
            assertFalse(actionable.suppressedNoAction(), "Actionable response must keep suppressedNoAction=false");
        }
    }

    @Test
    void shuttingDownRuntimeFailsFastWithoutPublishingOrphanedInjectCommand() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        Principal p = Principal.of("u-shut");
        sessionStore.create(SessionHeader.builder("s-shut").tenantId(p.tenantId()).principalId(p.id()).build());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                        StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()))
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .controlPlane(cp)
                .build()) {
            runtime.shutdownGracefully(java.time.Duration.ofSeconds(1));
            assertTrue(runtime.isShuttingDown());

            WakeupOutcome outcome = runtime.deliverInjectAsync(
                    "s-shut",
                    p,
                    new RunControlPlane.Command.Inject(
                            "sched:sc1:1:a0", "s-shut", "Wakeup", "SCHEDULE",
                            Map.of("scheduleId", "sc1", "fireCount", 1),
                            false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);

            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, outcome.status());
            assertTrue(cp.drainInject("s-shut").isEmpty(),
                    "Shutting down pod must NOT publish an orphaned unclaimed inject command");
            assertTrue(cp.publishIdempotent(new RunControlPlane.Command.Inject(
                    "sched:sc1:1:a0", "s-shut", "Wakeup", "SCHEDULE",
                    Map.of("scheduleId", "sc1", "fireCount", 1),
                    false, p.id(), Instant.now())),
                    "CommandId must remain free for a healthy pod to publish");
        }
    }

    @Test
    void orphanedScheduleAttemptIsCoalescedWithRetryAttemptWithoutDoublePromptOrDroppingSubagentInjects() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        Principal p = Principal.of("u-coal");
        sessionStore.create(SessionHeader.builder("s-coal").tenantId(p.tenantId()).principalId(p.id()).build());

        AtomicReference<String> receivedPrompt = new AtomicReference<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> {
                    Message last = req.messages().get(req.messages().size() - 1);
                    receivedPrompt.set(last.plainText());
                    return new ChatResponse(Message.AssistantMessage.text("done"),
                            StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
                })
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .controlPlane(cp)
                .build()) {

            // Simulate orphaned attempt :a0 and an unrelated SUBAGENT inject already queued before retry :a1
            cp.publishIdempotent(new RunControlPlane.Command.Inject(
                    "sched:sc-dup:1:a0", "s-coal", "<scheduled-wakeup>attempt-0</scheduled-wakeup>",
                    "SCHEDULE", Map.of("scheduleId", "sc-dup", "fireCount", 1),
                    false, p.id(), Instant.now()));
            cp.publishIdempotent(new RunControlPlane.Command.Inject(
                    "subagent:t-1", "s-coal", "<subagent-result>worker-ok</subagent-result>",
                    "SUBAGENT", Map.of("taskId", "t-1"),
                    false, p.id(), Instant.now()));

            WakeupOutcome outcome = runtime.deliverInjectAsync(
                    "s-coal",
                    p,
                    new RunControlPlane.Command.Inject(
                            "sched:sc-dup:1:a1", "s-coal", "<scheduled-wakeup>attempt-1</scheduled-wakeup>",
                            "SCHEDULE", Map.of("scheduleId", "sc-dup", "fireCount", 1),
                            false, p.id(), Instant.now()),
                    true
            ).get(5, TimeUnit.SECONDS);

            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, outcome.status());
            String prompt = receivedPrompt.get();
            assertNotNull(prompt);
            assertFalse(prompt.contains("attempt-0"), "Stale attempt :a0 must be deduplicated");
            assertTrue(prompt.contains("attempt-1"), "Latest retry attempt :a1 must be delivered");
            assertTrue(prompt.contains("worker-ok"), "Unrelated SUBAGENT inject must be preserved");
        }
    }

    private static AgentTool simpleTool(String name,
                                        ToolExecutionMode mode,
                                        boolean endsTurnOnSuccess,
                                        ToolFn fn) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        ToolSpec spec = new ToolSpec(name, name, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return mode;
            }

            @Override
            public boolean endsTurnOnSuccess() {
                return endsTurnOnSuccess;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    @FunctionalInterface
    private interface ToolFn {
        ToolResult apply(ToolContext ctx, Map<String, Object> args);
    }
}
