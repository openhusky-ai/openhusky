package dev.openhusky.core.runtime;

/**
 * Configuration for typed structured output execution on {@link AgentSession}.
 */
public record StructuredOutputOptions(
        String schemaName,
        String schemaDescription,
        boolean strict,
        int maxValidationRetries
) {
    public static final int DEFAULT_MAX_VALIDATION_RETRIES = 2;

    public StructuredOutputOptions {
        schemaName = (schemaName == null || schemaName.isBlank()) ? null : schemaName.trim();
        schemaDescription = schemaDescription == null ? "" : schemaDescription.trim();
        if (maxValidationRetries < 0) {
            throw new IllegalArgumentException("maxValidationRetries must be >= 0");
        }
    }

    public static StructuredOutputOptions defaults() {
        return new StructuredOutputOptions(null, "", true, DEFAULT_MAX_VALIDATION_RETRIES);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String schemaName;
        private String schemaDescription = "";
        private boolean strict = true;
        private int maxValidationRetries = DEFAULT_MAX_VALIDATION_RETRIES;

        private Builder() {}

        public Builder schemaName(String schemaName) {
            this.schemaName = schemaName;
            return this;
        }

        public Builder schemaDescription(String schemaDescription) {
            this.schemaDescription = schemaDescription;
            return this;
        }

        public Builder strict(boolean strict) {
            this.strict = strict;
            return this;
        }

        public Builder maxValidationRetries(int maxValidationRetries) {
            this.maxValidationRetries = maxValidationRetries;
            return this;
        }

        public StructuredOutputOptions build() {
            return new StructuredOutputOptions(schemaName, schemaDescription, strict, maxValidationRetries);
        }
    }
}
