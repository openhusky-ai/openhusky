package dev.openhusky.eval;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionProjector;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReplayAndChaosTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4o-replay",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    @Test
    void offlineDeterministicReplayRestoresFifoResultsNullStateDeltaAndIgnoresVolatileFieldsWithZeroRealExecutions() {
        // Phase 1: Record a multi-call trajectory (polling tool called twice with same logical args + volatile timestamp/request_id)
        AtomicInteger realExecutions = new AtomicInteger();
        AtomicInteger pollSeq = new AtomicInteger();

        AgentTool pollJobTool = simpleTool("poll_job", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            realExecutions.incrementAndGet();
            int n = pollSeq.incrementAndGet();
            if (n == 1) {
                Map<String, Object> delta = new LinkedHashMap<>();
                delta.put("status", "RUNNING");
                delta.put("tempToken", "active");
                return ToolResult.okWithState("status=RUNNING", "job", delta);
            }
            Map<String, Object> delta = new LinkedHashMap<>();
            delta.put("status", "DONE");
            delta.put("tempToken", null); // explicit deletion!
            return ToolResult.okWithState("status=DONE", "job", delta);
        });

        AtomicInteger recordStep = new AtomicInteger();
        LlmProvider recordProvider = (req, sig, onEvent) -> {
            int s = recordStep.incrementAndGet();
            if (s == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "poll_job",
                                "{\"jobId\":\"j-1\",\"timestamp\":1000,\"meta\":{\"request_id\":\"req-1\"}}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            } else if (s == 2) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c2", "poll_job",
                                "{\"meta\":{\"request_id\":\"req-2\"},\"timestamp\":2000,\"jobId\":\"j-1\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Job j-1 completed."),
                    StopReason.END_TURN, new TokenUsage(50, 10, 0, 0), MODEL.id());
        };

        InMemoryTrajectorySink recordSink = new InMemoryTrajectorySink();
        AgentRuntime.Builder recordBuilder = AgentRuntime.builder()
                .provider(recordProvider)
                .model(MODEL)
                .tool(pollJobTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyEval.installRecorder(recordBuilder, recordSink);

        try (AgentRuntime rt = recordBuilder.build()) {
            RunResult recordedRun = rt.openSession("record-fifo", Principal.anonymous()).prompt("Poll j-1");
            assertEquals("Job j-1 completed.", recordedRun.finalText());
        }
        assertEquals(2, realExecutions.get());
        TrajectoryCassette cassette = recordSink.last().orElseThrow();

        // Phase 2: Replay 100% offline with mutated volatile timestamp & request_id values!
        AtomicInteger replayRealCalls = new AtomicInteger();
        AgentTool bombTool = simpleTool("poll_job", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            replayRealCalls.incrementAndGet();
            throw new AssertionError("Real side-effecting tool must NEVER be invoked during replay!");
        });

        // Use a cassette with shifted volatile fields in LLM output to verify ignoredArgPaths matching
        ReplayLlmProvider replayLlm = ReplayLlmProvider.builder()
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("rc1", "poll_job",
                                "{\"jobId\":\"j-1\",\"timestamp\":999999,\"meta\":{\"request_id\":\"new-id-1\"}}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("rc2", "poll_job",
                                "{\"jobId\":\"j-1\",\"timestamp\":888888,\"meta\":{\"request_id\":\"new-id-2\"}}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .addResponse(new ChatResponse(Message.AssistantMessage.text("Job j-1 completed."),
                        StopReason.END_TURN, new TokenUsage(50, 10, 0, 0), MODEL.id()))
                .build();

        ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
                .fromCassette(cassette)
                .ignoreArgPaths("timestamp", "meta.request_id")
                .build();

        InMemorySessionStore replayStore = new InMemorySessionStore();
        InMemoryTrajectorySink replaySink = new InMemoryTrajectorySink();
        AgentRuntime.Builder replayBuilder = AgentRuntime.builder()
                .provider(replayLlm)
                .model(MODEL)
                .sessionStore(replayStore)
                .tool(bombTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolInterceptor(replayTools);
        OpenHuskyEval.installRecorder(replayBuilder, replaySink);

        try (AgentRuntime replayRt = replayBuilder.build()) {
            RunResult replayed = replayRt.openSession("replay-fifo", Principal.anonymous()).prompt("Poll j-1");
            assertEquals("Job j-1 completed.", replayed.finalText());
        }

        assertEquals(0, replayRealCalls.get(), "Real tool MUST NOT execute during replay");
        assertEquals(2, replayTools.replayHits());
        assertEquals(0, replayTools.replayMisses());
        assertEquals(0, replayTools.remainingStubCount());

        // Verify exact FIFO stateDelta restoration including null deletion of tempToken
        Map<String, Map<String, Object>> projectedState =
                SessionProjector.project(replayStore.getActiveBranch("replay-fifo")).state();
        assertEquals("DONE", projectedState.get("job").get("status"));
        assertFalse(projectedState.get("job").containsKey("tempToken"),
                "Null deletion in replayed ToolResult.stateDelta must delete key from SessionStore projection!");
    }

    @Test
    void failClosedBlocksDivergentCallsAndOnlyAllowsExplicitlyWhitelistedPassthrough() {
        AtomicInteger chargeCardCalls = new AtomicInteger();
        AtomicInteger readClockCalls = new AtomicInteger();

        AgentTool chargeCard = simpleTool("charge_card", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            chargeCardCalls.incrementAndGet();
            return ToolResult.ok("CHARGED");
        });
        AgentTool readClock = simpleTool("read_clock", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            readClockCalls.incrementAndGet();
            return ToolResult.ok("2026-01-01T00:00:00Z");
        });

        // 1. Direct ReplayToolInterceptor FAIL_CLOSED_THROW throws ReplayMissException with rich diff
        ReplayToolInterceptor throwReplay = ReplayToolInterceptor.builder()
                .stub("charge_card", "{\"amount\":10}", ToolResult.ok("stubbed-10"))
                .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW)
                .allowPassthrough("read_clock")
                .build();

        // Direct check: divergent amount=9999 throws ReplayMissException and NEVER calls chargeCard
        ToolContext dummyCtx = new ToolContext("s1", "r1", "tc-1", Principal.anonymous(), null, null, Map.of());
        ReplayMissException missEx = assertThrows(ReplayMissException.class, () ->
                throwReplay.intercept(
                        new dev.openhusky.core.interceptor.ToolInterceptor.Invocation(
                                chargeCard, dummyCtx, Map.of("amount", 9999)),
                        inv -> chargeCard.execute(inv.context(), inv.arguments())));
        assertEquals("charge_card", missEx.toolName());
        assertTrue(missEx.getMessage().contains("{\"amount\":9999}"));
        assertTrue(missEx.getMessage().contains("{\"amount\":10}"));
        assertEquals(0, chargeCardCalls.get());

        // 2. End-to-end inside AgentRuntime with FAIL_CLOSED_ERROR & allowPassthrough("read_clock")
        ReplayToolInterceptor errorReplay = ReplayToolInterceptor.builder()
                .stub("charge_card", "{\"amount\":10}", ToolResult.ok("stubbed-10"))
                .missPolicy(ReplayMissPolicy.FAIL_CLOSED_ERROR)
                .allowPassthrough("read_clock")
                .build();

        AtomicInteger step = new AtomicInteger();
        LlmProvider divergentModel = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c1", "charge_card", "{\"amount\":500}"),
                                new ContentBlock.ToolCallBlock("c2", "read_clock", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Handled safely"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        List<AgentEvent.ToolCallFinished> finishedTools = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(divergentModel)
                .model(MODEL)
                .tools(chargeCard, readClock)
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolInterceptor(errorReplay)
                .eventListener((ctx, ev) -> {
                    if (ev instanceof AgentEvent.ToolCallFinished tcf) {
                        finishedTools.add(tcf);
                    }
                })
                .build()) {
            RunResult res = rt.openSession("fail-closed-sess", Principal.anonymous()).prompt("pay");
            assertEquals("Handled safely", res.finalText());
        }

        assertEquals(0, chargeCardCalls.get(), "Side-effecting charge_card MUST NEVER run on miss!");
        assertEquals(1, readClockCalls.get(), "Whitelisted read_clock MUST be allowed to pass through");
        assertEquals(1, errorReplay.replayMisses());
        assertEquals(1, errorReplay.passthroughCalls());
        assertTrue(finishedTools.stream().anyMatch(e -> e.toolName().equals("charge_card") && e.isError()));
        assertTrue(finishedTools.stream().anyMatch(e -> e.toolName().equals("read_clock") && !e.isError()));
    }

    @Test
    void chaosFaultInjectorAndStreamingReplayExerciseAbortRaceErrorRecoveryAndEagerToolsOffline() throws Exception {
        // 1. Streaming ReplayLlmProvider + RFC-016 eagerToolExecution(true) 100% offline!
        AtomicInteger realReads = new AtomicInteger();
        AgentTool readFile = simpleTool("read_file", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            realReads.incrementAndGet();
            return ToolResult.ok("real-disk");
        });

        ReplayLlmProvider streamingReplay = ReplayLlmProvider.builder()
                .eventDelay(Duration.ofMillis(15))
                .textChunkSize(4)
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("e-1", "read_file", "{\"path\":\"a.txt\"}"),
                                new ContentBlock.TextBlock("reading...")
                        ),
                        StopReason.TOOL_USE, new TokenUsage(15, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(15, 5, 0, 0), MODEL.id()))
                .addResponse(new ChatResponse(Message.AssistantMessage.text("Read complete"),
                        StopReason.END_TURN, new TokenUsage(20, 5, 0, 0), MODEL.id()))
                .build();

        ReplayToolInterceptor eagerStubs = ReplayToolInterceptor.builder()
                .stub("read_file", "{\"path\":\"a.txt\"}", ToolResult.ok("stubbed-a-contents"))
                .build();

        InMemoryTrajectorySink eagerSink = new InMemoryTrajectorySink();
        AgentRuntime.Builder eagerBuilder = AgentRuntime.builder()
                .provider(streamingReplay)
                .model(MODEL)
                .tool(readFile)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .toolInterceptor(eagerStubs);
        OpenHuskyEval.installRecorder(eagerBuilder, eagerSink);

        try (AgentRuntime rt = eagerBuilder.build()) {
            RunResult res = rt.openSession("offline-eager", Principal.anonymous()).prompt("read a.txt");
            assertEquals("Read complete", res.finalText());
        }
        assertEquals(0, realReads.get());
        TrajectoryCassette eagerCassette = eagerSink.last().orElseThrow();
        assertEquals(1, eagerCassette.toolCalls().size());
        assertTrue(eagerCassette.toolCalls().get(0).eager(),
                "Streaming ReplayLlmProvider must trigger RFC-016 eager tool execution offline!");

        // 2. Chaos FaultInjector: error on call #1, exception on call #2, success on call #3
        FaultInjector chaosErrors = FaultInjector.builder()
                .returnError("flaky_api", 1, "503 Service Unavailable")
                .throwException("flaky_api", 2, () -> new IllegalStateException("connection reset"))
                .build();

        ReplayToolInterceptor chaosReplay = ReplayToolInterceptor.builder()
                .stub("flaky_api", "{\"id\":1}", ToolResult.ok("recovered-ok"))
                .faultInjector(chaosErrors)
                .build();

        AgentTool flakyApi = simpleTool("flaky_api", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("unreachable"));
        ReplayLlmProvider retryModel = ReplayLlmProvider.builder()
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("f1", "flaky_api", "{\"id\":1}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("f2", "flaky_api", "{\"id\":1}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("f3", "flaky_api", "{\"id\":1}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .addResponse(new ChatResponse(Message.AssistantMessage.text("Recovered on 3rd try"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .build();

        List<AgentEvent.ToolCallFinished> chaosToolEvents = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(retryModel)
                .model(MODEL)
                .tool(flakyApi)
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolInterceptor(chaosReplay)
                .eventListener((ctx, ev) -> {
                    if (ev instanceof AgentEvent.ToolCallFinished tcf) {
                        chaosToolEvents.add(tcf);
                    }
                })
                .build()) {
            RunResult res = rt.openSession("chaos-retry", Principal.anonymous()).prompt("call flaky");
            assertEquals("Recovered on 3rd try", res.finalText());
        }
        assertEquals(3, chaosToolEvents.size());
        assertTrue(chaosToolEvents.get(0).isError());
        assertTrue(chaosToolEvents.get(0).outputPreview().contains("503"));
        assertTrue(chaosToolEvents.get(1).isError());
        assertTrue(chaosToolEvents.get(1).outputPreview().contains("connection reset"));
        assertFalse(chaosToolEvents.get(2).isError());
        assertEquals("recovered-ok", chaosToolEvents.get(2).outputPreview());

        // 3. Chaos FaultInjector: injected delay + cooperative AbortSignal cancellation race
        CountDownLatch delayEntered = new CountDownLatch(1);
        FaultInjector delayFault = FaultInjector.builder()
                .custom("slow_tool", 1, (inv, idx) -> {
                    delayEntered.countDown();
                    return java.util.Optional.empty();
                })
                .delay("slow_tool", 1, Duration.ofSeconds(5))
                .build();
        ReplayToolInterceptor slowReplay = ReplayToolInterceptor.builder()
                .stub("slow_tool", "{}", ToolResult.ok("too-late"))
                .faultInjector(delayFault)
                .build();
        AgentTool slowTool = simpleTool("slow_tool", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("never"));

        ReplayLlmProvider slowLlm = ReplayLlmProvider.builder()
                .addResponse(new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("s1", "slow_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .build();

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(slowLlm)
                .model(MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolInterceptor(slowReplay)
                .build()) {
            AgentSession session = rt.openSession("chaos-abort", Principal.anonymous());
            Thread aborter = HuskyExecutors.startThread(() -> {
                try {
                    if (delayEntered.await(2, TimeUnit.SECONDS)) {
                        session.abort("chaos timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            long start = System.currentTimeMillis();
            RunResult aborted = session.prompt("run slow");
            long elapsed = System.currentTimeMillis() - start;
            aborter.join(2_000);
            assertEquals(RunTerminationReason.ABORTED, aborted.terminationReason());
            assertTrue(elapsed < 2_000, "Abort must interrupt injected delay cooperatively, elapsed=" + elapsed + "ms");
        }
    }

    private static AgentTool simpleTool(
            String name,
            ToolExecutionMode mode,
            java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
    ) {
        ToolSpec spec = new ToolSpec(name, name, JsonNodeFactory.instance.objectNode().put("type", "object"));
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
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
