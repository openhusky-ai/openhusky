package dev.openhusky.core.quota;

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
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class QuotaPolicyTest {

    private static final ModelSpec PRICED_MODEL = new ModelSpec(
            "priced-model", "mock", ModelSpec.Protocol.CUSTOM,
            32_000, 4_096, ModelSpec.Capabilities.full(),
            new ModelSpec.Pricing(10.0, 20.0, 0.0, 0.0));

    @Test
    void preRunAcquireRejectionThrowsBeforeRunStartedAndDoesNotCallReleaseRun() {
        AtomicInteger releaseCount = new AtomicInteger();
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());

        QuotaPolicy rejectingPolicy = new QuotaPolicy() {
            @Override
            public QuotaLease acquireRun(RunQuotaRequest request) {
                throw new QuotaExceededException("RPM", "Rate limit hit", Duration.ofSeconds(12));
            }
            @Override
            public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                releaseCount.incrementAndGet();
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simpleProvider("unused", new TokenUsage(10, 5, 0, 0)))
                .model(PRICED_MODEL)
                .quotaPolicy(rejectingPolicy)
                .build();
        try {
            AgentSession session = runtime.openSession("sess-pre-deny", Principal.anonymous());
            QuotaExceededException ex = assertThrows(QuotaExceededException.class,
                    () -> session.prompt("hello", events::add));
            assertEquals("RPM", ex.quotaType());
            assertEquals(Duration.ofSeconds(12), ex.retryAfter());
            assertTrue(events.isEmpty(), "No RunStarted/RunError/RunFinished may be emitted before acquireRun passes");
            assertEquals(0, releaseCount.get(), "releaseRun must NOT be called when acquireRun threw");
        } finally {
            runtime.close();
        }
    }

    @Test
    void stepThrottleResumesAndWakesImmediatelyOnAbortSignal() throws Exception {
        // 1. Throttle once (20ms), then Allow
        AtomicInteger checks = new AtomicInteger();
        QuotaPolicy throttleOnce = new QuotaPolicy() {
            @Override
            public QuotaLease acquireRun(RunQuotaRequest req) {
                return QuotaPolicy.unlimited().acquireRun(req);
            }
            @Override
            public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                if (checks.incrementAndGet() == 1) {
                    return StepQuotaDecision.throttle(Duration.ofMillis(20), "pacing");
                }
                return StepQuotaDecision.allow();
            }
        };
        AgentRuntime rt1 = AgentRuntime.builder()
                .provider(simpleProvider("throttled-ok", new TokenUsage(10, 5, 0, 0)))
                .model(PRICED_MODEL)
                .quotaPolicy(throttleOnce)
                .build();
        try {
            RunResult res = rt1.openSession("sess-thr-ok", Principal.anonymous()).prompt("hi");
            assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
            assertEquals("throttled-ok", res.finalText());
            assertEquals(2, checks.get());
        } finally {
            rt1.close();
        }

        // 2. Long throttle (30s) aborted externally -> wakes up immediately!
        CountDownLatch enteredThrottle = new CountDownLatch(1);
        QuotaPolicy longThrottle = new QuotaPolicy() {
            @Override
            public QuotaLease acquireRun(RunQuotaRequest req) {
                return QuotaPolicy.unlimited().acquireRun(req);
            }
            @Override
            public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                enteredThrottle.countDown();
                return StepQuotaDecision.throttle(Duration.ofSeconds(30), "long-wait");
            }
        };
        AgentRuntime rt2 = AgentRuntime.builder()
                .provider(simpleProvider("never", new TokenUsage(10, 5, 0, 0)))
                .model(PRICED_MODEL)
                .quotaPolicy(longThrottle)
                .build();
        try {
            AgentSession session = rt2.openSession("sess-thr-abort", Principal.anonymous());
            Thread aborter = new Thread(() -> {
                try {
                    assertTrue(enteredThrottle.await(5, TimeUnit.SECONDS));
                    Thread.sleep(30);
                    session.abort("cancel throttle");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            long start = System.nanoTime();
            aborter.start();
            RunResult res = session.prompt("hi");
            aborter.join(5000);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals(RunTerminationReason.ABORTED, res.terminationReason());
            assertTrue(elapsedMs < 3_000L, "Abort must interrupt throttle wait immediately, took " + elapsedMs + "ms");
        } finally {
            rt2.close();
        }
    }

    @Test
    void stepDenyEmitsQuotaExceededAndTerminatesWithQuotaExceeded() {
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        List<QuotaPolicy.RunUsageSummary> released = new CopyOnWriteArrayList<>();

        QuotaPolicy stepDeny = new QuotaPolicy() {
            @Override
            public QuotaLease acquireRun(RunQuotaRequest req) {
                return QuotaPolicy.unlimited().acquireRun(req);
            }
            @Override
            public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                return StepQuotaDecision.deny("TPM", "Tokens per minute exceeded", Duration.ofSeconds(15));
            }
            @Override
            public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                released.add(summary);
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simpleProvider("never", new TokenUsage(10, 5, 0, 0)))
                .model(PRICED_MODEL)
                .quotaPolicy(stepDeny)
                .build();
        try {
            RunResult res = runtime.openSession("sess-step-deny", Principal.anonymous()).prompt("hi", events::add);
            assertEquals(RunTerminationReason.QUOTA_EXCEEDED, res.terminationReason());
            assertEquals(StopReason.MAX_TOKENS, res.stopReason());
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.QuotaExceeded qe
                    && "TPM".equals(qe.quotaType())
                    && Duration.ofSeconds(15).equals(qe.retryAfter())));
            assertEquals(1, released.size());
            assertEquals(RunTerminationReason.QUOTA_EXCEEDED, released.get(0).terminationReason());
        } finally {
            runtime.close();
        }
    }

    @Test
    void recordStepUsageReportsProviderUsageAndEstimatedFallbackOnBlockedStream() {
        List<QuotaPolicy.StepUsageReport> reports = new CopyOnWriteArrayList<>();
        QuotaPolicy recorder = new QuotaPolicy() {
            @Override public QuotaLease acquireRun(RunQuotaRequest req) { return QuotaPolicy.unlimited().acquireRun(req); }
            @Override public void recordStepUsage(QuotaLease lease, StepUsageReport report) { reports.add(report); }
        };

        // 1. Normal step -> provider usage, estimated=false, abortedOrBlocked=false, cost > 0
        AgentRuntime rtNormal = AgentRuntime.builder()
                .provider(simpleProvider("normal answer", new TokenUsage(1000, 500, 0, 0)))
                .model(PRICED_MODEL)
                .quotaPolicy(recorder)
                .build();
        try {
            rtNormal.openSession("sess-u1", Principal.anonymous()).prompt("hello world");
            assertEquals(1, reports.size());
            QuotaPolicy.StepUsageReport r = reports.get(0);
            assertFalse(r.estimated());
            assertFalse(r.abortedOrBlocked());
            assertEquals(1000, r.usage().inputTokens());
            assertEquals(500, r.usage().outputTokens());
            // 1000 * $10/1M + 500 * $20/1M = 0.01 + 0.01 = 0.02
            assertEquals(0.02, r.costUsd(), 1e-6);
        } finally {
            rtNormal.close();
        }

        // 2. Output guardrail aborts mid-stream -> 0 provider usage -> TokenEstimator fallback (estimated=true, abortedOrBlocked=true)
        reports.clear();
        AgentRuntime rtBlocked = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        listener.accept(new StreamEvent.TextDelta("generated partial text before block"));
                        sig.throwIfAborted();
                        throw new AssertionError("Should have aborted");
                    }
                })
                .model(PRICED_MODEL)
                .quotaPolicy(recorder)
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        return OutputStreamGuardrail.ChunkAction.block("BLK", "blocked", "Refused", false);
                    }
                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            RunResult res = rtBlocked.openSession("sess-u2", Principal.anonymous()).prompt("some prompt text here");
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, res.terminationReason());
            assertEquals(1, reports.size());
            QuotaPolicy.StepUsageReport r = reports.get(0);
            assertTrue(r.estimated(), "Aborted/blocked stream without provider usage must use TokenEstimator fallback");
            assertTrue(r.abortedOrBlocked());
            assertTrue(r.usage().inputTokens() > 0);
            assertTrue(r.usage().outputTokens() > 0);
            assertTrue(r.costUsd() > 0.0);
        } finally {
            rtBlocked.close();
        }
    }

    @Test
    void releaseRunCalledUnconditionallyAcrossAllExitPaths() {
        List<RunTerminationReason> releasedReasons = new CopyOnWriteArrayList<>();
        QuotaPolicy tracker = new QuotaPolicy() {
            @Override public QuotaLease acquireRun(RunQuotaRequest req) { return QuotaPolicy.unlimited().acquireRun(req); }
            @Override public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
                releasedReasons.add(summary.terminationReason());
            }
        };

        // 1. SUSPENDED_WAITING_APPROVAL
        AgentTool writeTool = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("write_file", "write", ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("ok"); }
        };
        AgentRuntime rtSuspend = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        Message.AssistantMessage msg = new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc1", "write_file", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(5, 5, 0, 0), Map.of());
                        return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), req.model().id());
                    }
                })
                .model(PRICED_MODEL)
                .tool(writeTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApprovalForWrites().build())
                .approvalMode(ApprovalMode.SUSPEND)
                .quotaPolicy(tracker)
                .build();
        try {
            RunResult r = rtSuspend.openSession("sess-susp", Principal.anonymous()).prompt("do write");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, r.terminationReason());
        } finally {
            rtSuspend.close();
        }

        // 2. ERROR
        AgentRuntime rtError = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        throw new IllegalStateException("provider boom");
                    }
                })
                .model(PRICED_MODEL)
                .quotaPolicy(tracker)
                .build();
        try {
            assertThrows(IllegalStateException.class,
                    () -> rtError.openSession("sess-err", Principal.anonymous()).prompt("boom"));
        } finally {
            rtError.close();
        }

        assertEquals(List.of(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, RunTerminationReason.ERROR), releasedReasons);
    }

    @Test
    void subagentAndScheduleWakeupShareQuotaLedgerAndWakeupClassifiesQuotaAsTransient() {
        List<QuotaPolicy.RunQuotaRequest> seenRequests = new CopyOnWriteArrayList<>();
        AtomicBoolean rejectNext = new AtomicBoolean(false);
        QuotaPolicy sharedPolicy = req -> {
            seenRequests.add(req);
            if (rejectNext.get()) {
                throw new QuotaExceededException("RPM", "transient burst", Duration.ofSeconds(5));
            }
            return QuotaPolicy.unlimited().acquireRun(req);
        };

        InMemorySessionStore store = new InMemorySessionStore();
        AgentRuntime childRuntime = AgentRuntime.builder()
                .sessionStore(store)
                .provider(simpleProvider("child done", new TokenUsage(10, 5, 0, 0)))
                .model(PRICED_MODEL)
                .quotaPolicy(sharedPolicy)
                .build();

        SubagentTool syncSubagent = SubagentTool.builder("helper", "helper subagent", childRuntime).build();
        AtomicInteger parentStep = new AtomicInteger();
        AgentRuntime parentRuntime = AgentRuntime.builder()
                .sessionStore(store)
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        if (parentStep.incrementAndGet() == 1) {
                            Message.AssistantMessage msg = new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("c1", "helper", "{\"task\":\"do work\"}")),
                                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of());
                            return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), req.model().id());
                        }
                        listener.accept(new StreamEvent.TextDelta("parent done"));
                        return new ChatResponse(
                                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("parent done")),
                                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), Map.of()),
                                StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), req.model().id());
                    }
                })
                .model(PRICED_MODEL)
                .tool(syncSubagent)
                .permissionPolicy(PermissionPolicy.failClosed().allowReadOnlyTools().build())
                .quotaPolicy(sharedPolicy)
                .build();

        BackgroundSubagentManager bgManager = BackgroundSubagentManager.builder(parentRuntime)
                .registerSubagent("bg_helper", childRuntime)
                .build();
        try {
            Principal tenantPrincipal = new Principal("u1", "tenant-shared", Map.of());
            AgentSession parentSession = parentRuntime.openSession("sess-parent", tenantPrincipal);
            RunResult res = parentSession.prompt("delegate please");
            assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());

            // Verify parent + sync subagent requests
            assertEquals(2, seenRequests.size());
            assertFalse(seenRequests.get(0).isSubagent());
            assertEquals("USER_PROMPT", seenRequests.get(0).triggerSource());
            assertTrue(seenRequests.get(1).isSubagent());
            assertEquals("SUBAGENT", seenRequests.get(1).triggerSource());
            assertEquals("sess-parent", seenRequests.get(1).parentSessionId());
            assertEquals(seenRequests.get(0).runId(), seenRequests.get(1).parentRunId());

            // Verify async BackgroundSubagentManager also propagates isSubagent & parentRunId
            ToolContext tc = new ToolContext("sess-parent", "parent-run-99", "tc-bg",
                    tenantPrincipal, AbortSignal.none(), ignored -> {}, Map.of(), Map.of());
            ToolResult bgResult = bgManager.launchOrWait(tc, "bg_helper", childRuntime, "bg work",
                    null, false, 3, 5,
                    dev.openhusky.core.subagent.SubagentDeliveryMode.QUIET,
                    dev.openhusky.core.subagent.ParentClosePolicy.DETACH);
            assertFalse(bgResult.isError());
            assertEquals(3, seenRequests.size());
            assertTrue(seenRequests.get(2).isSubagent());
            assertEquals("parent-run-99", seenRequests.get(2).parentRunId());
            assertEquals("SUBAGENT", seenRequests.get(2).triggerSource());

            // Verify SCHEDULE wakeup triggerSource AND QuotaExceededException -> FAILED_TRANSIENT!
            String schedSessionId = "sess-sched-wakeup";
            store.create(SessionHeader.builder(schedSessionId)
                    .tenantId("tenant-shared").principalId("u1").build());

            WakeupOutcome okOutcome = parentRuntime.deliverInjectAsync(schedSessionId, tenantPrincipal,
                    new RunControlPlane.Command.Inject(
                            UUID.randomUUID().toString(), schedSessionId, "tick",
                            ScheduleDispatcher.SOURCE_SCHEDULE, Map.of(), false, "system", Instant.now()),
                    true).join();
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, okOutcome.status());
            assertEquals("SCHEDULE", seenRequests.get(3).triggerSource());

            rejectNext.set(true);
            WakeupOutcome quotaTransient = parentRuntime.deliverInjectAsync(schedSessionId, tenantPrincipal,
                    new RunControlPlane.Command.Inject(
                            UUID.randomUUID().toString(), schedSessionId, "tick-2",
                            ScheduleDispatcher.SOURCE_SCHEDULE, Map.of(), false, "system", Instant.now()),
                    true).join();
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, quotaTransient.status(),
                    "QuotaExceededException on scheduled wakeup must be classified as FAILED_TRANSIENT for backoff retry");
        } finally {
            bgManager.close();
            parentRuntime.close();
            childRuntime.close();
        }
    }

    private static LlmProvider simpleProvider(String reply, TokenUsage usage) {
        return new LlmProvider() {
            @Override public String id() { return "mock"; }
            @Override
            public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                listener.accept(new StreamEvent.TextDelta(reply));
                Message.AssistantMessage msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(reply)), StopReason.END_TURN, usage, Map.of());
                return new ChatResponse(msg, StopReason.END_TURN, usage, req.model().id());
            }
        };
    }
}
