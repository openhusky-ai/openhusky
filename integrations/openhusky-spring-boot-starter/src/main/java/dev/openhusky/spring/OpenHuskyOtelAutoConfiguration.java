package dev.openhusky.spring;

import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * Optional Spring Boot auto-configuration installing {@link OpenHuskyOtel} onto
 * {@code AgentRuntime.Builder} when both {@code openhusky-otel} and an {@link OpenTelemetry}
 * bean are available.
 */
@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)
@ConditionalOnClass({OpenHuskyOtel.class, OpenTelemetry.class})
@Conditional(OpenHuskyOtelAutoConfiguration.OtelEnabledCondition.class)
@ConditionalOnBean(OpenTelemetry.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyOtelAutoConfiguration {

    @Bean
    public NamedAgentRuntimeCustomizer openHuskyOtelCustomizer(
            OpenTelemetry openTelemetry,
            OpenHuskyProperties properties
    ) {
        return (agentName, builder) -> {
            OpenHuskyProperties.Otel otel = properties.getOtel();
            String effectiveAgentName = resolveOtelAgentName(agentName, builder.agentId(), properties);
            OpenHuskyOtelConfig.ContentCaptureMode mode = resolveContentCaptureMode(otel);
            OpenHuskyOtelConfig config = OpenHuskyOtelConfig.builder()
                    .agentName(effectiveAgentName)
                    .contentCaptureMode(mode)
                    .maxCapturedChars(otel.getMaxCapturedChars())
                    .recordLifecycleSpanEvents(otel.isRecordLifecycleSpanEvents())
                    .emitLegacyGenAiSystem(otel.isEmitLegacyGenAiSystem())
                    .metricsEnabled(otel.isMetricsEnabled())
                    .build();
            OpenHuskyOtel.install(builder, openTelemetry, config);
        };
    }

    static String resolveOtelAgentName(String agentName, String agentId, OpenHuskyProperties properties) {
        if (agentName != null && !properties.getAgents().isEmpty()) {
            OpenHuskyProperties.AgentProperties agentProps = properties.getAgents().get(agentName);
            if (agentProps != null && agentProps.getOtelAgentName() != null && !agentProps.getOtelAgentName().isBlank()) {
                return agentProps.getOtelAgentName().trim();
            }
            if (agentId != null) {
                return agentId;
            }
        }
        return properties.getOtel().getAgentName();
    }

    private static OpenHuskyOtelConfig.ContentCaptureMode resolveContentCaptureMode(OpenHuskyProperties.Otel otel) {
        OpenHuskyProperties.Otel.ContentCaptureMode propMode = otel.getContentCaptureMode();
        if (propMode == null) {
            return otel.isCaptureContent()
                    ? OpenHuskyOtelConfig.ContentCaptureMode.SPAN_ONLY
                    : OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT;
        }
        return switch (propMode) {
            case NO_CONTENT -> OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT;
            case SPAN_ONLY -> OpenHuskyOtelConfig.ContentCaptureMode.SPAN_ONLY;
            case EVENT_ONLY -> OpenHuskyOtelConfig.ContentCaptureMode.EVENT_ONLY;
            case SPAN_AND_EVENT -> OpenHuskyOtelConfig.ContentCaptureMode.SPAN_AND_EVENT;
        };
    }

    static final class OtelEnabledCondition extends AllNestedConditions {
        OtelEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.otel", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OtelEnabled {}
    }
}
