package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static org.junit.jupiter.api.Assertions.*;

class OtelArgumentPolicyMetricsTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    @Test
    void argumentPolicyMetricsEmitOnlyBoundedEnumDimensions() {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().build())
                .setMeterProvider(meterProvider)
                .build();

        Queue<ChatResponse> queue = new ConcurrentLinkedQueue<>(List.of(
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "refund", "{\"amountInCents\":500,\"secret\":\"TOPSECRET\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()),
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("done")), StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()),
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c2", "refund", "{\"amountInCents\":99999999}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()),
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("denied")), StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id())
        ));
        LlmProvider provider = (ChatRequest req, AbortSignal sig, java.util.function.Consumer<dev.openhusky.ai.model.StreamEvent> cb) -> queue.poll();
        LlmClient llm = new LlmClient(provider, List.of());

        AgentTool refund = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("refund", "Refund",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("ok");
            }
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "sensitive-rule-id-v42", r ->
                        r.requireLong("amountInCents") > 10_000 ? DENY : ALLOW)
                .build();

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .agentId("billing-agent")
                .llmClient(llm)
                .model(MODEL)
                .permissionPolicy(policy)
                .tool(refund);
        OpenHuskyOtel.install(builder, sdk, OpenHuskyOtelConfig.builder().metricsEnabled(true).build());

        try (AgentRuntime runtime = builder.build()) {
            var s = runtime.openSession("s-otel-arg", Principal.of("secret-alice", "secret-tenant"));
            s.prompt("1");
            s.prompt("2");

            Collection<MetricData> metrics = reader.collectAllMetrics();
            MetricData counter = metrics.stream()
                    .filter(m -> m.getName().equals("openhusky.policy.argument.decisions"))
                    .findFirst()
                    .orElseThrow();
            MetricData hist = metrics.stream()
                    .filter(m -> m.getName().equals("openhusky.policy.argument.evaluation.duration"))
                    .findFirst()
                    .orElseThrow();

            assertFalse(counter.getData().getPoints().isEmpty());
            assertFalse(hist.getData().getPoints().isEmpty());

            for (MetricData md : List.of(counter, hist)) {
                for (var pt : md.getData().getPoints()) {
                    var attrs = pt.getAttributes();
                    assertNotNull(attrs.get(OtelMetrics.OPENHUSKY_POLICY_DECISION));
                    assertNotNull(attrs.get(OtelMetrics.OPENHUSKY_POLICY_STAGE));
                    assertNotNull(attrs.get(OtelMetrics.OPENHUSKY_POLICY_REASON));
                    String rendered = attrs.toString();
                    assertFalse(rendered.contains("sensitive-rule-id-v42"));
                    assertFalse(rendered.contains("TOPSECRET"));
                    assertFalse(rendered.contains("secret-alice"));
                    assertFalse(rendered.contains("secret-tenant"));
                    assertFalse(rendered.contains("99999999"));
                    assertNull(attrs.get(AttributeKey.stringKey("rule_id")));
                    assertNull(attrs.get(AttributeKey.stringKey("openhusky.policy.rule_id")));
                }
            }
        } finally {
            meterProvider.close();
        }
    }
}
