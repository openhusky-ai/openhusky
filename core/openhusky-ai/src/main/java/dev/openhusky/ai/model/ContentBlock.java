package dev.openhusky.ai.model;

import java.util.List;
import java.util.Objects;

/**
 * Rich protocol-neutral content blocks for multi-provider LLM conversations.
 * Supports lossless round-tripping of text, extended thinking (with cryptographic signature),
 * multimodal images, tool calls, and structured tool results across providers.
 */
public sealed interface ContentBlock permits
        ContentBlock.TextBlock,
        ContentBlock.ThinkingBlock,
        ContentBlock.ImageBlock,
        ContentBlock.DocumentBlock,
        ContentBlock.ToolCallBlock,
        ContentBlock.ToolResultBlock {

    record TextBlock(String text) implements ContentBlock {
        public TextBlock {
            text = text == null ? "" : text;
        }
    }

    record ThinkingBlock(String thinking, String signature, boolean redacted) implements ContentBlock {
        public ThinkingBlock {
            thinking = thinking == null ? "" : thinking;
        }

        public static ThinkingBlock of(String thinking) {
            return new ThinkingBlock(thinking, null, false);
        }

        public static ThinkingBlock signed(String thinking, String signature) {
            return new ThinkingBlock(thinking, signature, false);
        }
    }

    record ImageBlock(String mediaType, String base64Data, String url) implements ContentBlock {
        public static ImageBlock fromUrl(String url) {
            return new ImageBlock(null, null, Objects.requireNonNull(url, "url"));
        }

        public static ImageBlock fromBase64(String mediaType, String base64Data) {
            return new ImageBlock(
                    Objects.requireNonNull(mediaType, "mediaType"),
                    Objects.requireNonNull(base64Data, "base64Data"),
                    null
            );
        }
    }

    /**
     * Multimodal document attachment (PDF, plain text, markdown, CSV, HTML, etc.) sourced from
     * exactly one of inline base64 bytes, a remote/data/GCS URL, or a provider-managed file ID.
     */
    record DocumentBlock(
            String mediaType,
            String filename,
            String base64Data,
            String url,
            String fileId
    ) implements ContentBlock {
        public DocumentBlock {
            mediaType = normalizeOptional(mediaType);
            filename = normalizeOptional(filename);
            base64Data = normalizeOptional(base64Data);
            url = normalizeOptional(url);
            fileId = normalizeOptional(fileId);

            int sourceCount = (base64Data != null ? 1 : 0)
                    + (url != null ? 1 : 0)
                    + (fileId != null ? 1 : 0);
            if (sourceCount != 1) {
                throw new IllegalArgumentException(
                        "DocumentBlock must specify exactly one source (base64Data, url, or fileId), got " + sourceCount);
            }
            if (base64Data != null && mediaType == null) {
                throw new IllegalArgumentException(
                        "DocumentBlock with base64Data requires non-blank mediaType (e.g. 'application/pdf')");
            }
        }

        public static DocumentBlock fromBase64(String mediaType, String filename, String base64Data) {
            return new DocumentBlock(
                    Objects.requireNonNull(mediaType, "mediaType"),
                    filename,
                    Objects.requireNonNull(base64Data, "base64Data"),
                    null,
                    null
            );
        }

        public static DocumentBlock fromBase64(String mediaType, String base64Data) {
            return fromBase64(mediaType, null, base64Data);
        }

        public static DocumentBlock fromUrl(String mediaType, String filename, String url) {
            return new DocumentBlock(mediaType, filename, null, Objects.requireNonNull(url, "url"), null);
        }

        public static DocumentBlock fromUrl(String url) {
            return fromUrl(null, null, url);
        }

        public static DocumentBlock fromFileId(String fileId) {
            return fromFileId(null, null, fileId);
        }

        public static DocumentBlock fromFileId(String mediaType, String filename, String fileId) {
            return new DocumentBlock(mediaType, filename, null, null, Objects.requireNonNull(fileId, "fileId"));
        }

        private static String normalizeOptional(String s) {
            if (s == null) {
                return null;
            }
            String trimmed = s.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
    }

    record ToolCallBlock(String id, String name, String argumentsJson, String thoughtSignature) implements ContentBlock {
        public ToolCallBlock {
            id = Objects.requireNonNull(id, "id");
            name = Objects.requireNonNull(name, "name");
            argumentsJson = argumentsJson == null || argumentsJson.isBlank() ? "{}" : argumentsJson;
        }

        public ToolCallBlock(String id, String name, String argumentsJson) {
            this(id, name, argumentsJson, null);
        }

        public static ToolCallBlock signed(String id, String name, String argumentsJson, String thoughtSignature) {
            return new ToolCallBlock(id, name, argumentsJson, thoughtSignature);
        }
    }

    record ToolResultBlock(
            String toolCallId,
            String toolName,
            List<ContentBlock> content,
            boolean isError
    ) implements ContentBlock {
        public ToolResultBlock {
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            toolName = toolName == null ? "" : toolName;
            content = content == null ? List.of() : List.copyOf(content);
        }

        public static ToolResultBlock text(String toolCallId, String toolName, String text, boolean isError) {
            return new ToolResultBlock(toolCallId, toolName, List.of(new TextBlock(text)), isError);
        }

        public String plainText() {
            StringBuilder sb = new StringBuilder();
            for (ContentBlock block : content) {
                if (block instanceof TextBlock tb) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(tb.text());
                }
            }
            return sb.toString();
        }
    }
}
