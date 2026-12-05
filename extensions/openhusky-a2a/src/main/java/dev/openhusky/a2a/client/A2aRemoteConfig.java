package dev.openhusky.a2a.client;

import dev.openhusky.core.tool.ToolExecutionMode;

import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable configuration for a remote A2A agent mounted into {@link A2aToolkit}.
 */
public record A2aRemoteConfig(
        String alias,
        URI baseUri,
        URI rpcUri,
        Map<String, String> headers,
        String bearerToken,
        Duration requestTimeout,
        boolean streaming,
        String toolName,
        ToolExecutionMode executionMode
) {
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofMinutes(2);
    private static final Pattern NON_IDENTIFIER = Pattern.compile("[^a-zA-Z0-9_-]");

    public A2aRemoteConfig {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("alias must not be blank");
        }
        alias = alias.trim();
        baseUri = Objects.requireNonNull(baseUri, "baseUri");
        headers = (headers == null || headers.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        bearerToken = (bearerToken == null || bearerToken.isBlank()) ? null : bearerToken.trim();
        requestTimeout = (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative())
                ? DEFAULT_REQUEST_TIMEOUT
                : requestTimeout;
        toolName = (toolName == null || toolName.isBlank()) ? null : toolName.trim();
        executionMode = executionMode == null ? ToolExecutionMode.PARALLEL_SAFE : executionMode;
    }

    public static Builder builder(String alias, URI baseUri) {
        return new Builder(alias, baseUri);
    }

    public static Builder builder(String alias, String baseUri) {
        return new Builder(alias, URI.create(Objects.requireNonNull(baseUri, "baseUri")));
    }

    /**
     * Effective {@code AgentTool} name exposed to the LLM ({@code a2a__<alias>} by default).
     */
    public String effectiveToolName() {
        if (toolName != null && !toolName.isBlank()) {
            return toolName;
        }
        String sanitized = NON_IDENTIFIER.matcher(alias.toLowerCase(Locale.ROOT)).replaceAll("_");
        return "a2a__" + sanitized;
    }

    /**
     * Merges configured static headers with {@code Authorization: Bearer <bearerToken>} if present
     * and not already overridden by an explicit {@code Authorization} header.
     */
    public Map<String, String> effectiveHeaders() {
        if (bearerToken == null) {
            return headers;
        }
        boolean hasAuth = false;
        for (String key : headers.keySet()) {
            if ("authorization".equalsIgnoreCase(key)) {
                hasAuth = true;
                break;
            }
        }
        if (hasAuth) {
            return headers;
        }
        Map<String, String> merged = new LinkedHashMap<>(headers);
        merged.put("Authorization", "Bearer " + bearerToken);
        return Collections.unmodifiableMap(merged);
    }

    public static final class Builder {
        private final String alias;
        private final URI baseUri;
        private URI rpcUri;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String bearerToken;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private boolean streaming = true;
        private String toolName;
        private ToolExecutionMode executionMode = ToolExecutionMode.PARALLEL_SAFE;

        private Builder(String alias, URI baseUri) {
            this.alias = alias;
            this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
        }

        public Builder rpcUri(URI rpcUri) {
            this.rpcUri = rpcUri;
            return this;
        }

        public Builder rpcUri(String rpcUri) {
            this.rpcUri = rpcUri == null ? null : URI.create(rpcUri);
            return this;
        }

        public Builder header(String name, String value) {
            this.headers.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            if (headers != null) {
                this.headers.putAll(headers);
            }
            return this;
        }

        public Builder bearerToken(String bearerToken) {
            this.bearerToken = bearerToken;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        public Builder streaming(boolean streaming) {
            this.streaming = streaming;
            return this;
        }

        public Builder toolName(String toolName) {
            this.toolName = toolName;
            return this;
        }

        public Builder executionMode(ToolExecutionMode executionMode) {
            this.executionMode = executionMode;
            return this;
        }

        public A2aRemoteConfig build() {
            return new A2aRemoteConfig(
                    alias, baseUri, rpcUri, headers, bearerToken, requestTimeout, streaming, toolName, executionMode);
        }
    }
}
