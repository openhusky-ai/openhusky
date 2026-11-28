package io.github.huskyruntime.core.tool;

import io.github.huskyruntime.ai.model.ContentBlock;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Result returned by an {@link AgentTool}.
 * Supports multimodal {@link ContentBlock}s (text + images), AG-UI-style {@code stateDelta}
 * (including {@code null} values for key deletion), and UI-only {@code details}.
 */
public record ToolResult(
        List<ContentBlock> content,
        boolean isError,
        String stateNamespace,
        Map<String, Object> stateDelta,
        Map<String, Object> details
) {
    public ToolResult {
        content = content == null ? List.of() : List.copyOf(content);
        stateDelta = unmodifiableCopy(stateDelta);
        details = unmodifiableCopy(details);
    }

    public ToolResult(
            List<ContentBlock> content,
            boolean isError,
            String stateNamespace,
            Map<String, Object> stateDelta
    ) {
        this(content, isError, stateNamespace, stateDelta, Map.of());
    }

    public static ToolResult ok(String text) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(text)), false, null, Map.of(), Map.of());
    }

    public static ToolResult ok(List<ContentBlock> content) {
        return new ToolResult(content, false, null, Map.of(), Map.of());
    }

    public static ToolResult ok(List<ContentBlock> content, Map<String, Object> details) {
        return new ToolResult(content, false, null, Map.of(), details);
    }

    public static ToolResult okWithDetails(String text, Map<String, Object> details) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(text)), false, null, Map.of(), details);
    }

    public static ToolResult okWithState(String text, String namespace, Map<String, Object> stateDelta) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(text)), false, namespace, stateDelta, Map.of());
    }

    public static ToolResult error(String message) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(message)), true, null, Map.of(), Map.of());
    }

    public static ToolResult error(String message, Map<String, Object> details) {
        return new ToolResult(List.of(new ContentBlock.TextBlock(message)), true, null, Map.of(), details);
    }

    public ToolResult withDetails(Map<String, Object> mergedDetails) {
        if (mergedDetails == null || mergedDetails.isEmpty()) {
            return this;
        }
        Map<String, Object> merged = new LinkedHashMap<>(this.details);
        merged.putAll(mergedDetails);
        return new ToolResult(content, isError, stateNamespace, stateDelta, merged);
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

    private static Map<String, Object> unmodifiableCopy(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
