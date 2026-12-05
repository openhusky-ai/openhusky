package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A2A protocol message exchanged between client ({@code role="user"}) and agent ({@code role="agent"}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aMessage(
        String messageId,
        String role,
        List<A2aPart> parts,
        String contextId,
        String taskId,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, Object> metadata
) {
    public static final String ROLE_USER = "user";
    public static final String ROLE_AGENT = "agent";

    public A2aMessage {
        role = (role == null || role.isBlank()) ? ROLE_USER : role;
        parts = parts == null ? List.of() : List.copyOf(parts);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    @JsonProperty("kind")
    public String kind() {
        return "message";
    }

    public static A2aMessage userText(String text) {
        return userText(text, null, null);
    }

    public static A2aMessage userText(String text, String contextId, String taskId) {
        return new A2aMessage(
                UUID.randomUUID().toString(),
                ROLE_USER,
                List.of(A2aPart.text(text)),
                contextId,
                taskId,
                Map.of()
        );
    }

    public static A2aMessage user(List<A2aPart> parts, String contextId, String taskId) {
        return new A2aMessage(
                UUID.randomUUID().toString(),
                ROLE_USER,
                parts,
                contextId,
                taskId,
                Map.of()
        );
    }

    public static A2aMessage agentText(String text, String contextId, String taskId) {
        return new A2aMessage(
                UUID.randomUUID().toString(),
                ROLE_AGENT,
                List.of(A2aPart.text(text)),
                contextId,
                taskId,
                Map.of()
        );
    }

    public static A2aMessage agent(List<A2aPart> parts, String contextId, String taskId) {
        return new A2aMessage(
                UUID.randomUUID().toString(),
                ROLE_AGENT,
                parts,
                contextId,
                taskId,
                Map.of()
        );
    }

    public String plainText() {
        StringBuilder sb = new StringBuilder();
        for (A2aPart part : parts) {
            if (part instanceof A2aPart.TextPart tp && tp.text() != null && !tp.text().isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(tp.text());
            }
        }
        return sb.toString();
    }

    public List<A2aPart.DataPart> dataParts() {
        List<A2aPart.DataPart> result = new ArrayList<>();
        for (A2aPart part : parts) {
            if (part instanceof A2aPart.DataPart dp) {
                result.add(dp);
            }
        }
        return Collections.unmodifiableList(result);
    }

    public List<A2aPart.FilePart> fileParts() {
        List<A2aPart.FilePart> result = new ArrayList<>();
        for (A2aPart part : parts) {
            if (part instanceof A2aPart.FilePart fp) {
                result.add(fp);
            }
        }
        return Collections.unmodifiableList(result);
    }

    public A2aMessage withContextAndTask(String newContextId, String newTaskId) {
        String id = (messageId == null || messageId.isBlank()) ? UUID.randomUUID().toString() : messageId;
        return new A2aMessage(id, role, parts, newContextId, newTaskId, metadata);
    }
}
