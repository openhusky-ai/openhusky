package dev.openhusky.otel;

/**
 * Immutable configuration for {@link OpenHuskyOtel} instrumentation.
 */
public record OpenHuskyOtelConfig(
        String agentName,
        boolean captureContent,
        boolean recordLifecycleSpanEvents,
        boolean emitLegacyGenAiSystem
) {
    public OpenHuskyOtelConfig {
        agentName = (agentName == null || agentName.isBlank()) ? null : agentName.trim();
    }

    public static OpenHuskyOtelConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String agentName;
        private boolean captureContent = false;
        private boolean recordLifecycleSpanEvents = true;
        private boolean emitLegacyGenAiSystem = true;

        private Builder() {}

        public Builder agentName(String agentName) {
            this.agentName = agentName;
            return this;
        }

        public Builder captureContent(boolean captureContent) {
            this.captureContent = captureContent;
            return this;
        }

        public Builder recordLifecycleSpanEvents(boolean recordLifecycleSpanEvents) {
            this.recordLifecycleSpanEvents = recordLifecycleSpanEvents;
            return this;
        }

        public Builder emitLegacyGenAiSystem(boolean emitLegacyGenAiSystem) {
            this.emitLegacyGenAiSystem = emitLegacyGenAiSystem;
            return this;
        }

        public OpenHuskyOtelConfig build() {
            return new OpenHuskyOtelConfig(
                    agentName,
                    captureContent,
                    recordLifecycleSpanEvents,
                    emitLegacyGenAiSystem
            );
        }
    }
}
