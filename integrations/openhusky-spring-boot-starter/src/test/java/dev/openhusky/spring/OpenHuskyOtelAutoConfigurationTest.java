package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyOtelAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyOtelAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    private static LlmProvider echoProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("otel-ok"),
                StopReason.END_TURN,
                new TokenUsage(12, 8, 0, 0),
                "gpt-4.1"
        );
    }

    @ParameterizedTest
    @CsvSource({"cart,global,cart", "'',global,orders", ",global,global", ",,openhusky-agent"})
    void durableSpansShareTheDefaultAgentsIdentity(String override, String global, String expected) {
        var exporter = InMemorySpanExporter.create();
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build()) {
            var runner = contextRunner.withConfiguration(AutoConfigurations.of(OpenHuskyDurableAutoConfiguration.class))
                    .withBean(OpenTelemetry.class, () -> sdk)
                    .withBean("stub", LlmProvider.class, OpenHuskyOtelAutoConfigurationTest::echoProvider)
                    .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false");
            if (global != null) {
                runner = runner.withPropertyValues("openhusky.otel.agent-name=" + global);
            }
            if (override != null) {
                runner = runner.withBean(AgentRuntimeCustomizer.class, () -> builder -> builder.agentId("orders"))
                        .withPropertyValues("openhusky.models.m1.provider=stub", "openhusky.models.m1.model=m1",
                                "openhusky.agents.shop.model=m1", "openhusky.agents.shop.otel-agent-name=" + override);
            }
            runner.run(context -> {
                var worker = context.getBean(DurableTurnRuntime.class);
                worker.submit(Principal.anonymous(), TurnSubmission.text("s", "hello"));
                assertThat(worker.processNextTurnOnce()).isTrue();
                for (String operation : List.of("chat", "invoke_agent", "durable_turn")) {
                    assertThat(exporter.getFinishedSpanItems()).filteredOn(s -> s.getName().startsWith(operation))
                            .as(operation).isNotEmpty().allSatisfy(span -> assertThat(span.getAttributes()
                                    .get(AttributeKey.stringKey("gen_ai.agent.name"))).isEqualTo(expected));
                }
            });
        }
    }

    @Test
    void namedAgentInheritsCustomizedLogicalIdWhenNoOtelNameIsConfigured() {
        var exporter = InMemorySpanExporter.create();
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build()) {
            contextRunner.withBean(OpenTelemetry.class, () -> sdk)
                    .withBean("stub", LlmProvider.class, OpenHuskyOtelAutoConfigurationTest::echoProvider)
                    .withBean(AgentRuntimeCustomizer.class, () -> builder -> builder.agentId("orders"))
                    .withPropertyValues("openhusky.models.m1.provider=stub", "openhusky.models.m1.model=m1",
                            "openhusky.agents.shop.model=m1")
                    .run(context -> {
                        var runtime = context.getBean(OpenHuskyAgentRegistry.class).require("shop");
                        runtime.openSession().prompt("hello");
                        assertThat(exporter.getFinishedSpanItems()).extracting(SpanData::getName)
                                .contains("invoke_agent orders");
                    });
        }
    }

    @Test
    void wiresFullOtelPropertiesIncludingEventOnlyContentAndMetricsToggle() {
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        InMemoryMetricReader metricReader = InMemoryMetricReader.create();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                        .build())
                .setMeterProvider(SdkMeterProvider.builder()
                        .registerMetricReader(metricReader)
                        .build())
                .build();

        try {
            contextRunner
                    .withPropertyValues(
                            "openhusky.runtime.eager-tool-execution=true",
                            "openhusky.runtime.buffer-output-until-parallel-guardrails-pass=false",
                            "openhusky.otel.enabled=true",
                            "openhusky.otel.agent-name=orders-bot",
                            "openhusky.otel.content-capture-mode=event-only",
                            "openhusky.otel.max-captured-chars=256",
                            "openhusky.otel.record-lifecycle-span-events=false",
                            "openhusky.otel.emit-legacy-gen-ai-system=false",
                            "openhusky.otel.metrics-enabled=true"
                    )
                    .withBean(OpenTelemetry.class, () -> sdk)
                    .withBean(LlmProvider.class, OpenHuskyOtelAutoConfigurationTest::echoProvider)
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        AgentRuntime runtime = context.getBean(AgentRuntime.class);
                        assertThat(runtime.openSession("s-otel", Principal.anonymous())
                                .prompt("hello").finalText()).isEqualTo("otel-ok");

                        List<SpanData> spans = spanExporter.getFinishedSpanItems();
                        SpanData chatSpan = spans.stream()
                                .filter(s -> s.getName().startsWith("chat"))
                                .findFirst().orElseThrow();
                        assertThat(chatSpan.getAttributes().get(AttributeKey.stringKey("gen_ai.system"))).isNull();
                        assertThat(chatSpan.getAttributes().get(AttributeKey.stringKey("gen_ai.input.messages"))).isNull();
                        assertThat(chatSpan.getEvents())
                                .extracting(e -> e.getName())
                                .contains("gen_ai.client.inference.operation.details");

                        Collection<MetricData> metrics = metricReader.collectAllMetrics();
                        assertThat(metrics)
                                .extracting(MetricData::getName)
                                .contains("gen_ai.client.token.usage", "openhusky.run.completed");
                    });
        } finally {
            sdk.close();
        }
    }

    @Test
    void metricsEnabledFalseSuppressesAllOtelMetrics() {
        InMemoryMetricReader metricReader = InMemoryMetricReader.create();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().build())
                .setMeterProvider(SdkMeterProvider.builder()
                        .registerMetricReader(metricReader)
                        .build())
                .build();

        try {
            contextRunner
                    .withPropertyValues("openhusky.otel.metrics-enabled=false")
                    .withBean(OpenTelemetry.class, () -> sdk)
                    .withBean(LlmProvider.class, OpenHuskyOtelAutoConfigurationTest::echoProvider)
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        AgentRuntime runtime = context.getBean(AgentRuntime.class);
                        runtime.openSession("s-quiet", Principal.anonymous()).prompt("hi");
                        assertThat(metricReader.collectAllMetrics()).isEmpty();
                    });
        } finally {
            sdk.close();
        }
    }
}
