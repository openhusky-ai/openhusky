package dev.openhusky.ai.model;

import java.util.List;
import java.util.Map;

/**
 * Protocol-neutral conversation message backed by structured {@link ContentBlock}s.
 */
public sealed interface Message permits
        Message.SystemMessage,
        Message.UserMessage,
        Message.AssistantMessage,
        Message.ToolMessage {

    List<ContentBlock> content();

    Map<String, Object> metadata();

    default String plainText() {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : content()) {
            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(tb.text());
            }
        }
        return sb.toString();
    }

    record SystemMessage(List<ContentBlock> content, Map<String, Object> metadata) implements Message {
        public SystemMessage {
            content = content == null ? List.of() : List.copyOf(content);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public static SystemMessage of(String text) {
            return new SystemMessage(List.of(new ContentBlock.TextBlock(text)), Map.of());
        }
    }

    record UserMessage(List<ContentBlock> content, Map<String, Object> metadata) implements Message {
        public UserMessage {
            content = content == null ? List.of() : List.copyOf(content);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public static UserMessage of(String text) {
            return new UserMessage(List.of(new ContentBlock.TextBlock(text)), Map.of());
        }

        public static UserMessage of(String text, Map<String, Object> metadata) {
            return new UserMessage(List.of(new ContentBlock.TextBlock(text)), metadata);
        }
    }

    record AssistantMessage(
            List<ContentBlock> content,
            StopReason stopReason,
            TokenUsage usage,
            Map<String, Object> metadata
    ) implements Message {
        /** Standardized {@link #metadata()} key for normalized citation entries across providers. */
        public static final String META_CITATIONS = "citations";
        /** Standardized {@link #metadata()} key for provider grounding metadata (e.g. Gemini Search / URL Context). */
        public static final String META_GROUNDING_METADATA = "groundingMetadata";
        /** Standardized {@link #metadata()} key for provider-executed server tool items. */
        public static final String META_SERVER_TOOL_RESULTS = "serverToolResults";

        public AssistantMessage {
            content = content == null ? List.of() : List.copyOf(content);
            usage = usage == null ? TokenUsage.ZERO : usage;
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public List<ContentBlock.ToolCallBlock> toolCalls() {
            return content.stream()
                    .filter(ContentBlock.ToolCallBlock.class::isInstance)
                    .map(ContentBlock.ToolCallBlock.class::cast)
                    .toList();
        }

        public boolean hasToolCalls() {
            return content.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        }

        public static AssistantMessage text(String text) {
            return new AssistantMessage(List.of(new ContentBlock.TextBlock(text)), StopReason.END_TURN, TokenUsage.ZERO, Map.of());
        }
    }

    record ToolMessage(List<ContentBlock> content, Map<String, Object> metadata) implements Message {
        public ToolMessage {
            content = content == null ? List.of() : List.copyOf(content);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public List<ContentBlock.ToolResultBlock> toolResults() {
            return content.stream()
                    .filter(ContentBlock.ToolResultBlock.class::isInstance)
                    .map(ContentBlock.ToolResultBlock.class::cast)
                    .toList();
        }

        public static ToolMessage of(ContentBlock.ToolResultBlock... results) {
            return new ToolMessage(List.of(results), Map.of());
        }

        public static ToolMessage of(List<ContentBlock.ToolResultBlock> results) {
            return new ToolMessage(List.copyOf(results), Map.of());
        }
    }
}
