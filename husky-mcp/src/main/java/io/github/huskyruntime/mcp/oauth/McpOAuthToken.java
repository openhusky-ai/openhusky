package io.github.huskyruntime.mcp.oauth;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable OAuth 2.1 token record persisted per MCP server.
 */
public record McpOAuthToken(
        String accessToken,
        String tokenType,
        String refreshToken,
        Instant expiresAt,
        String scope,
        String clientId,
        String clientSecret,
        String tokenEndpoint,
        String resource
) {
    private static final long EXPIRY_SKEW_SECONDS = 60L;

    public McpOAuthToken {
        accessToken = Objects.requireNonNull(accessToken, "accessToken");
        tokenType = (tokenType == null || tokenType.isBlank()) ? "Bearer" : tokenType.trim();
        refreshToken = normalizeBlank(refreshToken);
        scope = normalizeBlank(scope);
        clientId = normalizeBlank(clientId);
        clientSecret = normalizeBlank(clientSecret);
        tokenEndpoint = normalizeBlank(tokenEndpoint);
        resource = normalizeBlank(resource);
    }

    public boolean isExpired(Instant now) {
        if (expiresAt == null) {
            return false;
        }
        Instant effectiveNow = now == null ? Instant.now() : now;
        return !effectiveNow.plusSeconds(EXPIRY_SKEW_SECONDS).isBefore(expiresAt);
    }

    public String authorizationHeaderValue() {
        String effectiveType = "bearer".equalsIgnoreCase(tokenType) ? "Bearer" : tokenType;
        return effectiveType + " " + accessToken;
    }

    private static String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
