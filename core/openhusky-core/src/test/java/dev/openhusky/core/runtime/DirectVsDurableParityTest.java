package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.*;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane.Command.Inject;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.tool.*;
import dev.openhusky.session.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static dev.openhusky.core.runtime.RunTerminationReason.*;
import static org.junit.jupiter.api.Assertions.*;

class DirectVsDurableParityTest {
    private static final ModelSpec MODEL = ModelSpec.custom("model", 128_000, 4096);
    private static final Principal OWNER = Principal.of("alice", "tenant");
    private static final Principal OTHER = Principal.of("bob", "tenant");
    private static final TokenUsage USAGE = new TokenUsage(7, 3, 0, 0);
    private static final String SESSION = "parity";

    private record Input(String model, String prompt, List<String> tools, List<Message> messages) {}
    private record Observation(List<Input> requests, List<String> invocations, List<Message> history,
                               Map<String, Map<String, Object>> state, String profile, List<String> events,
                               String text, RunTerminationReason reason, int steps, long tokens) {}

    private static void both(Consumer<Fixture> scenario) {
        Fixture direct = new Fixture(false);
        scenario.accept(direct);
        Fixture durable = new Fixture(true);
        scenario.accept(durable);
        assertNotNull(direct.result);
        assertEquals(direct.result, durable.result);
    }

