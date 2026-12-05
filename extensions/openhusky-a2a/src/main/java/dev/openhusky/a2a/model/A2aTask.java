package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Stateful A2A task record returned by {@code message/send}, {@code tasks/get}, and {@code tasks/cancel}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aTask(
        String id,
        String contextId,
        A2aTaskStatus status,
        List<A2aArtifact> artifacts,
        List<A2aMessage> history,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, Object> metadata
) {
    public A2aTask {
        id = Objects.requireNonNull(id, "id");
        contextId = Objects.requireNonNull(contextId, "contextId");
        status = Objects.requireNonNull(status, "status");
        artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        history = history == null ? List.of() : List.copyOf(history);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    @JsonProperty("kind")
    public String kind() {
        return "task";
    }

    /**
     * Extracts plain text from the task's artifacts, falling back to {@code status.message()}.
     */
    public String plainText() {
        StringBuilder sb = new StringBuilder();
        for (A2aArtifact artifact : artifacts) {
            String text = artifact.plainText();
            if (!text.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        }
        if (sb.length() > 0) {
            return sb.toString();
        }
        if (status.message() != null) {
            return status.message().plainText();
        }
        return "";
    }

    /**
     * Collects all {@link A2aPart.DataPart} instances across {@code status.message()} and {@code artifacts}.
     */
    public List<A2aPart.DataPart> allDataParts() {
        List<A2aPart.DataPart> result = new ArrayList<>();
        if (status.message() != null) {
            result.addAll(status.message().dataParts());
        }
        for (A2aArtifact artifact : artifacts) {
            result.addAll(artifact.dataParts());
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Returns a copy of this task with {@link #history()} trimmed to at most the latest
     * {@code historyLength} messages ({@code null} retains full history; {@code <= 0} returns empty history).
     */
    public A2aTask withHistoryLength(Integer historyLength) {
        if (historyLength == null) {
            return this;
        }
        if (historyLength <= 0) {
            return new A2aTask(id, contextId, status, artifacts, List.of(), metadata);
        }
        if (history.size() <= historyLength) {
            return this;
        }
        List<A2aMessage> trimmed = history.subList(history.size() - historyLength, history.size());
        return new A2aTask(id, contextId, status, artifacts, trimmed, metadata);
    }

    public A2aTask withMetadata(Map<String, Object> extraMetadata) {
        if (extraMetadata == null || extraMetadata.isEmpty()) {
            return this;
        }
        Map<String, Object> merged = new LinkedHashMap<>(metadata);
        merged.putAll(extraMetadata);
        return new A2aTask(id, contextId, status, artifacts, history, merged);
    }
}
