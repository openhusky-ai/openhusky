package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.ObjectCodec;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Streaming events emitted over SSE by {@code message/stream}.
 */
@JsonDeserialize(using = A2aStreamEvent.Deserializer.class)
public sealed interface A2aStreamEvent permits
        A2aStreamEvent.TaskStatusUpdateEvent,
        A2aStreamEvent.TaskArtifactUpdateEvent,
        A2aStreamEvent.TaskSnapshotEvent {

    String taskId();

    String contextId();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record TaskStatusUpdateEvent(
            String taskId,
            String contextId,
            A2aTaskStatus status,
            @JsonProperty("final")
            boolean isFinal,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> metadata
    ) implements A2aStreamEvent {
        public TaskStatusUpdateEvent {
            taskId = Objects.requireNonNull(taskId, "taskId");
            contextId = Objects.requireNonNull(contextId, "contextId");
            status = Objects.requireNonNull(status, "status");
            metadata = copyMap(metadata);
        }

        @JsonProperty("kind")
        public String kind() {
            return "status-update";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record TaskArtifactUpdateEvent(
            String taskId,
            String contextId,
            A2aArtifact artifact,
            boolean append,
            boolean lastChunk,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> metadata
    ) implements A2aStreamEvent {
        public TaskArtifactUpdateEvent {
            taskId = Objects.requireNonNull(taskId, "taskId");
            contextId = Objects.requireNonNull(contextId, "contextId");
            artifact = Objects.requireNonNull(artifact, "artifact");
            metadata = copyMap(metadata);
        }

        @JsonProperty("kind")
        public String kind() {
            return "artifact-update";
        }
    }

    /**
     * Full task snapshot emitted on an SSE stream; serializes directly as the {@link A2aTask}
     * JSON object ({@code "kind": "task"}) per the A2A JSON-RPC wire specification.
     */
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record TaskSnapshotEvent(@JsonValue A2aTask task) implements A2aStreamEvent {
        public TaskSnapshotEvent {
            task = Objects.requireNonNull(task, "task");
        }

        @Override
        public String taskId() {
            return task.id();
        }

        @Override
        public String contextId() {
            return task.contextId();
        }
    }

    private static Map<String, Object> copyMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    final class Deserializer extends JsonDeserializer<A2aStreamEvent> {
        @Override
        @SuppressWarnings("unchecked")
        public A2aStreamEvent deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            ObjectCodec codec = p.getCodec();
            JsonNode node = codec.readTree(p);
            if (node == null || !node.isObject()) {
                throw new IOException("Expected JSON object for A2aStreamEvent");
            }
            String kind = textOrNull(node, "kind");
            if (kind == null || kind.isBlank()) {
                kind = textOrNull(node, "type");
            }
            if (kind != null && !kind.isBlank()) {
                String normalized = kind.trim().toLowerCase(Locale.ROOT);
                if ("status-update".equals(normalized) || "status_update".equals(normalized)) {
                    return parseStatusUpdate(codec, node);
                }
                if ("artifact-update".equals(normalized) || "artifact_update".equals(normalized)) {
                    return parseArtifactUpdate(codec, node);
                }
                if ("task".equals(normalized)) {
                    return new TaskSnapshotEvent(codec.treeToValue(node, A2aTask.class));
                }
            }

            if (node.has("task") && node.get("task").isObject()) {
                return new TaskSnapshotEvent(codec.treeToValue(node.get("task"), A2aTask.class));
            }
            if (node.has("artifact") && node.has("taskId")) {
                return parseArtifactUpdate(codec, node);
            }
            if (node.has("status") && node.has("taskId")) {
                return parseStatusUpdate(codec, node);
            }
            if (node.has("id") && node.has("status")) {
                return new TaskSnapshotEvent(codec.treeToValue(node, A2aTask.class));
            }
            throw new IOException("Unable to classify A2aStreamEvent payload: " + node);
        }

        @SuppressWarnings("unchecked")
        private static TaskStatusUpdateEvent parseStatusUpdate(ObjectCodec codec, JsonNode node) throws IOException {
            String taskId = textOrNull(node, "taskId");
            String contextId = textOrNull(node, "contextId");
            A2aTaskStatus status = codec.treeToValue(node.get("status"), A2aTaskStatus.class);
            boolean isFinal = node.has("final")
                    ? node.get("final").asBoolean(false)
                    : (node.has("isFinal") && node.get("isFinal").asBoolean(false));
            Map<String, Object> metadata = node.has("metadata") && node.get("metadata").isObject()
                    ? codec.treeToValue(node.get("metadata"), Map.class)
                    : Map.of();
            return new TaskStatusUpdateEvent(taskId, contextId, status, isFinal, metadata);
        }

        @SuppressWarnings("unchecked")
        private static TaskArtifactUpdateEvent parseArtifactUpdate(ObjectCodec codec, JsonNode node) throws IOException {
            String taskId = textOrNull(node, "taskId");
            String contextId = textOrNull(node, "contextId");
            A2aArtifact artifact = codec.treeToValue(node.get("artifact"), A2aArtifact.class);
            boolean append = node.has("append") && node.get("append").asBoolean(false);
            boolean lastChunk = node.has("lastChunk") && node.get("lastChunk").asBoolean(false);
            Map<String, Object> metadata = node.has("metadata") && node.get("metadata").isObject()
                    ? codec.treeToValue(node.get("metadata"), Map.class)
                    : Map.of();
            return new TaskArtifactUpdateEvent(taskId, contextId, artifact, append, lastChunk, metadata);
        }

        private static String textOrNull(JsonNode node, String field) {
            JsonNode child = node.get(field);
            return (child != null && child.isTextual()) ? child.asText() : null;
        }
    }
}
