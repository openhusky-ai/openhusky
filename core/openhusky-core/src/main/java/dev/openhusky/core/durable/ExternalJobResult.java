package dev.openhusky.core.durable;

import dev.openhusky.core.interaction.InteractionCodec;

import java.util.Objects;

/**
 * Bounded, strictly typed external job callback result (RFC-033 §3.2).
 * Disallows state patches, arbitrary details, handoffs, or forged {@code ToolResult} objects.
 */
public record ExternalJobResult(boolean isError, String content) {

    public ExternalJobResult {
        content = content != null ? content : "";
        InteractionCodec.encodeExternalResult(isError, content);
    }

    public static ExternalJobResult ok(String content) {
        return new ExternalJobResult(false, Objects.requireNonNullElse(content, ""));
    }

    public static ExternalJobResult error(String content) {
        return new ExternalJobResult(true, Objects.requireNonNullElse(content, "External job failed"));
    }

    public String toJson() {
        return InteractionCodec.encodeExternalResult(isError, content);
    }
}
