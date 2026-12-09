package dev.openhusky.core.quota;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Cross-run, tenant-aware quota and rate-limit governance SPI anchored on {@code AgentRuntime}.
 *
 * <p>Implementations MUST be thread-safe and virtual-thread friendly (never hold {@code synchronized}
 * locks across network/Redis/DB calls).</p>
 */
public interface QuotaPolicy {

    /**
     * Admits a new run before {@code AgentEvent.RunStarted} is emitted.
     *
     * @return a non-null {@link QuotaLease} released unconditionally via {@link #releaseRun}
     * @throws QuotaExceededException if the tenant/principal exceeds pre-run limits (mapped to HTTP 429 in AG-UI)
     */
    QuotaLease acquireRun(RunQuotaRequest request);

    /**
     * Checked before each LLM step inside the run.
     */
    default StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
        return StepQuotaDecision.allow();
    }

    /**
     * Records actual (or locally estimated) step token and USD cost usage after every LLM step attempt.
     */
    default void recordStepUsage(QuotaLease lease, StepUsageReport report) {}

    /**
     * Unconditionally invoked in a {@code finally} block when the run exits.
     * MUST be idempotent and MUST NOT throw.
     */
    default void releaseRun(QuotaLease lease, RunUsageSummary summary) {}

    static QuotaPolicy unlimited() {
        return UnlimitedQuotaPolicy.INSTANCE;
    }

    record QuotaLease(
            String leaseId,
            String tenantId,
            String principalId,
            String sessionId,
            String runId,
            boolean isSubagent,
            String parentRunId,
            Instant acquiredAt,
            Map<String, Object> attributes
    ) {
        public QuotaLease {
            leaseId = Objects.requireNonNull(leaseId, "leaseId");
            tenantId = tenantId != null ? tenantId : "default";
            principalId = principalId != null ? principalId : "anonymous";
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            acquiredAt = acquiredAt != null ? acquiredAt : Instant.now();
            attributes = (attributes == null || attributes.isEmpty()) ? Map.of() : Map.copyOf(attributes);
        }
    }

    record RunQuotaRequest(
            String sessionId,
            String runId,
            Principal principal,
            ModelSpec model,
            boolean isSubagent,
            String parentSessionId,
            String parentRunId,
            String triggerSource,
            Map<String, Object> attributes
    ) {
        public RunQuotaRequest {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            principal = principal != null ? principal : Principal.anonymous();
            triggerSource = (triggerSource == null || triggerSource.isBlank()) ? "USER_PROMPT" : triggerSource;
            attributes = (attributes == null || attributes.isEmpty()) ? Map.of() : Map.copyOf(attributes);
        }
    }

    record StepQuotaRequest(
            int turnIndex,
            int stepIndex,
            ModelSpec model,
            int estimatedInputTokens,
            int maxOutputTokens,
            TokenUsage cumulativeRunUsage,
            double cumulativeRunCostUsd
    ) {
        public StepQuotaRequest {
            turnIndex = Math.max(0, turnIndex);
            stepIndex = Math.max(1, stepIndex);
            estimatedInputTokens = Math.max(0, estimatedInputTokens);
            maxOutputTokens = Math.max(0, maxOutputTokens);
            cumulativeRunUsage = cumulativeRunUsage != null ? cumulativeRunUsage : TokenUsage.ZERO;
            cumulativeRunCostUsd = Math.max(0.0, cumulativeRunCostUsd);
        }
    }

    sealed interface StepQuotaDecision permits
            StepQuotaDecision.Allow,
            StepQuotaDecision.Throttle,
            StepQuotaDecision.Deny {

        Allow ALLOW_SINGLETON = new Allow();

        record Allow() implements StepQuotaDecision {}

        record Throttle(Duration delay, String reason) implements StepQuotaDecision {
            public Throttle {
                delay = (delay == null || delay.isNegative()) ? Duration.ZERO : delay;
                reason = reason != null ? reason : "";
            }
        }

        record Deny(String quotaType, String reason, Duration retryAfter) implements StepQuotaDecision {
            public Deny {
                quotaType = (quotaType == null || quotaType.isBlank()) ? "QUOTA" : quotaType.trim();
                reason = reason != null ? reason : "";
                if (retryAfter != null && retryAfter.isNegative()) {
                    retryAfter = Duration.ZERO;
                }
            }
        }

        static Allow allow() { return ALLOW_SINGLETON; }
        static Throttle throttle(Duration delay, String reason) { return new Throttle(delay, reason); }
        static Deny deny(String quotaType, String reason, Duration retryAfter) {
            return new Deny(quotaType, reason, retryAfter);
        }
    }

    record StepUsageReport(
            int turnIndex,
            int stepIndex,
            ModelSpec model,
            String responseModelId,
            TokenUsage usage,
            double costUsd,
            boolean estimated,
            boolean abortedOrBlocked
    ) {
        public StepUsageReport {
            turnIndex = Math.max(0, turnIndex);
            stepIndex = Math.max(1, stepIndex);
            usage = usage != null ? usage : TokenUsage.ZERO;
            costUsd = Math.max(0.0, costUsd);
        }
    }

    record RunUsageSummary(
            RunTerminationReason terminationReason,
            TokenUsage totalUsage,
            double totalCostUsd,
            int turnsExecuted,
            int stepsExecuted,
            long durationMs
    ) {
        public RunUsageSummary {
            terminationReason = terminationReason != null ? terminationReason : RunTerminationReason.COMPLETED;
            totalUsage = totalUsage != null ? totalUsage : TokenUsage.ZERO;
            totalCostUsd = Math.max(0.0, totalCostUsd);
            turnsExecuted = Math.max(0, turnsExecuted);
            stepsExecuted = Math.max(0, stepsExecuted);
            durationMs = Math.max(0L, durationMs);
        }
    }
}

final class UnlimitedQuotaPolicy implements QuotaPolicy {

    static final UnlimitedQuotaPolicy INSTANCE = new UnlimitedQuotaPolicy();

    private UnlimitedQuotaPolicy() {}

    @Override
    public QuotaLease acquireRun(RunQuotaRequest request) {
        Objects.requireNonNull(request, "request");
        Principal p = request.principal();
        return new QuotaLease(
                "unlimited-" + UUID.randomUUID(),
                p.tenantId(),
                p.id(),
                request.sessionId(),
                request.runId(),
                request.isSubagent(),
                request.parentRunId(),
                Instant.now(),
                Map.of()
        );
    }
}
