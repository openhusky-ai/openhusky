package io.github.huskyruntime.session;

import java.time.Instant;
import java.util.Objects;

/**
 * Lightweight session summary projection returned by {@link SessionStore#list(SessionQuery)}
 * without loading full message payloads.
 */
public record SessionSummary(
        String id,
        String title,
        String tenantId,
        String principalId,
        String agentId,
        String sessionKey,
        Instant createdAt,
        Instant updatedAt,
        int entryCount,
        String leafEntryId,
        String parentSessionId
) {
    public SessionSummary {
        id = Objects.requireNonNull(id, "id");
        tenantId = tenantId == null ? SessionHeader.DEFAULT_TENANT_ID : tenantId;
        principalId = principalId == null ? SessionHeader.DEFAULT_PRINCIPAL_ID : principalId;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        if (entryCount < 0) {
            entryCount = 0;
        }
    }
}
