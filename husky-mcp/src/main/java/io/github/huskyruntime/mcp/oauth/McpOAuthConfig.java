package io.github.huskyruntime.mcp.oauth;

import java.util.List;
import java.util.Objects;

/**
 * Immutable OAuth 2.1 configuration for a Streamable HTTP MCP server.
 * All fields are optional: when {@code clientId} and {@code authorizationServerUrl} are omitted,
 * {@link McpOAuthClient} performs RFC 9728 / RFC 8414 discovery and RFC 7591 dynamic client registration.
 */
public record McpOAuthConfig(
        String clientId,
        String clientSecret,
        List<String> scopes,
        String authorizationServerUrl,
        String redirectUri
) {
    public McpOAuthConfig {
        clientId = normalizeBlank(clientId);
        clientSecret = normalizeBlank(clientSecret);
        scopes = scopes == null ? List.of() : scopes.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        authorizationServerUrl = normalizeBlank(authorizationServerUrl);
        redirectUri = normalizeBlank(redirectUri);
    }

    public static McpOAuthConfig empty() {
        return new McpOAuthConfig(null, null, List.of(), null, null);
    }

    private static String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
