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
