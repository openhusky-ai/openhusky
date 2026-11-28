package io.github.huskyruntime.sandbox;

import java.util.List;
import java.util.Objects;

/**
 * Structured result returned by {@link AgentSandbox#grep(String, String, String, GrepOptions)},
 * containing match lines, optional surrounding context lines, and limit-reached metadata.
 */
public record GrepResult(
        List<GrepEntry> entries,
        int matchCount,
        boolean matchLimitReached
) {
    public GrepResult {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public record GrepEntry(
            String relativePath,
            int lineNumber,
            String lineText,
            boolean match
    ) {
        public GrepEntry {
            relativePath = Objects.requireNonNull(relativePath, "relativePath");
            if (lineNumber < 1) {
                throw new IllegalArgumentException("lineNumber must be >= 1");
            }
            lineText = lineText == null ? "" : lineText;
        }
    }
}
