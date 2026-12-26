package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongHistogram;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Low-cardinality OpenTelemetry {@link Meter} instruments for OpenHusky GenAI, tool, HITL,
 * guardrail, quota, retry, and run-lifecycle telemetry.
 */
final class OtelMetrics {

    private static final int MAX_BOUNDED_LABEL_CHARS = 64;

    private static final List<Long> TOKEN_USAGE_BUCKETS = List.of(
            1L, 4L, 16L, 64L, 256L, 1024L, 4096L, 16384L, 65536L,
            262144L, 1048576L, 4194304L, 16777216L, 67108864L
    );
    private static final List<Double> OPERATION_DURATION_BUCKETS = List.of(
            0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28,
            2.56, 5.12, 10.24, 20.48, 40.96, 81.92
    );
    private static final List<Double> TTFT_BUCKETS = List.of(
            0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28,
            2.56, 5.12, 10.24, 20.48, 40.96
    );
    private static final List<Double> TOOL_DURATION_BUCKETS = List.of(
            0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0,
            2.5, 5.0, 10.0, 30.0, 60.0
    );
    private static final List<Double> APPROVAL_WAIT_BUCKETS = List.of(
            0.5, 1.0, 2.0, 5.0, 10.0, 30.0, 60.0, 120.0,
            300.0, 600.0, 1800.0
    );
    private static final List<Double> ARGUMENT_POLICY_DURATION_BUCKETS = List.of(
            0.0001, 0.0005, 0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0
    );

    static final AttributeKey<String> GEN_AI_TOKEN_TYPE = AttributeKey.stringKey("gen_ai.token.type");
    static final AttributeKey<String> GEN_AI_AGENT_NAME = AttributeKey.stringKey("gen_ai.agent.name");
    static final AttributeKey<String> GEN_AI_TOOL_NAME = AttributeKey.stringKey("gen_ai.tool.name");
    static final AttributeKey<String> OPENHUSKY_TOOL_OUTCOME = AttributeKey.stringKey("openhusky.tool.outcome");
    static final AttributeKey<Boolean> OPENHUSKY_TOOL_EAGER = AttributeKey.booleanKey("openhusky.tool.eager");
    static final AttributeKey<Boolean> OPENHUSKY_APPROVAL_APPROVED = AttributeKey.booleanKey("openhusky.approval.approved");
    static final AttributeKey<String> OPENHUSKY_TERMINATION_REASON = AttributeKey.stringKey("openhusky.termination.reason");
    static final AttributeKey<String> OPENHUSKY_DOOM_LOOP_ACTION = AttributeKey.stringKey("openhusky.doom_loop.action");
    static final AttributeKey<String> OPENHUSKY_GUARDRAIL_DIRECTION = AttributeKey.stringKey("openhusky.guardrail.direction");
    static final AttributeKey<String> OPENHUSKY_GUARDRAIL_ACTION = AttributeKey.stringKey("openhusky.guardrail.action");
    static final AttributeKey<String> OPENHUSKY_GUARDRAIL_NAME = AttributeKey.stringKey("openhusky.guardrail.name");
    static final AttributeKey<String> OPENHUSKY_GUARDRAIL_CODE = AttributeKey.stringKey("openhusky.guardrail.code");
    static final AttributeKey<String> OPENHUSKY_QUOTA_TYPE = AttributeKey.stringKey("openhusky.quota.type");
    static final AttributeKey<String> OPENHUSKY_RETRY_REASON = AttributeKey.stringKey("openhusky.retry.reason");
    static final AttributeKey<String> OPENHUSKY_HANDOFF_FROM_PROFILE = AttributeKey.stringKey("openhusky.handoff.from_profile");
    static final AttributeKey<String> OPENHUSKY_HANDOFF_TO_PROFILE = AttributeKey.stringKey("openhusky.handoff.to_profile");
    static final AttributeKey<String> OPENHUSKY_POLICY_DECISION = AttributeKey.stringKey("openhusky.policy.decision");
    static final AttributeKey<String> OPENHUSKY_POLICY_STAGE = AttributeKey.stringKey("openhusky.policy.stage");
    static final AttributeKey<String> OPENHUSKY_POLICY_REASON = AttributeKey.stringKey("openhusky.policy.reason");

