package dev.openhusky.otel;

import java.util.function.Function;

/**
 * Immutable configuration for {@link OpenHuskyOtel} instrumentation.
 */
public record OpenHuskyOtelConfig(
        String agentName,
        boolean captureContent,
        boolean recordLifecycleSpanEvents,
        boolean emitLegacyGenAiSystem,
        ContentCaptureMode contentCaptureMode,
        int maxCapturedChars,
        Function<String, String> trajectoryUriResolver,
        boolean metricsEnabled
) {
    /** Default per-attribute character cap for bounded OTel content capture. */
    public static final int DEFAULT_MAX_CAPTURED_CHARS = 4096;

    /**
     * Controls whether and where OTel GenAI prompt/completion/tool content is captured.
     */
    public enum ContentCaptureMode {
        /** Never attach prompts, completions, or tool arguments/results (default, PII-safe). */
        NO_CONTENT,
        /** Attach bounded OTel GenAI JSON content directly as Span attributes. */
        SPAN_ONLY,
        /** Emit bounded OTel GenAI JSON content as {@code gen_ai.client.inference.operation.details} Span Events, keeping Span attributes lean. */
        EVENT_ONLY,
        /** Emit bounded OTel GenAI JSON content on both Span attributes and Span Events. */
        SPAN_AND_EVENT
    }

    public OpenHuskyOtelConfig {
        agentName = (agentName == null || agentName.isBlank()) ? null : agentName.trim();
        if (contentCaptureMode == null) {
            contentCaptureMode = captureContent ? ContentCaptureMode.SPAN_ONLY : ContentCaptureMode.NO_CONTENT;
        }
        captureContent = contentCaptureMode != ContentCaptureMode.NO_CONTENT;
        if (maxCapturedChars <= 0) {
            maxCapturedChars = DEFAULT_MAX_CAPTURED_CHARS;
        }
    }

    /**
     * Backward-compatible 4-argument constructor retained from {@code 0.4.0}.
     */
    public OpenHuskyOtelConfig(
            String agentName,
            boolean captureContent,
            boolean recordLifecycleSpanEvents,
            boolean emitLegacyGenAiSystem
    ) {
        this(
                agentName,
                captureContent,
                recordLifecycleSpanEvents,
                emitLegacyGenAiSystem,
                captureContent ? ContentCaptureMode.SPAN_ONLY : ContentCaptureMode.NO_CONTENT,
                DEFAULT_MAX_CAPTURED_CHARS,
                null,
                true
        );
    }

    /**
     * Backward-compatible 7-argument constructor retained from {@code 0.5.0}.
     */
    public OpenHuskyOtelConfig(
            String agentName,
            boolean captureContent,
            boolean recordLifecycleSpanEvents,
            boolean emitLegacyGenAiSystem,
            ContentCaptureMode contentCaptureMode,
            int maxCapturedChars,
            Function<String, String> trajectoryUriResolver
    ) {
        this(
                agentName,
                captureContent,
                recordLifecycleSpanEvents,
                emitLegacyGenAiSystem,
                contentCaptureMode,
                maxCapturedChars,
                trajectoryUriResolver,
                true
        );
    }

    public boolean captureContentOnSpans() {
        return contentCaptureMode == ContentCaptureMode.SPAN_ONLY
                || contentCaptureMode == ContentCaptureMode.SPAN_AND_EVENT;
    }

    public boolean captureContentAsEvents() {
        return contentCaptureMode == ContentCaptureMode.EVENT_ONLY
                || contentCaptureMode == ContentCaptureMode.SPAN_AND_EVENT;
    }

    public static OpenHuskyOtelConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String agentName;
        private ContentCaptureMode contentCaptureMode = ContentCaptureMode.NO_CONTENT;
        private boolean recordLifecycleSpanEvents = true;
        private boolean emitLegacyGenAiSystem = true;
        private int maxCapturedChars = DEFAULT_MAX_CAPTURED_CHARS;
        private Function<String, String> trajectoryUriResolver;
        private boolean metricsEnabled = true;

        private Builder() {}

        public Builder agentName(String agentName) {
            this.agentName = agentName;
            return this;
        }

        /**
         * Backward-compatible toggle: {@code true} selects {@link ContentCaptureMode#SPAN_ONLY},
         * {@code false} selects {@link ContentCaptureMode#NO_CONTENT}.
         */
        public Builder captureContent(boolean captureContent) {
            this.contentCaptureMode = captureContent
                    ? ContentCaptureMode.SPAN_ONLY
                    : ContentCaptureMode.NO_CONTENT;
            return this;
        }

        public Builder contentCaptureMode(ContentCaptureMode contentCaptureMode) {
            this.contentCaptureMode = contentCaptureMode != null
                    ? contentCaptureMode
                    : ContentCaptureMode.NO_CONTENT;
            return this;
        }

        public Builder maxCapturedChars(int maxCapturedChars) {
            if (maxCapturedChars <= 0) {
                throw new IllegalArgumentException("maxCapturedChars must be positive");
            }
            this.maxCapturedChars = maxCapturedChars;
            return this;
        }

        /**
         * Optional resolver mapping a {@code runId} to an external lossless trajectory URI
         * (attached as {@code openhusky.trajectory.uri} and {@code openhusky.trajectory.id}
         * on the {@code invoke_agent} span).
         */
        public Builder trajectoryUriResolver(Function<String, String> trajectoryUriResolver) {
            this.trajectoryUriResolver = trajectoryUriResolver;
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

        public Builder metricsEnabled(boolean metricsEnabled) {
            this.metricsEnabled = metricsEnabled;
            return this;
        }

        public OpenHuskyOtelConfig build() {
            return new OpenHuskyOtelConfig(
                    agentName,
                    contentCaptureMode != ContentCaptureMode.NO_CONTENT,
                    recordLifecycleSpanEvents,
                    emitLegacyGenAiSystem,
                    contentCaptureMode,
                    maxCapturedChars,
                    trajectoryUriResolver,
                    metricsEnabled
            );
        }
    }
}
