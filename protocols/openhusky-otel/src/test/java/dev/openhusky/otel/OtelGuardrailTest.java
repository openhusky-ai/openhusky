package dev.openhusky.otel;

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
import dev.openhusky.core.tool.Principal;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OtelGuardrailTest {

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    private static final ModelSpec MODEL = ModelSpec.custom("mock-otel", 32_000, 4_096);

    @BeforeEach
    void clear() {
        OTEL.clearSpans();
    }

    @Test
    void recordsLowCardinalityGuardrailAndQuotaSpanEventsWithoutRawPayloadLeakage() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("ok")),
                        StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), Map.of()),
                StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), MODEL.id());

        // 1. GuardrailTriggered span event (no sensitive payload recorded!)
        AgentRuntime.Builder b1 = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .inputGuardrail(ctx -> InputGuardrail.Result.block(
                        "PII_BLOCK", "secret-raw-13812345678-do-not-log", "Refused"));
        OpenHuskyOtel.install(b1, OTEL.getOpenTelemetry());
        AgentRuntime rt1 = b1.build();
        try {
            rt1.openSession("sess-otel-g", Principal.anonymous()).prompt("TOP_SECRET_PAYLOAD_13812345678");
        } finally {
            rt1.close();
        }

        SpanData runSpan = OTEL.getSpans().stream()
                .filter(s -> s.getName().startsWith("invoke_agent"))
                .findFirst().orElseThrow();
        assertEquals("GUARDRAIL_BLOCKED",
                runSpan.getAttributes().get(AttributeKey.stringKey("openhusky.termination.reason")));
        EventData gEvent = runSpan.getEvents().stream()
                .filter(e -> "openhusky.guardrail_triggered".equals(e.getName()))
                .findFirst().orElseThrow();
        assertEquals("INPUT", gEvent.getAttributes().get(AttributeKey.stringKey("direction")));
        assertEquals("PII_BLOCK", gEvent.getAttributes().get(AttributeKey.stringKey("code")));
        assertEquals("BLOCK", gEvent.getAttributes().get(AttributeKey.stringKey("action")));
        assertFalse(gEvent.getAttributes().asMap().values().toString().contains("13812345678"),
                "OTel guardrail event must NEVER log raw PII or sensitive reason text");

        // 2. QuotaExceeded span event
        OTEL.clearSpans();
        AgentRuntime.Builder b2 = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .quotaPolicy(new QuotaPolicy() {
                    @Override public QuotaLease acquireRun(RunQuotaRequest req) { return QuotaPolicy.unlimited().acquireRun(req); }
                    @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                        return StepQuotaDecision.deny("TPM", "Over TPM", Duration.ofSeconds(20));
                    }
                });
        OpenHuskyOtel.install(b2, OTEL.getOpenTelemetry());
        AgentRuntime rt2 = b2.build();
        try {
            rt2.openSession("sess-otel-q", Principal.anonymous()).prompt("hi");
        } finally {
            rt2.close();
        }

        SpanData qSpan = OTEL.getSpans().stream()
                .filter(s -> s.getName().startsWith("invoke_agent"))
                .findFirst().orElseThrow();
        assertEquals("QUOTA_EXCEEDED",
                qSpan.getAttributes().get(AttributeKey.stringKey("openhusky.termination.reason")));
        EventData qEvent = qSpan.getEvents().stream()
                .filter(e -> "openhusky.quota_exceeded".equals(e.getName()))
                .findFirst().orElseThrow();
        assertEquals("TPM", qEvent.getAttributes().get(AttributeKey.stringKey("quota_type")));
        assertEquals(20_000L, qEvent.getAttributes().get(AttributeKey.longKey("retry_after_ms")));
    }
}
