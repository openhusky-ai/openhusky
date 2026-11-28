package io.github.huskyruntime.studio;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.mcp.McpAuthProvider;
import io.github.huskyruntime.mcp.McpProtocol;
import io.github.huskyruntime.mcp.oauth.McpOAuthClient;
import io.github.huskyruntime.mcp.oauth.McpOAuthConfig;
import io.github.huskyruntime.mcp.oauth.McpOAuthToken;
import io.github.huskyruntime.mcp.oauth.OAuthMcpAuthProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe manager for per-MCP-server OAuth 2.1 tokens ({@code studio-oauth-tokens.json}, {@code 0600})
 * and short-lived PKCE authorization states.
 */
public final class StudioMcpOAuthManager {

    private static final Logger log = LoggerFactory.getLogger(StudioMcpOAuthManager.class);
    private static final Duration PENDING_TTL = Duration.ofMinutes(10);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public record StartResult(String authorizationUrl, String state) {}

    public record CallbackResult(String serverName, boolean ok, String error) {}

    public record OAuthStatus(String status, String expiresAt, String scope) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record StoredToken(
            String accessToken,
            String tokenType,
            String refreshToken,
            String expiresAt,
            String scope,
            String clientId,
            String clientSecret,
            String tokenEndpoint,
            String resource
    ) {
        static StoredToken from(McpOAuthToken token) {
            return new StoredToken(
                    token.accessToken(),
                    token.tokenType(),
                    token.refreshToken(),
                    token.expiresAt() != null ? token.expiresAt().toString() : null,
                    token.scope(),
                    token.clientId(),
                    token.clientSecret(),
                    token.tokenEndpoint(),
                    token.resource()
            );
        }

        McpOAuthToken toToken() {
            Instant parsedExp = null;
            if (expiresAt != null && !expiresAt.isBlank()) {
                try {
                    parsedExp = Instant.parse(expiresAt.trim());
                } catch (Exception ignored) {
                    parsedExp = null;
                }
            }
            return new McpOAuthToken(
                    accessToken, tokenType, refreshToken, parsedExp, scope,
                    clientId, clientSecret, tokenEndpoint, resource);
        }
    }

    private record PendingState(
            String serverName,
            McpOAuthClient.PendingAuthorization pending,
            Instant createdAt
    ) {}

    private final Path tokensPath;
    private final McpOAuthClient oauthClient;
    private final ReentrantLock tokenLock = new ReentrantLock();
    private final ConcurrentHashMap<String, PendingState> pendingByState = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, OAuthMcpAuthProvider> activeProviders = new ConcurrentHashMap<>();
    private volatile Map<String, McpOAuthToken> tokensCache;

    public StudioMcpOAuthManager(Path tokensPath) {
        this(tokensPath, new McpOAuthClient());
    }

    public StudioMcpOAuthManager(Path tokensPath, McpOAuthClient oauthClient) {
        this.tokensPath = Objects.requireNonNull(tokensPath, "tokensPath").toAbsolutePath().normalize();
        this.oauthClient = Objects.requireNonNull(oauthClient, "oauthClient");
    }

    public StartResult startAuthorization(
            StudioSettingsStore.McpServerEntry server,
            String callbackUrl,
            String wwwAuthenticateHint
    ) {
        Objects.requireNonNull(server, "server");
        if (server.url() == null || server.url().isBlank()) {
            throw new IllegalArgumentException("OAuth is only supported for Streamable HTTP MCP servers");
        }
        URI mcpUri = McpOAuthClient.validateHttpUri(URI.create(server.url().trim()), "mcpServerUrl");
        String effectiveWwwAuth = (wwwAuthenticateHint != null && !wwwAuthenticateHint.isBlank())
                ? wwwAuthenticateHint
                : probeWwwAuthenticate(mcpUri, server.headers());

        StudioSettingsStore.McpOAuthEntry o = server.oauth() != null
                ? server.oauth()
                : StudioSettingsStore.McpOAuthEntry.empty();
        McpOAuthConfig oauthConfig = new McpOAuthConfig(
                o.clientId(),
                o.clientSecret(),
                o.scopes(),
                o.authorizationServerUrl(),
                callbackUrl
        );

        McpOAuthClient.PendingAuthorization pending = oauthClient.startAuthorization(
                mcpUri, effectiveWwwAuth, oauthConfig, callbackUrl, "Husky Studio");

        pruneExpiredPending();
        pendingByState.put(pending.state(), new PendingState(server.name(), pending, Instant.now()));
        return new StartResult(pending.authorizationUrl(), pending.state());
    }

    public CallbackResult completeCallback(String state, String code, String error, String errorDescription) {
        pruneExpiredPending();
        if (state == null || state.isBlank()) {
            return new CallbackResult(null, false, "Missing OAuth state parameter");
        }
        PendingState entry = pendingByState.remove(state.trim());
        if (entry == null) {
            return new CallbackResult(null, false, "OAuth authorization session expired or unknown");
        }
        String serverName = entry.serverName();
        if (error != null && !error.isBlank()) {
            String msg = (errorDescription != null && !errorDescription.isBlank())
                    ? error.trim() + ": " + errorDescription.trim()
                    : error.trim();
            return new CallbackResult(serverName, false, msg);
        }
        if (code == null || code.isBlank()) {
            return new CallbackResult(serverName, false, "Missing authorization code");
        }
        try {
            McpOAuthToken token = oauthClient.exchangeCode(entry.pending(), code.trim());
            saveToken(serverName, token);
            return new CallbackResult(serverName, true, null);
        } catch (Exception e) {
            log.warn("OAuth callback token exchange failed for '{}': {}", serverName, e.getMessage());
            return new CallbackResult(serverName, false, e.getMessage() != null ? e.getMessage() : "Token exchange failed");
        }
    }

