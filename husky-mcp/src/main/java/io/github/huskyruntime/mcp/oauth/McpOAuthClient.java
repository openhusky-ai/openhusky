package io.github.huskyruntime.mcp.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.transport.EnvProxySelector;
import io.github.huskyruntime.mcp.McpException;
import io.github.huskyruntime.mcp.McpProtocol;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 21 OAuth 2.1 client for MCP servers supporting:
 * <ul>
 *   <li>RFC 9728 OAuth 2.0 Protected Resource Metadata discovery</li>
 *   <li>RFC 8414 / OIDC Authorization Server Metadata discovery</li>
 *   <li>RFC 7591 Dynamic Client Registration (DCR)</li>
 *   <li>Authorization Code flow with PKCE {@code S256} and RFC 8707 {@code resource}</li>
 *   <li>Token exchange and refresh token grant</li>
 * </ul>
 */
public final class McpOAuthClient {

    private static final ObjectMapper MAPPER = McpProtocol.mapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern WWW_AUTH_RESOURCE_METADATA = Pattern.compile(
            "(?i)\\bresource_metadata\\s*=\\s*(?:\"([^\"]*)\"|([^\\s,]+))");
    private static final Pattern WWW_AUTH_SCOPE = Pattern.compile(
            "(?i)\\bscope\\s*=\\s*(?:\"([^\"]*)\"|([^\\s,]+))");

    public record DiscoveryResult(
            McpOAuthMetadata.ProtectedResourceMetadata protectedResource,
            McpOAuthMetadata.AuthorizationServerMetadata authorizationServer,
            String challengedScope,
            String resource
    ) {}

    public record RegisteredClient(
            String clientId,
            String clientSecret
    ) {}

    public record PendingAuthorization(
            String state,
            String codeVerifier,
            String authorizationUrl,
            String clientId,
            String clientSecret,
            String tokenEndpoint,
            String redirectUri,
            String resource,
            String scope
    ) {}

    private final HttpClient httpClient;

