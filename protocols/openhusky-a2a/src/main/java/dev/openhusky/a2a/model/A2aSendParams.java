package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Parameters for A2A JSON-RPC methods {@code message/send} and {@code message/stream}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aSendParams(
        A2aMessage message,
        Configuration configuration,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, Object> metadata
) {
    public A2aSendParams {
        message = Objects.requireNonNull(message, "message");
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public static A2aSendParams of(A2aMessage message) {
        return new A2aSendParams(message, null, Map.of());
    }

    public static A2aSendParams of(A2aMessage message, Configuration configuration) {
        return new A2aSendParams(message, configuration, Map.of());
    }

    public static A2aSendParams text(String text) {
        return of(A2aMessage.userText(text));
    }

    public static A2aSendParams text(String text, String contextId, String taskId) {
        return of(A2aMessage.userText(text, contextId, taskId));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Configuration(
            List<String> acceptedOutputModes,
            Integer historyLength,
            Boolean blocking,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> metadata
    ) {
        public Configuration {
            acceptedOutputModes = acceptedOutputModes == null ? null : List.copyOf(acceptedOutputModes);
            metadata = (metadata == null || metadata.isEmpty())
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }

        public static Configuration of(Integer historyLength, Boolean blocking) {
            return new Configuration(null, historyLength, blocking, Map.of());
        }
    }
}
