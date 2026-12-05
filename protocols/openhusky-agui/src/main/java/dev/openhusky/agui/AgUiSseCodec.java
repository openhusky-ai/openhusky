package dev.openhusky.agui;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.SseReader;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.function.BiConsumer;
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
     * Formats an {@link AgUiEvent} as an SSE frame, prepending {@code id: <sequenceId>\n}
     * when {@code sequenceId > 0} for {@code Last-Event-ID} resumable streams.
     */
    public static String encodeSseFrame(long sequenceId, AgUiEvent event) {
        String json = encodeJson(event);
        if (sequenceId > 0L) {
            return "id: " + sequenceId + "\ndata: " + json + "\n\n";
        }
        return "data: " + json + "\n\n";
    }

    /**
     * Parses an AG-UI SSE stream into JSON payloads using {@link SseReader}.
     */
    public static void readSseStream(InputStream stream, AbortSignal signal, Consumer<JsonNode> onEvent) throws IOException {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(onEvent, "onEvent");
        readSseStreamWithIds(stream, signal, (ignoredId, node) -> onEvent.accept(node));
    }

    /**
     * Parses an AG-UI SSE stream into {@code (eventId, jsonPayload)} pairs using {@link SseReader}.
     * {@code eventId} is {@code null} when the SSE frame did not carry an {@code id:} line.
     */
    public static void readSseStreamWithIds(
            InputStream stream,
            AbortSignal signal,
            BiConsumer<String, JsonNode> onEvent
    ) throws IOException {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(onEvent, "onEvent");
        SseReader.read(stream, signal, sseEvent -> {
            String data = sseEvent.data();
            if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
                return;
            }
            String id = extractEventId(sseEvent);
            try {
                onEvent.accept(id, MAPPER.readTree(data));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid AG-UI SSE JSON payload: " + data, e);
            }
        });
    }

    private static String extractEventId(SseReader.SseEvent sseEvent) {
        String lastId = null;
        if (sseEvent.raw() != null) {
            for (String line : sseEvent.raw()) {
                if (line != null && line.startsWith("id:")) {
                    String value = line.substring(3);
                    if (!value.isEmpty() && value.charAt(0) == ' ') {
                        value = value.substring(1);
                    }
                    lastId = value;
                }
            }
        }
        return lastId;
    }
}
