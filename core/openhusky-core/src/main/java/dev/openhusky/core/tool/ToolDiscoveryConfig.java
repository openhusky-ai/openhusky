package dev.openhusky.core.tool;

import java.util.Objects;
import java.util.function.Function;

/**
 * Immutable configuration for progressive tool discovery and on-demand schema loading (RFC-032).
 *
 * <p>Disabled by default ({@code null} on {@code AgentRuntime} / {@code AgentDefinition}).
 * When enabled, {@code search_tools} is reserved and synthesized per step only when at least
 * one policy-allowed {@link Mode#SUMMARY} or {@link Mode#DEFERRED} candidate exists.</p>
 */
public final class ToolDiscoveryConfig {

    public static final String SEARCH_TOOL_NAME = "search_tools";
    public static final String STATE_NAMESPACE = "openhusky.toolDiscovery";
    public static final String STATE_KEY_SLOT = "slot";
    public static final int STATE_VERSION = 1;

    public static final int DEFAULT_MAX_CATALOG_BYTES = 4096;
    public static final int MIN_CATALOG_BYTES = 256;
    public static final int DEFAULT_MAX_ACTIVE_TOOLS = 16;
    public static final int DEFAULT_MAX_ACTIVE_BYTES = 65_536;
    public static final int DEFAULT_SEARCH_LIMIT = 8;
    public static final int MAX_SEARCH_LIMIT = 32;
    public static final int MAX_QUERY_CODE_POINTS = 256;
    public static final int MAX_NAMES_COUNT = 32;
    public static final int SUMMARY_MAX_CODE_POINTS = 160;

    /**
     * Tool exposure mode in the model-visible view before discovery activation.
     */
    public enum Mode {
        /** Always send full ToolSpec declaration. */
        DIRECT,
        /** Show name and first line of description (up to 160 code points) in catalog appendix. */
        SUMMARY,
        /** Show only group name (once per group) or generic hint until activated via search_tools. */
        DEFERRED
    }

    /**
     * Classification result returned by the application-supplied classifier callback.
     *
     * @param mode  exposure mode before activation
     * @param group optional application-defined group name (blank normalized to {@code null})
     */
    public record Exposure(Mode mode, String group) {

        public static final Exposure DIRECT = new Exposure(Mode.DIRECT, null);

        public Exposure {
            mode = Objects.requireNonNull(mode, "mode");
            group = (group == null || group.isBlank()) ? null : group.trim();
        }

        public static Exposure direct() {
            return DIRECT;
        }

        public static Exposure summary() {
            return new Exposure(Mode.SUMMARY, null);
        }

        public static Exposure summary(String group) {
            return new Exposure(Mode.SUMMARY, group);
        }

        public static Exposure deferred() {
            return new Exposure(Mode.DEFERRED, null);
        }

        public static Exposure deferred(String group) {
            return new Exposure(Mode.DEFERRED, group);
        }

        public boolean isDiscoverable() {
            return mode == Mode.SUMMARY || mode == Mode.DEFERRED;
        }
    }

    private final Function<AgentTool, Exposure> classifier;
    private final int maxCatalogBytes;
    private final int maxActiveTools;
    private final int maxActiveBytes;
    private final int defaultLimit;
    private final int maxLimit;

    private ToolDiscoveryConfig(Builder builder) {
        this.classifier = Objects.requireNonNull(builder.classifier, "classifier");
        this.maxCatalogBytes = builder.maxCatalogBytes;
        this.maxActiveTools = builder.maxActiveTools;
        this.maxActiveBytes = builder.maxActiveBytes;
        this.defaultLimit = builder.defaultLimit;
        this.maxLimit = builder.maxLimit;
        if (defaultLimit > maxLimit) {
            throw new IllegalArgumentException(
                    "defaultLimit must be between 1 and maxLimit (" + maxLimit + "): " + defaultLimit);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static ToolDiscoveryConfig defaults() {
        return new Builder().build();
    }

    public Function<AgentTool, Exposure> classifier() {
        return classifier;
    }

    public int maxCatalogBytes() {
        return maxCatalogBytes;
    }

    public int maxActiveTools() {
        return maxActiveTools;
    }

    public int maxActiveBytes() {
        return maxActiveBytes;
    }

    public int defaultLimit() {
        return defaultLimit;
    }

    public int maxLimit() {
        return maxLimit;
    }

    /**
     * Classifies a tool, normalizing {@code null} return values to {@link Exposure#DIRECT}.
     * Any exception thrown by the classifier propagates directly.
     */
    public Exposure classify(AgentTool tool) {
        Exposure result = classifier.apply(tool);
        return result != null ? result : Exposure.DIRECT;
    }

    public static final class Builder {
        private Function<AgentTool, Exposure> classifier = tool -> Exposure.DIRECT;
        private int maxCatalogBytes = DEFAULT_MAX_CATALOG_BYTES;
        private int maxActiveTools = DEFAULT_MAX_ACTIVE_TOOLS;
        private int maxActiveBytes = DEFAULT_MAX_ACTIVE_BYTES;
        private int defaultLimit = DEFAULT_SEARCH_LIMIT;
        private int maxLimit = MAX_SEARCH_LIMIT;

        private Builder() {
        }

        /**
         * Sets the thread-safe per-tool classifier callback. Returning {@code null} is treated as
         * {@link Exposure#DIRECT}; exceptions propagate directly.
         */
        public Builder classifier(Function<AgentTool, Exposure> classifier) {
            this.classifier = Objects.requireNonNull(classifier, "classifier");
            return this;
        }

        public Builder maxCatalogBytes(int maxCatalogBytes) {
            if (maxCatalogBytes < MIN_CATALOG_BYTES) {
                throw new IllegalArgumentException(
                        "maxCatalogBytes must be >= " + MIN_CATALOG_BYTES + ": " + maxCatalogBytes);
            }
            this.maxCatalogBytes = maxCatalogBytes;
            return this;
        }

        public Builder maxActiveTools(int maxActiveTools) {
            if (maxActiveTools <= 0) {
                throw new IllegalArgumentException("maxActiveTools must be positive: " + maxActiveTools);
            }
            this.maxActiveTools = maxActiveTools;
            return this;
        }

        public Builder maxActiveBytes(int maxActiveBytes) {
            if (maxActiveBytes <= 0) {
                throw new IllegalArgumentException("maxActiveBytes must be positive: " + maxActiveBytes);
            }
            this.maxActiveBytes = maxActiveBytes;
            return this;
        }

        public Builder defaultLimit(int defaultLimit) {
            if (defaultLimit <= 0) {
                throw new IllegalArgumentException("defaultLimit must be positive: " + defaultLimit);
            }
            this.defaultLimit = defaultLimit;
            return this;
        }

        public Builder maxLimit(int maxLimit) {
            if (maxLimit <= 0 || maxLimit > MAX_SEARCH_LIMIT) {
                throw new IllegalArgumentException(
                        "maxLimit must be between 1 and " + MAX_SEARCH_LIMIT + ": " + maxLimit);
            }
            this.maxLimit = maxLimit;
            return this;
        }

        public ToolDiscoveryConfig build() {
            return new ToolDiscoveryConfig(this);
        }
    }
}
