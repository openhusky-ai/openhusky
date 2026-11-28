package io.github.huskyruntime.mcp.oauth;

import io.github.huskyruntime.mcp.McpAuthProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Thread-safe, virtual-thread-friendly {@link McpAuthProvider} backed by an {@link McpOAuthToken}.
 * Uses {@link ReentrantLock} (never {@code synchronized} across network I/O) to serialize proactive
 * expiry refreshes and reactive HTTP 401 token refreshes.
 */
public final class OAuthMcpAuthProvider implements McpAuthProvider {

    private static final Logger log = LoggerFactory.getLogger(OAuthMcpAuthProvider.class);

    private final McpOAuthClient oauthClient;
    private final Consumer<McpOAuthToken> onTokenRefreshed;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile McpOAuthToken currentToken;

    public OAuthMcpAuthProvider(
            McpOAuthToken initialToken,
            McpOAuthClient oauthClient,
            Consumer<McpOAuthToken> onTokenRefreshed
    ) {
        this.currentToken = initialToken;
        this.oauthClient = Objects.requireNonNull(oauthClient, "oauthClient");
        this.onTokenRefreshed = onTokenRefreshed;
    }

    public McpOAuthToken currentToken() {
        return currentToken;
    }

    public void updateToken(McpOAuthToken token) {
        refreshLock.lock();
        try {
            this.currentToken = token;
        } finally {
            refreshLock.unlock();
        }
    }

    @Override
    public Map<String, String> authorizationHeaders() {
        McpOAuthToken token = this.currentToken;
        if (token == null) {
            return Map.of();
        }
        if (token.isExpired(Instant.now()) && token.refreshToken() != null) {
            refreshLock.lock();
            try {
                McpOAuthToken latest = this.currentToken;
                if (latest != null && latest.isExpired(Instant.now()) && latest.refreshToken() != null) {
                    try {
                        McpOAuthToken refreshed = oauthClient.refreshToken(latest);
                        this.currentToken = refreshed;
                        notifyRefreshed(refreshed);
                        token = refreshed;
                    } catch (Exception e) {
                        log.warn("Proactive MCP OAuth token refresh failed: {}", e.getMessage());
                        token = latest;
                    }
                } else if (latest != null) {
                    token = latest;
                }
            } finally {
                refreshLock.unlock();
            }
        }
        return token == null ? Map.of() : Map.of("Authorization", token.authorizationHeaderValue());
    }

    @Override
    public boolean onUnauthorized(int statusCode, String wwwAuthenticateHeader) {
        if (statusCode != 401) {
            return false;
        }
        refreshLock.lock();
        try {
            McpOAuthToken token = this.currentToken;
            if (token == null || token.refreshToken() == null || token.tokenEndpoint() == null) {
                return false;
            }
            try {
                McpOAuthToken refreshed = oauthClient.refreshToken(token);
                this.currentToken = refreshed;
                notifyRefreshed(refreshed);
                return true;
            } catch (Exception e) {
                log.warn("Reactive MCP OAuth 401 token refresh failed: {}", e.getMessage());
                return false;
            }
        } finally {
            refreshLock.unlock();
        }
    }

    private void notifyRefreshed(McpOAuthToken token) {
        if (onTokenRefreshed != null && token != null) {
            try {
                onTokenRefreshed.accept(token);
            } catch (Exception e) {
                log.warn("Failed to persist refreshed MCP OAuth token: {}", e.getMessage());
            }
        }
    }
}
