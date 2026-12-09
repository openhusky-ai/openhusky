package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyMicrometerAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyOtelAutoConfiguration.class,
                    OpenHuskyMicrometerAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    @Test
    void autoActivatesWithMeterRegistryAndRecordsLowCardinalityMetricsWithoutLeakingGauge() {
        AtomicInteger turn = new AtomicInteger(0);
        LlmProvider provider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("thinking"));
            if (turn.getAndIncrement() == 0) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                java.util.List.of(new ContentBlock.ToolCallBlock("tc-1", "write_item", "{}", null)),
                                StopReason.TOOL_USE,
                                new TokenUsage(20, 10, 0, 0),
                                Map.of()),
                        StopReason.TOOL_USE,
                        new TokenUsage(20, 10, 0, 0),
                        req.model().id()
                );
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("all done"),
                    StopReason.END_TURN,
                    new TokenUsage(30, 15, 0, 0),
                    req.model().id()
            );
        };

        AgentTool writeTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("write_item", "Write item",
                    ProviderConfig.sharedObjectMapper().createObjectNode());

            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("written");
            }
        };

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ApprovalDecision.Handler autoApprove = (req, sig) -> ApprovalDecision.approveOnce();

        contextRunner
                .withBean(MeterRegistry.class, () -> meterRegistry)
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withBean(AgentTool.class, () -> writeTool)
                .withBean(ApprovalDecision.Handler.class, () -> autoApprove)
                .withPropertyValues(
                        "openhusky.models.m1.provider=stubProv",
                        "openhusky.models.m1.model=gpt-4.1",
                        "openhusky.default-agent=ops",
                        "openhusky.agents.ops.model=m1",
                        "openhusky.permissions.mode=require-approval-for-writes",
                        "openhusky.permissions.require-approval=write_item"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("openHuskyMicrometerCustomizer");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    runtime.openSession("sess-high-card", Principal.of("user-99")).prompt("go");

                    DistributionSummary inputTokens = meterRegistry.find("gen_ai.client.token.usage")
                            .tag("gen_ai.token.type", "input")
                            .tag("gen_ai.agent.name", "ops")
                            .summary();
                    assertThat(inputTokens).isNotNull();
                    assertThat(inputTokens.totalAmount()).isEqualTo(50.0);

                    Timer opDuration = meterRegistry.find("gen_ai.client.operation.duration")
                            .tag("gen_ai.agent.name", "ops")
                            .timer();
                    assertThat(opDuration).isNotNull();
                    assertThat(opDuration.count()).isEqualTo(2L);

                    Timer ttft = meterRegistry.find("gen_ai.client.operation.time_to_first_chunk")
                            .tag("gen_ai.agent.name", "ops")
                            .timer();
                    assertThat(ttft).isNotNull();
                    assertThat(ttft.count()).isEqualTo(2L);

                    Counter toolCalls = meterRegistry.find("openhusky.tool.calls")
                            .tag("gen_ai.tool.name", "write_item")
                            .tag("openhusky.tool.outcome", "success")
                            .counter();
                    assertThat(toolCalls).isNotNull();
                    assertThat(toolCalls.count()).isEqualTo(1.0);

                    Timer approvalWait = meterRegistry.find("openhusky.hitl.approval.wait.duration")
                            .tag("gen_ai.tool.name", "write_item")
                            .tag("openhusky.approval.approved", "true")
                            .timer();
                    assertThat(approvalWait).isNotNull();
                    assertThat(approvalWait.count()).isEqualTo(1L);

                    Gauge pending = meterRegistry.find("openhusky.hitl.approvals.pending")
                            .tag("gen_ai.agent.name", "ops")
                            .gauge();
                    assertThat(pending).isNotNull();
                    assertThat(pending.value()).isEqualTo(0.0);

                    Counter completed = meterRegistry.find("openhusky.run.completed")
                            .tag("openhusky.termination.reason", "COMPLETED")
                            .counter();
                    assertThat(completed).isNotNull();
                    assertThat(completed.count()).isEqualTo(1.0);

                    runtime.emitRuntimeEvent("sess-high-card", Principal.anonymous(),
                            new dev.openhusky.core.event.AgentEvent.AgentHandoff(
                                    "sess-high-card", "run-1", "triage", "billing",
                                    "sensitive user reason", true, 1, java.time.Instant.now()));
                    Counter handoffs = meterRegistry.find("openhusky.agent.handoffs")
                            .tag("openhusky.handoff.from_profile", "triage")
                            .tag("openhusky.handoff.to_profile", "billing")
                            .tag("gen_ai.agent.name", "ops")
                            .counter();
                    assertThat(handoffs).isNotNull();
                    assertThat(handoffs.count()).isEqualTo(1.0);

                    // Strict low-cardinality verification
                    for (Meter meter : meterRegistry.getMeters()) {
                        for (Tag tag : meter.getId().getTags()) {
                            assertThat(tag.getKey()).isNotIn(
                                    "session.id", "run.id", "tenant_id",
                                    "principal_id", "tool_call_id", "approval_id"
                            );
                        }
                    }
                });
    }

    @Test
    void backsOffWhenOpenTelemetryMetricsAreActiveUnlessOptedIn() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());

        // 1. Default with OpenTelemetry bean present -> Micrometer bridge backs off
        contextRunner
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(OpenTelemetry.class, OpenTelemetry::noop)
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues("openhusky.provider.model=gpt-4.1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("openHuskyMicrometerCustomizer");
                    assertThat(context).hasBean("openHuskyOtelCustomizer");
                });

        // 2. OTel metrics disabled -> Micrometer bridge auto-activates
        contextRunner
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(OpenTelemetry.class, OpenTelemetry::noop)
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.otel.metrics-enabled=false"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("openHuskyMicrometerCustomizer");
                });

        // 3. Explicit opt-in -> Micrometer bridge activates alongside OTel
        contextRunner
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(OpenTelemetry.class, OpenTelemetry::noop)
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.metrics.micrometer.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("openHuskyMicrometerCustomizer");
                });

        // 4. Explicit opt-out -> stays off even without OTel
        contextRunner
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.metrics.micrometer.enabled=false"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("openHuskyMicrometerCustomizer");
                });
    }
}
