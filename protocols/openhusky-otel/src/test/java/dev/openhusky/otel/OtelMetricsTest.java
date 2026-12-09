package dev.openhusky.otel;

import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.gateway.RetryInterceptor;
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
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.DoublePointData;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class OtelMetricsTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4o-metrics",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    private static final Set<String> FORBIDDEN_ATTRIBUTE_KEYS = Set.of(
            "openhusky.session.id",
            "gen_ai.conversation.id",
            "openhusky.run.id",
            "gen_ai.tool.call.id",
            "openhusky.principal.id",
            "openhusky.tenant.id",
            "approval_id",
            "openhusky.trajectory.id",
            "openhusky.trajectory.uri"
    );

    private static final class TestOtelHarness implements AutoCloseable {
        final InMemoryMetricReader metricReader = InMemoryMetricReader.create();
        final SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(metricReader)
                .build();
        final SdkTracerProvider tracerProvider = SdkTracerProvider.builder().build();
        final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setMeterProvider(meterProvider)
                .setTracerProvider(tracerProvider)
                .build();

        Collection<MetricData> collect() {
            return metricReader.collectAllMetrics();
        }

        @Override
        public void close() {
            sdk.close();
        }
    }

    @Test
    void legacyConfigConstructorsCompileAndDefaultMetricsEnabledTrue() {
        OpenHuskyOtelConfig cfg4 = new OpenHuskyOtelConfig("agent-4", true, true, true);
        assertTrue(cfg4.metricsEnabled());
        assertEquals(OpenHuskyOtelConfig.ContentCaptureMode.SPAN_ONLY, cfg4.contentCaptureMode());

        OpenHuskyOtelConfig cfg7 = new OpenHuskyOtelConfig(
                "agent-7", false, true, false,
                OpenHuskyOtelConfig.ContentCaptureMode.EVENT_ONLY, 2048, id -> "uri://" + id);
        assertTrue(cfg7.metricsEnabled());
        assertFalse(cfg7.emitLegacyGenAiSystem());

        OpenHuskyOtelConfig cfg8 = OpenHuskyOtelConfig.builder()
                .agentName("agent-8")
                .metricsEnabled(false)
                .build();
        assertFalse(cfg8.metricsEnabled());
    }

    @Test
    void recordsGenAiTokensDurationTtftRetryAndLegacySystemFlag() {
        try (TestOtelHarness otel = new TestOtelHarness()) {
            AtomicInteger attempt = new AtomicInteger();
            LlmProvider provider = (req, sig, onEvent) -> {
                int idx = attempt.incrementAndGet();
                if (idx == 1) {
                    throw new RateLimitException("429 Too Many Requests", "openai", "", Duration.ofMillis(1), null);
                }
                if (onEvent != null) {
                    onEvent.accept(new StreamEvent.TextDelta("Hello "));
                    onEvent.accept(new StreamEvent.TextDelta("world"));
                }
                return new ChatResponse(
                        Message.AssistantMessage.text("Hello world"),
                        StopReason.END_TURN,
                        new TokenUsage(120, 45, 30, 15),
                        "gpt-4o-2025"
                );
            };

            LlmClient client = new LlmClient(provider, List.of(
                    OpenHuskyOtel.llmInterceptor(
                            otel.sdk,
                            OpenHuskyOtelConfig.builder()
                                    .agentName("standalone-agent")
                                    .emitLegacyGenAiSystem(true)
                                    .build()),
                    RetryInterceptor.builder()
                            .maxRetries(2)
                            .initialBackoff(Duration.ofMillis(1))
                            .maxBackoff(Duration.ofMillis(5))
                            .jitterFactor(0.0)
                            .build()
            ));

            ChatResponse res = client.complete(ChatRequest.builder(MODEL)
                    .messages(List.of(Message.UserMessage.of("hi")))
                    .build(), AbortSignal.none());
            assertEquals("Hello world", res.message().plainText());

            Collection<MetricData> metrics = otel.collect();
            assertStrictLowCardinality(metrics);

            MetricData tokens = findMetric(metrics, "gen_ai.client.token.usage");
            List<HistogramPointData> tokenPoints = tokens.getHistogramData().getPoints().stream().toList();
            assertEquals(4, tokenPoints.size());
            assertTokenPoint(tokenPoints, "input", 120L);
            assertTokenPoint(tokenPoints, "output", 45L);
            assertTokenPoint(tokenPoints, "cache_read", 30L);
            assertTokenPoint(tokenPoints, "cache_creation", 15L);
            assertEquals(
                    List.of(1.0, 4.0, 16.0, 64.0, 256.0, 1024.0, 4096.0, 16384.0, 65536.0,
                            262144.0, 1048576.0, 4194304.0, 16777216.0, 67108864.0),
                    tokenPoints.get(0).getBoundaries()
            );

            MetricData duration = findMetric(metrics, "gen_ai.client.operation.duration");
            HistogramPointData durPoint = duration.getHistogramData().getPoints().iterator().next();
            assertEquals(1L, durPoint.getCount());
            assertEquals("openai", durPoint.getAttributes().get(AttributeKey.stringKey("gen_ai.provider.name")));
            assertEquals("openai", durPoint.getAttributes().get(AttributeKey.stringKey("gen_ai.system")));
            assertEquals("gpt-4o-metrics", durPoint.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model")));
            assertEquals("gpt-4o-2025", durPoint.getAttributes().get(AttributeKey.stringKey("gen_ai.response.model")));
            assertEquals("standalone-agent", durPoint.getAttributes().get(AttributeKey.stringKey("gen_ai.agent.name")));
            assertNull(durPoint.getAttributes().get(AttributeKey.stringKey("error.type")));

            MetricData ttft = findMetric(metrics, "gen_ai.client.operation.time_to_first_chunk");
            HistogramPointData ttftPoint = ttft.getHistogramData().getPoints().iterator().next();
            assertEquals(1L, ttftPoint.getCount());
            assertTrue(ttftPoint.getSum() <= durPoint.getSum() + 0.001);

            MetricData retries = findMetric(metrics, "openhusky.llm.retries");
            LongPointData retryPoint = retries.getLongSumData().getPoints().iterator().next();
            assertEquals(1L, retryPoint.getValue());
            assertEquals("rate_limit", retryPoint.getAttributes().get(AttributeKey.stringKey("openhusky.retry.reason")));
        }

        // Fast-fail pre-chunk error MUST NOT emit time_to_first_chunk, MUST emit operation.duration with error.type
        try (TestOtelHarness otel = new TestOtelHarness()) {
            LlmProvider failingProvider = (req, sig, onEvent) -> {
                throw new IllegalStateException("pre-stream 400");
            };
            LlmClient client = new LlmClient(failingProvider, List.of(
                    OpenHuskyOtel.llmInterceptor(
                            otel.sdk,
                            OpenHuskyOtelConfig.builder().emitLegacyGenAiSystem(false).build())
            ));
            assertThrows(IllegalStateException.class, () -> client.complete(ChatRequest.builder(MODEL)
                    .messages(List.of(Message.UserMessage.of("fail")))
                    .build(), AbortSignal.none()));

            Collection<MetricData> metrics = otel.collect();
            assertFalse(metrics.stream().anyMatch(m -> "gen_ai.client.operation.time_to_first_chunk".equals(m.getName())));
            MetricData duration = findMetric(metrics, "gen_ai.client.operation.duration");
            HistogramPointData p = duration.getHistogramData().getPoints().iterator().next();
            assertEquals(IllegalStateException.class.getName(), p.getAttributes().get(AttributeKey.stringKey("error.type")));
            assertNull(p.getAttributes().get(AttributeKey.stringKey("gen_ai.system")));
        }
    }

    @Test
    void recordsToolOutcomesEagerFlagAndRuntimeMetricsWithoutDoubleCounting() {
        try (TestOtelHarness otel = new TestOtelHarness()) {
            AtomicInteger step = new AtomicInteger();
            LlmProvider provider = (req, sig, onEvent) -> {
                int s = step.incrementAndGet();
                if (s == 1) {
                    ContentBlock.ToolCallBlock okCall = new ContentBlock.ToolCallBlock("c1", "ok_tool", "{}");
                    if (onEvent != null) {
                        onEvent.accept(new StreamEvent.ToolCallEnd(0, okCall));
                    }
                    return new ChatResponse(
                            new Message.AssistantMessage(List.of(
                                    okCall,
                                    new ContentBlock.ToolCallBlock("c2", "err_tool", "{}"),
                                    new ContentBlock.ToolCallBlock("c3", "boom_tool", "{}")
                            ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, new TokenUsage(10, 10, 0, 0), MODEL.id());
                }
                return new ChatResponse(
                        Message.AssistantMessage.text("done"),
                        StopReason.END_TURN, new TokenUsage(20, 5, 0, 0), MODEL.id());
            };

            LlmClient clientWithStandaloneOtel = new LlmClient(provider, List.of(
                    OpenHuskyOtel.llmInterceptor(otel.sdk)
            ));

            AgentRuntime.Builder builder = AgentRuntime.builder()
                    .llmClient(clientWithStandaloneOtel)
                    .model(MODEL)
                    .eagerToolExecution(true)
                    .tool(tool("ok_tool", ToolExecutionMode.PARALLEL_SAFE, (c, a) -> ToolResult.ok("yay")))
                    .tool(tool("err_tool", ToolExecutionMode.SEQUENTIAL, (c, a) -> ToolResult.error("bad input")))
                    .tool(tool("boom_tool", ToolExecutionMode.SEQUENTIAL, (c, a) -> {
                        throw new RuntimeException("kaboom");
                    }))
                    .permissionPolicy(PermissionPolicy.allowAll());

            OpenHuskyOtel.install(builder, otel.sdk, OpenHuskyOtelConfig.builder().agentName("tool-bot").build());
            try (AgentRuntime rt = builder.build()) {
                RunResult res = rt.openSession("s-tools", Principal.of("u1", "t1")).prompt("run tools");
                assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
            }

            Collection<MetricData> metrics = otel.collect();
            assertStrictLowCardinality(metrics);

            // Zero double counting: 2 LLM steps total -> operation.duration count == 2 (not 4!)
            MetricData opDur = findMetric(metrics, "gen_ai.client.operation.duration");
            long totalStepCalls = opDur.getHistogramData().getPoints().stream()
                    .mapToLong(HistogramPointData::getCount).sum();
            assertEquals(2L, totalStepCalls);

            MetricData toolCalls = findMetric(metrics, "openhusky.tool.calls");
            assertToolCallCount(toolCalls, "ok_tool", "ok", true, 1L);
            assertToolCallCount(toolCalls, "err_tool", "tool_error", false, 1L);
            assertToolCallCount(toolCalls, "boom_tool", "exception", false, 1L);

            MetricData toolDur = findMetric(metrics, "openhusky.tool.execution.duration");
            assertEquals(3L, toolDur.getHistogramData().getPoints().stream()
                    .mapToLong(HistogramPointData::getCount).sum());

            MetricData runCompleted = findMetric(metrics, "openhusky.run.completed");
            LongPointData rcPoint = runCompleted.getLongSumData().getPoints().iterator().next();
            assertEquals(1L, rcPoint.getValue());
            assertEquals("COMPLETED", rcPoint.getAttributes().get(AttributeKey.stringKey("openhusky.termination.reason")));
        }
    }

    @Test
    void pendingApprovalsDrainToExactZeroAcrossApproveDenyAbortExceptionSuspendAndCrossPodResume() throws Exception {
        try (TestOtelHarness otel = new TestOtelHarness()) {
            // 1. Approve & 2. Deny in-process
            for (boolean approve : List.of(true, false)) {
                AtomicInteger step = new AtomicInteger();
                LlmProvider provider = (req, sig, onEvent) -> {
                    if (step.incrementAndGet() == 1) {
                        return new ChatResponse(
                                new Message.AssistantMessage(
                                        List.of(new ContentBlock.ToolCallBlock("c-" + approve, "write_op", "{}")),
                                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                                StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
                    }
                    return new ChatResponse(Message.AssistantMessage.text("ok"),
                            StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
                };
                AgentRuntime.Builder b = AgentRuntime.builder()
                        .provider(provider)
                        .model(MODEL)
                        .tool(writeTool("write_op"))
                        .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_op").build())
                        .approvalHandler((req, sig) -> {
                            try {
                                Thread.sleep(15);
                            } catch (InterruptedException ignored) {}
                            return approve ? ApprovalDecision.approveOnce() : ApprovalDecision.reject("nope");
                        });
                OpenHuskyOtel.install(b, otel.sdk, OpenHuskyOtelConfig.builder().agentName("hitl-bot").build());
                try (AgentRuntime rt = b.build()) {
                    rt.openSession("s-hitl-" + approve, Principal.anonymous()).prompt("go");
                }
            }

            // 3. Run abort while waiting on approval -> RunFinished drains pending to 0
            CountDownLatch waitingOnApproval = new CountDownLatch(1);
            LlmProvider abortProvider = (req, sig, onEvent) -> new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c-abort", "write_op", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
            AgentRuntime.Builder abortBuilder = AgentRuntime.builder()
                    .provider(abortProvider)
                    .model(MODEL)
                    .tool(writeTool("write_op"))
                    .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_op").build())
                    .approvalHandler((req, sig) -> {
                        waitingOnApproval.countDown();
                        while (!sig.isAborted()) {
                            try {
                                Thread.sleep(10);
                            } catch (InterruptedException ignored) {
                                break;
                            }
                        }
                        return ApprovalDecision.reject("aborted");
                    });
            OpenHuskyOtel.install(abortBuilder, otel.sdk, OpenHuskyOtelConfig.builder().agentName("hitl-bot").build());
            try (AgentRuntime rt = abortBuilder.build()) {
                AgentSession session = rt.openSession("s-abort", Principal.anonymous());
                Thread aborter = new Thread(() -> {
                    try {
                        assertTrue(waitingOnApproval.await(5, TimeUnit.SECONDS));
                        session.abort("test abort");
                    } catch (InterruptedException ignored) {}
                });
                aborter.start();
                RunResult res = session.prompt("go");
                aborter.join(5000);
                assertEquals(RunTerminationReason.ABORTED, res.terminationReason());
            }

            // 4. ApprovalMode.SUSPEND (ApprovalRequested without ApprovalResolved) -> RunFinished drains pending to 0
            InMemorySessionStore sharedStore = new InMemorySessionStore();
            LlmProvider suspendProvider = (req, sig, onEvent) -> new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c-susp", "write_op", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
            AgentRuntime.Builder suspendBuilder = AgentRuntime.builder()
                    .provider(suspendProvider)
                    .model(MODEL)
                    .sessionStore(sharedStore)
                    .tool(writeTool("write_op"))
                    .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_op").build());
            OpenHuskyOtel.install(suspendBuilder, otel.sdk, OpenHuskyOtelConfig.builder().agentName("hitl-bot").build());
            String approvalId;
            try (AgentRuntime rt = suspendBuilder.build()) {
                RunResult res = rt.openSession("s-suspend", Principal.anonymous())
                        .prompt("go", RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build(), null);
                assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, res.terminationReason());
                approvalId = res.pendingApproval().orElseThrow().approvalId();
            }

            // 5. Cross-Pod ApprovalResolved on Pod B (no prior ApprovalRequested on Pod B) must NOT go negative!
            try (TestOtelHarness podB = new TestOtelHarness()) {
                AtomicInteger podBStep = new AtomicInteger();
                LlmProvider podBProvider = (req, sig, onEvent) -> {
                    if (podBStep.incrementAndGet() == 1) {
                        return new ChatResponse(Message.AssistantMessage.text("resumed ok"),
                                StopReason.END_TURN, new TokenUsage(15, 5, 0, 0), MODEL.id());
                    }
                    return new ChatResponse(Message.AssistantMessage.text("ok"),
                            StopReason.END_TURN, new TokenUsage(15, 5, 0, 0), MODEL.id());
                };
                AgentRuntime.Builder podBBuilder = AgentRuntime.builder()
                        .provider(podBProvider)
                        .model(MODEL)
                        .sessionStore(sharedStore)
                        .tool(writeTool("write_op"))
                        .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_op").build());
                OpenHuskyOtel.install(podBBuilder, podB.sdk, OpenHuskyOtelConfig.builder().agentName("hitl-bot").build());
                try (AgentRuntime rt = podBBuilder.build()) {
                    RunResult res = rt.openSession("s-suspend", Principal.anonymous())
                            .resumeApproval(approvalId, ApprovalDecision.approveOnce());
                    assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
                }
                Collection<MetricData> podBMetrics = podB.collect();
                assertFalse(podBMetrics.stream().anyMatch(m -> "openhusky.hitl.approvals.pending".equals(m.getName())));
                MetricData podBWait = findMetric(podBMetrics, "openhusky.hitl.approval.wait.duration");
                assertTrue(podBWait.getHistogramData().getPoints().stream()
                        .mapToLong(HistogramPointData::getCount).sum() >= 1L);
            }

            // 6. Synthetic RunFinished drain after exception during approval
            OtelRunState syntheticState = new OtelRunState(
                    otel.sdk.getTracer(OpenHuskyOtel.INSTRUMENTATION_NAME),
                    OtelMetrics.create(otel.sdk.getMeter(OpenHuskyOtel.INSTRUMENTATION_NAME),
                            OpenHuskyOtelConfig.builder().agentName("hitl-bot").build()),
                    OpenHuskyOtelConfig.builder().agentName("hitl-bot").build());
            EventContext ectx = new EventContext("s-err", Principal.anonymous(), MODEL);
            syntheticState.onEvent(ectx, new AgentEvent.RunStarted("s-err", "r-err", Instant.now(), Map.of()));
            syntheticState.onEvent(ectx, new AgentEvent.ApprovalRequested(
                    "s-err", "r-err", "ap-err", "tc-err", "write_op", "{}", "reason", Instant.now()));
            syntheticState.onEvent(ectx, new AgentEvent.RunError("s-err", "r-err", "boom", new RuntimeException("boom"), Instant.now()));
            syntheticState.onEvent(ectx, new AgentEvent.RunFinished(
                    "s-err", "r-err", StopReason.ERROR, RunTerminationReason.ERROR, TokenUsage.ZERO, 5L, null, Instant.now()));

            Collection<MetricData> metrics = otel.collect();
            assertStrictLowCardinality(metrics);

            MetricData pending = findMetric(metrics, "openhusky.hitl.approvals.pending");
            long sumPending = pending.getLongSumData().getPoints().stream()
                    .mapToLong(LongPointData::getValue).sum();
            assertEquals(0L, sumPending, "Pending approvals gauge MUST drain to exact 0");

            MetricData wait = findMetric(metrics, "openhusky.hitl.approval.wait.duration");
            List<HistogramPointData> waitPoints = wait.getHistogramData().getPoints().stream().toList();
            assertEquals(2, waitPoints.size());
            assertTrue(waitPoints.stream().anyMatch(p ->
                    Boolean.TRUE.equals(p.getAttributes().get(AttributeKey.booleanKey("openhusky.approval.approved")))
                            && p.getSum() >= 0.01));
            assertTrue(waitPoints.stream().anyMatch(p ->
                    Boolean.FALSE.equals(p.getAttributes().get(AttributeKey.booleanKey("openhusky.approval.approved")))));
        }
    }

    @Test
    void recordsGuardrailDoomLoopQuotaAndNormalizedRetryReasonBuckets() {
        try (TestOtelHarness otel = new TestOtelHarness()) {
            // 1. DoomLoopDetected via runtime
            AtomicInteger step = new AtomicInteger();
            LlmProvider loopProvider = (req, sig, onEvent) -> {
                if (step.incrementAndGet() <= 3) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("c" + step.get(), "spin_tool", "{\"x\":1}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, new TokenUsage(5, 5, 0, 0), MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("stopped"),
                        StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), MODEL.id());
            };
            AgentRuntime.Builder doomBuilder = AgentRuntime.builder()
                    .provider(loopProvider)
                    .model(MODEL)
                    .tool(tool("spin_tool", ToolExecutionMode.SEQUENTIAL, (c, a) -> ToolResult.ok("ok")))
                    .stepInterceptor(DoomLoopGuardInterceptor.builder().nudgeThreshold(2).breakThreshold(3).build())
                    .permissionPolicy(PermissionPolicy.allowAll());
            OpenHuskyOtel.install(doomBuilder, otel.sdk, OpenHuskyOtelConfig.builder().agentName("gov-bot").build());
            try (AgentRuntime rt = doomBuilder.build()) {
                rt.openSession("s-doom", Principal.anonymous()).prompt("spin");
            }

            // 2. GuardrailTriggered via runtime
            AgentRuntime.Builder guardBuilder = AgentRuntime.builder()
                    .provider((req, sig, onEvent) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                            StopReason.END_TURN, new TokenUsage(1, 1, 0, 0), MODEL.id()))
                    .model(MODEL)
                    .inputGuardrail(ctx -> InputGuardrail.Result.block("PII_PHONE", "secret-13800001111", "blocked"));
            OpenHuskyOtel.install(guardBuilder, otel.sdk, OpenHuskyOtelConfig.builder().agentName("gov-bot").build());
            try (AgentRuntime rt = guardBuilder.build()) {
                rt.openSession("s-guard", Principal.anonymous()).prompt("13800001111");
            }

            // 3. QuotaExceeded via runtime
            AgentRuntime.Builder quotaBuilder = AgentRuntime.builder()
                    .provider((req, sig, onEvent) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                            StopReason.END_TURN, new TokenUsage(1, 1, 0, 0), MODEL.id()))
                    .model(MODEL)
                    .quotaPolicy(new QuotaPolicy() {
                        @Override public QuotaLease acquireRun(RunQuotaRequest req) { return QuotaPolicy.unlimited().acquireRun(req); }
                        @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                            return StepQuotaDecision.deny("RPM", "rpm exceeded", Duration.ofSeconds(5));
                        }
                    });
            OpenHuskyOtel.install(quotaBuilder, otel.sdk, OpenHuskyOtelConfig.builder().agentName("gov-bot").build());
            try (AgentRuntime rt = quotaBuilder.build()) {
                rt.openSession("s-quota", Principal.anonymous()).prompt("hi");
            }

            // 4. Retry bucket normalization
            assertEquals("rate_limit", OtelMetrics.classifyRetryReason("429 Too Many Requests"));
            assertEquals("server_error", OtelMetrics.classifyRetryReason("503 Service Unavailable"));
            assertEquals("timeout", OtelMetrics.classifyRetryReason("Read timed out"));
            assertEquals("network", OtelMetrics.classifyRetryReason("SocketException: Connection reset"));
            assertEquals("other", OtelMetrics.classifyRetryReason("Unexpected empty body"));

            OtelMetrics direct = OtelMetrics.create(
                    otel.sdk.getMeter(OpenHuskyOtel.INSTRUMENTATION_NAME),
                    OpenHuskyOtelConfig.builder().agentName("gov-bot").build());
            direct.recordLlmRetry(MODEL, "503 Service Unavailable for https://secret-host?token=abc");
            direct.recordGuardrailTriggered(
                    GuardrailDirection.OUTPUT.name(), GuardrailAction.MODIFY.name(), "Redactor", "");

            Collection<MetricData> metrics = otel.collect();
            assertStrictLowCardinality(metrics);

            MetricData doom = findMetric(metrics, "openhusky.guardrail.doom_loop.count");
            LongPointData doomPt = doom.getLongSumData().getPoints().iterator().next();
            assertEquals(1L, doomPt.getValue());
            assertEquals("spin_tool", doomPt.getAttributes().get(AttributeKey.stringKey("gen_ai.tool.name")));

            MetricData guard = findMetric(metrics, "openhusky.guardrail.triggered.count");
            assertEquals(2L, guard.getLongSumData().getPoints().stream().mapToLong(LongPointData::getValue).sum());
            assertTrue(guard.getLongSumData().getPoints().stream()
                    .anyMatch(p -> "UNKNOWN".equals(p.getAttributes().get(AttributeKey.stringKey("openhusky.guardrail.code")))));

            MetricData quota = findMetric(metrics, "openhusky.quota.exceeded.count");
            LongPointData quotaPt = quota.getLongSumData().getPoints().iterator().next();
            assertEquals("RPM", quotaPt.getAttributes().get(AttributeKey.stringKey("openhusky.quota.type")));

            MetricData retries = findMetric(metrics, "openhusky.llm.retries");
            LongPointData retryPt = retries.getLongSumData().getPoints().iterator().next();
            assertEquals("server_error", retryPt.getAttributes().get(AttributeKey.stringKey("openhusky.retry.reason")));
        }
    }

    @Test
    void metricsDisabledEmitsZeroMetrics() {
        try (TestOtelHarness otel = new TestOtelHarness()) {
            LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                    Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN, new TokenUsage(50, 25, 10, 5), MODEL.id());
            AgentRuntime.Builder builder = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL);
            OpenHuskyOtel.install(builder, otel.sdk, OpenHuskyOtelConfig.builder()
                    .agentName("quiet-bot")
                    .metricsEnabled(false)
                    .build());
            try (AgentRuntime rt = builder.build()) {
                rt.openSession("s-disabled", Principal.anonymous()).prompt("hi");
            }
            assertTrue(otel.collect().isEmpty(), "metricsEnabled=false must emit zero metrics");
        }
    }

    private static MetricData findMetric(Collection<MetricData> metrics, String name) {
        return metrics.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metric: " + name + ", actual="
                        + metrics.stream().map(MetricData::getName).toList()));
    }

    private static void assertTokenPoint(List<HistogramPointData> points, String tokenType, long expectedSum) {
        HistogramPointData match = points.stream()
                .filter(p -> tokenType.equals(p.getAttributes().get(AttributeKey.stringKey("gen_ai.token.type"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing token.type=" + tokenType));
        assertEquals(expectedSum, match.getSum());
    }

    private static void assertToolCallCount(MetricData toolCalls, String toolName, String outcome, boolean eager, long expected) {
        LongPointData match = toolCalls.getLongSumData().getPoints().stream()
                .filter(p -> toolName.equals(p.getAttributes().get(AttributeKey.stringKey("gen_ai.tool.name")))
                        && outcome.equals(p.getAttributes().get(AttributeKey.stringKey("openhusky.tool.outcome")))
                        && Boolean.valueOf(eager).equals(p.getAttributes().get(AttributeKey.booleanKey("openhusky.tool.eager"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing tool call point for " + toolName + "/" + outcome));
        assertEquals(expected, match.getValue());
    }

    private static void assertStrictLowCardinality(Collection<MetricData> metrics) {
        for (MetricData metric : metrics) {
            Collection<? extends PointData> points = switch (metric.getType()) {
                case HISTOGRAM -> metric.getHistogramData().getPoints();
                case LONG_SUM -> metric.getLongSumData().getPoints();
                case DOUBLE_SUM -> metric.getDoubleSumData().getPoints();
                case LONG_GAUGE -> metric.getLongGaugeData().getPoints();
                case DOUBLE_GAUGE -> metric.getDoubleGaugeData().getPoints();
                default -> List.of();
            };
            for (PointData point : points) {
                Attributes attrs = point.getAttributes();
                attrs.forEach((key, value) -> assertFalse(
                        FORBIDDEN_ATTRIBUTE_KEYS.contains(key.getKey()),
                        "Forbidden high-cardinality attribute '" + key.getKey() + "' on metric " + metric.getName()));
            }
        }
    }

    private static AgentTool tool(String name, ToolExecutionMode mode,
                                  java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec(name, name,
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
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

    private static AgentTool writeTool(String name) {
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec(name, name,
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("ok");
            }
        };
    }
}