    private static final OtelMetrics DISABLED = new OtelMetrics();

    private final boolean enabled;
    private final String agentName;
    private final boolean emitLegacyGenAiSystem;

    private final LongHistogram tokenUsage;
    private final DoubleHistogram operationDuration;
    private final DoubleHistogram timeToFirstChunk;
    private final DoubleHistogram toolExecutionDuration;
    private final LongCounter toolCalls;
    private final LongUpDownCounter pendingApprovals;
    private final DoubleHistogram approvalWaitDuration;
    private final LongCounter doomLoopCount;
    private final LongCounter guardrailTriggeredCount;
    private final LongCounter quotaExceededCount;
    private final LongCounter runCompleted;
    private final LongCounter llmRetries;
    private final LongCounter agentHandoffs;
    private final LongCounter argumentPolicyDecisions;
    private final DoubleHistogram argumentPolicyDuration;

    private OtelMetrics() {
        this.enabled = false;
        this.agentName = null;
        this.emitLegacyGenAiSystem = false;
        this.tokenUsage = null;
        this.operationDuration = null;
        this.timeToFirstChunk = null;
        this.toolExecutionDuration = null;
        this.toolCalls = null;
        this.pendingApprovals = null;
        this.approvalWaitDuration = null;
        this.doomLoopCount = null;
        this.guardrailTriggeredCount = null;
        this.quotaExceededCount = null;
        this.runCompleted = null;
        this.llmRetries = null;
        this.agentHandoffs = null;
        this.argumentPolicyDecisions = null;
        this.argumentPolicyDuration = null;
    }

    private OtelMetrics(Meter meter, OpenHuskyOtelConfig config) {
        this.enabled = true;
        this.agentName = config.agentName();
        this.emitLegacyGenAiSystem = config.emitLegacyGenAiSystem();

        this.tokenUsage = meter.histogramBuilder("gen_ai.client.token.usage")
                .ofLongs()
                .setUnit("{token}")
                .setDescription("Number of input and output tokens used in GenAI client operations")
                .setExplicitBucketBoundariesAdvice(TOKEN_USAGE_BUCKETS)
                .build();

        this.operationDuration = meter.histogramBuilder("gen_ai.client.operation.duration")
                .setUnit("s")
                .setDescription("GenAI client operation duration in seconds")
                .setExplicitBucketBoundariesAdvice(OPERATION_DURATION_BUCKETS)
                .build();

        this.timeToFirstChunk = meter.histogramBuilder("gen_ai.client.operation.time_to_first_chunk")
                .setUnit("s")
                .setDescription("Time to first streaming chunk from GenAI client operation in seconds")
                .setExplicitBucketBoundariesAdvice(TTFT_BUCKETS)
                .build();

        this.toolExecutionDuration = meter.histogramBuilder("openhusky.tool.execution.duration")
                .setUnit("s")
                .setDescription("Tool execution duration in seconds excluding HITL approval wait")
                .setExplicitBucketBoundariesAdvice(TOOL_DURATION_BUCKETS)
                .build();

        this.toolCalls = meter.counterBuilder("openhusky.tool.calls")
                .setUnit("{call}")
                .setDescription("Count of tool calls by outcome")
                .build();

        this.pendingApprovals = meter.upDownCounterBuilder("openhusky.hitl.approvals.pending")
                .setUnit("{approval}")
                .setDescription("Current number of in-flight HITL approvals on this JVM")
                .build();

        this.approvalWaitDuration = meter.histogramBuilder("openhusky.hitl.approval.wait.duration")
                .setUnit("s")
                .setDescription("Time spent waiting for human approval in seconds")
                .setExplicitBucketBoundariesAdvice(APPROVAL_WAIT_BUCKETS)
                .build();

        this.doomLoopCount = meter.counterBuilder("openhusky.guardrail.doom_loop.count")
                .setUnit("{event}")
                .setDescription("Count of doom-loop detections")
                .build();

        this.guardrailTriggeredCount = meter.counterBuilder("openhusky.guardrail.triggered.count")
                .setUnit("{event}")
                .setDescription("Count of input/output guardrail activations")
                .build();

        this.quotaExceededCount = meter.counterBuilder("openhusky.quota.exceeded.count")
                .setUnit("{event}")
                .setDescription("Count of quota exceeded denials")
                .build();

        this.runCompleted = meter.counterBuilder("openhusky.run.completed")
                .setUnit("{run}")
                .setDescription("Count of completed agent runs by termination reason")
                .build();

        this.llmRetries = meter.counterBuilder("openhusky.llm.retries")
                .setUnit("{retry}")
                .setDescription("Count of scheduled LLM retries by normalized reason")
                .build();

        this.agentHandoffs = meter.counterBuilder("openhusky.agent.handoffs")
                .setUnit("{handoff}")
                .setDescription("Count of same-session agent profile handoffs")
                .build();

        this.argumentPolicyDecisions = meter.counterBuilder("openhusky.policy.argument.decisions")
                .setUnit("{decision}")
                .setDescription("Count of argument-level permission policy evaluations")
                .build();

        this.argumentPolicyDuration = meter.histogramBuilder("openhusky.policy.argument.evaluation.duration")
                .setUnit("s")
                .setDescription("Argument-level permission policy evaluation duration in seconds")
                .setExplicitBucketBoundariesAdvice(ARGUMENT_POLICY_DURATION_BUCKETS)
                .build();
    }

