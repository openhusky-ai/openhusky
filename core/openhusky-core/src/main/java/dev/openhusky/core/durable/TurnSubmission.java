package dev.openhusky.core.durable;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.session.SessionHeader;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Validated request to submit a durable turn into {@link TurnStore} (RFC-028 §4.2, §4.4, §8).
 */
public record TurnSubmission(
        String turnId,
        String sessionId,
        String idempotencyKey,
        List<ContentBlock> inputContent,
        String source,
        String modelId,
        String providerId,
        String profileId,
        Map<String, Object> metadata,
        Integer maxAttempts,
        Integer maxYields,
        Instant nextAttemptAt
) {
    public static final int MAX_TURN_ID_LENGTH = 96;
    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int DEFAULT_MAX_YIELDS = 5;
    public static final String DEFAULT_SOURCE = "USER_PROMPT";

    public TurnSubmission {
        turnId = (turnId == null || turnId.isBlank()) ? UUID.randomUUID().toString() : turnId.trim();
        if (turnId.length() > MAX_TURN_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "turnId length exceeds " + MAX_TURN_ID_LENGTH + " characters: " + turnId.length());
        }
        sessionId = SessionHeader.requireSafeSessionId(sessionId);
        idempotencyKey = (idempotencyKey == null || idempotencyKey.isBlank()) ? null : idempotencyKey.trim();
        if (idempotencyKey != null && idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "idempotencyKey length exceeds " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        if (inputContent == null || inputContent.isEmpty()) {
            throw new IllegalArgumentException("inputContent must not be empty");
        }
        inputContent = List.copyOf(inputContent);
        source = (source == null || source.isBlank()) ? DEFAULT_SOURCE : source.trim();
        modelId = (modelId == null || modelId.isBlank()) ? null : modelId.trim();
        providerId = (providerId == null || providerId.isBlank()) ? null : providerId.trim();
        profileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
        DurableJsonCodec.rejectReservedMetadataKeys(metadata);
        metadata = DurableJsonCodec.nullPreservingUnmodifiableCopy(metadata);
        if (maxAttempts != null && maxAttempts <= 0) {
            maxAttempts = null;
        }
        if (maxYields != null && maxYields < 0) {
            maxYields = null;
        }
    }

    /**
     * Resolves the effective max recovery attempts, preferring an explicit per-submission override
     * and falling back to {@code runtimeDefault} (or {@value #DEFAULT_MAX_ATTEMPTS} if unset).
     */
    public int effectiveMaxAttempts(int runtimeDefault) {
        if (maxAttempts != null && maxAttempts > 0) {
            return maxAttempts;
        }
        return runtimeDefault > 0 ? runtimeDefault : DEFAULT_MAX_ATTEMPTS;
    }

    /**
     * Resolves the effective max cooperative shutdown yields, preferring an explicit per-submission
     * override (including {@code 0}) and falling back to {@code runtimeDefault} (or
     * {@value #DEFAULT_MAX_YIELDS} if unset).
     */
    public int effectiveMaxYields(int runtimeDefault) {
        if (maxYields != null && maxYields >= 0) {
            return maxYields;
        }
        return runtimeDefault >= 0 ? runtimeDefault : DEFAULT_MAX_YIELDS;
    }

    public static TurnSubmission text(String sessionId, String promptText) {
        Objects.requireNonNull(promptText, "promptText");
        return builder(sessionId, promptText).build();
    }

    public static Builder builder(String sessionId, String promptText) {
        Objects.requireNonNull(promptText, "promptText");
        return new Builder(sessionId, List.of(new ContentBlock.TextBlock(promptText)));
    }

    public static Builder builder(String sessionId, List<ContentBlock> inputContent) {
        return new Builder(sessionId, inputContent);
    }

    /**
     * Encodes {@link #inputContent()} as JSON for persistence in {@code openhusky_turns.input_json}.
     */
    public String encodeInputJson() {
        return DurableJsonCodec.encodeContentBlocks(inputContent);
    }

    /**
     * Computes the canonical 64-char SHA-256 hex payload digest for idempotency conflict detection (RFC-028 §4.4).
     */
    public String computePayloadDigest() {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("sessionId", sessionId);
        canonical.put("inputJson", encodeInputJson());
        canonical.put("source", source);
        canonical.put("modelId", modelId);
        canonical.put("providerId", providerId);
        canonical.put("profileId", profileId);
        canonical.put("metadata", metadata);
        return ToolInvocationId.sha256LowerHex(DurableJsonCodec.encodeCanonicalJson(canonical));
    }

    public static final class Builder {
        private String turnId;
        private final String sessionId;
        private String idempotencyKey;
        private List<ContentBlock> inputContent;
        private String source = DEFAULT_SOURCE;
        private String modelId;
        private String providerId;
        private String profileId;
        private Map<String, Object> metadata = Map.of();
        private Integer maxAttempts;
        private Integer maxYields;
        private Instant nextAttemptAt;

        private Builder(String sessionId, List<ContentBlock> inputContent) {
            this.sessionId = sessionId;
            this.inputContent = inputContent;
        }

        public Builder turnId(String turnId) {
            this.turnId = turnId;
            return this;
        }

        public Builder idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
            return this;
        }

        public Builder inputContent(List<ContentBlock> inputContent) {
            this.inputContent = inputContent;
            return this;
        }

        public Builder source(String source) {
            this.source = source;
            return this;
        }

        public Builder modelId(String modelId) {
            this.modelId = modelId;
            return this;
        }

        public Builder providerId(String providerId) {
            this.providerId = providerId;
            return this;
        }

        public Builder profileId(String profileId) {
            this.profileId = profileId;
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            this.metadata = metadata == null ? Map.of() : metadata;
            return this;
        }

        public Builder maxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
            return this;
        }

        public Builder maxYields(int maxYields) {
            this.maxYields = maxYields;
            return this;
        }

        public Builder nextAttemptAt(Instant nextAttemptAt) {
            this.nextAttemptAt = nextAttemptAt;
            return this;
        }

        public TurnSubmission build() {
            return new TurnSubmission(
                    turnId,
                    sessionId,
                    idempotencyKey,
                    inputContent,
                    source,
                    modelId,
                    providerId,
                    profileId,
                    metadata,
                    maxAttempts,
                    maxYields,
                    nextAttemptAt
            );
        }
    }
}
