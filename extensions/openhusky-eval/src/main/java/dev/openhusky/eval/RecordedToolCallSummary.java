package dev.openhusky.eval;

import java.util.Objects;

/**
 * Compact summary of one recorded tool invocation inside an {@link EvalSetTrialSummary}.
 */
public record RecordedToolCallSummary(
        String toolCallId,
        String toolName,
        String argumentsJson,
        String outputPreview,
        boolean isError,
        long durationMs
) {
    private static final int MAX_OUTPUT_PREVIEW_CHARS = 500;

    public RecordedToolCallSummary {
        toolCallId = toolCallId == null ? "" : toolCallId;
        toolName = Objects.requireNonNull(toolName, "toolName");
        argumentsJson = (argumentsJson == null || argumentsJson.isBlank()) ? "{}" : argumentsJson;
        outputPreview = outputPreview == null ? "" : outputPreview;
        durationMs = Math.max(0L, durationMs);
    }

    public static RecordedToolCallSummary fromRecorded(RecordedToolCall call) {
        Objects.requireNonNull(call, "call");
        String args = call.effectiveArgumentsJson() != null
                ? call.effectiveArgumentsJson()
                : call.canonicalArgumentsJson();
        String output = "";
        if (call.result() != null) {
            output = truncate(call.result().plainText(), MAX_OUTPUT_PREVIEW_CHARS);
        } else if (call.hasException()) {
            output = truncate(
                    (call.exceptionType() != null ? call.exceptionType() : "Exception")
                            + ": " + (call.exceptionMessage() != null ? call.exceptionMessage() : ""),
                    MAX_OUTPUT_PREVIEW_CHARS);
        }
        return new RecordedToolCallSummary(
                call.toolCallId(),
                call.toolName(),
                args,
                output,
                call.isError(),
                call.executionMs()
        );
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars - 3) + "...";
    }
}
