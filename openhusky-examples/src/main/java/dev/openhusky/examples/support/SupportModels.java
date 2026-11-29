package dev.openhusky.examples.support;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable DTOs and structured-output records for Demo 2 (Multi-Tenant Enterprise Support Desk).
 */
public final class SupportModels {

    private SupportModels() {}

    public record TicketTriage(
            String category,
            String severity,
            String sentiment,
            double confidence,
            List<String> citedPolicies,
            boolean requiresSupervisor,
            String recommendedAction
    ) {}

    public record PendingApprovalView(
            String approvalId,
            String sessionId,
            String tenantId,
            String principalId,
            String toolCallId,
            String toolName,
            String argumentsJson,
            String reason,
            Instant requestedAt
    ) {}

    public record SpanEventView(
            String name,
            long epochNanos,
            Map<String, String> attributes
    ) {}

    public record SpanView(
            String traceId,
            String spanId,
            String parentSpanId,
            String name,
            String operation,
            String kind,
            String tenantId,
            String sessionId,
            String runId,
            long startEpochNanos,
            long endEpochNanos,
            long durationMs,
            String status,
            Long inputTokens,
            Long outputTokens,
            Map<String, String> attributes,
            List<SpanEventView> events
    ) {}

    public record MemoryFact(
            String fact,
            String category,
            String savedAt,
            String sourceSessionId
    ) {}
}
