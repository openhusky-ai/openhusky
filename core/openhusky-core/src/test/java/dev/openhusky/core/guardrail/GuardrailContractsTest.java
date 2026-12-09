package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolContextKey;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class GuardrailContractsTest {

    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void stepInterceptorContextBackwardCompatibilityAnd8ArgPropagation() {
        ChatRequest dummyReq = ChatRequest.builder(TEST_MODEL)
                .messages(List.of(Message.UserMessage.of("hi")))
                .build();
        StepInterceptor.Context compat = new StepInterceptor.Context("s1", "r1", 1, dummyReq, ignored -> {});
        assertEquals(Principal.anonymous(), compat.principal());
        assertNotNull(compat.abortSignal());
        assertFalse(compat.abortSignal().isAborted());
        assertEquals(0, compat.turnIndex());
        assertSame(dummyReq, compat.withRequest(dummyReq).request());

        AtomicReference<StepInterceptor.Context> captured = new AtomicReference<>();
        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simpleProvider("hello"))
                .model(TEST_MODEL)
                .stepInterceptor((ctx, next) -> {
                    captured.set(ctx);
                    return next.proceed(ctx);
                })
                .build();
        try {
            Principal alice = new Principal("user-1", "tenant-a", Map.of());
            AgentSession session = runtime.openSession("sess-ctx", alice);
            RunResult result = session.prompt("test");
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertNotNull(captured.get());
            assertEquals(alice, captured.get().principal());
            assertNotNull(captured.get().abortSignal());
            assertEquals(1, captured.get().turnIndex());
            assertEquals(1, captured.get().stepIndex());
        } finally {
            runtime.close();
        }
    }

    @Test
    void byokLlmClientCannotBypassRuntimeGuardrailsOrQuotaPolicy() {
        AtomicBoolean inputChecked = new AtomicBoolean(false);
        AtomicBoolean outputChecked = new AtomicBoolean(false);
        AtomicBoolean quotaAcquired = new AtomicBoolean(false);

        QuotaPolicy trackingQuota = req -> {
            quotaAcquired.set(true);
            return new QuotaPolicy.QuotaLease(
                    "q-" + UUID.randomUUID(), req.principal().tenantId(), req.principal().id(),
                    req.sessionId(), req.runId(), req.isSubagent(), req.parentRunId(), Instant.now(), Map.of());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simpleProvider("default-provider-never-used"))
                .model(TEST_MODEL)
                .quotaPolicy(trackingQuota)
                .inputGuardrail(ctx -> {
                    inputChecked.set(true);
                    return InputGuardrail.Result.allow();
                })
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        outputChecked.set(true);
                        return OutputStreamGuardrail.ChunkAction.emit(delta);
                    }

                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            LlmClient byokClient = LlmClient.of(simpleProvider("byok-response"));
            AgentSession session = runtime.openSession("sess-byok", Principal.anonymous());
            RunResult result = session.prompt("hello byok", RunOptions.builder().llmClient(byokClient).build(), null);

            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertEquals("byok-response", result.finalText());
            assertTrue(quotaAcquired.get(), "QuotaPolicy must execute on BYOK client");
            assertTrue(inputChecked.get(), "InputGuardrail must execute on BYOK client");
            assertTrue(outputChecked.get(), "OutputStreamGuardrail must execute on BYOK client");
        } finally {
            runtime.close();
        }
    }

    @Test
    void runOptionsGuardrailsAreStrictlyAdditiveAndRunAfterRuntimeBaseline() {
        List<String> order = new ArrayList<>();
        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simpleProvider("ok"))
                .model(TEST_MODEL)
                .inputGuardrail(ctx -> {
                    order.add("runtime-in");
                    return InputGuardrail.Result.allow();
                })
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        order.add("runtime-out");
                        return OutputStreamGuardrail.ChunkAction.emit(delta);
                    }

                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            RunOptions opts = RunOptions.builder()
                    .inputGuardrail(ctx -> {
                        order.add("opts-in");
                        return InputGuardrail.Result.allow();
                    })
                    .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                        @Override
                        public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                            order.add("opts-out");
                            return OutputStreamGuardrail.ChunkAction.emit(delta);
                        }

                        @Override
                        public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                            return OutputStreamGuardrail.FinalAction.pass();
                        }
                    })
                    .build();
            AgentSession session = runtime.openSession("sess-additive", Principal.anonymous());
            session.prompt("hi", opts, null);

            assertEquals(List.of("runtime-in", "opts-in", "runtime-out", "opts-out"), order);
        } finally {
            runtime.close();
        }
    }

    @Test
    void runtimeToBuilderPreservesGuardrailsBufferFlagAndQuotaPolicy() {
        InputGuardrail inG = ctx -> InputGuardrail.Result.allow();
        OutputStreamGuardrail outG = ctx -> new OutputStreamGuardrail.Session() {
            @Override
            public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String d) {
                return OutputStreamGuardrail.ChunkAction.emit(d);
            }

            @Override
            public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                return OutputStreamGuardrail.FinalAction.pass();
            }
        };
        QuotaPolicy quota = QuotaPolicy.unlimited();

        AgentRuntime original = AgentRuntime.builder()
                .provider(simpleProvider("hi"))
                .model(TEST_MODEL)
                .inputGuardrail(inG)
                .outputStreamGuardrail(outG)
                .bufferOutputUntilParallelGuardrailsPass(false)
                .quotaPolicy(quota)
                .build();
        AgentRuntime copied = original.toBuilder().build();
        try {
            assertEquals(List.of(inG), copied.inputGuardrails());
            assertEquals(List.of(outG), copied.outputStreamGuardrails());
            assertFalse(copied.bufferOutputUntilParallelGuardrailsPass());
            assertSame(quota, copied.quotaPolicy());
        } finally {
            copied.close();
            original.close();
        }
    }

    @Test
    void internalAttributesAreReservedAndCannotBeSpoofedFromRunOptions() {
        assertTrue(ToolContext.isReservedAttributeKey(ToolContext.ATTR_INTERNAL_IS_SUBAGENT));
        assertTrue(ToolContext.isReservedAttributeKey("openhusky.internal.anything"));
        assertThrows(IllegalArgumentException.class,
                () -> ToolContextKey.of("openhusky.internal.isSubagent", Boolean.class));

        AtomicReference<QuotaPolicy.RunQuotaRequest> capturedReq = new AtomicReference<>();
        QuotaPolicy quota = req -> {
            capturedReq.set(req);
            return QuotaPolicy.unlimited().acquireRun(req);
        };
        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simpleProvider("ok"))
                .model(TEST_MODEL)
                .quotaPolicy(quota)
                .build();
        try {
            RunOptions spoofed = RunOptions.builder()
                    .toolAttribute(ToolContext.ATTR_INTERNAL_IS_SUBAGENT, Boolean.TRUE)
                    .toolAttribute(ToolContext.ATTR_INTERNAL_PARENT_RUN_ID, "forged-parent")
                    .toolAttribute("safeKey", "safeVal")
                    .build();
            AgentSession session = runtime.openSession("sess-spoof", Principal.anonymous());
            session.prompt("hi", spoofed, null);

            assertNotNull(capturedReq.get());
            assertFalse(capturedReq.get().isSubagent(), "Untrusted RunOptions must never spoof isSubagent");
            assertNull(capturedReq.get().parentRunId());
            assertEquals("safeVal", capturedReq.get().attributes().get("safeKey"));
            assertFalse(capturedReq.get().attributes().containsKey(ToolContext.ATTR_INTERNAL_IS_SUBAGENT));
        } finally {
            runtime.close();
        }
    }

    private static LlmProvider simpleProvider(String reply) {
        return new LlmProvider() {
            @Override
            public String id() { return "mock"; }

            @Override
            public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> listener) {
                listener.accept(new StreamEvent.TextDelta(reply));
                Message.AssistantMessage msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(reply)),
                        StopReason.END_TURN,
                        new TokenUsage(10, 5, 0, 0),
                        Map.of());
                return new ChatResponse(msg, StopReason.END_TURN, msg.usage(), request.model().id());
            }
        };
    }
}