    static OtelMetrics disabled() {
        return DISABLED;
    }

    static OtelMetrics create(Meter meter, OpenHuskyOtelConfig config) {
        Objects.requireNonNull(config, "config");
        if (!config.metricsEnabled() || meter == null) {
            return DISABLED;
        }
        return new OtelMetrics(meter, config);
    }

    boolean isEnabled() {
        return enabled;
    }

    void recordLlmStep(
            ModelSpec model,
            ChatResponse response,
            Throwable failure,
            long attemptStartNanos,
            long firstTokenNanos,
            long endNanos
    ) {
        if (!enabled) {
            return;
        }
        String responseModel = resolveResponseModel(model, response);
        String errorType = resolveErrorType(response, failure);

        AttributesBuilder durAttrs = baseChatAttributes(model);
        if (responseModel != null) {
            durAttrs.put(OtelLlmInterceptor.GEN_AI_RESPONSE_MODEL, responseModel);
        }
        if (errorType != null) {
            durAttrs.put(OtelLlmInterceptor.ERROR_TYPE, errorType);
        }
        double durationSec = Math.max(0.0, (endNanos - attemptStartNanos) / 1_000_000_000.0);
        operationDuration.record(durationSec, durAttrs.build());

        if (firstTokenNanos > 0L) {
            double ttftSec = Math.max(0.0, Math.min(durationSec, (firstTokenNanos - attemptStartNanos) / 1_000_000_000.0));
            timeToFirstChunk.record(ttftSec, baseChatAttributes(model).build());
        }

        if (response != null && response.usage() != null) {
            recordTokenUsage(model, responseModel, response.usage());
        }
    }

    private void recordTokenUsage(ModelSpec model, String responseModel, TokenUsage usage) {
        recordTokenBucket(model, responseModel, "input", usage.inputTokens());
        recordTokenBucket(model, responseModel, "output", usage.outputTokens());
        recordTokenBucket(model, responseModel, "cache_read", usage.cacheReadTokens());
        recordTokenBucket(model, responseModel, "cache_creation", usage.cacheWriteTokens());
    }

    private void recordTokenBucket(ModelSpec model, String responseModel, String tokenType, int count) {
        if (count <= 0) {
            return;
        }
        AttributesBuilder attrs = baseChatAttributes(model);
        if (responseModel != null) {
            attrs.put(OtelLlmInterceptor.GEN_AI_RESPONSE_MODEL, responseModel);
        }
        attrs.put(GEN_AI_TOKEN_TYPE, tokenType);
        tokenUsage.record(count, attrs.build());
    }

