package dev.openhusky.core.durable;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.core.tool.ToolResult;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Versioned multimodal tool result payload persisted in {@code openhusky_turn_tool_executions.result_payload_json}
 * (RFC-028 §6.2).
 *
 * <p>Preserves full {@link ContentBlock}s (text, images, documents), {@code isError},
 * {@code stateNamespace}, null-preserving {@code stateDelta} (where {@code null} values denote
 * key deletion), {@code details}, {@code approvalModification}, and {@code skippedReason}.</p>
 */
public record JournalResultPayload(
        int version,
        List<ContentBlock> content,
        boolean isError,
        String stateNamespace,
        Map<String, Object> stateDelta,
        Map<String, Object> details,
        String approvalModification,
        String skippedReason
) {
    public static final int CURRENT_VERSION = 1;

    public JournalResultPayload {
        if (version <= 0) {
            version = CURRENT_VERSION;
        }
        content = content == null ? List.of() : List.copyOf(content);
        stateDelta = DurableJsonCodec.nullPreservingUnmodifiableCopy(stateDelta);
        details = DurableJsonCodec.nullPreservingUnmodifiableCopy(
                isError ? DurableErrorSanitizer.sanitizeDetails(details) : details);
        approvalModification = (approvalModification == null || approvalModification.isBlank())
                ? null : approvalModification;
        skippedReason = (skippedReason == null || skippedReason.isBlank()) ? null : skippedReason;
    }

    public static JournalResultPayload fromToolResult(ToolResult result, String approvalModification) {
        Objects.requireNonNull(result, "result");
        return new JournalResultPayload(
                CURRENT_VERSION,
                result.content(),
                result.isError(),
                result.stateNamespace(),
                result.stateDelta(),
                result.details(),
                approvalModification,
                null
        );
    }

    public static JournalResultPayload okText(String text) {
        return new JournalResultPayload(
                CURRENT_VERSION,
                List.of(new ContentBlock.TextBlock(text == null ? "" : text)),
                false,
                null,
                Map.of(),
                Map.of(),
                null,
                null
        );
    }

    public static JournalResultPayload errorText(String message) {
        return new JournalResultPayload(
                CURRENT_VERSION,
                List.of(new ContentBlock.TextBlock(message == null ? "Tool failed" : message)),
                true,
                null,
                Map.of(),
                Map.of(),
                null,
                null
        );
    }

    public static JournalResultPayload skipped(String reason) {
        String effective = (reason == null || reason.isBlank()) ? "Skipped" : reason;
        return new JournalResultPayload(
                CURRENT_VERSION,
                List.of(new ContentBlock.TextBlock(effective)),
                false,
                null,
                Map.of(),
                Map.of(),
                null,
                effective
        );
    }

    public boolean hasStateDelta() {
        return !stateDelta.isEmpty();
    }

    public ToolResult toToolResult() {
        return new ToolResult(content, isError, stateNamespace, stateDelta, details);
    }
}
