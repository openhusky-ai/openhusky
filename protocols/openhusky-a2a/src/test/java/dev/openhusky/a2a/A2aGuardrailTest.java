package dev.openhusky.a2a;

import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class A2aGuardrailTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-model", 32_000, 4_096);

    @Test
    void guardrailBlockedMapsToRejectedAndQuotaMapsToFailed() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("ok")),
                        StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), Map.of()),
                StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), MODEL.id());

        // 1. GUARDRAIL_BLOCKED -> A2aTaskState.REJECTED with safe refusal text
        AgentRuntime blockedRuntime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .inputGuardrail(ctx -> InputGuardrail.Result.block("POLICY", "blocked", "Policy refusal text"))
                .build();
        try {
            A2aTaskRunner runner = A2aTaskRunner.builder(blockedRuntime).build();
            A2aTask task = runner.sendMessage(new A2aSendParams(A2aMessage.userText("bad input"), null, Map.of()));
            assertEquals(A2aTaskState.REJECTED, task.status().state());
            assertTrue(task.status().message().plainText().contains("Policy refusal text"));
        } finally {
            blockedRuntime.close();
        }

        // 2. Pre-run QuotaExceededException -> A2aTaskState.FAILED
        AgentRuntime preQuotaRuntime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .quotaPolicy(req -> {
                    throw new QuotaExceededException("RPM", "Rate limit exceeded", Duration.ofSeconds(10));
                })
                .build();
        try {
            A2aTaskRunner runner = A2aTaskRunner.builder(preQuotaRuntime).build();
            A2aTask task = runner.sendMessage(new A2aSendParams(A2aMessage.userText("hi"), null, Map.of()));
            assertEquals(A2aTaskState.FAILED, task.status().state());
        } finally {
            preQuotaRuntime.close();
        }

        // 3. Mid-run QUOTA_EXCEEDED -> A2aTaskState.FAILED
        AgentRuntime midQuotaRuntime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .quotaPolicy(new QuotaPolicy() {
                    @Override public QuotaLease acquireRun(RunQuotaRequest req) { return QuotaPolicy.unlimited().acquireRun(req); }
                    @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                        return StepQuotaDecision.deny("TPM", "Tokens limit", Duration.ofSeconds(5));
                    }
                })
                .build();
        try {
            A2aTaskRunner runner = A2aTaskRunner.builder(midQuotaRuntime).build();
            A2aTask task = runner.sendMessage(new A2aSendParams(A2aMessage.userText("hi"), null, Map.of()));
            assertEquals(A2aTaskState.FAILED, task.status().state());
        } finally {
            midQuotaRuntime.close();
        }
    }
}
