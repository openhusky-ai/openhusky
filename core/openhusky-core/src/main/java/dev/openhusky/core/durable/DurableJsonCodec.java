package dev.openhusky.core.durable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.session.SessionJsonCodec;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lossless JSON codec for durable turn runtime payloads ({@code input_json}, {@code metadata_json},
 * {@code checkpoint_json}, {@code result_payload_json}) reusing {@link SessionJsonCodec#sharedObjectMapper()}
 * so polymorphic {@link ContentBlock}s and null-valued {@code stateDelta} deletion keys round-trip cleanly.
 */
public final class DurableJsonCodec {

    public static final String RESERVED_METADATA_PREFIX = "openhusky.durable.";

    private static final ObjectMapper MAPPER = SessionJsonCodec.sharedObjectMapper();
    private static final ObjectMapper CANONICAL_MAPPER = MAPPER.copy()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private static final TypeReference<List<ContentBlock>> CONTENT_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<LinkedHashMap<String, Object>> LINKED_MAP_TYPE = new TypeReference<>() {};

    private DurableJsonCodec() {}

    public static String encodeContentBlocks(List<ContentBlock> blocks) {
        List<ContentBlock> effective = blocks == null ? List.of() : blocks;
        try {
            return MAPPER.writerFor(CONTENT_LIST_TYPE).writeValueAsString(effective);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Failed to serialize input content blocks", e);
        }
    }

    public static List<ContentBlock> decodeContentBlocks(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<ContentBlock> parsed = MAPPER.readValue(json, CONTENT_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Corrupted input content blocks JSON", e);
        }
    }

    public static String encodeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Failed to serialize metadata JSON", e);
        }
    }

    public static Map<String, Object> decodeMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            LinkedHashMap<String, Object> parsed = MAPPER.readValue(json, LINKED_MAP_TYPE);
            return (parsed == null || parsed.isEmpty()) ? Map.of() : Collections.unmodifiableMap(parsed);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Corrupted metadata JSON", e);
        }
    }

    public static String encodeCheckpointExtra(ContinuationCheckpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Map<String, Object> extra = new LinkedHashMap<>();
        if (checkpoint.guardrailDecision() != null && checkpoint.guardrailDecision() != GuardrailDecision.NONE) {
            extra.put("guardrailDecision", checkpoint.guardrailDecision().name());
        }
        if (checkpoint.pendingTerminationReason() != null) {
            extra.put("pendingTerminationReason", checkpoint.pendingTerminationReason().name());
        }
        if (checkpoint.pendingFinalOutputText() != null) {
            extra.put("pendingFinalOutputText", checkpoint.pendingFinalOutputText());
        }
        if (checkpoint.pendingErrorCode() != null) {
            extra.put("pendingErrorCode", checkpoint.pendingErrorCode());
        }
        if (checkpoint.pendingErrorMessage() != null) {
            extra.put("pendingErrorMessage", checkpoint.pendingErrorMessage());
        }
        if (checkpoint.activeHandoffTargetProfileId() != null) {
            extra.put("activeHandoffTargetProfileId", checkpoint.activeHandoffTargetProfileId());
        }
        if (checkpoint.effectiveModelId() != null) {
            extra.put("effectiveModelId", checkpoint.effectiveModelId());
        }
        if (checkpoint.effectiveProviderId() != null) {
            extra.put("effectiveProviderId", checkpoint.effectiveProviderId());
        }
        if (!checkpoint.blockedCommandIds().isEmpty()) {
            extra.put("blockedCommandIds", checkpoint.blockedCommandIds());
        }
        if (checkpoint.cleanupAttempts() > 0) {
            extra.put("cleanupAttempts", checkpoint.cleanupAttempts());
        }
        if (extra.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(extra);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Failed to serialize checkpoint JSON", e);
        }
    }

    public static Map<String, Object> decodeCheckpointExtra(String json) {
        return decodeMetadata(json);
    }

    public static String encodeJournalResult(JournalResultPayload payload) {
        if (payload == null) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Failed to serialize journal result payload", e);
        }
    }

    public static JournalResultPayload decodeJournalResult(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, JournalResultPayload.class);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Corrupted journal result payload JSON", e);
        }
    }

    public static String encodeCanonicalJson(Object value) {
        try {
            return CANONICAL_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new DurableException("DURABLE_CODEC_ERROR", "Failed to serialize canonical JSON", e);
        }
    }

    /**
     * Rejects any caller-supplied metadata key within the reserved {@value #RESERVED_METADATA_PREFIX} namespace.
     */
    public static void rejectReservedMetadataKeys(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return;
        }
        for (String key : metadata.keySet()) {
            if (key != null && key.startsWith(RESERVED_METADATA_PREFIX)) {
                throw new IllegalArgumentException(
                        "Metadata key '" + key + "' uses reserved namespace '" + RESERVED_METADATA_PREFIX + "'");
            }
        }
    }

    /**
     * Returns an unmodifiable copy of {@code metadata} with reserved {@value #RESERVED_METADATA_PREFIX} keys stripped.
     */
    public static Map<String, Object> stripReservedMetadataKeys(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().startsWith(RESERVED_METADATA_PREFIX)) {
                cleaned.put(entry.getKey(), entry.getValue());
            }
        }
        return cleaned.isEmpty() ? Map.of() : Collections.unmodifiableMap(cleaned);
    }

    static Map<String, Object> nullPreservingUnmodifiableCopy(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
