package io.github.huskyruntime.core.tool;

import io.github.huskyruntime.ai.model.ContentBlock;

import java.util.List;
import java.util.Map;

/**
 * Result returned by an {@link AgentTool}.
 * Supports multimodal {@link ContentBlock}s (text + images) and optional AG-UI-style {@code stateDelta}.
 */
public record ToolResult(
        List<ContentBlock> content,
        boolean isError,
        String stateNamespace,
        Map<String, Object> stateDelta
) {
    public ToolResult {
        content = content == null ? List.of() : List.copyOf(content);
        stateDelta = stateDelta == null ? Map.of() : Map.copyOf(stateDelta);
    }

    public static ToolResult ok(String text) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(text)), false, null, Map.of());
    }

    public static ToolResult okWithState(String text, String namespace, Map<String, Object> stateDelta) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(text)), false, namespace, stateDelta);
    }

    public static ToolResult error(String message) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(message)), true, null, Map.of());
    }

    public boolean hasStateDelta() {
        return !stateDelta.isEmpty();
    }

    public String plainText() {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : content) {
            if (block instanceof ContentBlock.TextBlock tb) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(tb.text());
            }
        }
        return sb.toString();
    }
}
