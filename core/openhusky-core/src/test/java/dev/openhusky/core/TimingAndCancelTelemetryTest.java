package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.CancelTiming;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TimingAndCancelTelemetryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("timing-model", 64_000, 4_096);

    @Test
    void recordsStepTtftGenerationAndTotalLatencyForStreamingAndNonStreamingSteps() {
        AtomicInteger call = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (call.incrementAndGet() == 1) {
                sleepQuietly(45);
                onEvent.accept(new StreamEvent.TextDelta("Hello "));
                sleepQuietly(45);
                onEvent.accept(new StreamEvent.TextDelta("world"));
                return new ChatResponse(Message.AssistantMessage.text("Hello world"),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            sleepQuietly(25);
            // Non-streaming response: no token events -> ttftMs == totalMs, generationMs == 0
            return new ChatResponse(Message.AssistantMessage.text("No stream"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build()) {
            AgentSession session = runtime.openSession("s-step-timing", Principal.anonymous());

            List<AgentEvent> events1 = new CopyOnWriteArrayList<>();
            RunResult res1 = session.prompt("streaming", events1::add);
            assertEquals(RunTerminationReason.COMPLETED, res1.terminationReason());
            assertNull(res1.cancelTiming());

            AgentEvent.StepFinished sf1 = events1.stream()
                    .filter(AgentEvent.StepFinished.class::isInstance)
                    .map(AgentEvent.StepFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertTrue(sf1.ttftMs() >= 30L, "Expected ttftMs >= 30ms, got " + sf1.ttftMs());
            assertTrue(sf1.generationMs() >= 30L, "Expected generationMs >= 30ms, got " + sf1.generationMs());
            assertEquals(sf1.totalMs(), sf1.ttftMs() + sf1.generationMs());

            List<AgentEvent> events2 = new CopyOnWriteArrayList<>();
            session.prompt("non-streaming", events2::add);
            AgentEvent.StepFinished sf2 = events2.stream()
                    .filter(AgentEvent.StepFinished.class::isInstance)
                    .map(AgentEvent.StepFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(sf2.totalMs(), sf2.ttftMs(), "Without token events, ttftMs must equal totalMs");
            assertEquals(0L, sf2.generationMs(), "Without token events, generationMs must be 0");
            assertTrue(sf2.totalMs() >= 15L);
        }
    }

    @Test
    void separatesApprovalWaitMsFromExecutionMsInBlockingAndSuspendModes() {
        AgentTool sensitiveTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("deploy", "deploy", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.SEQUENTIAL; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                sleepQuietly(40);
                return ToolResult.ok("deployed");
            }
        };

        // 1. BLOCKING mode
        AtomicInteger blockingStep = new AtomicInteger();
        LlmProvider blockingProvider = (req, sig, onEvent) -> {
            if (blockingStep.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-blk", "deploy", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done-blocking"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(blockingProvider)
                .model(MODEL)
                .tool(sensitiveTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("deploy").build())
                .approvalHandler((req, sig) -> {
                    sleepQuietly(70);
                    return ApprovalDecision.approveOnce();
                })
                .build()) {

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult res = runtime.openSession("s-blk-timing", Principal.anonymous()).prompt("deploy", events::add);
            assertEquals("done-blocking", res.finalText());

            AgentEvent.ToolCallFinished tcf = events.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertTrue(tcf.approvalWaitMs() >= 55L, "Expected approvalWaitMs >= 55ms, got " + tcf.approvalWaitMs());
            assertTrue(tcf.executionMs() >= 30L && tcf.executionMs() < 200L,
                    "Expected executionMs ~40ms excluding approval wait, got " + tcf.executionMs());
            assertTrue(tcf.durationMs() >= tcf.approvalWaitMs() + tcf.executionMs());
            assertFalse(tcf.eagerlyExecuted());
        }

        // 2. SUSPEND resume mode
        AtomicInteger suspendStep = new AtomicInteger();
        LlmProvider suspendProvider = (req, sig, onEvent) -> {
            if (suspendStep.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-sus", "deploy", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done-suspend"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(suspendProvider)
                .model(MODEL)
                .tool(sensitiveTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("deploy").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {

            AgentSession session = runtime.openSession("s-sus-timing", Principal.anonymous());
            RunResult suspended = session.prompt("deploy");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            sleepQuietly(65);
            List<AgentEvent> resumeEvents = new CopyOnWriteArrayList<>();
            RunResult resumed = session.resumeApproval(approvalId, ApprovalDecision.approveOnce(), resumeEvents::add);
            assertEquals("done-suspend", resumed.finalText());

            AgentEvent.ToolCallFinished tcf = resumeEvents.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertTrue(tcf.approvalWaitMs() >= 50L,
                    "SUSPEND resume approvalWaitMs must reflect wall time since PendingApprovalEntry.timestamp(): "
                            + tcf.approvalWaitMs());
            assertTrue(tcf.executionMs() >= 30L, "Expected executionMs >= 30ms, got " + tcf.executionMs());
            assertFalse(tcf.eagerlyExecuted());
        }
    }

    @Test
    void recordsThreeStageCancelTimingOnAbortedRun() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        AgentTool blockingTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("wait_forever", "wait", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                toolEntered.countDown();
                while (!context.abortSignal().isAborted()) {
                    sleepQuietly(5);
                }
                sleepQuietly(15);
                context.abortSignal().throwIfAborted();
                return ToolResult.ok("unreachable");
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("c-abort", "wait_forever", "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(blockingTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            AgentSession session = runtime.openSession("s-cancel-timing", Principal.anonymous());
            Thread aborter = HuskyExecutors.startThread(() -> {
                try {
                    if (toolEntered.await(2, TimeUnit.SECONDS)) {
                        session.abort("user cancel");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = session.prompt("start", events::add);
            aborter.join(2000);

            assertEquals(RunTerminationReason.ABORTED, result.terminationReason());
            CancelTiming timing = result.cancelTiming();
            assertNotNull(timing, "Aborted RunResult must carry CancelTiming");
            assertTrue(result.cancelTimingOptional().isPresent());
            assertFalse(timing.outputStoppedAt().isBefore(timing.cancelAcceptedAt()),
                    "outputStoppedAt must be >= cancelAcceptedAt");
            assertFalse(timing.cleanupCompletedAt().isBefore(timing.outputStoppedAt()),
                    "cleanupCompletedAt must be >= outputStoppedAt");
            assertTrue(timing.stopLatencyMs() >= 0L);
            assertTrue(timing.cleanupLatencyMs() >= 0L);

            AgentEvent.RunFinished runFinished = events.stream()
                    .filter(AgentEvent.RunFinished.class::isInstance)
                    .map(AgentEvent.RunFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(timing, runFinished.cancelTiming());
            assertEquals(RunTerminationReason.ABORTED, runFinished.terminationReason());
        }
    }

    @Test
    void doomLoopBreakMarksRunTerminationReasonAsNoProgress() {
        AtomicInteger callSeq = new AtomicInteger();
        LlmProvider loopingProvider = (req, sig, onEvent) -> {
            int n = callSeq.incrementAndGet();
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-" + n, "stuck_tool", "{\"q\":\"same\"}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool stuckTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("stuck_tool", "stuck", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("no progress");
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(loopingProvider)
                .model(MODEL)
                .tool(stuckTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .stepInterceptor(DoomLoopGuardInterceptor.builder().nudgeThreshold(2).breakThreshold(3).build())
                .maxStepsPerTurn(10)
                .build()) {

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = runtime.openSession("s-no-progress", Principal.anonymous()).prompt("loop", events::add);

            assertEquals(RunTerminationReason.NO_PROGRESS, result.terminationReason());
            assertEquals(StopReason.END_TURN, result.stopReason());
            assertTrue(result.finalText().contains("without making progress"));

            AgentEvent.RunFinished rf = events.stream()
                    .filter(AgentEvent.RunFinished.class::isInstance)
                    .map(AgentEvent.RunFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(RunTerminationReason.NO_PROGRESS, rf.terminationReason());
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
