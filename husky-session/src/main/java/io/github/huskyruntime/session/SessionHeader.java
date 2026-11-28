package io.github.huskyruntime.session;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Storage-level metadata header for a session tree, supporting multi-tenant isolation,
 * channel routing keys, fork ancestry, and arbitrary extension metadata.
 */
public record SessionHeader(
        int version,
        String id,
        Instant createdAt,
        String tenantId,
        String principalId,
        String agentId,
        String sessionKey,
        String parentSessionId,
        String parentEntryId,
        Map<String, Object> metadata
) {
    public static final int CURRENT_FORMAT_VERSION = 1;
    public static final String DEFAULT_TENANT_ID = "default";
    public static final String DEFAULT_PRINCIPAL_ID = "anonymous";

    public SessionHeader {
        if (version <= 0) {
            throw new SessionCorruptionException("Session header version must be positive, got: " + version);
        }
        id = requireSafeSessionId(id);
        createdAt = createdAt == null ? Instant.now() : createdAt;
        tenantId = (tenantId == null || tenantId.isBlank()) ? DEFAULT_TENANT_ID : tenantId;
        principalId = (principalId == null || principalId.isBlank()) ? DEFAULT_PRINCIPAL_ID : principalId;
        agentId = normalizeBlank(agentId);
        sessionKey = normalizeBlank(sessionKey);
        parentSessionId = normalizeBlank(parentSessionId);
        parentEntryId = normalizeBlank(parentEntryId);
        metadata = unmodifiableCopy(metadata);
    }

    public static SessionHeader defaults(String sessionId) {
        return new SessionHeader(
                CURRENT_FORMAT_VERSION,
                sessionId,
                Instant.now(),
                DEFAULT_TENANT_ID,
                DEFAULT_PRINCIPAL_ID,
                null,
                null,
                null,
                null,
                Map.of()
        );
    }

    public static Builder builder(String sessionId) {
        return new Builder(sessionId);
    }

    /**
     * Validates that {@code sessionId} is non-blank and safe against path traversal or control characters.
     */
    public static String requireSafeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new SessionCorruptionException("sessionId must not be null or blank");
        }
        if (".".equals(sessionId) || sessionId.contains("..")
                || sessionId.indexOf('/') >= 0 || sessionId.indexOf('\\') >= 0) {
            throw new SessionCorruptionException("Unsafe sessionId (path traversal prohibited): " + sessionId);
        }
        for (int i = 0; i < sessionId.length(); i++) {
            if (Character.isISOControl(sessionId.charAt(i))) {
                throw new SessionCorruptionException("Unsafe sessionId (control character prohibited)");
            }
        }
        return sessionId;
    }

    private static String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }

    private static Map<String, Object> unmodifiableCopy(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    public static final class Builder {
        private int version = CURRENT_FORMAT_VERSION;
        private final String id;
        private Instant createdAt;
        private String tenantId = DEFAULT_TENANT_ID;
        private String principalId = DEFAULT_PRINCIPAL_ID;
        private String agentId;
        private String sessionKey;
        private String parentSessionId;
        private String parentEntryId;
        private Map<String, Object> metadata = Map.of();

        private Builder(String id) {
            this.id = requireSafeSessionId(id);
        }

        public Builder version(int version) {
            this.version = version;
            return this;
        }

        public Builder createdAt(Instant createdAt) {
            this.createdAt = createdAt;
            return this;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder principalId(String principalId) {
            this.principalId = principalId;
            return this;
        }

        public Builder agentId(String agentId) {
            this.agentId = agentId;
            return this;
        }

        public Builder sessionKey(String sessionKey) {
            this.sessionKey = sessionKey;
            return this;
        }

        public Builder parentSessionId(String parentSessionId) {
            this.parentSessionId = parentSessionId;
            return this;
        }

        public Builder parentEntryId(String parentEntryId) {
            this.parentEntryId = parentEntryId;
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            this.metadata = metadata == null ? Map.of() : metadata;
            return this;
        }

        public SessionHeader build() {
            return new SessionHeader(
                    version,
                    id,
                    createdAt != null ? createdAt : Instant.now(),
                    tenantId,
                    principalId,
                    agentId,
                    sessionKey,
                    parentSessionId,
                    parentEntryId,
                    metadata
            );
        }
    }
}