    private static List<Message> visible(List<Message> messages) {
        List<Message> result = new ArrayList<>();
        List<ContentBlock.ToolCallBlock> pending = List.of();
        for (Message message : messages) {
            if (message instanceof Message.ToolMessage tools) {
                assertFalse(pending.isEmpty());
                assertEquals(pending.stream().map(ContentBlock.ToolCallBlock::id).toList(),
                        tools.toolResults().stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
                assertEquals(pending.stream().map(ContentBlock.ToolCallBlock::name).toList(),
                        tools.toolResults().stream().map(ContentBlock.ToolResultBlock::toolName).toList());
                pending = List.of();
                result.add(new Message.ToolMessage(tools.content(), Map.of()));
                continue;
            }
            assertTrue(pending.isEmpty(), "Missing tool results");
            if (message instanceof Message.AssistantMessage assistant) {
                pending = assistant.toolCalls();
                result.add(new Message.AssistantMessage(assistant.content(), assistant.stopReason(), assistant.usage(), Map.of()));
            } else if (message instanceof Message.UserMessage user) {
                result.add(new Message.UserMessage(user.content(), Map.of()));
            } else {
                result.add(message);
            }
        }
        assertTrue(pending.isEmpty());
        return result;
    }

    private static final class Fixture {
        final boolean durable;
        final InMemoryRunControlPlane commands = new InMemoryRunControlPlane();
        final InMemorySessionStore store = new InMemorySessionStore();
        final AgentRuntime.Builder builder = AgentRuntime.builder().model(MODEL).sessionStore(store)
                .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED)
                .permissionPolicy(PermissionPolicy.allowAll()).approvalMode(ApprovalMode.SUSPEND);
        final List<Input> inputs = new ArrayList<>();
        final List<AgentEvent> events = new CopyOnWriteArrayList<>();
        final List<ToolContext> contexts = new CopyOnWriteArrayList<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        List<ApprovalDecision> decisions = List.of();
        Clock clock = Clock.systemUTC();
        AgentSession session;
        DurableTurnRuntime worker;
        TurnRecord turn;
        Observation result;

        Fixture(boolean durable) {
            this.durable = durable;
        }

        void steer() {
            if (durable) worker.steerTurn(OWNER, turn.turnId(), "redirect");
            else session.steer("redirect");
        }

        void inject() {
            if (durable) worker.injectTurn(OWNER, turn.turnId(), "extra", "EXTERNAL", Map.of(), false);
            else session.inject("extra");
        }

        void tool(String name, boolean parallel, boolean ends,
                  BiFunction<ToolContext, Map<String, Object>, ToolResult> action) {
            builder.tool(new AgentTool() {
                @Override public ToolSpec spec() {
                    return new ToolSpec(name, name, ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
                }
                @Override public ToolExecutionMode executionMode() {
                    return parallel ? ToolExecutionMode.PARALLEL_SAFE : ToolExecutionMode.SEQUENTIAL;
                }
                @Override public boolean readOnly() { return parallel; }
                @Override public boolean endsTurnOnSuccess() { return ends; }
                @Override public ToolResult execute(ToolContext context, Map<String, Object> args) {
                    contexts.add(context);
                    calls.add(context.toolCallId() + "/" + name + args);
                    return action.apply(context, args);
                }
            });
        }

        void tool(String name) {
            tool(name, false, false, (ctx, args) -> ToolResult.ok(name));
        }

        void configureDurableStores() {
            var leases = new InMemorySessionLeaseManager(clock);
            var approvals = new InMemoryApprovalStore(clock);
            var turns = new InMemoryTurnStore(leases, store, approvals, clock);
            builder.leaseManager(leases).controlPlane(commands)
                    .turnStore(turns).approvalStore(approvals)
                    .toolExecutionJournal(new InMemoryToolExecutionJournal(turns, store, clock));
        }

        void run(ChatResponse... replies) {
            run((req, signal, stream) -> replies[inputs.size() - 1]);
        }

        void run(LlmProvider script) {
            builder.provider((req, signal, stream) -> {
                inputs.add(new Input(req.model().id(), req.systemPrompt(), req.tools().stream().map(ToolSpec::name).toList(),
                        visible(req.messages())));
                return script.stream(req, signal, stream);
            });
            if (durable) configureDurableStores();
            try (AgentRuntime runtime = builder.build()) {
                if (durable) {
                    try (var durableRuntime = DurableTurnRuntime.builder(runtime).clock(clock)
                            .autoStart(false).eventListener(events::add).build()) {
                        worker = durableRuntime;
                        turn = worker.submit(OWNER, TurnSubmission.text(SESSION, "start"));
                        String incarnation = turn.executionIncarnation();
                        assertThrows(SessionAccessDeniedException.class, () -> worker.getTurn(OTHER, turn.turnId()));
                        for (int i = 0; i <= decisions.size(); i++) {
                            assertTrue(worker.processNextTurnOnce());
                            turn = worker.getTurn(OWNER, turn.turnId()).orElseThrow();
                            assertEquals(incarnation, turn.executionIncarnation());
                            if (i == decisions.size()) break;
                            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, turn.status());
                            assertEquals(ContinuationPhase.APPROVAL_PENDING, turn.checkpoint().phase());
                            assertEquals(1, inputs.size());
                            assertTrue(messages().stream().noneMatch(Message.ToolMessage.class::isInstance));
                            worker.resumeApproval(OWNER, turn.turnId(), turn.checkpoint().activeApprovalId(), decisions.get(i));
                        }
                        assertEquals(TurnStatus.COMPLETED, turn.status(), turn.errorMessage());
                        assertEquals(ContinuationPhase.TERMINAL, turn.checkpoint().phase());
                        for (Message message : messages()) {
                            assertEquals(turn.turnId(), message.metadata().get("openhusky.durable.turnId"));
                            assertEquals(incarnation, message.metadata().get("openhusky.durable.executionIncarnation"));
                            assertNotNull(message.metadata().get("openhusky.durable.kind"));
                        }
                        finish(Objects.toString(turn.finalOutputText(), ""), turn.terminationReason(),
                                turn.checkpoint().totalSteps(), turn.checkpoint().totalTokens());
                    }
                    return;
                }
                session = runtime.openSession(SESSION, OWNER);
                RunResult run = session.prompt("start", events::add);
                assertThrows(SessionAccessDeniedException.class, () -> runtime.openSession(SESSION, OTHER).history());
                int steps = run.stepsExecuted();
                long tokens = run.totalUsage().totalTokens();
                for (ApprovalDecision decision : decisions) {
                    assertEquals(SUSPENDED_WAITING_APPROVAL, run.terminationReason());
                    assertEquals(1, inputs.size());
                    assertTrue(messages().stream().noneMatch(Message.ToolMessage.class::isInstance));
                    String previous = run.runId();
                    run = session.resumeApproval(run.pendingApproval().orElseThrow().approvalId(), decision, events::add);
                    assertNotEquals(previous, run.runId());
                    steps += run.stepsExecuted();
                    tokens += run.totalUsage().totalTokens();
                }
                finish(run.finalText(), run.terminationReason(), steps, tokens);
            }
        }

        List<Message> messages() {
            return store.getActiveBranch(SESSION).stream().filter(SessionEntry.MessageEntry.class::isInstance)
                    .map(SessionEntry.MessageEntry.class::cast).map(SessionEntry.MessageEntry::message).toList();
        }

        void finish(String text, RunTerminationReason reason, int steps, long tokens) {
            for (var ctx : contexts) {
                assertEquals(OWNER, ctx.principal());
                assertEquals(ToolInvocationId.computeIdempotencyKey(SESSION, ctx.runId(),
                        ctx.assistantMessageEntryId(), ctx.toolCallId()), ctx.idempotencyKey());
                if (durable) assertEquals(turn.turnId(), ctx.runId());
            }
            assertEquals(contexts.size(), contexts.stream().map(ToolContext::idempotencyKey).distinct().count());
            var projection = SessionProjector.project(store.getActiveBranch(SESSION));
            List<String> order = new ArrayList<>();
            for (var event : events) {
                if (event instanceof AgentEvent.StepStarted) order.add("start");
                if (event instanceof AgentEvent.StepFinished) order.add("finish");
                if (event instanceof AgentEvent.GuardrailTriggered g) order.add(g.action().name());
                if (event instanceof AgentEvent.SteeringApplied s) order.add("steer " + s.skippedToolsCount());
                if (event instanceof AgentEvent.ContextInjected) order.add("inject");
            }
            result = new Observation(inputs, calls.stream().sorted().toList(), visible(messages()), projection.state(),
                    projection.activeProfile() == null ? null : projection.activeProfile().profileId(),
                    order, text, reason, steps, tokens);
        }

        void expect(int requests, RunTerminationReason reason, String text) {
            assertEquals(requests, inputs.size());
            assertEquals(reason, result.reason());
            assertEquals(text, result.text());
        }

        List<ContentBlock.ToolResultBlock> results() {
            return result.history().stream().filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast).flatMap(tm -> tm.toolResults().stream()).toList();
        }
    }

    private static ChatResponse answer(String text) {
        return response(StopReason.END_TURN, new ContentBlock.TextBlock(text));
    }

    private static ChatResponse response(StopReason stop, ContentBlock... blocks) {
        return new ChatResponse(new Message.AssistantMessage(List.of(blocks), stop, USAGE, Map.of()), stop, USAGE, MODEL.id());
    }

    private static ChatResponse batch(ContentBlock... blocks) {
        return response(StopReason.TOOL_USE, blocks);
    }

    private static ContentBlock.ToolCallBlock call(String id, String name) {
        return new ContentBlock.ToolCallBlock(id, name, "{}");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void agentIdIsOnlyWrittenOnSessionCreation(boolean legacy) {
        both(f -> {
            if (legacy) {
                f.store.create(SessionHeader.builder(SESSION).tenantId(OWNER.tenantId()).principalId(OWNER.id()).build());
            }
            f.builder.agentId("support").instanceId("worker");
            f.run(answer("ok"));
            f.expect(1, COMPLETED, "ok");
            assertEquals(legacy ? null : "support", f.store.getHeader(SESSION).orElseThrow().agentId());
        });
    }

    @ParameterizedTest
    @EnumSource(value = StopReason.class, names = {"END_TURN", "MAX_TOKENS"})
    void plainTextAndModelTruncation(StopReason stop) {
        both(f -> {
            f.run(response(stop, new ContentBlock.TextBlock("answer")));
            f.expect(1, stop == StopReason.END_TURN ? COMPLETED : MODEL_MAX_TOKENS, "answer");
            assertEquals(1, f.result.steps());
            assertEquals(10, f.result.tokens());
            assertEquals(List.of("start", "finish"), f.result.events());
            assertEquals(List.of("start", "answer"), f.messages().stream().map(Message::plainText).toList());
        });
    }

    @Test
    void doomLoopStopsBeforeAnotherProviderCall() {
        both(f -> {
            f.tool("repeat");
            f.builder.stepInterceptor(DoomLoopGuardInterceptor.builder().nudgeThreshold(2).breakThreshold(3).build());
            var repeated = batch(call("r", "repeat"));
            f.run(repeated, repeated, repeated);
            f.expect(3, NO_PROGRESS, "Execution halted: tool 'repeat' was invoked identically 3 consecutive times without making progress.");
            assertEquals(4, f.result.steps());
            assertEquals(30, f.result.tokens());
            assertEquals(3, f.calls.size());
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(e);
        }
    }

    @Test
    void parallelAndSequentialResultsKeepModelOrderAndRepeatedIdsHaveDistinctKeys() {
        both(f -> {
            CountDownLatch started = new CountDownLatch(2);
            f.tool("read", true, false, (ctx, args) -> {
                started.countDown();
                await(started);
                return ToolResult.ok(ctx.toolCallId());
            });
            f.tool("write");
            f.run(batch(call("call_0", "read"), call("b", "write"), call("c", "read")),
                    batch(call("call_0", "write")), answer("done"));
            f.expect(3, COMPLETED, "done");
            assertEquals(List.of("b/write{}", "c/read{}", "call_0/read{}", "call_0/write{}"), f.result.invocations());
            assertEquals(List.of("call_0", "write", "c", "write"),
                    f.results().stream().map(ContentBlock.ToolResultBlock::plainText).toList());
            assertEquals(f.result.history().subList(0, 5), f.inputs.get(2).messages());
            var repeated = f.contexts.stream().filter(ctx -> ctx.toolCallId().equals("call_0")).toList();
            assertNotEquals(repeated.get(0).assistantMessageEntryId(), repeated.get(1).assistantMessageEntryId());
            if (f.durable) {
                var rows = f.worker.toolExecutionJournal().listByTurn(f.turn.turnId());
                assertEquals(4, rows.size());
                assertEquals(f.contexts.stream().map(ToolContext::idempotencyKey).sorted().toList(),
                        rows.stream().map(JournalEntry::durableIdempotencyKey).sorted().toList());
            }
        });
    }

    @Test
    void preDispatchErrorsFailureAndNullPreservingState() {
        both(f -> {
            f.tool("denied");
            f.tool("fail", false, false, (ctx, args) -> { throw new IllegalStateException("failed"); });
            f.tool("add", false, false, (ctx, args) ->
                    ToolResult.okWithState("added", "app", Map.of("keep", 1, "remove", 2)));
            f.tool("delete", false, false, (ctx, args) ->
                    ToolResult.okWithState("deleted", "app", Collections.singletonMap("remove", null)));
            f.builder.permissionPolicy(PermissionPolicy.failClosed().allow("fail", "add", "delete").build());
            f.run(batch(call("a", "missing"), call("b", "denied"),
                    new ContentBlock.ToolCallBlock("c", "add", "{"), call("d", "fail"), call("e", "add")),
                    batch(call("f", "delete")), answer("done"));
            f.expect(3, COMPLETED, "done");
            assertTrue(f.inputs.stream().noneMatch(in -> in.tools().contains("denied")));
            assertEquals(List.of("d/fail{}", "e/add{}", "f/delete{}"), f.calls);
            assertEquals(List.of(true, true, true, true, false, false),
                    f.results().stream().map(ContentBlock.ToolResultBlock::isError).toList());
            assertTrue(f.results().get(0).plainText().startsWith("Unknown tool"));
            assertTrue(f.results().get(1).plainText().startsWith("Permission denied"));
            assertTrue(f.results().get(2).plainText().startsWith("Invalid JSON"));
            assertEquals(Map.of("keep", 1), f.result.state().get("app"));
            var patches = f.store.getActiveBranch(SESSION).stream().filter(SessionEntry.StatePatchEntry.class::isInstance)
                    .map(SessionEntry.StatePatchEntry.class::cast).toList();
            assertEquals(2, patches.size());
            assertEquals(Collections.singletonMap("remove", null), patches.get(1).patch());
            if (f.durable) {
                for (var patch : patches) {
                    assertEquals(f.turn.executionIncarnation(), patch.executionIncarnation());
                    assertEquals(f.turn.turnId(), patch.turnId());
                    assertNotNull(patch.invocationId());
                }
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"all", "mixed", "error", "skip"})
    void onlySuccessfulPresentationBatchesFinishEarly(String kind) {
        both(f -> {
            f.tool("first", false, true, (ctx, args) -> {
                if (kind.equals("skip")) f.steer();
                return ToolResult.ok("shown");
            });
            f.tool("second", false, !kind.equals("mixed"), (ctx, args) ->
                    kind.equals("error") ? ToolResult.error("failed") : ToolResult.ok("ok"));
            f.run(batch(new ContentBlock.TextBlock("card"), call("one", "first"), call("two", "second")), answer("done"));
            if (kind.equals("all")) f.expect(1, COMPLETED, "card");
            else f.expect(2, COMPLETED, "done");
            assertEquals(List.of("one", "two"), f.results().stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
            assertEquals(kind.equals("error") || kind.equals("skip"), f.results().get(1).isError());
            if (kind.equals("skip")) {
                assertEquals(List.of("one/first{}"), f.calls);
                assertTrue(f.results().get(1).plainText().startsWith("Skipped"));
                assertEquals("redirect", f.inputs.get(1).messages().get(3).plainText());
                assertEquals(List.of("start", "finish", "steer 1", "start", "finish"), f.result.events());
            } else {
                assertEquals(List.of("one/first{}", "two/second{}"), f.calls);
            }
        });
    }

    @Test
    void handoffChangesBindingAndSkipsRemainingCalls() {
        both(f -> {
            f.tool("show", false, true, (ctx, args) -> ToolResult.ok("shown"));
            f.builder.profile(AgentProfile.builder("a").description("entry").systemPrompt("A").handoffTarget("b").build())
                    .profile(AgentProfile.builder("b").description("expert").systemPrompt("B")
                            .model(ModelSpec.custom("expert", 128_000, 4096)).build()).defaultProfileId("a");
            f.run(batch(call("h", "transfer_to_b"), call("skip", "show")), answer("expert"));
            f.expect(2, COMPLETED, "expert");
            assertEquals("b", f.result.profile());
            assertEquals(List.of("A", "B"), f.inputs.stream().map(Input::prompt).toList());
            assertEquals("expert", f.inputs.get(1).model());
            assertTrue(f.calls.isEmpty());
            assertEquals("Skipped because conversation was handed off to 'b'.", f.results().get(1).plainText());
            assertEquals("skip", f.results().get(1).toolCallId());
            if (f.durable) assertEquals(1, f.turn.checkpoint().handoffCount());
        });
    }

    @ParameterizedTest
    @EnumSource(InputGuardrail.HistoryPolicy.class)
    void orderedModifyThenBlockUsesSelectedHistory(InputGuardrail.HistoryPolicy policy) {
        both(f -> {
            f.builder.inputGuardrail(ctx -> InputGuardrail.Result.modify(Message.UserMessage.of("safe"), "edit", ""))
                    .inputGuardrail(ctx -> {
                        assertEquals(OWNER, ctx.principal());
                        assertEquals("safe", ctx.plainText());
                        return InputGuardrail.Result.block("stop", "blocked", "refusal", policy);
                    }).inputGuardrail(ctx -> fail("must stop at first block"));
            f.run();
            f.expect(0, GUARDRAIL_BLOCKED, "refusal");
            assertEquals(List.of("MODIFY", "BLOCK"), f.result.events());
            assertTrue(f.events.stream().noneMatch(AgentEvent.TurnStarted.class::isInstance));
            List<String> expected = switch (policy) {
                case OMIT -> List.of();
                case PERSIST_REDACTED -> List.of("[REDACTED BY INPUT GUARDRAIL: stop]", "refusal");
                case PERSIST_REFUSAL_ONLY -> List.of("refusal");
            };
            assertEquals(expected, f.messages().stream().map(Message::plainText).toList());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"refusal", ""})
    void blockedOutputNeverDispatchesOrLeaksPreviousAnswer(String replacement) {
        both(f -> {
            f.tool("forbidden");
            f.builder.outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                @Override public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel channel, String delta) {
                    if (!delta.equals("unsafe")) return OutputStreamGuardrail.ChunkAction.emit(delta);
                    return OutputStreamGuardrail.ChunkAction.block("unsafe", "stop", replacement, true);
                }
                @Override public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel channel) {
                    return OutputStreamGuardrail.FinalAction.pass();
                }
            });
            f.run((req, signal, stream) -> {
                if (f.inputs.size() == 1) {
                    f.steer();
                    return answer("previous");
                }
                stream.accept(new StreamEvent.TextDelta("unsafe"));
                return batch(call("bad", "forbidden"));
            });
            f.expect(2, GUARDRAIL_BLOCKED, replacement);
            assertTrue(f.calls.isEmpty());
            var expected = new ArrayList<>(List.of("start", "previous", "redirect"));
            if (!replacement.isEmpty()) expected.add(replacement);
            assertEquals(expected, f.messages().stream().map(Message::plainText).toList());
        });
    }

    @Test
    void midRunScheduleAndRetryUseHeldWindow() {
        both(f -> {
            var reads = new AtomicInteger();
            f.builder.sessionStore(ScheduleInjectionTest.countingStore(f.store, reads))
                    .inputGuardrail(ctx -> InputGuardrail.Result.modify(Message.UserMessage.of(ctx.plainText()), "edit", ""))
                    .controlPlane(f.commands).eventListener((ctx, event) -> {
                        if (event instanceof AgentEvent.StepFinished step && step.stepIndex() <= 2) {
                            f.commands.publish(new Inject(
                                    "sched:daily:1:a" + (step.stepIndex() - 1), SESSION, "extra", "SCHEDULE",
                                    Map.of("scheduleId", "daily", "fireCount", 1), false, OWNER.id(), Instant.now(),
                                    f.durable ? f.turn.turnId() : null, f.durable ? f.turn.executionIncarnation() : null));
                        }
                    });
            f.run(answer("previous"), answer("done"));
            f.expect(2, COMPLETED, "done");
            assertEquals(List.of("start", "previous", "extra", "done"),
                    f.messages().stream().map(Message::plainText).toList());
            assertEquals(List.of("sched:daily:1:a0"),
                    f.messages().get(2).metadata().get(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS));
            assertEquals(0, reads.get());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"steer", "inject", "blocked"})
    void lateCommandAfterAssistantAppendIsConsumedOnce(String kind) {
        both(f -> {
            f.builder.inputGuardrail(ctx -> {
                if (ctx.source() == InputGuardrail.Source.USER_PROMPT) {
                    return InputGuardrail.Result.modify(Message.UserMessage.of("safe"), "edit", "");
                }
                if (kind.equals("blocked")) return InputGuardrail.Result.block("stop", "", "no");
                return InputGuardrail.Result.modify(Message.UserMessage.of("clean " + ctx.plainText()), "edit", "");
            }).eventListener((ctx, event) -> {
                if (event instanceof AgentEvent.StepFinished step && step.stepIndex() == 1) {
                    if (kind.equals("inject")) f.inject();
                    else f.steer();
                }
            });
            f.run(answer("previous"), answer("done"));
            assertEquals("safe", f.inputs.get(0).messages().get(0).plainText());
            if (kind.equals("blocked")) {
                f.expect(1, GUARDRAIL_BLOCKED, "no");
                assertEquals(2, f.messages().size());
                if (f.durable) assertEquals(1, f.turn.checkpoint().blockedCommandIds().size());
                return;
            }
            f.expect(2, COMPLETED, "done");
            String command = kind.equals("inject") ? "clean extra" : "clean redirect";
            assertEquals(List.of("safe", "previous", command, "done"), f.messages().stream().map(Message::plainText).toList());
            assertEquals(f.result.history().subList(0, 3), f.inputs.get(1).messages());
            if (f.durable) assertTrue(f.messages().get(2).metadata().containsKey("openhusky.durable.consumedCommandIds"));
        });
    }

    @Test
    void modifiedApprovalThenSecondSuspensionAndRejection() {
        both(f -> {
            f.tool("one", false, false, (ctx, args) -> ToolResult.ok("value " + args.get("x")));
            f.tool("two");
            f.builder.permissionPolicy(PermissionPolicy.failClosed().requireApproval("one", "two").build());
            f.decisions = List.of(ApprovalDecision.approveOnceWithModifiedArgs(Map.of("x", 3)), ApprovalDecision.reject("no"));
            f.run(batch(call("a", "one"), call("b", "two")), answer("done"));
            f.expect(2, COMPLETED, "done");
            assertEquals(List.of("a/one{x=3}"), f.calls);
            assertTrue(f.results().get(0).plainText().endsWith("value 3"));
            assertTrue(f.results().get(1).isError());
            assertTrue(f.results().get(1).plainText().contains("no"));
            assertEquals(f.result.history().subList(0, 3), f.inputs.get(1).messages());
            if (f.durable) {
                assertEquals(3, f.turn.executionGeneration());
            } else {
                var runs = f.events.stream().filter(AgentEvent.RunStarted.class::isInstance)
                        .map(AgentEvent.RunStarted.class::cast).map(AgentEvent.RunStarted::runId).toList();
                assertEquals(3, new HashSet<>(runs).size());
                assertEquals(List.of(runs.get(0), runs.get(2)), f.events.stream()
                        .filter(AgentEvent.TurnFinished.class::isInstance).map(AgentEvent.TurnFinished.class::cast).map(AgentEvent.TurnFinished::runId).toList());
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void exactTokenBudgetPrecedesStepLimit(boolean limitTokens) {
        both(f -> {
            f.builder.maxStepsPerTurn(1).maxTotalTokensPerRun(limitTokens ? 10 : 11);
            f.tool("op");
            f.run(batch(call("id", "op")));
            f.expect(1, limitTokens ? TOKEN_BUDGET_EXHAUSTED : MAX_STEPS, "");
            assertEquals(10, f.result.tokens());
            assertEquals(1, f.calls.size());
        });
    }

    @Test
    void durationReachedBeforeFirstFreshStep() {
        for (boolean durable : List.of(false, true)) {
            var f = new Fixture(durable);
            AtomicBoolean expired = new AtomicBoolean();
            f.clock = new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
                @Override public Instant instant() { return Instant.EPOCH.plusNanos(expired.get() ? 1 : 0); }
            };
            f.builder.maxRunDuration(Duration.ofNanos(1)).inputGuardrail(ctx -> {
                expired.set(true);
                return InputGuardrail.Result.allow();
            });
            f.run();
            f.expect(0, DURATION_BUDGET_EXHAUSTED, "");
            assertEquals(0, f.result.steps());
            assertEquals(durable ? List.of(Message.UserMessage.of("start")) : List.of(), f.result.history());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void quotaEstimatesInputOnceAndReleasesOneLease(boolean throttle) {
        both(f -> {
            List<QuotaPolicy.StepQuotaRequest> checks = new ArrayList<>();
            List<QuotaPolicy.StepUsageReport> reports = new ArrayList<>();
            List<QuotaPolicy.QuotaLease> acquired = new ArrayList<>();
            List<QuotaPolicy.QuotaLease> released = new ArrayList<>();
            List<QuotaPolicy.RunUsageSummary> summaries = new ArrayList<>();
            f.builder.maxOutputTokens(99).quotaPolicy(new QuotaPolicy() {
                @Override public QuotaLease acquireRun(RunQuotaRequest request) {
                    assertEquals(OWNER, request.principal());
                    var lease = QuotaPolicy.unlimited().acquireRun(request);
                    acquired.add(lease);
                    return lease;
                }
                @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
                    assertSame(acquired.get(0), lease);
                    assertEquals(f.durable ? 1 : 0, f.messages().size());
                    checks.add(request);
                    if (throttle && checks.size() == 1) return StepQuotaDecision.throttle(Duration.ZERO, "busy");
                    return StepQuotaDecision.allow();
                }
                @Override public void recordStepUsage(QuotaLease lease, StepUsageReport report) {
                    reports.add(report);
                }
                @Override public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                    released.add(lease);
                    summaries.add(summary);
                }
            });
            f.run(answer("done"));
            f.expect(1, COMPLETED, "done");
            assertEquals(throttle ? 2 : 1, checks.size());
            for (var req : checks) {
                assertEquals(1, req.stepIndex());
                assertEquals(1, req.turnIndex());
                assertEquals(99, req.maxOutputTokens());
                assertEquals(HeuristicTokenEstimator.DEFAULT.estimateMessage(Message.UserMessage.of("start")),
                        req.estimatedInputTokens());
            }
            assertEquals(1, reports.size());
            assertEquals(USAGE, reports.get(0).usage());
            assertFalse(reports.get(0).abortedOrBlocked());
            assertEquals(1, acquired.size());
            assertEquals(acquired, released);
            assertEquals(USAGE, summaries.get(0).totalUsage());
            assertEquals(COMPLETED, summaries.get(0).terminationReason());
        });
    }

    @Test
    void overflowCompactsOnceAndProtectsExactPairOnRetry() {
        both(f -> {
            f.tool("read");
            List<ContextPipeline.CompactionMode> modes = new ArrayList<>();
            f.builder.contextStrategy(req -> {
                assertEquals(OWNER, req.principal());
                modes.add(req.mode());
                List<Message> messages = req.projection().messages();
                if (req.mode() == ContextPipeline.CompactionMode.EMERGENCY) {
                    String anchor = req.activeBranch().get(req.activeBranch().size() - 2).id();
                    return new ContextPipeline.PreparedContext(messages.subList(1, 3), true, "summary", anchor, 3, 2, 10);
                }
                return new ContextPipeline.PreparedContext(messages, false, null, null, messages.size(), messages.size(), 10);
            });
            f.run((req, signal, stream) -> switch (f.inputs.size()) {
                case 1 -> batch(call("id", "read"));
                case 2 -> throw new ContextOverflowException("over");
                default -> answer("recovered");
            });
            f.expect(3, COMPLETED, "recovered");
            assertEquals(2, f.result.steps());
            assertEquals(1, f.calls.size());
            assertEquals(List.of(ContextPipeline.CompactionMode.PROACTIVE, ContextPipeline.CompactionMode.PROACTIVE,
                    ContextPipeline.CompactionMode.EMERGENCY), modes);
            assertEquals(f.inputs.get(1).messages().subList(1, 3), f.inputs.get(2).messages());
            var branch = f.store.getActiveBranch(SESSION);
            assertEquals(1, branch.stream().filter(SessionEntry.CompactionEntry.class::isInstance).count());
            var projected = visible(SessionProjector.deriveMessages(branch));
            assertTrue(projected.containsAll(f.inputs.get(2).messages()));
        });
    }

    @Test
    void onlyDirectDispatchesDuringStreaming() {
        both(f -> {
            CountDownLatch started = new CountDownLatch(1);
            AtomicBoolean streaming = new AtomicBoolean(true);
            AtomicBoolean early = new AtomicBoolean();
            f.builder.eagerToolExecution(true);
            f.tool("read", true, false, (ctx, args) -> {
                early.set(streaming.get());
                started.countDown();
                return ToolResult.ok("ok");
            });
            f.run((req, signal, stream) -> {
                if (f.inputs.size() > 1) return answer("done");
                var tc = call("eager", "read");
                stream.accept(new StreamEvent.ToolCallStart(0, tc.id(), tc.name()));
                stream.accept(new StreamEvent.ToolCallDelta(0, tc.id(), tc.argumentsJson()));
                stream.accept(new StreamEvent.ToolCallEnd(0, tc));
                if (!f.durable) await(started);
                streaming.set(false);
                return batch(tc);
            });
            f.expect(2, COMPLETED, "done");
            assertEquals(!f.durable, early.get());
            assertEquals(1, f.calls.size());
        });
    }

    @Test
    void tripwireRunsInlineOnlyForDurableAndBeforeAnyPersistence() {
        both(f -> {
            Thread caller = Thread.currentThread();
            CountDownLatch model = new CountDownLatch(1);
            AtomicBoolean evaluated = new AtomicBoolean();
            f.builder.inputGuardrail(new InputGuardrail() {
                @Override public ExecutionMode executionMode() { return ExecutionMode.PARALLEL_TRIPWIRE; }
                @Override public Result evaluate(Context context) {
                    assertTrue(f.messages().isEmpty());
                    assertEquals(f.durable, Thread.currentThread() == caller);
                    if (!f.durable) await(model);
                    evaluated.set(true);
                    return Result.allow();
                }
            });
            f.run((req, signal, stream) -> {
                assertEquals(f.durable, evaluated.get());
                model.countDown();
                return answer("done");
            });
            f.expect(1, COMPLETED, "done");
            assertTrue(evaluated.get());
        });
    }

    record Answer(String value) {}

    @Test
    void structuredRetrySuppressesToolsAndDurableRejectsBeforeSubmit() {
        Fixture f = new Fixture(false);
        f.tool("op");
        List<ChatRequest> requests = new ArrayList<>();
        List<String> guarded = new ArrayList<>();
        f.builder.inputGuardrail(ctx -> {
            guarded.add(ctx.plainText());
            return InputGuardrail.Result.allow();
        });
        try (AgentRuntime runtime = f.builder.provider((req, signal, stream) -> {
            requests.add(req);
            return answer(requests.size() < 3 ? "invalid" : "{\"value\":\"ok\"}");
        }).build()) {
            var result = runtime.openSession(SESSION, OWNER).promptStructured("start", Answer.class,
                    StructuredOutputOptions.builder().maxValidationRetries(2).build());
            assertEquals(new Answer("ok"), result.value());
            assertEquals(3, result.stepsExecuted());
            assertEquals(List.of("start"), guarded);
            assertTrue(requests.get(2).tools().isEmpty());
            assertInstanceOf(ResponseFormat.JsonSchema.class, requests.get(0).responseFormat());
            assertFalse(requests.get(0).tools().isEmpty());
            assertTrue(requests.get(1).tools().isEmpty());
        }
        var queued = new Fixture(true);
        queued.configureDurableStores();
        try (var runtime = queued.builder.provider((req, signal, stream) -> fail()).build();
             var durable = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            assertThrows(UnsupportedOperationException.class, () ->
                    durable.submitStructured(OWNER, TurnSubmission.text(SESSION, "start"), Answer.class));
            assertTrue(durable.turnStore().findActiveTurn(SESSION).isEmpty());
        }
    }

    @Test
    void directDrainsFollowUpBeforeTailInjectWithinSameRun() {
        Fixture f = new Fixture(false);
        f.builder.maxStepsPerTurn(1);
        f.run((req, signal, stream) -> {
            if (f.inputs.size() == 1) {
                f.inject();
                f.session.followUp("follow");
            }
            return answer("reply");
        });
        f.expect(3, COMPLETED, "reply");
        assertEquals(List.of("start", "reply", "follow", "reply", "extra", "reply"),
                f.messages().stream().map(Message::plainText).toList());
        assertEquals(1, f.events.stream().filter(AgentEvent.RunStarted.class::isInstance).count());
        assertEquals(3, f.events.stream().filter(AgentEvent.TurnStarted.class::isInstance).count());
    }

    @Test
    void nudgeDuringLeaseReleaseReacquiresForExactlyOneNewRun() {
        Fixture f = new Fixture(false);
        AtomicInteger epochs = new AtomicInteger();
        var store = (SessionStore) Proxy.newProxyInstance(SessionStore.class.getClassLoader(),
                new Class<?>[]{SessionStore.class}, (proxy, method, args) -> {
                    // 首次获取和释放租约各推进一次 epoch，在释放期间发布后续输入。
                    if (method.getName().equals("advanceFencingEpoch") && epochs.incrementAndGet() == 2) {
                        f.session.followUp("late");
                    }
                    return method.invoke(f.store, args);
                });
        f.builder.sessionStore(store);
        f.run(answer("first"), answer("second"));
        f.expect(2, COMPLETED, "second");
        assertEquals(List.of("start", "first", "late", "second"),
                f.messages().stream().map(Message::plainText).toList());
        assertEquals(4, epochs.get());
        assertEquals(2, f.events.stream().filter(AgentEvent.RunStarted.class::isInstance)
                .map(AgentEvent.RunStarted.class::cast).map(AgentEvent.RunStarted::runId).distinct().count());
    }

    @Test
    void directBatchSteeringDefersSimultaneousInjectUntilNextReply() {
        Fixture f = new Fixture(false);
        f.tool("op", false, false, (ctx, args) -> {
            f.steer();
            f.inject();
            return ToolResult.ok("done");
        });
        f.run(batch(call("a", "op"), call("b", "op")), answer("redirected"), answer("done"));
        f.expect(3, COMPLETED, "done");
        assertEquals(List.of("a/op{}"), f.calls);
        assertEquals(List.of("redirect", "redirected", "extra", "done"),
                f.messages().stream().skip(3).map(Message::plainText).toList());
        assertEquals(List.of("start", "finish", "steer 1", "start", "finish", "inject", "start", "finish"),
                f.result.events());
    }

    @ParameterizedTest
    @ValueSource(strings = {"deny", "throw"})
    void quotaExitBeforeInitialAppendClosesPendingTripwire(String mode) {
        Fixture f = new Fixture(false);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        List<RunTerminationReason> releases = new ArrayList<>();
        f.builder.inputGuardrail(new InputGuardrail() {
            @Override public ExecutionMode executionMode() { return ExecutionMode.PARALLEL_TRIPWIRE; }
            @Override public Result evaluate(Context ctx) {
                ctx.abortSignal().onAbort(stopped::countDown);
                started.countDown();
                await(stopped);
                return Result.allow();
            }
        }).quotaPolicy(new QuotaPolicy() {
            @Override public QuotaLease acquireRun(RunQuotaRequest request) {
                return QuotaPolicy.unlimited().acquireRun(request);
            }
            @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
                await(started);
                if (mode.equals("throw")) throw new IllegalStateException("quota unavailable");
                return StepQuotaDecision.deny("TPM", "busy", Duration.ofSeconds(1));
            }
            @Override public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                releases.add(summary.terminationReason());
            }
        });
        try (var runtime = f.builder.provider((req, signal, stream) -> fail()).build()) {
            var session = runtime.openSession(SESSION, OWNER);
            if (mode.equals("throw")) {
                assertEquals("quota unavailable", assertThrows(IllegalStateException.class,
                        () -> session.prompt("start", f.events::add)).getMessage());
                assertEquals(List.of(ERROR), releases);
            } else {
                assertEquals(QUOTA_EXCEEDED, session.prompt("start", f.events::add).terminationReason());
                assertEquals(List.of(QUOTA_EXCEEDED), releases);
            }
            assertTrue(f.messages().isEmpty());
            assertTrue(f.events.stream().noneMatch(AgentEvent.StepStarted.class::isInstance));
            assertFalse(runtime.leaseManager().isLeased(SESSION));
            assertEquals(0, stopped.getCount(), "Pending tripwire must receive cancellation on scope exit");
        } finally {
            stopped.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"provider", "tool", "listener"})
    void failuresReleaseTheRunAndDetachTheParentSignal(String mode) {
        Fixture f = new Fixture(false);
        List<AbortSignal> signals = new ArrayList<>();
        List<QuotaPolicy.RunUsageSummary> releases = new ArrayList<>();
        f.builder.inputGuardrail(ctx -> {
            signals.add(ctx.abortSignal());
            return InputGuardrail.Result.allow();
        }).quotaPolicy(new QuotaPolicy() {
            @Override public QuotaLease acquireRun(RunQuotaRequest request) {
                return QuotaPolicy.unlimited().acquireRun(request);
            }
            @Override public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                releases.add(summary);
            }
        });
        f.tool("op", false, false, (ctx, args) -> { throw new IllegalStateException("tool failed"); });
        try (var parent = AbortSignal.create(); var runtime = f.builder.provider((req, signal, stream) -> {
            if (req.messages().size() == 1) {
                if (mode.equals("provider")) throw new IllegalStateException("provider failed");
                if (mode.equals("tool")) return batch(call("id", "op"));
            }
            return answer("done");
        }).build()) {
            var session = runtime.openSession(SESSION, OWNER);
            var first = Message.UserMessage.of("first");
            Consumer<AgentEvent> listener = event -> {
                f.events.add(event);
                if (mode.equals("listener") && event instanceof AgentEvent.StepFinished) {
                    throw new IllegalStateException("listener failed");
                }
            };
            if (mode.equals("provider")) {
                assertThrows(IllegalStateException.class,
                        () -> session.promptWithParentSignal(first, parent.signal(), Map.of(), listener));
                assertEquals(ERROR, releases.get(0).terminationReason());
            } else {
                assertEquals(COMPLETED, session.promptWithParentSignal(first, parent.signal(), Map.of(), listener)
                        .terminationReason());
                assertTrue(f.events.stream().anyMatch(AgentEvent.StepFinished.class::isInstance));
                if (mode.equals("tool")) {
                    assertTrue(assertInstanceOf(Message.ToolMessage.class, f.messages().get(2)).toolResults().get(0).isError());
                }
            }
            assertEquals(1, releases.size());
            assertEquals(mode.equals("tool") ? 2 : 1, releases.get(0).stepsExecuted());
            assertFalse(runtime.leaseManager().isLeased(SESSION));
            parent.abort();
            assertFalse(signals.get(0).isAborted());
            session.abort("no active run");
            assertFalse(signals.get(0).isAborted());
            assertEquals("done", session.prompt("again").finalText());
            assertEquals(2, releases.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"error", "block", "text"})
    void eagerCallAbsentFromFinalBatchIsCancelledBeforeTurnFinishes(String mode) {
        Fixture f = new Fixture(false);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        f.builder.eagerToolExecution(true);
        f.tool("read", true, false, (ctx, args) -> {
            ctx.abortSignal().onAbort(cancelled::countDown);
            started.countDown();
            await(cancelled);
            return ToolResult.ok("discard");
        });
        if (mode.equals("block")) {
            f.builder.outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                @Override public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel channel, String delta) {
                    return OutputStreamGuardrail.ChunkAction.block("unsafe", "stop", "blocked", true);
                }
                @Override public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel channel) {
                    return OutputStreamGuardrail.FinalAction.pass();
                }
            });
        }
        try (var runtime = f.builder.provider((req, signal, stream) -> {
            stream.accept(new StreamEvent.ToolCallEnd(0, call("early", "read")));
            await(started);
            if (mode.equals("block")) stream.accept(new StreamEvent.TextDelta("unsafe"));
            return response(mode.equals("error") ? StopReason.ERROR : StopReason.END_TURN,
                    new ContentBlock.TextBlock("final"));
        }).build()) {
            var run = runtime.openSession(SESSION, OWNER).prompt("start", event -> {
                if (event instanceof AgentEvent.TurnFinished) assertEquals(0, cancelled.getCount());
                f.events.add(event);
            });
            assertEquals(mode.equals("block") ? GUARDRAIL_BLOCKED : COMPLETED, run.terminationReason());
            assertEquals(0, cancelled.getCount());
            assertEquals(1, f.calls.size());
            assertTrue(f.events.stream().noneMatch(AgentEvent.ToolCallStarted.class::isInstance));
            assertTrue(f.messages().stream().noneMatch(Message.ToolMessage.class::isInstance));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "tool", "structured", "blocked", "resumed", "aborted"})
    void directStoreTrace(String mode) {
        directStoreTrace(mode, false);
        directStoreTrace(mode, true);
    }

    private void directStoreTrace(String mode, boolean guarded) {
        List<String> durable = new ArrayList<>();
        List<String> trace = new ArrayList<>();
        var delegate = new InMemorySessionStore();
        var store = (SessionStore) Proxy.newProxyInstance(SessionStore.class.getClassLoader(),
                new Class<?>[]{SessionStore.class, TurnStore.class, ToolExecutionJournal.class, ApprovalStore.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == TurnStore.class
                            || method.getDeclaringClass() == ToolExecutionJournal.class
                            || method.getDeclaringClass() == ApprovalStore.class) {
                        durable.add(method.getName());
                        return false;
                    }
                    trace.add(method.getName());
                    return method.invoke(delegate, args);
                });
        Fixture f = new Fixture(false);
        f.tool("op");
        if (guarded) f.builder.turnStore((TurnStore) store);
        if (mode.equals("blocked")) f.builder.inputGuardrail(ctx -> InputGuardrail.Result.block("stop", "", ""));
        if (mode.equals("resumed")) f.builder.permissionPolicy(PermissionPolicy.failClosed().requireApproval("op").build());
        try (var runtime = f.builder.sessionStore(store).provider((req, signal, stream) -> {
            if (mode.equals("aborted")) f.session.abort("cancel");
            if (mode.equals("structured")) return answer("{\"value\":\"ok\"}");
            if ((mode.equals("tool") || mode.equals("resumed")) && req.messages().size() == 1) {
                return batch(call("id", "op"));
            }
            return answer("done");
        }).build()) {
            f.session = runtime.openSession(SESSION, OWNER);
            assertNull(runtime.toolExecutionJournal());
            assertNull(runtime.approvalStore());
            if (!guarded) assertNull(runtime.turnStore());
            trace.clear();
            if (mode.equals("structured")) {
                assertEquals(new Answer("ok"), f.session.promptStructured("start", Answer.class).value());
            } else {
                var run = f.session.prompt("start");
                if (mode.equals("resumed")) {
                    run = f.session.resumeApproval(run.pendingApproval().orElseThrow().approvalId(), ApprovalDecision.approveOnce());
                }
                assertEquals(switch (mode) {
                    case "blocked" -> GUARDRAIL_BLOCKED;
                    case "aborted" -> ABORTED;
                    default -> COMPLETED;
                }, run.terminationReason());
            }
            List<String> expected = new ArrayList<>(List.of("create", "advanceFencingEpoch", "loadActiveWindow"));
            expected.addAll(Collections.nCopies(switch (mode) {
                case "tool" -> 4;
                case "resumed" -> 3;
                case "blocked" -> 0;
                case "aborted" -> 1;
                default -> 2;
            }, "appendToLeafFenced"));
            if (mode.equals("resumed")) {
                expected.addAll(List.of("advanceFencingEpoch", "advanceFencingEpoch", "loadActiveWindow",
                        "appendToLeafFenced", "appendToLeafFenced", "appendToLeafFenced"));
            }
            if (mode.equals("structured") || mode.equals("resumed")) expected.add("loadHead");
            expected.add("advanceFencingEpoch");
            assertEquals(expected, trace);
            int guards = switch (mode) {
                case "structured" -> 2;
                case "resumed" -> 5;
                default -> 3;
            };
            assertEquals(Collections.nCopies(guarded ? guards : 0, List.of("isQuarantined", "isDurableMode"))
                    .stream().flatMap(List::stream).toList(), durable);
        }
    }

    @Test
    void simultaneousLimitsPreferTokensThenDurationThenSteps() {
        Instant now = Instant.EPOCH;
        assertEquals(TOKEN_BUDGET_EXHAUSTED, TurnDecisions.stepStop(10, 10, now, () -> now, 1, 1));
        assertEquals(DURATION_BUDGET_EXHAUSTED, TurnDecisions.stepStop(9, 10, now, () -> now, 1, 1));
        assertEquals(MAX_STEPS, TurnDecisions.stepStop(9, 10, now.plusNanos(1), () -> now, 1, 1));
        assertNull(TurnDecisions.stepStop(Long.MAX_VALUE, 0, null, () -> now, 0, 1));
    }

    @Test
    void throttleCapStopsDirectButRequeuesDurableAheadOfFollowUp() {
        for (boolean durable : List.of(false, true)) {
            List<QuotaPolicy.StepQuotaRequest> checks = new ArrayList<>();
            List<QuotaPolicy.QuotaLease> releases = new ArrayList<>();
            List<AgentEvent> events = new ArrayList<>();
            List<String> prompts = new ArrayList<>();
            Fixture f = new Fixture(durable);
            var store = f.store;
            f.builder.provider((req, signal, stream) -> {
                prompts.add(req.messages().get(req.messages().size() - 1).plainText());
                return answer("ok");
            }).quotaPolicy(new QuotaPolicy() {
                @Override public QuotaLease acquireRun(RunQuotaRequest request) {
                    return QuotaPolicy.unlimited().acquireRun(request);
                }
                @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
                    checks.add(request);
                    if (checks.size() <= 17) return StepQuotaDecision.throttle(Duration.ZERO, "busy");
                    return StepQuotaDecision.allow();
                }
                @Override public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                    releases.add(lease);
                }
            });
            if (durable) f.configureDurableStores();
            try (var runtime = f.builder.build()) {
                if (!durable) {
                    var result = runtime.openSession(SESSION, OWNER).prompt("start", events::add);
                    assertEquals(QUOTA_EXCEEDED, result.terminationReason());
                    assertTrue(store.getActiveBranch(SESSION).isEmpty());
                    assertEquals(17, checks.size());
                    assertTrue(prompts.isEmpty());
                    assertEquals(1, releases.size());
                } else {
                    try (var worker = DurableTurnRuntime.builder(runtime).autoStart(false).eventListener(events::add)
                            .baseRetryBackoff(Duration.ZERO).build()) {
                        var first = worker.submit(OWNER, TurnSubmission.text(SESSION, "start"));
                        var second = worker.submit(OWNER, TurnSubmission.builder(SESSION, "follow").source("FOLLOW_UP").build());
                        assertTrue(worker.processNextTurnOnce());
                        var retry = worker.getTurn(OWNER, first.turnId()).orElseThrow();
                        assertEquals(TurnStatus.QUEUED, retry.status());
                        assertEquals(ContinuationPhase.MODEL_STEP_PENDING, retry.continuationPhase());
                        assertEquals(0, retry.checkpoint().totalSteps());
                        assertEquals(1, store.getActiveBranch(SESSION).size());
                        assertEquals(17, checks.size());
                        assertTrue(prompts.isEmpty());
                        assertEquals(1, releases.size());
                        assertTrue(worker.processNextTurnOnce());
                        assertEquals(TurnStatus.COMPLETED, worker.getTurn(OWNER, first.turnId()).orElseThrow().status());
                        assertEquals(TurnStatus.QUEUED, worker.getTurn(OWNER, second.turnId()).orElseThrow().status());
                        assertTrue(worker.processNextTurnOnce());
                        assertEquals(List.of("start", "follow"), prompts);
                        assertEquals(3, releases.size());
                    }
                }
                var exceeded = events.stream().filter(AgentEvent.QuotaExceeded.class::isInstance)
                        .map(AgentEvent.QuotaExceeded.class::cast).toList();
                assertEquals(1, exceeded.size());
                assertEquals("THROTTLE_EXHAUSTED", exceeded.get(0).quotaType());
                assertEquals(Duration.ZERO, exceeded.get(0).retryAfter());
            }
        }
    }
}
