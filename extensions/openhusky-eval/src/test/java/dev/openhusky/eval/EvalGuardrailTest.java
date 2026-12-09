package dev.openhusky.eval;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EvalGuardrailTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-eval", 32_000, 4_096);

    @Test
    void trajectoryRecorderPreservesGuardrailTriggeredAndQuotaExceededLifecycleEvents() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("ok")),
                        StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), Map.of()),
                StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), MODEL.id());

        List<TrajectoryCassette> recorded = new ArrayList<>();
        TrajectoryRecorder recorder = new TrajectoryRecorder(recorded::add);

        // 1. GuardrailTriggered
        AgentRuntime rt1 = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .inputGuardrail(ctx -> InputGuardrail.Result.block("INJ", "prompt injection", "Blocked"))
                .stepInterceptor(recorder.stepInterceptor())
                .toolInterceptor(recorder.toolInterceptor())
                .eventListener(recorder.eventListener())
                .build();
        try {
            rt1.openSession("eval-g", Principal.anonymous()).prompt("bad");
        } finally {
            rt1.close();
        }

        // 2. QuotaExceeded
        AgentRuntime rt2 = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .quotaPolicy(new QuotaPolicy() {
                    @Override public QuotaLease acquireRun(RunQuotaRequest req) { return QuotaPolicy.unlimited().acquireRun(req); }
                    @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                        return StepQuotaDecision.deny("DAILY_COST", "Over budget", Duration.ofSeconds(60));
                    }
                })
                .stepInterceptor(recorder.stepInterceptor())
                .toolInterceptor(recorder.toolInterceptor())
                .eventListener(recorder.eventListener())
                .build();
        try {
            rt2.openSession("eval-q", Principal.anonymous()).prompt("hi");
        } finally {
            rt2.close();
        }

        assertEquals(2, recorded.size());
        assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, recorded.get(0).terminationReason());
        assertTrue(recorded.get(0).lifecycleEvents().stream()
                .anyMatch(e -> "GuardrailTriggered".equals(e.type()) && "INJ".equals(e.attributes().get("code"))));

        assertEquals(RunTerminationReason.QUOTA_EXCEEDED, recorded.get(1).terminationReason());
        assertTrue(recorded.get(1).lifecycleEvents().stream()
                .anyMatch(e -> "QuotaExceeded".equals(e.type()) && "DAILY_COST".equals(e.attributes().get("quotaType"))));
    }
}