    void recordToolExecution(String toolName, String outcome, boolean eager, double durationSeconds) {
        if (!enabled) {
            return;
        }
        AttributesBuilder attrs = Attributes.builder()
                .put(GEN_AI_TOOL_NAME, nonNull(toolName))
                .put(OPENHUSKY_TOOL_OUTCOME, outcome)
                .put(OPENHUSKY_TOOL_EAGER, eager);
        appendAgentName(attrs);
        Attributes built = attrs.build();
        toolExecutionDuration.record(Math.max(0.0, durationSeconds), built);
        toolCalls.add(1L, built);
    }

    Attributes pendingApprovalAttributes(String toolName) {
        if (!enabled) {
            return Attributes.empty();
        }
        AttributesBuilder attrs = Attributes.builder()
                .put(GEN_AI_TOOL_NAME, nonNull(toolName));
        appendAgentName(attrs);
        return attrs.build();
    }

    void incrementPendingApprovals(Attributes gaugeAttrs) {
        if (enabled) {
            pendingApprovals.add(1L, gaugeAttrs);
        }
    }

    void decrementPendingApprovals(Attributes gaugeAttrs) {
        if (enabled) {
            pendingApprovals.add(-1L, gaugeAttrs);
        }
    }

    void recordApprovalWait(String toolName, boolean approved, double waitSeconds) {
        if (!enabled) {
            return;
        }
        AttributesBuilder attrs = Attributes.builder()
                .put(GEN_AI_TOOL_NAME, nonNull(toolName))
                .put(OPENHUSKY_APPROVAL_APPROVED, approved);
        appendAgentName(attrs);
        approvalWaitDuration.record(Math.max(0.0, waitSeconds), attrs.build());
    }

    void recordDoomLoop(String toolName, String action) {
        if (!enabled) {
            return;
        }
        String normalizedAction = (action != null && !action.isBlank())
                ? capLabel(action.trim().toLowerCase(Locale.ROOT))
                : "unknown";
        AttributesBuilder attrs = Attributes.builder()
                .put(GEN_AI_TOOL_NAME, nonNull(toolName))
                .put(OPENHUSKY_DOOM_LOOP_ACTION, normalizedAction);
        appendAgentName(attrs);
        doomLoopCount.add(1L, attrs.build());
    }

    void recordGuardrailTriggered(String direction, String action, String guardrailName, String code) {
        if (!enabled) {
            return;
        }
        String safeName = (guardrailName != null && !guardrailName.isBlank())
                ? capLabel(guardrailName.trim())
                : "UNKNOWN";
        String safeCode = (code != null && !code.isBlank())
                ? capLabel(code.trim())
                : "UNKNOWN";
        AttributesBuilder attrs = Attributes.builder()
                .put(OPENHUSKY_GUARDRAIL_DIRECTION, nonNull(direction))
                .put(OPENHUSKY_GUARDRAIL_ACTION, nonNull(action))
                .put(OPENHUSKY_GUARDRAIL_NAME, safeName)
                .put(OPENHUSKY_GUARDRAIL_CODE, safeCode);
        appendAgentName(attrs);
        guardrailTriggeredCount.add(1L, attrs.build());
    }

    void recordQuotaExceeded(String quotaType) {
        if (!enabled) {
            return;
        }
        String safeType = (quotaType != null && !quotaType.isBlank())
                ? capLabel(quotaType.trim())
                : "QUOTA";
        AttributesBuilder attrs = Attributes.builder()
                .put(OPENHUSKY_QUOTA_TYPE, safeType);
        appendAgentName(attrs);
        quotaExceededCount.add(1L, attrs.build());
    }

    void recordRunCompleted(String terminationReason) {
        if (!enabled) {
            return;
        }
        AttributesBuilder attrs = Attributes.builder()
                .put(OPENHUSKY_TERMINATION_REASON,
                        (terminationReason != null && !terminationReason.isBlank()) ? terminationReason : "UNKNOWN");
        appendAgentName(attrs);
        runCompleted.add(1L, attrs.build());
    }

