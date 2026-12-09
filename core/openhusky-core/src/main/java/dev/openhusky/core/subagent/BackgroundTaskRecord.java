package dev.openhusky.core.subagent;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable durable record of a background subagent task (RFC-018 §3.2).
 */
public record BackgroundTaskRecord(
        String taskId,
        String parentSessionId,
        String childSessionId,
        String subagentName,
        String tenantId,
        String principalId,
        String prompt,
        BackgroundTaskStatus status,
        SubagentDeliveryMode deliveryMode,
        ParentClosePolicy parentClosePolicy,
        String resultText,
        String errorMessage,
        Map<String, Object> details,
        String ownerInstanceId,
        Instant heartbeatAt,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt,
        int delegationDepth
) {
    public BackgroundTaskRecord {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (parentSessionId == null || parentSessionId.isBlank()) {
            throw new IllegalArgumentException("parentSessionId must not be blank");
        }
        if (childSessionId == null || childSessionId.isBlank()) {
            throw new IllegalArgumentException("childSessionId must not be blank");
        }
        if (subagentName == null || subagentName.isBlank()) {
            throw new IllegalArgumentException("subagentName must not be blank");
        }
        prompt = prompt == null ? "" : prompt;
        status = Objects.requireNonNull(status, "status");
        deliveryMode = deliveryMode != null ? deliveryMode : SubagentDeliveryMode.WAKEUP;
        parentClosePolicy = parentClosePolicy != null ? parentClosePolicy : ParentClosePolicy.CANCEL_ON_PARENT_ABORT;
        details = (details == null || details.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(details));
        createdAt = createdAt != null ? createdAt : Instant.now();
        updatedAt = updatedAt != null ? updatedAt : createdAt;
        heartbeatAt = heartbeatAt != null ? heartbeatAt : createdAt;
        delegationDepth = Math.max(0, delegationDepth);
    }
}
