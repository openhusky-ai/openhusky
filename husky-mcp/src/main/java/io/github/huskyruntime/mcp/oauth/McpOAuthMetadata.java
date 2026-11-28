package io.github.huskyruntime.mcp.oauth;

import java.util.List;
import java.util.Objects;

/**
 * Immutable OAuth 2.1 discovery metadata models for RFC 9728 (Protected Resource Metadata)
 * and RFC 8414 / OIDC Discovery (Authorization Server Metadata).
 */
public final class McpOAuthMetadata {

    private McpOAuthMetadata() {}

    public record ProtectedResourceMetadata(
            String resource,
            List<String> authorizationServers,
            List<String> scopesSupported,
            List<String> bearerMethodsSupported
    ) {
        public ProtectedResourceMetadata {
            authorizationServers = copyNonBlank(authorizationServers);
            scopesSupported = copyNonBlank(scopesSupported);
            bearerMethodsSupported = copyNonBlank(bearerMethodsSupported);
        }
    }

    public record AuthorizationServerMetadata(
            String issuer,
            String authorizationEndpoint,
            String tokenEndpoint,
            String registrationEndpoint,
            List<String> codeChallengeMethodsSupported,
            List<String> scopesSupported
    ) {
        public AuthorizationServerMetadata {
            codeChallengeMethodsSupported = copyNonBlank(codeChallengeMethodsSupported);
            scopesSupported = copyNonBlank(scopesSupported);
        }
    }

    private static List<String> copyNonBlank(List<String> items) {
        if (items == null) {
            return List.of();
        }
        return items.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
