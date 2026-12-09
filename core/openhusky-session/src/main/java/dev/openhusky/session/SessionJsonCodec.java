package dev.openhusky.session;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.util.Map;
import java.util.Objects;

/**
 * Lossless JSON codec for {@link SessionHeader}, {@link SessionEntry}, and {@code openhusky-ai} domain types
 * using non-invasive Jackson MixIns and a single shared {@link ObjectMapper}.
 */
public final class SessionJsonCodec {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final ObjectMapper SHARED_MAPPER = buildObjectMapper();

    private SessionJsonCodec() {}

    private static ObjectMapper buildObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.addMixIn(Message.class, MessageMixIn.class);
        mapper.addMixIn(ContentBlock.class, ContentBlockMixIn.class);
        mapper.addMixIn(SessionEntry.class, SessionEntryMixIn.class);
        mapper.addMixIn(JsonlLine.class, JsonlLineMixIn.class);
        return mapper;
    }

    public static ObjectMapper sharedObjectMapper() {
        return SHARED_MAPPER;
    }

    public static String encodeHeader(SessionHeader header) {
        Objects.requireNonNull(header, "header");
        return writeValueAsString(header);
    }

    public static SessionHeader decodeHeader(String json) {
        return readValue(json, SessionHeader.class, "SessionHeader");
    }

    public static String encodeEntry(SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        return writeValueAsString(entry);
    }

    public static SessionEntry decodeEntry(String json) {
        return readValue(json, SessionEntry.class, "SessionEntry");
    }

    public static String encodeMessage(Message message) {
        Objects.requireNonNull(message, "message");
        return writeValueAsString(message);
    }

    public static Message decodeMessage(String json) {
        return readValue(json, Message.class, "Message");
    }

    public static String encodeBranchSnapshot(BranchSnapshot snapshot) {
        return writeValueAsString(snapshot == null ? BranchSnapshot.EMPTY : snapshot);
    }

    public static BranchSnapshot decodeBranchSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return BranchSnapshot.EMPTY;
        }
        return readValue(json, BranchSnapshot.class, "BranchSnapshot");
    }

    public static String encodeMetadata(Map<String, Object> metadata) {
        return writeValueAsString(metadata == null ? Map.of() : metadata);
    }

    public static Map<String, Object> decodeMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = SHARED_MAPPER.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException e) {
            throw new SessionCorruptionException("Corrupted metadata JSON", e);
        }
    }

    static String encodeJsonlLine(JsonlLine line) {
        Objects.requireNonNull(line, "line");
        return writeValueAsString(line);
    }

    static JsonlLine decodeJsonlLine(String json) {
        return readValue(json, JsonlLine.class, "JsonlLine");
    }

    public static String writeValueAsString(Object value) {
        try {
            return SHARED_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new SessionCorruptionException("Failed to serialize session JSON", e);
        }
    }

    private static <T> T readValue(String json, Class<T> type, String label) {
        if (json == null || json.isBlank()) {
            throw new SessionCorruptionException("Empty JSON for " + label);
        }
        try {
            T value = SHARED_MAPPER.readValue(json, type);
            if (value == null) {
                throw new SessionCorruptionException("Decoded null " + label);
            }
            return value;
        } catch (SessionException se) {
            throw se;
        } catch (JsonProcessingException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SessionException se) {
                throw se;
            }
            throw new SessionCorruptionException("Corrupted " + label + " JSON", e);
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "role")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = Message.SystemMessage.class, name = "system"),
            @JsonSubTypes.Type(value = Message.UserMessage.class, name = "user"),
            @JsonSubTypes.Type(value = Message.AssistantMessage.class, name = "assistant"),
            @JsonSubTypes.Type(value = Message.ToolMessage.class, name = "tool")
    })
    private interface MessageMixIn {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ContentBlock.TextBlock.class, name = "text"),
            @JsonSubTypes.Type(value = ContentBlock.ThinkingBlock.class, name = "thinking"),
            @JsonSubTypes.Type(value = ContentBlock.ImageBlock.class, name = "image"),
            @JsonSubTypes.Type(value = ContentBlock.DocumentBlock.class, name = "document"),
            @JsonSubTypes.Type(value = ContentBlock.ToolCallBlock.class, name = "tool_call"),
            @JsonSubTypes.Type(value = ContentBlock.ToolResultBlock.class, name = "tool_result")
    })
    private interface ContentBlockMixIn {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "entryType")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = SessionEntry.MessageEntry.class, name = "message"),
            @JsonSubTypes.Type(value = SessionEntry.CompactionEntry.class, name = "compaction"),
            @JsonSubTypes.Type(value = SessionEntry.StatePatchEntry.class, name = "state_patch"),
            @JsonSubTypes.Type(value = SessionEntry.ModelChangeEntry.class, name = "model_change"),
            @JsonSubTypes.Type(value = SessionEntry.ProfileChangeEntry.class, name = "profile_change"),
            @JsonSubTypes.Type(value = SessionEntry.SessionInfoEntry.class, name = "session_info"),
            @JsonSubTypes.Type(value = SessionEntry.CustomEntry.class, name = "custom"),
            @JsonSubTypes.Type(value = SessionEntry.ApprovalGrantEntry.class, name = "approval_grant"),
            @JsonSubTypes.Type(value = SessionEntry.PendingApprovalEntry.class, name = "pending_approval")
    })
    private interface SessionEntryMixIn {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "recordType")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = JsonlLine.HeaderLine.class, name = "header"),
            @JsonSubTypes.Type(value = JsonlLine.EntryLine.class, name = "entry"),
            @JsonSubTypes.Type(value = JsonlLine.LeafLine.class, name = "leaf")
    })
    private interface JsonlLineMixIn {}
}
