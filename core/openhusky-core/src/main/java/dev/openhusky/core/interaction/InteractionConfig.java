package dev.openhusky.core.interaction;

import dev.openhusky.core.durable.AdmissionInputSanitizer;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable runtime configuration for resumable interactions and async external tools
 * (RFC-033 §3.1, §5.1, §5.2).
 *
 * <p>Attached exclusively to {@code AgentRuntime.Builder} (never {@code AgentDefinition} or
 * {@code AgentDefinition.toBuilder()}) so adapters, credentials, and callback policies stay bound
 * to the host environment.</p>
 */
public final class InteractionConfig {

    public static final Duration DEFAULT_TTL = Duration.ofHours(24);
    public static final Duration DEFAULT_MAX_TTL = Duration.ofDays(7);
    public static final Duration DEFAULT_DISPATCH_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_DISPATCH_CLAIM_TTL = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_CONCURRENT_DISPATCHES = 8;
    public static final int DEFAULT_MAX_DISPATCH_ATTEMPTS = 3;

    private static final InteractionConfig DISABLED = builder().enabled(false).build();

    private final boolean enabled;
    private final Duration defaultTtl;
    private final Duration maxTtl;
    private final Duration dispatchTimeout;
    private final Duration dispatchClaimTtl;
    private final int maxConcurrentDispatches;
    private final int maxDispatchAttempts;
    private final Map<String, ExternalJobAdapter> adapters;
    private final ExternalCallbackPolicy callbackPolicy;
    private final boolean callbackPolicyExplicit;
    private final AdmissionInputSanitizer answerSanitizer;
    private final InteractionResultDisclosurePolicy resultDisclosurePolicy;

    private InteractionConfig(Builder builder) {
        this.enabled = builder.enabled;
        this.defaultTtl = builder.defaultTtl;
        this.maxTtl = builder.maxTtl;
        if (this.defaultTtl.compareTo(this.maxTtl) > 0) {
            throw new IllegalArgumentException(
                    "defaultTtl (" + defaultTtl + ") must be <= maxTtl (" + maxTtl + ")");
        }
        this.dispatchTimeout = builder.dispatchTimeout;
        this.dispatchClaimTtl = builder.dispatchClaimTtl;
        this.maxConcurrentDispatches = builder.maxConcurrentDispatches;
        this.maxDispatchAttempts = builder.maxDispatchAttempts;
        this.adapters = Collections.unmodifiableMap(new LinkedHashMap<>(builder.adapters));
        this.callbackPolicyExplicit = builder.callbackPolicyExplicit;
        this.callbackPolicy = builder.callbackPolicy != null
                ? builder.callbackPolicy
                : ExternalCallbackPolicy.denyAll();
        this.answerSanitizer = builder.answerSanitizer != null
                ? builder.answerSanitizer
                : AdmissionInputSanitizer.noop();
        this.resultDisclosurePolicy = builder.resultDisclosurePolicy != null
                ? builder.resultDisclosurePolicy
                : InteractionResultDisclosurePolicy.allowAll();
    }

