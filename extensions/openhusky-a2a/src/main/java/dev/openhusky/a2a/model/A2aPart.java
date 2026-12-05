package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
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
 * Multimodal payload part in an {@link A2aMessage} or {@link A2aArtifact}.
 *
 * <p>Serializes cleanly with standard {@code "kind"} discriminator ({@code "text"}, {@code "data"},
 * {@code "file"}) while tolerantly deserializing {@code "kind"}, {@code "type"}, or implicit field
 * presence ({@code "text"}, {@code "data"}, {@code "file"}) across A2A v0.3 and v1.0 payloads.</p>
 */
@JsonDeserialize(using = A2aPart.Deserializer.class)
public sealed interface A2aPart permits A2aPart.TextPart, A2aPart.DataPart, A2aPart.FilePart {

    @JsonProperty("kind")
    String kind();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Map<String, Object> metadata();

    static TextPart text(String text) {
        return new TextPart(text, Map.of());
    }

    static TextPart text(String text, Map<String, Object> metadata) {
        return new TextPart(text, metadata);
    }

    static DataPart data(Map<String, Object> data) {
        return new DataPart(data, Map.of());
    }

    static DataPart data(Map<String, Object> data, Map<String, Object> metadata) {
        return new DataPart(data, metadata);
    }

    static FilePart file(FileContent file) {
        return new FilePart(file, Map.of());
    }

    static FilePart file(FileContent file, Map<String, Object> metadata) {
        return new FilePart(file, metadata);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record TextPart(
            String text,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> metadata
    ) implements A2aPart {
        public TextPart {
            text = Objects.requireNonNull(text, "text");
            metadata = copyMap(metadata);
        }

        public TextPart(String text) {
            this(text, Map.of());
        }

        @Override
        @JsonProperty("kind")
        public String kind() {
            return "text";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record DataPart(
            Map<String, Object> data,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> metadata
    ) implements A2aPart {
        public DataPart {
            data = copyMap(data);
            metadata = copyMap(metadata);
        }

        public DataPart(Map<String, Object> data) {
            this(data, Map.of());
        }

        @Override
        @JsonProperty("kind")
        public String kind() {
            return "data";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record FileContent(
            String name,
            String mimeType,
            String bytes,
            String uri
    ) {
        public static FileContent fromUri(String name, String mimeType, String uri) {
            return new FileContent(name, mimeType, null, Objects.requireNonNull(uri, "uri"));
        }

        public static FileContent fromBytes(String name, String mimeType, String base64Bytes) {
            return new FileContent(name, mimeType, Objects.requireNonNull(base64Bytes, "base64Bytes"), null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record FilePart(
            FileContent file,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            Map<String, Object> metadata
    ) implements A2aPart {
        public FilePart {
            file = Objects.requireNonNull(file, "file");
            metadata = copyMap(metadata);
        }

        public FilePart(FileContent file) {
            this(file, Map.of());
        }

        @Override
        @JsonProperty("kind")
        public String kind() {
            return "file";
        }
    }

    private static Map<String, Object> copyMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    final class Deserializer extends JsonDeserializer<A2aPart> {
        @Override
        @SuppressWarnings("unchecked")
        public A2aPart deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            ObjectCodec codec = p.getCodec();
            JsonNode node = codec.readTree(p);
            if (node == null || !node.isObject()) {
                throw new IOException("Expected JSON object for A2aPart");
            }

            Map<String, Object> metadata = Map.of();
            JsonNode metaNode = node.get("metadata");
            if (metaNode != null && metaNode.isObject()) {
                metadata = codec.treeToValue(metaNode, Map.class);
            }

            String discriminator = textOrNull(node, "kind");
            if (discriminator == null || discriminator.isBlank()) {
                discriminator = textOrNull(node, "type");
            }
            if (discriminator != null && !discriminator.isBlank()) {
                String normalized = discriminator.trim().toLowerCase(Locale.ROOT);
                if ("text".equals(normalized)) {
                    return parseText(node, metadata);
                }
                if ("data".equals(normalized)) {
                    return parseData(codec, node, metadata);
                }
                if ("file".equals(normalized)) {
                    return parseFile(codec, node, metadata);
                }
                throw new IOException("Unsupported A2aPart kind/type: " + discriminator);
            }

            // Implicit field presence fallback (A2A v1.0 / minimal JSON style)
            if (node.has("text") && !node.get("text").isNull()) {
                return parseText(node, metadata);
            }
            if (node.has("data") && !node.get("data").isNull()) {
                return parseData(codec, node, metadata);
            }
            if (node.has("file") && !node.get("file").isNull()) {
                return parseFile(codec, node, metadata);
            }
            if (node.has("uri") || node.has("bytes") || node.has("raw")) {
                return parseFile(codec, node, metadata);
            }
            throw new IOException("Cannot determine A2aPart variant from fields: " + node);
        }

        private static TextPart parseText(JsonNode node, Map<String, Object> metadata) throws IOException {
            JsonNode textNode = node.get("text");
            if (textNode == null || textNode.isNull()) {
                throw new IOException("TextPart requires non-null 'text' field");
            }
            return new TextPart(textNode.asText(), metadata);
        }

        @SuppressWarnings("unchecked")
        private static DataPart parseData(ObjectCodec codec, JsonNode node, Map<String, Object> metadata) throws IOException {
            JsonNode dataNode = node.get("data");
            if (dataNode == null || dataNode.isNull()) {
                return new DataPart(Map.of(), metadata);
            }
            if (!dataNode.isObject()) {
                throw new IOException("DataPart 'data' field must be a JSON object");
            }
            Map<String, Object> dataMap = codec.treeToValue(dataNode, Map.class);
            return new DataPart(dataMap, metadata);
        }

        private static FilePart parseFile(ObjectCodec codec, JsonNode node, Map<String, Object> metadata) throws IOException {
            JsonNode fileNode = node.get("file");
            if (fileNode != null && fileNode.isObject()) {
                String name = textOrNull(fileNode, "name");
                String mimeType = firstNonNull(textOrNull(fileNode, "mimeType"), textOrNull(fileNode, "mediaType"));
                String bytes = firstNonNull(textOrNull(fileNode, "bytes"), textOrNull(fileNode, "raw"));
                String uri = textOrNull(fileNode, "uri");
                return new FilePart(new FileContent(name, mimeType, bytes, uri), metadata);
            }
            // A2A v1.0 flat file part fields
            String name = textOrNull(node, "name");
            String mimeType = firstNonNull(textOrNull(node, "mimeType"), textOrNull(node, "mediaType"));
            String bytes = firstNonNull(textOrNull(node, "bytes"), textOrNull(node, "raw"));
            String uri = textOrNull(node, "uri");
            if (bytes == null && uri == null) {
                throw new IOException("FilePart requires 'file' object or 'uri'/'bytes' field");
            }
            return new FilePart(new FileContent(name, mimeType, bytes, uri), metadata);
        }

        private static String textOrNull(JsonNode node, String field) {
            JsonNode child = node.get(field);
            return (child != null && child.isTextual()) ? child.asText() : null;
        }

        private static String firstNonNull(String a, String b) {
            return a != null ? a : b;
        }
    }
}