    public McpOAuthClient() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(EnvProxySelector.systemDefault())
                .build());
    }

    public McpOAuthClient(HttpClient httpClient) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    }

    public DiscoveryResult discover(URI mcpServerUri, String wwwAuthenticateHeader) {
        return discover(mcpServerUri, wwwAuthenticateHeader, McpOAuthConfig.empty());
    }

    public DiscoveryResult discover(URI mcpServerUri, String wwwAuthenticateHeader, McpOAuthConfig config) {
        validateHttpUri(mcpServerUri, "mcpServerUri");
        McpOAuthConfig safeConfig = config == null ? McpOAuthConfig.empty() : config;

        String challengedMetadataUrl = extractWwwAuthParam(WWW_AUTH_RESOURCE_METADATA, wwwAuthenticateHeader);
        String challengedScope = extractWwwAuthParam(WWW_AUTH_SCOPE, wwwAuthenticateHeader);

        McpOAuthMetadata.ProtectedResourceMetadata prMeta = discoverProtectedResource(mcpServerUri, challengedMetadataUrl);

        URI asBaseUri;
        if (safeConfig.authorizationServerUrl() != null) {
            asBaseUri = validateHttpUri(URI.create(safeConfig.authorizationServerUrl()), "authorizationServerUrl");
        } else if (prMeta != null && !prMeta.authorizationServers().isEmpty()) {
            asBaseUri = validateHttpUri(URI.create(prMeta.authorizationServers().getFirst()), "authorizationServers[0]");
        } else {
            asBaseUri = URI.create(originOf(mcpServerUri));
        }

        McpOAuthMetadata.AuthorizationServerMetadata asMeta = discoverAuthorizationServer(asBaseUri);
        String resource = (prMeta != null && nonBlank(prMeta.resource()) != null)
                ? prMeta.resource().trim()
                : stripQueryAndFragment(mcpServerUri);
        return new DiscoveryResult(prMeta, asMeta, challengedScope, resource);
    }

    public RegisteredClient registerClientIfNeeded(
            McpOAuthMetadata.AuthorizationServerMetadata asMeta,
            McpOAuthConfig config,
            String redirectUri,
            String clientName
    ) {
        Objects.requireNonNull(asMeta, "asMeta");
        McpOAuthConfig safeConfig = config == null ? McpOAuthConfig.empty() : config;
        if (safeConfig.clientId() != null) {
            return new RegisteredClient(safeConfig.clientId(), safeConfig.clientSecret());
        }
        String regEndpoint = nonBlank(asMeta.registrationEndpoint());
        if (regEndpoint == null) {
            throw new McpException("Authorization server does not advertise registration_endpoint and no client_id is configured");
        }
        URI regUri = validateHttpUri(URI.create(regEndpoint), "registrationEndpoint");
        String effectiveRedirect = nonBlank(safeConfig.redirectUri()) != null
                ? safeConfig.redirectUri()
                : nonBlank(redirectUri);
        if (effectiveRedirect == null) {
            throw new McpException("OAuth redirectUri is required for dynamic client registration");
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("client_name", nonBlank(clientName) != null ? clientName.trim() : "Husky Studio");
        ArrayNode redirects = payload.putArray("redirect_uris");
        redirects.add(effectiveRedirect);
        ArrayNode grants = payload.putArray("grant_types");
        grants.add("authorization_code");
        grants.add("refresh_token");
        ArrayNode responseTypes = payload.putArray("response_types");
        responseTypes.add("code");
        payload.put("token_endpoint_auth_method", "none");

        JsonNode resp = postJson(regUri, payload, "OAuth dynamic client registration");
        String clientId = nonBlank(textOrNull(resp, "client_id"));
        if (clientId == null) {
            throw new McpException("OAuth dynamic client registration response missing client_id");
        }
        String clientSecret = nonBlank(textOrNull(resp, "client_secret"));
        return new RegisteredClient(clientId, clientSecret);
    }

    public PendingAuthorization startAuthorization(
            URI mcpServerUri,
            String wwwAuthenticateHeader,
            McpOAuthConfig config,
            String redirectUri,
            String clientName
    ) {
        McpOAuthConfig safeConfig = config == null ? McpOAuthConfig.empty() : config;
        String effectiveRedirect = nonBlank(safeConfig.redirectUri()) != null
                ? safeConfig.redirectUri()
                : nonBlank(redirectUri);
        if (effectiveRedirect == null) {
            throw new McpException("OAuth redirectUri is required");
        }

        DiscoveryResult discovery = discover(mcpServerUri, wwwAuthenticateHeader, safeConfig);
        McpOAuthMetadata.AuthorizationServerMetadata asMeta = discovery.authorizationServer();
        RegisteredClient client = registerClientIfNeeded(asMeta, safeConfig, effectiveRedirect, clientName);

        String authEndpointRaw = nonBlank(asMeta.authorizationEndpoint());
        if (authEndpointRaw == null) {
            throw new McpException("Authorization server metadata missing authorization_endpoint");
        }
        validateHttpUri(URI.create(authEndpointRaw), "authorizationEndpoint");

        String tokenEndpointRaw = nonBlank(asMeta.tokenEndpoint());
        if (tokenEndpointRaw == null) {
            throw new McpException("Authorization server metadata missing token_endpoint");
        }
        validateHttpUri(URI.create(tokenEndpointRaw), "tokenEndpoint");

        String state = randomBase64Url(32);
        String codeVerifier = randomBase64Url(64);
        String codeChallenge = sha256Base64Url(codeVerifier);
        String scope = resolveScope(safeConfig, discovery);

        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", client.clientId());
        params.put("redirect_uri", effectiveRedirect);
        params.put("code_challenge", codeChallenge);
        params.put("code_challenge_method", "S256");
        params.put("state", state);
        if (scope != null) {
            params.put("scope", scope);
        }
        if (discovery.resource() != null) {
            params.put("resource", discovery.resource());
        }

        String authorizationUrl = appendQueryParams(authEndpointRaw, params);
        return new PendingAuthorization(
                state,
                codeVerifier,
                authorizationUrl,
                client.clientId(),
                client.clientSecret(),
                tokenEndpointRaw,
                effectiveRedirect,
                discovery.resource(),
                scope
        );
    }

    public McpOAuthToken exchangeCode(PendingAuthorization pending, String authorizationCode) {
        Objects.requireNonNull(pending, "pending");
        String code = nonBlank(authorizationCode);
        if (code == null) {
            throw new McpException("OAuth authorization code must not be blank");
        }
        URI tokenUri = validateHttpUri(URI.create(pending.tokenEndpoint()), "tokenEndpoint");

        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", pending.redirectUri());
        form.put("client_id", pending.clientId());
        form.put("code_verifier", pending.codeVerifier());
        if (pending.clientSecret() != null) {
            form.put("client_secret", pending.clientSecret());
        }
        if (pending.resource() != null) {
            form.put("resource", pending.resource());
        }

        JsonNode resp = postForm(tokenUri, form, "OAuth token exchange");
        return parseTokenResponse(
                resp,
                null,
                pending.clientId(),
                pending.clientSecret(),
                pending.tokenEndpoint(),
                pending.resource(),
                pending.scope()
        );
    }

    public McpOAuthToken refreshToken(McpOAuthToken current) {
        Objects.requireNonNull(current, "current");
        if (current.refreshToken() == null) {
            throw new McpException("No refresh_token available for OAuth token refresh");
        }
        if (current.tokenEndpoint() == null) {
            throw new McpException("No token_endpoint available for OAuth token refresh");
        }
        URI tokenUri = validateHttpUri(URI.create(current.tokenEndpoint()), "tokenEndpoint");

        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", current.refreshToken());
        if (current.clientId() != null) {
            form.put("client_id", current.clientId());
        }
        if (current.clientSecret() != null) {
            form.put("client_secret", current.clientSecret());
        }
        if (current.resource() != null) {
            form.put("resource", current.resource());
        }
        if (current.scope() != null) {
            form.put("scope", current.scope());
        }

        JsonNode resp = postForm(tokenUri, form, "OAuth token refresh");
        return parseTokenResponse(
                resp,
                current.refreshToken(),
                current.clientId(),
                current.clientSecret(),
                current.tokenEndpoint(),
                current.resource(),
                current.scope()
        );
    }

    private McpOAuthMetadata.ProtectedResourceMetadata discoverProtectedResource(
            URI mcpServerUri,
            String challengedMetadataUrl
    ) {
        List<URI> candidates = new ArrayList<>();
        if (nonBlank(challengedMetadataUrl) != null) {
            candidates.add(validateHttpUri(URI.create(challengedMetadataUrl.trim()), "resource_metadata"));
        } else {
            String origin = originOf(mcpServerUri);
            String path = normalizePath(mcpServerUri.getRawPath());
            if (!path.isEmpty()) {
                candidates.add(URI.create(origin + "/.well-known/oauth-protected-resource" + path));
            }
            candidates.add(URI.create(origin + "/.well-known/oauth-protected-resource"));
        }

        for (URI candidate : candidates) {
            JsonNode node = tryGetJson(candidate);
            if (node != null && node.isObject()) {
                return new McpOAuthMetadata.ProtectedResourceMetadata(
                        textOrNull(node, "resource"),
                        readStringList(node.get("authorization_servers")),
                        readStringList(node.get("scopes_supported")),
                        readStringList(node.get("bearer_methods_supported"))
                );
            }
        }
        return null;
    }

    private McpOAuthMetadata.AuthorizationServerMetadata discoverAuthorizationServer(URI asBaseUri) {
        String origin = originOf(asBaseUri);
        String path = normalizePath(asBaseUri.getRawPath());
        List<URI> candidates = new ArrayList<>();
        if (!path.isEmpty()) {
            candidates.add(URI.create(origin + "/.well-known/oauth-authorization-server" + path));
            candidates.add(URI.create(origin + "/.well-known/openid-configuration" + path));
            candidates.add(URI.create(origin + path + "/.well-known/openid-configuration"));
        }
        candidates.add(URI.create(origin + "/.well-known/oauth-authorization-server"));
        candidates.add(URI.create(origin + "/.well-known/openid-configuration"));

        for (URI candidate : candidates) {
            JsonNode node = tryGetJson(candidate);
            if (node != null && node.isObject()) {
                String authEndpoint = nonBlank(textOrNull(node, "authorization_endpoint"));
                String tokenEndpoint = nonBlank(textOrNull(node, "token_endpoint"));
                if (authEndpoint != null && tokenEndpoint != null) {
                    return new McpOAuthMetadata.AuthorizationServerMetadata(
                            textOrNull(node, "issuer"),
                            authEndpoint,
                            tokenEndpoint,
                            textOrNull(node, "registration_endpoint"),
                            readStringList(node.get("code_challenge_methods_supported")),
                            readStringList(node.get("scopes_supported"))
                    );
                }
            }
        }
        throw new McpException("Failed to discover OAuth 2.1 authorization server metadata from " + asBaseUri);
    }

    private JsonNode tryGetJson(URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return null;
            }
            return MAPPER.readTree(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("Interrupted during OAuth discovery GET " + uri, e);
        } catch (Exception e) {
            return null;
        }
    }

    private JsonNode postJson(URI uri, JsonNode payload, String operation) {
        try {
            String json = MAPPER.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            return sendAndParseJson(request, operation);
        } catch (IOException e) {
            throw new McpException(operation + " failed: " + e.getMessage(), e);
        }
    }

    private JsonNode postForm(URI uri, Map<String, String> form, String operation) {
        String encoded = encodeForm(form);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(encoded, StandardCharsets.UTF_8))
                .build();
        return sendAndParseJson(request, operation);
    }

    private JsonNode sendAndParseJson(HttpRequest request, String operation) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                throw new McpException(operation + " rejected HTTP redirect (" + status + ")", null, status, null);
            }
            if (status < 200 || status >= 300) {
                String msg = extractOAuthError(response.body(), status);
                throw new McpException(operation + " failed: " + msg, null, status, null);
            }
            JsonNode node = MAPPER.readTree(response.body());
            if (node == null || !node.isObject()) {
                throw new McpException(operation + " returned non-object JSON response");
            }
            return node;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException(operation + " interrupted", e);
        } catch (McpException e) {
            throw e;
        } catch (Exception e) {
            throw new McpException(operation + " failed: " + e.getMessage(), e);
        }
    }

    private static McpOAuthToken parseTokenResponse(
            JsonNode resp,
            String fallbackRefreshToken,
            String clientId,
            String clientSecret,
            String tokenEndpoint,
            String resource,
            String fallbackScope
    ) {
        String accessToken = nonBlank(textOrNull(resp, "access_token"));
        if (accessToken == null) {
            throw new McpException("OAuth token response missing access_token");
        }
        String tokenType = nonBlank(textOrNull(resp, "token_type"));
        String refreshToken = nonBlank(textOrNull(resp, "refresh_token"));
        if (refreshToken == null) {
            refreshToken = fallbackRefreshToken;
        }
        Instant expiresAt = null;
        if (resp.hasNonNull("expires_in") && resp.get("expires_in").canConvertToLong()) {
            long expiresIn = resp.get("expires_in").asLong();
            if (expiresIn > 0) {
                expiresAt = Instant.now().plusSeconds(expiresIn);
            }
        }
        String scope = nonBlank(textOrNull(resp, "scope"));
        if (scope == null) {
            scope = fallbackScope;
        }
        return new McpOAuthToken(
                accessToken,
                tokenType != null ? tokenType : "Bearer",
                refreshToken,
                expiresAt,
                scope,
                clientId,
                clientSecret,
                tokenEndpoint,
                resource
        );
    }

    private static String resolveScope(McpOAuthConfig config, DiscoveryResult discovery) {
        if (config != null && !config.scopes().isEmpty()) {
            return String.join(" ", config.scopes());
        }
        if (nonBlank(discovery.challengedScope()) != null) {
            return discovery.challengedScope().trim();
        }
        if (discovery.protectedResource() != null && !discovery.protectedResource().scopesSupported().isEmpty()) {
            return String.join(" ", discovery.protectedResource().scopesSupported());
        }
        if (discovery.authorizationServer() != null && !discovery.authorizationServer().scopesSupported().isEmpty()) {
            return String.join(" ", discovery.authorizationServer().scopesSupported());
        }
        return null;
    }

    private static String extractOAuthError(String body, int status) {
        if (body == null || body.isBlank()) {
            return "HTTP " + status;
        }
        try {
            JsonNode node = MAPPER.readTree(body);
            if (node != null && node.isObject()) {
                String err = nonBlank(textOrNull(node, "error"));
                String desc = nonBlank(textOrNull(node, "error_description"));
                if (err != null && desc != null) {
                    return err + " (" + desc + ")";
                }
                if (desc != null) {
                    return desc;
                }
                if (err != null) {
                    return err;
                }
                String msg = nonBlank(textOrNull(node, "message"));
                if (msg != null) {
                    return msg;
                }
            }
        } catch (Exception ignored) {
            // Non-JSON error body
        }
        return "HTTP " + status;
    }

    public static URI validateHttpUri(URI uri, String label) {
        Objects.requireNonNull(uri, label);
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new McpException("Invalid OAuth URI scheme for " + label + " (expected http or https)");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new McpException("Invalid OAuth URI host for " + label);
        }
        return uri;
    }

    private static String originOf(URI uri) {
        StringBuilder sb = new StringBuilder();
        sb.append(uri.getScheme().toLowerCase(Locale.ROOT))
                .append("://")
                .append(uri.getHost());
        if (uri.getPort() > 0) {
            sb.append(':').append(uri.getPort());
        }
        return sb.toString();
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank() || "/".equals(rawPath)) {
            return "";
        }
        String trimmed = rawPath.trim();
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return "/".equals(trimmed) ? "" : trimmed;
    }

    private static String stripQueryAndFragment(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            return originOf(uri);
        }
        return originOf(uri) + path;
    }

    private static String extractWwwAuthParam(Pattern pattern, String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        Matcher m = pattern.matcher(header);
        if (!m.find()) {
            return null;
        }
        String quoted = m.group(1);
        String unquoted = m.group(2);
        return nonBlank(quoted != null ? quoted : unquoted);
    }

    private static String appendQueryParams(String baseUrl, Map<String, String> params) {
        StringBuilder sb = new StringBuilder(baseUrl);
        sb.append(baseUrl.contains("?") ? '&' : '?');
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        return sb.toString();
    }

    private static String encodeForm(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        return sb.toString();
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String randomBase64Url(int numBytes) {
        byte[] bytes = new byte[numBytes];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Base64Url(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                out.add(item.asText().trim());
            }
        }
        return List.copyOf(out);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private static String nonBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