    public void disconnect(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return;
        }
        String key = serverName.trim();
        tokenLock.lock();
        try {
            Map<String, McpOAuthToken> map = new LinkedHashMap<>(loadTokensLocked());
            map.remove(key);
            persistTokensLocked(map);
            activeProviders.remove(key);
        } finally {
            tokenLock.unlock();
        }
    }

    public OAuthStatus statusFor(StudioSettingsStore.McpServerEntry server, boolean has401Error) {
        if (server == null || server.name() == null) {
            return new OAuthStatus("none", null, null);
        }
        McpOAuthToken token = loadTokens().get(server.name());
        if (token != null) {
            String exp = token.expiresAt() != null ? token.expiresAt().toString() : null;
            if (token.isExpired(Instant.now()) && token.refreshToken() == null) {
                return new OAuthStatus("expired", exp, token.scope());
            }
            if (has401Error) {
                return new OAuthStatus("needs_auth", exp, token.scope());
            }
            return new OAuthStatus("authorized", exp, token.scope());
        }
        if (server.oauthEnabled() || has401Error) {
            return new OAuthStatus("needs_auth", null, null);
        }
        return new OAuthStatus("none", null, null);
    }

    public McpAuthProvider authProviderFor(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return null;
        }
        String key = serverName.trim();
        McpOAuthToken token = loadTokens().get(key);
        if (token == null) {
            return null;
        }
        OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(
                token,
                oauthClient,
                refreshed -> saveToken(key, refreshed)
        );
        activeProviders.put(key, provider);
        return provider;
    }

    public boolean hasToken(String serverName) {
        return serverName != null && loadTokens().containsKey(serverName.trim());
    }

    private void saveToken(String serverName, McpOAuthToken token) {
        tokenLock.lock();
        try {
            Map<String, McpOAuthToken> map = new LinkedHashMap<>(loadTokensLocked());
            map.put(serverName, token);
            persistTokensLocked(map);
            OAuthMcpAuthProvider active = activeProviders.get(serverName);
            if (active != null) {
                active.updateToken(token);
            }
        } finally {
            tokenLock.unlock();
        }
    }

    private Map<String, McpOAuthToken> loadTokens() {
        Map<String, McpOAuthToken> cached = tokensCache;
        if (cached != null) {
            return cached;
        }
        tokenLock.lock();
        try {
            return loadTokensLocked();
        } finally {
            tokenLock.unlock();
        }
    }

    private Map<String, McpOAuthToken> loadTokensLocked() {
        if (tokensCache != null) {
            return tokensCache;
        }
        if (!Files.isRegularFile(tokensPath)) {
            tokensCache = Map.of();
            return tokensCache;
        }
        try {
            String raw = Files.readString(tokensPath, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                tokensCache = Map.of();
                return tokensCache;
            }
            Map<String, StoredToken> stored = MAPPER.readValue(
                    raw, new TypeReference<Map<String, StoredToken>>() {});
            Map<String, McpOAuthToken> out = new LinkedHashMap<>();
            if (stored != null) {
                for (Map.Entry<String, StoredToken> e : stored.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null && e.getValue().accessToken() != null) {
                        out.put(e.getKey(), e.getValue().toToken());
                    }
                }
            }
            tokensCache = Map.copyOf(out);
            return tokensCache;
        } catch (Exception e) {
            log.warn("Failed to read OAuth tokens from {}: {}", tokensPath, e.getMessage());
            tokensCache = Map.of();
            return tokensCache;
        }
    }

    private void persistTokensLocked(Map<String, McpOAuthToken> tokens) {
        Map<String, StoredToken> serialized = new LinkedHashMap<>();
        for (Map.Entry<String, McpOAuthToken> e : tokens.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                serialized.put(e.getKey(), StoredToken.from(e.getValue()));
            }
        }
        StudioSettingsStore.writeAtomicRestricted(tokensPath, serialized);
        tokensCache = Map.copyOf(tokens);
    }

    private void pruneExpiredPending() {
        Instant cutoff = Instant.now().minus(PENDING_TTL);
        Iterator<Map.Entry<String, PendingState>> it = pendingByState.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().createdAt().isBefore(cutoff)) {
                it.remove();
            }
        }
    }

    private static String probeWwwAuthenticate(URI mcpUri, Map<String, String> headers) {
        try {
            HttpClient probeClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest.Builder rb = HttpRequest.newBuilder(mcpUri)
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Accept", McpProtocol.ACCEPT_STREAMABLE_HTTP)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
                            StandardCharsets.UTF_8));
            if (headers != null) {
                headers.forEach((k, v) -> {
                    if (k != null && !k.isBlank() && v != null) {
                        rb.setHeader(k.trim(), v);
                    }
                });
            }
            HttpResponse<Void> resp = probeClient.send(rb.build(), HttpResponse.BodyHandlers.discarding());
            return resp.headers().firstValue("WWW-Authenticate").orElse(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }
}
