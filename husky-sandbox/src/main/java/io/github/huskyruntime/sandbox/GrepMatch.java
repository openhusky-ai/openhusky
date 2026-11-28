package io.github.huskyruntime.sandbox;

import java.util.Objects;

/**
 * Single line match returned by {@link AgentSandbox#grep(String, String, String, int)}.
 */
public record GrepMatch(
        String relativePath,
        int lineNumber,
        String lineText
) {
    public GrepMatch {
        relativePath = Objects.requireNonNull(relativePath, "relativePath");
        if (lineNumber < 1) {
            throw new IllegalArgumentException("lineNumber must be >= 1");
        }
        lineText = lineText == null ? "" : lineText;
    }
}
