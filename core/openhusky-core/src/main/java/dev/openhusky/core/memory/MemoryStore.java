package dev.openhusky.core.memory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Multi-tenant, key-idempotent long-term memory storage SPI.
 */
public interface MemoryStore {

    /**
     * Generates an opaque memory record identifier.
     */
    static String generateMemoryId() {
        return "mem_" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Idempotent key-based upsert within {@code scope}.
     * If a record with the same {@code (scope, request.key())} already exists, updates its content,
     * tags, metadata, expiresAt, and updatedAt while preserving its stable {@code id} and {@code createdAt}.
     */
    MemoryRecord upsert(MemoryScope scope, MemoryPutRequest request);

    /** Returns non-expired record matching exact {@code (scope, id)}. */
    Optional<MemoryRecord> get(MemoryScope scope, String id);

    /** Returns non-expired record matching exact {@code (scope, key)}. */
    Optional<MemoryRecord> getByKey(MemoryScope scope, String key);

    /**
     * Searches non-expired memories strictly inside {@code scope}.
     * Semantic/vector implementations can rank {@code query.query()} semantically behind this exact
     * contract while still enforcing {@code scope} and {@code tags}.
     */
    List<MemoryRecord> search(MemoryScope scope, MemoryQuery query);

    /** Lists up to {@code limit} most recently updated non-expired memories in {@code scope}. */
    List<MemoryRecord> list(MemoryScope scope, int limit);

    /** Deletes a memory in {@code scope} matching either {@code id} or {@code key}. */
    boolean delete(MemoryScope scope, String idOrKey);

    /** Deletes all memories in exact {@code scope}. Returns deleted count. */
    int deleteByScope(MemoryScope scope);

    /** GDPR / user-offboarding helper: deletes all memories for {@code (tenantId, principalId)} across all agents and namespaces. */
    int deleteByPrincipal(String tenantId, String principalId);

    /** Purges expired memories with {@code expiresAt <= now}. Returns deleted count. */
    int deleteExpired(Instant now);
}
