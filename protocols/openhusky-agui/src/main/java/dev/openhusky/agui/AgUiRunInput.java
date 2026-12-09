package dev.openhusky.agui;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable representation of an incoming AG-UI {@code RunAgentInput} payload.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgUiRunInput(
        String threadId,
        String runId,
        Map<String, Object> state,
        List<InputMessage> messages,
        List<Map<String, Object>> tools,
        List<Map<String, Object>> context,
        Map<String, Object> forwardedProps
) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InputMessage(String id, String role, Object content) {}

    public AgUiRunInput {
        state = immutableMap(state);
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        context = context == null ? List.of() : List.copyOf(context);
        forwardedProps = immutableMap(forwardedProps);
    }

    /**
     * Parses a JSON string into an {@link AgUiRunInput}.
     */
    public static AgUiRunInput fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("AG-UI RunAgentInput JSON must not be blank");
        }
        try {
            return AgUiSseCodec.objectMapper().readValue(json, AgUiRunInput.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid AG-UI RunAgentInput JSON: " + e.getOriginalMessage(), e);
        }
    }

    /**
     * Extracts the latest {@code "user"} message and converts text and multimodal image parts
     * into a {@link Message.UserMessage}.
     */
    public Optional<Message.UserMessage> extractLatestUserMessage() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            InputMessage msg = messages.get(i);
            if (msg != null && "user".equalsIgnoreCase(msg.role())) {
                return Optional.of(toUserMessage(msg));
            }
        }
        return Optional.empty();
    }

    public String effectiveThreadId() {
        return (threadId != null && !threadId.isBlank()) ? threadId : UUID.randomUUID().toString();
    }

    public String effectiveRunId() {
        return (runId != null && !runId.isBlank()) ? runId : UUID.randomUUID().toString();
    }

    private static Message.UserMessage toUserMessage(InputMessage msg) {
        Object content = msg.content();
        if (content instanceof String text) {
            return Message.UserMessage.of(text);
        }
        if (content instanceof List<?> parts) {
            List<ContentBlock> blocks = new ArrayList<>(parts.size());
            for (Object partObj : parts) {
                if (partObj instanceof Map<?, ?> part) {
                    convertPart(part, blocks);
                }
            }
            if (!blocks.isEmpty()) {
                return new Message.UserMessage(blocks, Map.of());
            }
        }
        return Message.UserMessage.of("");
    }

    private static void convertPart(Map<?, ?> part, List<ContentBlock> blocks) {
        String type = stringVal(part.get("type"));
        if ("text".equalsIgnoreCase(type)) {
            String text = stringVal(part.get("text"));
            if (text != null) {
                blocks.add(new ContentBlock.TextBlock(text));
            }
            return;
        }
        if ("document".equalsIgnoreCase(type)
                || "file".equalsIgnoreCase(type)
                || "input_file".equalsIgnoreCase(type)) {
            ContentBlock.DocumentBlock doc = extractDocumentBlock(part);
            if (doc != null) {
                blocks.add(doc);
            }
            return;
        }
        if ("binary".equalsIgnoreCase(type)) {
            String mimeType = resolveMimeType(part);
            if (mimeType != null && !mimeType.isBlank()
                    && !mimeType.toLowerCase(java.util.Locale.ROOT).startsWith("image/")) {
                ContentBlock.DocumentBlock doc = extractDocumentBlock(part);
                if (doc != null) {
                    blocks.add(doc);
                }
                return;
            }
            ContentBlock.ImageBlock image = extractImageBlock(part);
            if (image != null) {
                blocks.add(image);
            }
            return;
        }
        if ("image".equalsIgnoreCase(type)
                || "input_image".equalsIgnoreCase(type)
                || "image_url".equalsIgnoreCase(type)) {
            ContentBlock.ImageBlock image = extractImageBlock(part);
            if (image != null) {
                blocks.add(image);
            }
        }
    }

    private static String resolveMimeType(Map<?, ?> part) {
        String mimeType = stringVal(part.get("mimeType"));
        if (mimeType == null || mimeType.isBlank()) {
            mimeType = stringVal(part.get("mediaType"));
        }
        return (mimeType != null && !mimeType.isBlank()) ? mimeType.trim() : null;
    }

    private static ContentBlock.DocumentBlock extractDocumentBlock(Map<?, ?> part) {
        String mimeType = resolveMimeType(part);
        String filename = stringVal(part.get("filename"));
        if (filename == null || filename.isBlank()) {
            filename = stringVal(part.get("name"));
        }

        String data = stringVal(part.get("data"));
        if (data == null || data.isBlank()) {
            data = stringVal(part.get("file_data"));
        }
        if (data != null && !data.isBlank()) {
            ContentBlock.DocumentBlock dataUriDoc = parseBase64DataUriDocument(data, mimeType, filename);
            if (dataUriDoc != null) {
                return dataUriDoc;
            }
            String effectiveMime = mimeType != null ? mimeType : "application/octet-stream";
            return ContentBlock.DocumentBlock.fromBase64(effectiveMime, filename, data);
        }

        String url = stringVal(part.get("url"));
        if (url == null || url.isBlank()) {
            url = stringVal(part.get("file_url"));
        }
        if (url != null && !url.isBlank()) {
            ContentBlock.DocumentBlock dataUriDoc = parseBase64DataUriDocument(url, mimeType, filename);
            if (dataUriDoc != null) {
                return dataUriDoc;
            }
            return ContentBlock.DocumentBlock.fromUrl(mimeType, filename, url);
        }

        String fileId = stringVal(part.get("fileId"));
        if (fileId == null || fileId.isBlank()) {
            fileId = stringVal(part.get("file_id"));
        }
        if (fileId != null && !fileId.isBlank()) {
            return ContentBlock.DocumentBlock.fromFileId(mimeType, filename, fileId);
        }
        return null;
    }

    private static ContentBlock.DocumentBlock parseBase64DataUriDocument(
            String value,
            String fallbackMimeType,
            String filename
    ) {
        String trimmed = value.trim();
        if (trimmed.length() < 5 || !trimmed.regionMatches(true, 0, "data:", 0, 5)) {
            return null;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        int markerIdx = lower.indexOf(";base64,", 5);
        if (markerIdx < 0) {
            return null;
        }
        String header = trimmed.substring(5, markerIdx).trim();
        int paramIdx = header.indexOf(';');
        String parsedMime = (paramIdx >= 0 ? header.substring(0, paramIdx) : header).trim();
        String effectiveMime = !parsedMime.isEmpty()
                ? parsedMime
                : (fallbackMimeType != null && !fallbackMimeType.isBlank()
                        ? fallbackMimeType.trim()
                        : "application/octet-stream");
        String base64Payload = trimmed.substring(markerIdx + ";base64,".length()).trim();
        if (base64Payload.isEmpty()) {
            return null;
        }
        return ContentBlock.DocumentBlock.fromBase64(effectiveMime, filename, base64Payload);
    }

    private static ContentBlock.ImageBlock extractImageBlock(Map<?, ?> part) {
        String data = stringVal(part.get("data"));
        String mimeType = stringVal(part.get("mimeType"));
        if (mimeType == null) {
            mimeType = stringVal(part.get("mediaType"));
        }
        if (data != null && !data.isBlank()) {
            String effectiveMime = (mimeType != null && !mimeType.isBlank()) ? mimeType : "image/png";
            return ContentBlock.ImageBlock.fromBase64(effectiveMime, data);
        }

        String url = stringVal(part.get("url"));
        if (url == null || url.isBlank()) {
            Object imageUrlObj = part.get("image_url");
            if (imageUrlObj instanceof Map<?, ?> imageUrlMap) {
                url = stringVal(imageUrlMap.get("url"));
            } else if (imageUrlObj instanceof String s) {
                url = s;
            }
        }
        if (url != null && !url.isBlank()) {
            ContentBlock.ImageBlock dataUriImage = parseBase64DataUri(url, mimeType);
            if (dataUriImage != null) {
                return dataUriImage;
            }
            return ContentBlock.ImageBlock.fromUrl(url);
        }
        return null;
    }

    private static ContentBlock.ImageBlock parseBase64DataUri(String url, String fallbackMimeType) {
        String trimmed = url.trim();
        if (trimmed.length() < 5 || !trimmed.regionMatches(true, 0, "data:", 0, 5)) {
            return null;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        int markerIdx = lower.indexOf(";base64,", 5);
        if (markerIdx < 0) {
            return null;
        }
        String header = trimmed.substring(5, markerIdx).trim();
        int paramIdx = header.indexOf(';');
        String parsedMime = (paramIdx >= 0 ? header.substring(0, paramIdx) : header).trim();
        String effectiveMime = !parsedMime.isEmpty()
                ? parsedMime
                : (fallbackMimeType != null && !fallbackMimeType.isBlank() ? fallbackMimeType.trim() : "image/png");
        String base64Payload = trimmed.substring(markerIdx + ";base64,".length()).trim();
        if (base64Payload.isEmpty()) {
            return null;
        }
        return ContentBlock.ImageBlock.fromBase64(effectiveMime, base64Payload);
    }

    private static String stringVal(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    private static Map<String, Object> immutableMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }
}
