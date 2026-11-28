package io.github.huskyruntime.sandbox;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Shared truncation utilities for tool outputs, faithfully porting
 * {@code pi-coding-agent/src/core/tools/truncate.ts}.
 *
 * <p>Truncation is based on two independent limits — whichever is hit first wins:
 * <ul>
 *   <li>Line limit (default: {@value #DEFAULT_MAX_LINES} lines)</li>
 *   <li>Byte limit (default: {@value #DEFAULT_MAX_BYTES} bytes / 50 KiB)</li>
 * </ul>
 * Never returns partial lines (except the bash tail-truncation edge case).</p>
 */
public final class OutputTruncator {

    public static final int DEFAULT_MAX_LINES = 2000;
    public static final int DEFAULT_MAX_BYTES = 50 * 1024;
    public static final int GREP_MAX_LINE_LENGTH = 500;

    private OutputTruncator() {}

    public record TruncationResult(
            String content,
            boolean truncated,
            String truncatedBy,
            int totalLines,
            int totalBytes,
            int outputLines,
            int outputBytes,
            boolean lastLinePartial,
            boolean firstLineExceedsLimit,
            int maxLines,
            int maxBytes
    ) {
        public TruncationResult withTotals(int newTotalLines, int newTotalBytes) {
            return new TruncationResult(
                    content,
                    truncated,
                    truncatedBy,
                    newTotalLines,
                    newTotalBytes,
                    outputLines,
                    outputBytes,
                    lastLinePartial,
                    firstLineExceedsLimit,
                    maxLines,
                    maxBytes
            );
        }
    }

    public record LineTruncation(String text, boolean wasTruncated) {}

    /**
     * Format bytes as human-readable size matching Pi's {@code formatSize}.
     */
    public static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + "B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0));
    }

    public static TruncationResult truncateHead(String content) {
        return truncateHead(content, DEFAULT_MAX_LINES, DEFAULT_MAX_BYTES);
    }

    /**
     * Truncate content from the head (keep first N lines/bytes).
     * Never returns partial lines. If the first line exceeds {@code maxBytes},
     * returns empty content with {@code firstLineExceedsLimit = true}.
     */
    public static TruncationResult truncateHead(String content, int maxLines, int maxBytes) {
        String safe = content == null ? "" : content;
        int effectiveMaxLines = Math.max(0, maxLines);
        int effectiveMaxBytes = Math.max(0, maxBytes);

        int totalBytes = utf8Length(safe);
        List<String> lines = splitLinesForCounting(safe);
        int totalLines = lines.size();

        if (totalLines <= effectiveMaxLines && totalBytes <= effectiveMaxBytes) {
            return new TruncationResult(
                    safe,
                    false,
                    null,
                    totalLines,
                    totalBytes,
                    totalLines,
                    totalBytes,
                    false,
                    false,
                    effectiveMaxLines,
                    effectiveMaxBytes
            );
        }

        if (totalLines > 0) {
            int firstLineBytes = utf8Length(lines.getFirst());
            if (firstLineBytes > effectiveMaxBytes) {
                return new TruncationResult(
                        "",
                        true,
                        "bytes",
                        totalLines,
                        totalBytes,
                        0,
                        0,
                        false,
                        true,
                        effectiveMaxLines,
                        effectiveMaxBytes
                );
            }
        }

        List<String> outputLinesArr = new ArrayList<>();
        int outputBytesCount = 0;
        String truncatedBy = "lines";

        for (int i = 0; i < lines.size() && i < effectiveMaxLines; i++) {
            String line = lines.get(i);
            int lineBytes = utf8Length(line) + (i > 0 ? 1 : 0);
            if (outputBytesCount + lineBytes > effectiveMaxBytes) {
                truncatedBy = "bytes";
                break;
            }
            outputLinesArr.add(line);
            outputBytesCount += lineBytes;
        }

        if (outputLinesArr.size() >= effectiveMaxLines && outputBytesCount <= effectiveMaxBytes) {
            truncatedBy = "lines";
        }

        String outputContent = String.join("\n", outputLinesArr);
        int finalOutputBytes = utf8Length(outputContent);

        return new TruncationResult(
                outputContent,
                true,
                truncatedBy,
                totalLines,
                totalBytes,
                outputLinesArr.size(),
                finalOutputBytes,
                false,
                false,
                effectiveMaxLines,
                effectiveMaxBytes
        );
    }

    public static TruncationResult truncateTail(String content) {
        return truncateTail(content, DEFAULT_MAX_LINES, DEFAULT_MAX_BYTES);
    }

    /**
     * Truncate content from the tail (keep last N lines/bytes).
     * Suitable for command output where errors and final results appear at the end.
     * May return a partial first line when the last non-blank line exceeds {@code maxBytes}.
     */
    public static TruncationResult truncateTail(String content, int maxLines, int maxBytes) {
        String safe = content == null ? "" : content;
        int effectiveMaxLines = Math.max(0, maxLines);
        int effectiveMaxBytes = Math.max(0, maxBytes);

        int totalBytes = utf8Length(safe);
        List<String> lines = splitLinesForCounting(safe);
        int totalLines = lines.size();

        if (totalLines <= effectiveMaxLines && totalBytes <= effectiveMaxBytes) {
            return new TruncationResult(
                    safe,
                    false,
                    null,
                    totalLines,
                    totalBytes,
                    totalLines,
                    totalBytes,
                    false,
                    false,
                    effectiveMaxLines,
                    effectiveMaxBytes
            );
        }

        ArrayDeque<String> outputLinesDeque = new ArrayDeque<>();
        int outputBytesCount = 0;
        String truncatedBy = "lines";
        boolean lastLinePartial = false;

        for (int i = lines.size() - 1; i >= 0 && outputLinesDeque.size() < effectiveMaxLines; i--) {
            String line = lines.get(i);
            int rawLineBytes = utf8Length(line);
            int lineBytes = rawLineBytes + (outputLinesDeque.isEmpty() ? 0 : 1);

            if (outputBytesCount + lineBytes > effectiveMaxBytes) {
                truncatedBy = "bytes";
                int remainingBytes = effectiveMaxBytes - outputBytesCount - (outputLinesDeque.isEmpty() ? 0 : 1);
                if (outputLinesDeque.isEmpty()
                        || (!isBlankLine(line) && allBlank(outputLinesDeque) && remainingBytes > 0)) {
                    String truncatedLine = truncateStringToBytesFromEnd(line, remainingBytes);
                    outputLinesDeque.addFirst(truncatedLine);
                    outputBytesCount += lineBytes - rawLineBytes + utf8Length(truncatedLine);
                    lastLinePartial = true;
                }
                break;
            }

            outputLinesDeque.addFirst(line);
            outputBytesCount += lineBytes;
        }

        if (outputLinesDeque.size() >= effectiveMaxLines && outputBytesCount <= effectiveMaxBytes) {
            truncatedBy = "lines";
        }

        String outputContent = String.join("\n", outputLinesDeque);
        int finalOutputBytes = utf8Length(outputContent);

        return new TruncationResult(
                outputContent,
                true,
                truncatedBy,
                totalLines,
                totalBytes,
                outputLinesDeque.size(),
                finalOutputBytes,
                lastLinePartial,
                false,
                effectiveMaxLines,
                effectiveMaxBytes
        );
    }

    public static LineTruncation truncateLine(String line) {
        return truncateLine(line, GREP_MAX_LINE_LENGTH);
    }

    /**
     * Truncate a single line to {@code maxChars} UTF-16 code units without splitting surrogate pairs,
     * appending {@code "... [truncated]"} when shortened.
     */
    public static LineTruncation truncateLine(String line, int maxChars) {
        String safe = line == null ? "" : line;
        if (safe.length() <= maxChars) {
            return new LineTruncation(safe, false);
        }
        return new LineTruncation(sliceHead(safe, maxChars) + "... [truncated]", true);
    }

    /**
     * Returns at most the first {@code maxUnits} UTF-16 code units of {@code text},
     * without splitting a surrogate pair.
     */
    public static String sliceHead(String text, int maxUnits) {
        if (text == null || text.isEmpty() || maxUnits <= 0) {
            return "";
        }
        int end = Math.min(maxUnits, text.length());
        if (end < text.length()
                && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            return text.substring(0, end - 1);
        }
        return text.substring(0, end);
    }

    /**
     * Returns at most the last {@code maxUnits} UTF-16 code units of {@code text},
     * without splitting a surrogate pair.
     */
    public static String sliceTail(String text, int maxUnits) {
        if (text == null || text.isEmpty() || maxUnits <= 0) {
            return "";
        }
        int start = Math.max(0, text.length() - maxUnits);
        if (start > 0
                && Character.isLowSurrogate(text.charAt(start))
                && Character.isHighSurrogate(text.charAt(start - 1))) {
            return text.substring(start + 1);
        }
        return text.substring(start);
    }

    static List<String> splitLinesForCounting(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        String[] raw = content.split("\n", -1);
        int count = content.endsWith("\n") ? raw.length - 1 : raw.length;
        List<String> lines = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            lines.add(raw[i]);
        }
        return lines;
    }

    static String truncateStringToBytesFromEnd(String str, int maxBytes) {
        if (str == null || str.isEmpty() || maxBytes <= 0) {
            return "";
        }
        byte[] buf = str.getBytes(StandardCharsets.UTF_8);
        if (buf.length <= maxBytes) {
            return str;
        }
        int start = buf.length - maxBytes;
        while (start < buf.length && (buf[start] & 0xC0) == 0x80) {
            start++;
        }
        return new String(buf, start, buf.length - start, StandardCharsets.UTF_8);
    }

    static int utf8Length(String s) {
        return s == null || s.isEmpty() ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean isBlankLine(String line) {
        return line.trim().isEmpty();
    }

    private static boolean allBlank(ArrayDeque<String> lines) {
        for (String line : lines) {
            if (!isBlankLine(line)) {
                return false;
            }
        }
        return true;
    }
}
