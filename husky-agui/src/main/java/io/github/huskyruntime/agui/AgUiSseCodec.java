package io.github.huskyruntime.agui;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.ai.transport.SseReader;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * JSON and Server-Sent Events (SSE) codec for AG-UI v1.0 wire frames.
 * Uses a dedicated {@link ObjectMapper} copy with {@link JsonInclude.Include#NON_NULL}
 * without mutating {@link ProviderConfig#sharedObjectMapper()}.
 */
public final class AgUiSseCodec {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private AgUiSseCodec() {}

    static ObjectMapper objectMapper() {
        return MAPPER;
    }

    /**
     * Serializes an {@link AgUiEvent} to a single-line JSON string with a top-level {@code "type"} field.
     */
    public static String encodeJson(AgUiEvent event) {
        Objects.requireNonNull(event, "event");
        try {
            return MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize AG-UI event: " + event.type(), e);
        }
    }

    /**
     * Formats an {@link AgUiEvent} as a standard SSE frame ({@code data: <json>\n\n}).
     */
    public static String encodeSseFrame(AgUiEvent event) {
        return "data: " + encodeJson(event) + "\n\n";
    }

    /**
     * Parses an AG-UI SSE stream into JSON payloads using {@link SseReader}.
     */
    public static void readSseStream(InputStream stream, AbortSignal signal, Consumer<JsonNode> onEvent) throws IOException {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(onEvent, "onEvent");
        SseReader.read(stream, signal, sseEvent -> {
            String data = sseEvent.data();
            if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
                return;
            }
            try {
                onEvent.accept(MAPPER.readTree(data));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid AG-UI SSE JSON payload: " + data, e);
            }
        });
    }
}