    public static InteractionConfig disabled() {
        return DISABLED;
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean enabled() {
        return enabled;
    }

    public Duration defaultTtl() {
        return defaultTtl;
    }

    public Duration maxTtl() {
        return maxTtl;
    }

    public Duration dispatchTimeout() {
        return dispatchTimeout;
    }

    public Duration dispatchClaimTtl() {
        return dispatchClaimTtl;
    }

    public int maxConcurrentDispatches() {
        return maxConcurrentDispatches;
    }

    public int maxDispatchAttempts() {
        return maxDispatchAttempts;
    }

    public Map<String, ExternalJobAdapter> adapters() {
        return adapters;
    }

    public ExternalJobAdapter adapter(String adapterId) {
        return adapterId != null ? adapters.get(adapterId) : null;
    }

    public ExternalCallbackPolicy callbackPolicy() {
        return callbackPolicy;
    }

    public boolean hasExplicitCallbackPolicy() {
        return callbackPolicyExplicit;
    }

    public AdmissionInputSanitizer answerSanitizer() {
        return answerSanitizer;
    }

    public InteractionResultDisclosurePolicy resultDisclosurePolicy() {
        return resultDisclosurePolicy;
    }

    public Duration clampTtl(Duration requested) {
        Duration effective = (requested == null || requested.isZero() || requested.isNegative())
                ? defaultTtl
                : requested;
        return effective.compareTo(maxTtl) > 0 ? maxTtl : effective;
    }

    public static final class Builder {
        private boolean enabled = false;
        private Duration defaultTtl = DEFAULT_TTL;
        private Duration maxTtl = DEFAULT_MAX_TTL;
        private Duration dispatchTimeout = DEFAULT_DISPATCH_TIMEOUT;
        private Duration dispatchClaimTtl = DEFAULT_DISPATCH_CLAIM_TTL;
        private int maxConcurrentDispatches = DEFAULT_MAX_CONCURRENT_DISPATCHES;
        private int maxDispatchAttempts = DEFAULT_MAX_DISPATCH_ATTEMPTS;
        private final Map<String, ExternalJobAdapter> adapters = new LinkedHashMap<>();
        private ExternalCallbackPolicy callbackPolicy;
        private boolean callbackPolicyExplicit = false;
        private AdmissionInputSanitizer answerSanitizer;
        private InteractionResultDisclosurePolicy resultDisclosurePolicy;

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder defaultTtl(Duration defaultTtl) {
            this.defaultTtl = requirePositive(defaultTtl, "defaultTtl");
            return this;
        }

        public Builder maxTtl(Duration maxTtl) {
            this.maxTtl = requirePositive(maxTtl, "maxTtl");
            return this;
        }

        public Builder dispatchTimeout(Duration dispatchTimeout) {
            this.dispatchTimeout = requirePositive(dispatchTimeout, "dispatchTimeout");
            return this;
        }

        public Builder dispatchClaimTtl(Duration dispatchClaimTtl) {
            this.dispatchClaimTtl = requirePositive(dispatchClaimTtl, "dispatchClaimTtl");
            return this;
        }

        public Builder maxConcurrentDispatches(int maxConcurrentDispatches) {
            if (maxConcurrentDispatches <= 0) {
                throw new IllegalArgumentException("maxConcurrentDispatches must be positive");
            }
            this.maxConcurrentDispatches = maxConcurrentDispatches;
            return this;
        }

        public Builder maxDispatchAttempts(int maxDispatchAttempts) {
            if (maxDispatchAttempts <= 0 || maxDispatchAttempts > DEFAULT_MAX_DISPATCH_ATTEMPTS) {
                throw new IllegalArgumentException("maxDispatchAttempts must be between 1 and 3");
            }
            this.maxDispatchAttempts = maxDispatchAttempts;
            return this;
        }

        public Builder adapter(String adapterId, ExternalJobAdapter adapter) {
            if (adapterId == null || adapterId.isBlank()) {
                throw new IllegalArgumentException("adapterId must not be blank");
            }
            Objects.requireNonNull(adapter, "adapter");
            String trimmed = adapterId.trim();
            if (this.adapters.containsKey(trimmed)) {
                throw new IllegalArgumentException("Duplicate external job adapterId: " + trimmed);
            }
            this.adapters.put(trimmed, adapter);
            return this;
        }

        public Builder callbackPolicy(ExternalCallbackPolicy callbackPolicy) {
            this.callbackPolicy = Objects.requireNonNull(callbackPolicy, "callbackPolicy");
            this.callbackPolicyExplicit = true;
            return this;
        }

        public Builder answerSanitizer(AdmissionInputSanitizer answerSanitizer) {
            this.answerSanitizer = Objects.requireNonNull(answerSanitizer, "answerSanitizer");
            return this;
        }

        public Builder resultDisclosurePolicy(InteractionResultDisclosurePolicy policy) {
            this.resultDisclosurePolicy = Objects.requireNonNull(policy, "resultDisclosurePolicy");
            return this;
        }

        public InteractionConfig build() {
            return new InteractionConfig(this);
        }

        private static Duration requirePositive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isZero() || value.isNegative()) {
                throw new IllegalArgumentException(name + " must be positive: " + value);
            }
            return value;
        }
    }
}
