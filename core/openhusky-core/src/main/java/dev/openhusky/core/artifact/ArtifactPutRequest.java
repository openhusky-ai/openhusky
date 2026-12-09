package dev.openhusky.core.artifact;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable write request for storing an artifact in {@link ArtifactStore}.
 */
public record ArtifactPutRequest(
        ArtifactScope scope,
        String name,
        String contentType,
        String idempotencyKey,
        Duration ttl,
        Map<String, Object> attributes
) {
    public static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";
    public static final String TEXT_PLAIN_UTF8 = "text/plain; charset=utf-8";

    public ArtifactPutRequest {
        scope = Objects.requireNonNull(scope, "scope");
        name = validateText(name, "name", 255, false);
        contentType = (contentType == null || contentType.isBlank())
                ? DEFAULT_CONTENT_TYPE
                : validateText(contentType, "contentType", 128, false);
        idempotencyKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? null
                : validateText(idempotencyKey, "idempotencyKey", 191, true);
        if (ttl != null && (ttl.isNegative() || ttl.isZero())) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    public static Builder builder(ArtifactScope scope, String name) {
        return new Builder(scope, name);
    }

    private static String validateText(String raw, String field, int maxLength, boolean nullable) {
        if (raw == null || raw.isBlank()) {
            if (nullable) {
                return null;
            }
            throw new IllegalArgumentException(field + " must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(field + " length must be <= " + maxLength + ": " + trimmed.length());
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException(field + " must not contain control characters");
            }
        }
        return trimmed;
    }

    public static final class Builder {
        private final ArtifactScope scope;
        private final String name;
        private String contentType = DEFAULT_CONTENT_TYPE;
        private String idempotencyKey;
        private Duration ttl;
        private final Map<String, Object> attributes = new LinkedHashMap<>();

        private Builder(ArtifactScope scope, String name) {
            this.scope = Objects.requireNonNull(scope, "scope");
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder contentType(String contentType) {
            this.contentType = contentType;
            return this;
        }

        public Builder idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
            return this;
        }

        public Builder ttl(Duration ttl) {
            this.ttl = ttl;
            return this;
        }

        public Builder attribute(String key, Object value) {
            Objects.requireNonNull(key, "key");
            this.attributes.put(key, value);
            return this;
        }

        public Builder attributes(Map<String, Object> attributes) {
            if (attributes != null) {
                this.attributes.putAll(attributes);
            }
            return this;
        }

        public ArtifactPutRequest build() {
            return new ArtifactPutRequest(scope, name, contentType, idempotencyKey, ttl, attributes);
        }
    }
}