    void recordLlmRetry(ModelSpec model, String rawReason) {
        if (!enabled) {
            return;
        }
        AttributesBuilder attrs = Attributes.builder();
        if (model != null) {
            if (model.provider() != null && !model.provider().isBlank()) {
                attrs.put(OtelLlmInterceptor.GEN_AI_PROVIDER_NAME, model.provider());
                if (emitLegacyGenAiSystem) {
                    attrs.put(OtelLlmInterceptor.GEN_AI_SYSTEM, model.provider());
                }
            }
            if (model.id() != null && !model.id().isBlank()) {
                attrs.put(OtelLlmInterceptor.GEN_AI_REQUEST_MODEL, model.id());
            }
        }
        attrs.put(OPENHUSKY_RETRY_REASON, classifyRetryReason(rawReason));
        appendAgentName(attrs);
        llmRetries.add(1L, attrs.build());
    }

    void recordAgentHandoff(String fromProfile, String toProfile) {
        if (!enabled) {
            return;
        }
        String from = (fromProfile == null || fromProfile.isBlank()) ? "root" : capLabel(fromProfile.trim());
        String to = (toProfile == null || toProfile.isBlank()) ? "root" : capLabel(toProfile.trim());
        AttributesBuilder attrs = Attributes.builder()
                .put(OPENHUSKY_HANDOFF_FROM_PROFILE, from)
                .put(OPENHUSKY_HANDOFF_TO_PROFILE, to);
        appendAgentName(attrs);
        agentHandoffs.add(1L, attrs.build());
    }

    void recordArgumentPolicyDecision(ToolArgumentPolicyObserver.Observation observation) {
        if (!enabled || observation == null) {
            return;
        }
        // RFC-034 §4: Strictly bounded enum labels ONLY — never ruleId, arguments, principal, state, or exception text.
        AttributesBuilder attrs = Attributes.builder()
                .put(OPENHUSKY_POLICY_DECISION, observation.decision() != null ? observation.decision().name() : "UNKNOWN")
                .put(OPENHUSKY_POLICY_STAGE, observation.stage() != null ? observation.stage().name() : "UNKNOWN")
                .put(OPENHUSKY_POLICY_REASON, observation.reason() != null ? observation.reason().name() : "NONE");
        appendAgentName(attrs);
        Attributes built = attrs.build();
        argumentPolicyDecisions.add(1L, built);
        argumentPolicyDuration.record(Math.max(0.0, observation.durationNanos() / 1_000_000_000.0), built);
    }

    static String classifyRetryReason(String reason) {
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

    private AttributesBuilder baseChatAttributes(ModelSpec model) {
        AttributesBuilder attrs = Attributes.builder()
                .put(OtelLlmInterceptor.GEN_AI_OPERATION_NAME, "chat");
        if (model != null) {
            if (model.provider() != null && !model.provider().isBlank()) {
                attrs.put(OtelLlmInterceptor.GEN_AI_PROVIDER_NAME, model.provider());
                if (emitLegacyGenAiSystem) {
                    attrs.put(OtelLlmInterceptor.GEN_AI_SYSTEM, model.provider());
                }
            }
            if (model.id() != null && !model.id().isBlank()) {
                attrs.put(OtelLlmInterceptor.GEN_AI_REQUEST_MODEL, model.id());
            }
        }
        appendAgentName(attrs);
        return attrs;
    }

    private void appendAgentName(AttributesBuilder attrs) {
        if (agentName != null) {
            attrs.put(GEN_AI_AGENT_NAME, agentName);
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

    private static String resolveErrorType(ChatResponse response, Throwable failure) {
        if (failure != null) {
            return failure.getClass().getName();
        }
        if (response != null && response.stopReason() == StopReason.ERROR) {
            return "model_error";
        }
        return null;
    }

    private static String capLabel(String value) {
        return value.length() > MAX_BOUNDED_LABEL_CHARS
                ? value.substring(0, MAX_BOUNDED_LABEL_CHARS)
                : value;
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
