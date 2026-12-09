package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.runtime.AgentRuntime;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ClassUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Optional Micrometer metrics bridge activated when {@code io.micrometer:micrometer-core} is on the
 * classpath, a {@link MeterRegistry} bean exists, and either OpenTelemetry metrics are inactive or
 * {@code openhusky.metrics.micrometer.enabled=true} is explicitly configured.
 */
@AutoConfiguration(after = OpenHuskyOtelAutoConfiguration.class, before = OpenHuskyAutoConfiguration.class)
@ConditionalOnClass({MeterRegistry.class, AgentRuntime.class})
@Conditional(OpenHuskyMicrometerAutoConfiguration.MicrometerBridgeCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyMicrometerAutoConfiguration {

    private static final int MAX_BOUNDED_LABEL_CHARS = 64;

    @Bean
    public NamedAgentRuntimeCustomizer openHuskyMicrometerCustomizer(
            MeterRegistry meterRegistry,
            OpenHuskyProperties properties
    ) {
        boolean emitLegacyGenAiSystem = properties.getOtel().isEmitLegacyGenAiSystem();
        ConcurrentHashMap<String, MicrometerAgentInstrumenter> byAgent = new ConcurrentHashMap<>();
        return (agentName, builder) -> {
            String effectiveAgentName = resolveAgentName(agentName, properties);
            String key = effectiveAgentName != null ? effectiveAgentName : "";
            MicrometerAgentInstrumenter instrumenter = byAgent.computeIfAbsent(
                    key, ignored -> new MicrometerAgentInstrumenter(
                            meterRegistry, effectiveAgentName, emitLegacyGenAiSystem));
            builder.stepInterceptor(instrumenter.stepInterceptor());
            builder.eventListener((ctx, event) -> instrumenter.onEvent(event));
        };
    }

    private static String resolveAgentName(String agentName, OpenHuskyProperties properties) {
        if (agentName != null && !properties.getAgents().isEmpty()) {
            OpenHuskyProperties.AgentProperties agentProps = properties.getAgents().get(agentName);
            if (agentProps != null && agentProps.getOtelAgentName() != null && !agentProps.getOtelAgentName().isBlank()) {
                return agentProps.getOtelAgentName().trim();
            }
            return agentName;
        }
        String otelName = properties.getOtel().getAgentName();
        return (otelName != null && !otelName.isBlank()) ? otelName.trim() : null;
    }

    private static final class MicrometerAgentInstrumenter {

        private final MeterRegistry registry;
        private final String agentName;
        private final boolean emitLegacyGenAiSystem;
        private final AtomicLong pendingApprovalsGaugeValue = new AtomicLong(0L);
        private final ConcurrentHashMap<String, ActiveStep> activeSteps = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, PendingApproval> pendingApprovals = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Set<String>> pendingApprovalsByRun = new ConcurrentHashMap<>();

        MicrometerAgentInstrumenter(
                MeterRegistry registry,
                String agentName,
                boolean emitLegacyGenAiSystem
        ) {
            this.registry = Objects.requireNonNull(registry, "registry");
            this.agentName = agentName;
            this.emitLegacyGenAiSystem = emitLegacyGenAiSystem;

            List<Tag> gaugeTags = new ArrayList<>(1);
            appendAgentTag(gaugeTags);
            Gauge.builder("openhusky.hitl.approvals.pending", pendingApprovalsGaugeValue, AtomicLong::doubleValue)
                    .baseUnit("{approval}")
                    .description("Current number of in-flight HITL approvals on this JVM")
                    .tags(gaugeTags)
                    .register(registry);
        }

        StepInterceptor stepInterceptor() {
            return (ctx, next) -> {
                ChatRequest request = ctx.request();
                ModelSpec model = request != null ? request.model() : null;
                ActiveStep activeStep = new ActiveStep(model);
                if (ctx.runId() != null) {
                    activeSteps.put(ctx.runId(), activeStep);
                }
                ChatResponse response = null;
                Throwable failure = null;
                try {
                    response = next.proceed(ctx);
                    return response;
                } catch (Throwable t) {
                    failure = t;
                    throw t;
                } finally {
                    if (ctx.runId() != null) {
                        activeSteps.remove(ctx.runId(), activeStep);
                    }
                    long elapsedNanos = Math.max(0L, System.nanoTime() - activeStep.startNanos.get());
                    long ttftNanos = activeStep.ttftNanosOrZero();
                    ModelSpec effectiveModel = activeStep.model != null ? activeStep.model : model;
                    recordLlmStep(effectiveModel, response, failure, elapsedNanos, ttftNanos);
                }
            };
        }

        void onEvent(AgentEvent event) {
            if (event instanceof AgentEvent.TextDelta td) {
                markFirstToken(td.runId());
            } else if (event instanceof AgentEvent.ThinkingDelta th) {
                markFirstToken(th.runId());
            } else if (event instanceof AgentEvent.ToolCallDelta tcd) {
                markFirstToken(tcd.runId());
            } else if (event instanceof AgentEvent.ModelRetryScheduled retry) {
                ActiveStep step = retry.runId() != null ? activeSteps.get(retry.runId()) : null;
                if (step != null) {
                    step.onRetryScheduled();
                }
                ModelSpec model = step != null ? step.model : null;
                recordLlmRetry(model, retry.reason());
            } else if (event instanceof AgentEvent.ToolCallFinished finished) {
                recordToolExecution(
                        finished.toolName(),
                        finished.isError() ? "error" : "success",
                        finished.eagerlyExecuted(),
                        finished.executionMs() > 0L ? finished.executionMs() : finished.durationMs()
                );
            } else if (event instanceof AgentEvent.ApprovalRequested req) {
                trackApprovalRequested(req);
            } else if (event instanceof AgentEvent.ApprovalResolved res) {
                trackApprovalResolved(res);
            } else if (event instanceof AgentEvent.DoomLoopDetected dl) {
                recordDoomLoop(dl.toolName(), dl.action());
            } else if (event instanceof AgentEvent.GuardrailTriggered gt) {
                recordGuardrailTriggered(gt.direction().name(), gt.action().name(), gt.guardrailName(), gt.code());
            } else if (event instanceof AgentEvent.QuotaExceeded qe) {
                recordQuotaExceeded(qe.quotaType());
            } else if (event instanceof AgentEvent.AgentHandoff ah) {
                recordAgentHandoff(ah.fromProfileId(), ah.toProfileId());
            } else if (event instanceof AgentEvent.RunFinished rf) {
                drainPendingApprovalsForRun(rf.runId());
                recordRunCompleted(rf.terminationReason() != null ? rf.terminationReason().name() : "UNKNOWN");
            } else if (event instanceof AgentEvent.RunError re) {
                drainPendingApprovalsForRun(re.runId());
            }
        }

        private void markFirstToken(String runId) {
            if (runId != null) {
                ActiveStep step = activeSteps.get(runId);
                if (step != null) {
                    step.onFirstToken();
                }
            }
        }

        private void recordLlmStep(
                ModelSpec model,
                ChatResponse response,
                Throwable failure,
                long durationNanos,
                long ttftNanos
        ) {
            List<Tag> base = baseChatTags(model);
            String responseModel = resolveResponseModel(model, response);
            if (responseModel != null) {
                base.add(Tag.of("gen_ai.response.model", responseModel));
            }
            if (failure != null) {
                base.add(Tag.of("error.type", failure.getClass().getName()));
            } else if (response != null && response.stopReason() == StopReason.ERROR) {
                base.add(Tag.of("error.type", "model_error"));
            }

            Timer.builder("gen_ai.client.operation.duration")
                    .description("GenAI client operation duration")
                    .tags(base)
                    .register(registry)
                    .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);

            if (ttftNanos > 0L) {
                Timer.builder("gen_ai.client.operation.time_to_first_chunk")
                        .description("Time to first streaming chunk from GenAI client operation")
                        .tags(base)
                        .register(registry)
                        .record(ttftNanos, TimeUnit.NANOSECONDS);
            }

            if (response != null && response.usage() != null) {
                TokenUsage usage = response.usage();
                recordTokens(base, "input", usage.inputTokens());
                recordTokens(base, "output", usage.outputTokens());
                recordTokens(base, "cache_read", usage.cacheReadTokens());
                recordTokens(base, "cache_creation", usage.cacheWriteTokens());
            }
        }

        private void recordTokens(List<Tag> base, String tokenType, long count) {
            if (count <= 0L) {
                return;
            }
            DistributionSummary.builder("gen_ai.client.token.usage")
                    .baseUnit("{token}")
                    .description("Number of input and output tokens used in GenAI client operations")
                    .tags(Tags.of(base).and("gen_ai.token.type", tokenType))
                    .register(registry)
                    .record(count);
        }

        private void recordToolExecution(String toolName, String outcome, boolean eagerlyExecuted, long durationMs) {
            List<Tag> tags = new ArrayList<>(4);
            tags.add(Tag.of("gen_ai.tool.name", nonNull(toolName)));
            tags.add(Tag.of("openhusky.tool.outcome", nonNull(outcome)));
            tags.add(Tag.of("openhusky.tool.eager", String.valueOf(eagerlyExecuted)));
            appendAgentTag(tags);

            Timer.builder("openhusky.tool.execution.duration")
                    .description("Tool execution duration excluding HITL approval wait")
                    .tags(tags)
                    .register(registry)
                    .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);

            Counter.builder("openhusky.tool.calls")
                    .baseUnit("{call}")
                    .description("Count of tool calls by outcome")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private void trackApprovalRequested(AgentEvent.ApprovalRequested event) {
            if (event.approvalId() == null) {
                return;
            }
            long tsNanos = toNanos(event.timestamp());
            PendingApproval entry = new PendingApproval(event.runId(), tsNanos);
            if (pendingApprovals.putIfAbsent(event.approvalId(), entry) == null) {
                pendingApprovalsGaugeValue.incrementAndGet();
                if (event.runId() != null) {
                    pendingApprovalsByRun
                            .computeIfAbsent(event.runId(), ignored -> ConcurrentHashMap.newKeySet())
                            .add(event.approvalId());
                }
            }
        }

        private void trackApprovalResolved(AgentEvent.ApprovalResolved event) {
            if (event.approvalId() == null) {
                return;
            }
            PendingApproval removed = pendingApprovals.remove(event.approvalId());
            if (removed == null) {
                return;
            }
            if (removed.runId != null) {
                Set<String> byRun = pendingApprovalsByRun.get(removed.runId);
                if (byRun != null) {
                    byRun.remove(event.approvalId());
                }
            }
            pendingApprovalsGaugeValue.updateAndGet(v -> Math.max(0L, v - 1L));
            long waitNanos = Math.max(0L, toNanos(event.timestamp()) - removed.requestedNanos);

            List<Tag> tags = new ArrayList<>(3);
            tags.add(Tag.of("gen_ai.tool.name", nonNull(event.toolName())));
            tags.add(Tag.of("openhusky.approval.approved", String.valueOf(event.approved())));
            appendAgentTag(tags);

            Timer.builder("openhusky.hitl.approval.wait.duration")
                    .description("Time spent waiting for human approval")
                    .tags(tags)
                    .register(registry)
                    .record(waitNanos, TimeUnit.NANOSECONDS);
        }

        private void drainPendingApprovalsForRun(String runId) {
            if (runId == null) {
                return;
            }
            Set<String> approvalIds = pendingApprovalsByRun.remove(runId);
            if (approvalIds == null || approvalIds.isEmpty()) {
                return;
            }
            long removedCount = 0L;
            for (String approvalId : approvalIds) {
                if (pendingApprovals.remove(approvalId) != null) {
                    removedCount++;
                }
            }
            if (removedCount > 0L) {
                long delta = removedCount;
                pendingApprovalsGaugeValue.updateAndGet(v -> Math.max(0L, v - delta));
            }
        }

        private void recordDoomLoop(String toolName, String action) {
            List<Tag> tags = new ArrayList<>(3);
            tags.add(Tag.of("gen_ai.tool.name", nonNull(toolName)));
            tags.add(Tag.of("openhusky.doom_loop.action", capLabel(nonNull(action))));
            appendAgentTag(tags);
            Counter.builder("openhusky.guardrail.doom_loop.count")
                    .baseUnit("{event}")
                    .description("Count of doom-loop detections")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private void recordGuardrailTriggered(String direction, String action, String guardrailName, String code) {
            List<Tag> tags = new ArrayList<>(5);
            tags.add(Tag.of("openhusky.guardrail.direction", capLabel(nonNull(direction))));
            tags.add(Tag.of("openhusky.guardrail.action", capLabel(nonNull(action))));
            tags.add(Tag.of("openhusky.guardrail.name", capLabel(nonNull(guardrailName))));
            tags.add(Tag.of("openhusky.guardrail.code", capLabel(nonNull(code))));
            appendAgentTag(tags);
            Counter.builder("openhusky.guardrail.triggered.count")
                    .baseUnit("{event}")
                    .description("Count of input/output guardrail activations")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private void recordQuotaExceeded(String quotaType) {
            List<Tag> tags = new ArrayList<>(2);
            tags.add(Tag.of("openhusky.quota.type", capLabel(nonNull(quotaType))));
            appendAgentTag(tags);
            Counter.builder("openhusky.quota.exceeded.count")
                    .baseUnit("{event}")
                    .description("Count of quota exceeded denials")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private void recordAgentHandoff(String fromProfile, String toProfile) {
            String from = (fromProfile == null || fromProfile.isBlank()) ? "root" : capLabel(fromProfile.trim());
            String to = (toProfile == null || toProfile.isBlank()) ? "root" : capLabel(toProfile.trim());
            List<Tag> tags = new ArrayList<>(3);
            tags.add(Tag.of("openhusky.handoff.from_profile", from));
            tags.add(Tag.of("openhusky.handoff.to_profile", to));
            appendAgentTag(tags);
            Counter.builder("openhusky.agent.handoffs")
                    .baseUnit("{handoff}")
                    .description("Count of same-session agent profile handoffs")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private void recordRunCompleted(String terminationReason) {
            List<Tag> tags = new ArrayList<>(2);
            tags.add(Tag.of("openhusky.termination.reason", capLabel(nonNull(terminationReason))));
            appendAgentTag(tags);
            Counter.builder("openhusky.run.completed")
                    .baseUnit("{run}")
                    .description("Count of completed agent runs by termination reason")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private void recordLlmRetry(ModelSpec model, String rawReason) {
            List<Tag> tags = new ArrayList<>(5);
            if (model != null) {
                if (model.provider() != null && !model.provider().isBlank()) {
                    tags.add(Tag.of("gen_ai.provider.name", model.provider()));
                    if (emitLegacyGenAiSystem) {
                        tags.add(Tag.of("gen_ai.system", model.provider()));
                    }
                }
                if (model.id() != null && !model.id().isBlank()) {
                    tags.add(Tag.of("gen_ai.request.model", model.id()));
                }
            }
            tags.add(Tag.of("openhusky.retry.reason", classifyRetryReason(rawReason)));
            appendAgentTag(tags);
            Counter.builder("openhusky.llm.retries")
                    .baseUnit("{retry}")
                    .description("Count of scheduled LLM retries by normalized reason")
                    .tags(tags)
                    .register(registry)
                    .increment();
        }

        private List<Tag> baseChatTags(ModelSpec model) {
            List<Tag> tags = new ArrayList<>(6);
            tags.add(Tag.of("gen_ai.operation.name", "chat"));
            if (model != null) {
                if (model.provider() != null && !model.provider().isBlank()) {
                    tags.add(Tag.of("gen_ai.provider.name", model.provider()));
                    if (emitLegacyGenAiSystem) {
                        tags.add(Tag.of("gen_ai.system", model.provider()));
                    }
                }
                if (model.id() != null && !model.id().isBlank()) {
                    tags.add(Tag.of("gen_ai.request.model", model.id()));
                }
            }
            appendAgentTag(tags);
            return tags;
        }

        private void appendAgentTag(List<Tag> tags) {
            if (agentName != null) {
                tags.add(Tag.of("gen_ai.agent.name", agentName));
            }
        }

        private static long toNanos(Instant timestamp) {
            if (timestamp != null) {
                return timestamp.getEpochSecond() * 1_000_000_000L + timestamp.getNano();
            }
            return System.nanoTime();
        }

        private record PendingApproval(String runId, long requestedNanos) {}

        private static final class ActiveStep {
            final ModelSpec model;
            final AtomicLong startNanos = new AtomicLong(System.nanoTime());
            final AtomicLong firstTokenNanos = new AtomicLong(0L);
            final AtomicBoolean firstTokenEmitted = new AtomicBoolean(false);

            ActiveStep(ModelSpec model) {
                this.model = model;
            }

            void onFirstToken() {
                if (firstTokenEmitted.compareAndSet(false, true)) {
                    firstTokenNanos.set(System.nanoTime());
                }
            }

            void onRetryScheduled() {
                startNanos.set(System.nanoTime());
                firstTokenNanos.set(0L);
                firstTokenEmitted.set(false);
            }

            long ttftNanosOrZero() {
                long first = firstTokenNanos.get();
                if (first <= 0L) {
                    return 0L;
                }
                return Math.max(0L, first - startNanos.get());
            }
        }
    }

    private static String resolveResponseModel(ModelSpec model, ChatResponse response) {
        if (response != null && response.modelId() != null && !response.modelId().isBlank()) {
            return response.modelId();
        }
        if (model != null && model.id() != null && !model.id().isBlank()) {
            return model.id();
        }
        return null;
    }

    private static String classifyRetryReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "other";
        }
        String r = reason.toLowerCase(Locale.ROOT);
        if (r.contains("429") || r.contains("rate") || r.contains("limit")
                || r.contains("throttl") || r.contains("quota") || r.contains("too many")) {
            return "rate_limit";
        }
        if (r.contains("timeout") || r.contains("timed out") || r.contains("504") || r.contains("408")) {
            return "timeout";
        }
        if (r.contains("500") || r.contains("502") || r.contains("503") || r.contains("529")
                || r.contains("server") || r.contains("overloaded") || r.contains("unavailable")
                || r.contains("bad gateway") || r.contains("internal")) {
            return "server_error";
        }
        if (r.contains("network") || r.contains("connect") || r.contains("socket")
                || r.contains("reset") || r.contains("eof") || r.contains("dns")
                || r.contains("broken pipe") || r.contains("ioexception")) {
            return "network";
        }
        return "other";
    }

    private static String capLabel(String value) {
        return value.length() > MAX_BOUNDED_LABEL_CHARS
                ? value.substring(0, MAX_BOUNDED_LABEL_CHARS)
                : value;
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }

    static final class MicrometerBridgeCondition extends SpringBootCondition implements ConfigurationCondition {

        @Override
        public ConfigurationPhase getConfigurationPhase() {
            return ConfigurationPhase.REGISTER_BEAN;
        }

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Boolean rootEnabled = context.getEnvironment().getProperty("openhusky.enabled", Boolean.class, Boolean.TRUE);
            if (!Boolean.TRUE.equals(rootEnabled)) {
                return ConditionOutcome.noMatch("openhusky.enabled=false");
            }
            ConfigurableListableBeanFactory beanFactory = context.getBeanFactory();
            if (beanFactory == null || beanFactory.getBeanNamesForType(MeterRegistry.class, false, false).length == 0) {
                return ConditionOutcome.noMatch("No MeterRegistry bean available");
            }
            Boolean explicit = context.getEnvironment().getProperty("openhusky.metrics.micrometer.enabled", Boolean.class);
            if (Boolean.FALSE.equals(explicit)) {
                return ConditionOutcome.noMatch("openhusky.metrics.micrometer.enabled=false");
            }
            if (Boolean.TRUE.equals(explicit)) {
                return ConditionOutcome.match("openhusky.metrics.micrometer.enabled=true");
            }
            boolean otelEnabled = Boolean.TRUE.equals(
                    context.getEnvironment().getProperty("openhusky.otel.enabled", Boolean.class, Boolean.TRUE));
            boolean otelMetricsEnabled = Boolean.TRUE.equals(
                    context.getEnvironment().getProperty("openhusky.otel.metrics-enabled", Boolean.class, Boolean.TRUE));
            if (otelEnabled && otelMetricsEnabled && hasOpenTelemetryBean(beanFactory, context.getClassLoader())) {
                return ConditionOutcome.noMatch("OTel GenAI metrics already active");
            }
            return ConditionOutcome.match("MeterRegistry present and OTel GenAI metrics inactive");
        }

        private static boolean hasOpenTelemetryBean(ConfigurableListableBeanFactory beanFactory, ClassLoader cl) {
            if (!ClassUtils.isPresent("io.opentelemetry.api.OpenTelemetry", cl)) {
                return false;
            }
            try {
                Class<?> otelClass = Class.forName("io.opentelemetry.api.OpenTelemetry", false, cl);
                return beanFactory.getBeanNamesForType(otelClass, false, false).length > 0;
            } catch (ClassNotFoundException ex) {
                return false;
            }
        }
    }
}
