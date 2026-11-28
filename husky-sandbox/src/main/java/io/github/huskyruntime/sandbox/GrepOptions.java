package io.github.huskyruntime.sandbox;

/**
 * Options for {@link AgentSandbox#grep(String, String, String, GrepOptions)}.
 */
public record GrepOptions(
        boolean ignoreCase,
        boolean literal,
        int contextLines,
        int maxMatches
) {
    public static final int DEFAULT_MAX_MATCHES = 100;

    public GrepOptions {
        if (contextLines < 0) {
            throw new IllegalArgumentException("contextLines must be >= 0");
        }
        if (maxMatches <= 0) {
            throw new IllegalArgumentException("maxMatches must be > 0");
        }
    }

    public static GrepOptions of(int maxMatches) {
        return new GrepOptions(false, false, 0, maxMatches);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean ignoreCase = false;
        private boolean literal = false;
        private int contextLines = 0;
        private int maxMatches = DEFAULT_MAX_MATCHES;

        public Builder ignoreCase(boolean ignoreCase) {
            this.ignoreCase = ignoreCase;
            return this;
        }

        public Builder literal(boolean literal) {
            this.literal = literal;
            return this;
        }

        public Builder contextLines(int contextLines) {
            this.contextLines = contextLines;
            return this;
        }

        public Builder maxMatches(int maxMatches) {
            this.maxMatches = maxMatches;
            return this;
        }

        public GrepOptions build() {
            return new GrepOptions(ignoreCase, literal, contextLines, maxMatches);
        }
    }
}
