package dev.openhusky.mcp.oauth;

import dev.openhusky.mcp.McpAuthProvider;
import dev.openhusky.mcp.McpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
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
    private static final Duration DEFAULT_TRANSIENT_FAILURE_COOLDOWN = Duration.ofSeconds(5);

    private final McpOAuthClient oauthClient;
    private final Consumer<McpOAuthToken> onTokenRefreshed;
    private final long transientFailureCooldownNanos;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile McpOAuthToken currentToken;
    private volatile long tokenGeneration = 0L;
    private volatile long refreshAttemptSeq = 0L;
    private long permanentFailedGeneration = -1L;
    private String permanentFailedAuthHeader;
    private long transientFailedGeneration = -1L;
    private String transientFailedAuthHeader;
    private long transientFailedUntilNanos = 0L;

    public OAuthMcpAuthProvider(
            McpOAuthToken initialToken,
            McpOAuthClient oauthClient,
            Consumer<McpOAuthToken> onTokenRefreshed
    ) {
        this(initialToken, oauthClient, onTokenRefreshed, DEFAULT_TRANSIENT_FAILURE_COOLDOWN);
    }

    public OAuthMcpAuthProvider(
            McpOAuthToken initialToken,
            McpOAuthClient oauthClient,
            Consumer<McpOAuthToken> onTokenRefreshed,
            Duration transientFailureCooldown
    ) {
        this.currentToken = initialToken;
        this.oauthClient = Objects.requireNonNull(oauthClient, "oauthClient");
        this.onTokenRefreshed = onTokenRefreshed;
        Duration effectiveCooldown = transientFailureCooldown != null
                ? transientFailureCooldown
                : DEFAULT_TRANSIENT_FAILURE_COOLDOWN;
        this.transientFailureCooldownNanos = effectiveCooldown.isNegative() ? 0L : effectiveCooldown.toNanos();
    }

    public McpOAuthToken currentToken() {
        return currentToken;
    }

    public void updateToken(McpOAuthToken token) {
        refreshLock.lock();
        try {
            this.currentToken = token;
            this.tokenGeneration++;
            clearFailureState();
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
                        this.tokenGeneration++;
                        clearFailureState();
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
    public boolean onUnauthorized(int statusCode, String wwwAuthenticateHeader, String failedAuthHeader) {
        if (statusCode != 401) {
            return false;
        }
        long observedGeneration = this.tokenGeneration;
        long observedAttemptSeq = this.refreshAttemptSeq;
        refreshLock.lock();
        try {
            McpOAuthToken token = this.currentToken;
            if (token == null) {
                return false;
            }
            String currentAuthHeader = token.authorizationHeaderValue();

            // Double-checked lock: another caller already refreshed or updated the token.
            if (failedAuthHeader != null && !Objects.equals(failedAuthHeader, currentAuthHeader)) {
                return true;
            }
            if (this.tokenGeneration != observedGeneration) {
                return true;
            }

            // Concurrent waiters from the same wave: another caller already attempted refresh and failed.
            if (this.refreshAttemptSeq != observedAttemptSeq) {
                return false;
            }

            // Permanent failure suppression (e.g. invalid_grant 400/401/403 or missing refresh token):
            // do not re-storm the token endpoint until updateToken() installs a fresh token generation.
            if (this.permanentFailedGeneration == this.tokenGeneration
                    && matchesFailedHeader(failedAuthHeader, currentAuthHeader, this.permanentFailedAuthHeader)) {
                return false;
            }

            // Transient failure cooldown (e.g. 5xx / 429 / network timeout): suppress trailing 401s
            // from the same wave while allowing recovery once the cooldown expires.
            if (this.transientFailedGeneration == this.tokenGeneration
                    && matchesFailedHeader(failedAuthHeader, currentAuthHeader, this.transientFailedAuthHeader)
                    && (this.transientFailedUntilNanos - System.nanoTime()) > 0L) {
                return false;
            }

            this.refreshAttemptSeq++;
            if (token.refreshToken() == null || token.tokenEndpoint() == null) {
                this.permanentFailedGeneration = this.tokenGeneration;
                this.permanentFailedAuthHeader = currentAuthHeader;
                return false;
            }
            try {
                McpOAuthToken refreshed = oauthClient.refreshToken(token);
                this.currentToken = refreshed;
                this.tokenGeneration++;
                clearFailureState();
                notifyRefreshed(refreshed);
                return true;
            } catch (Exception e) {
                if (isPermanentRefreshFailure(e)) {
                    this.permanentFailedGeneration = this.tokenGeneration;
                    this.permanentFailedAuthHeader = currentAuthHeader;
                } else {
                    this.transientFailedGeneration = this.tokenGeneration;
                    this.transientFailedAuthHeader = currentAuthHeader;
                    this.transientFailedUntilNanos = System.nanoTime() + transientFailureCooldownNanos;
                }
                log.warn("Reactive MCP OAuth 401 token refresh failed: {}", e.getMessage());
                return false;
            }
        } finally {
            refreshLock.unlock();
        }
    }

    private void clearFailureState() {
        this.permanentFailedGeneration = -1L;
        this.permanentFailedAuthHeader = null;
        this.transientFailedGeneration = -1L;
        this.transientFailedAuthHeader = null;
        this.transientFailedUntilNanos = 0L;
    }

    private static boolean matchesFailedHeader(
            String failedAuthHeader,
            String currentAuthHeader,
            String recordedFailedHeader
    ) {
        return failedAuthHeader == null
                || Objects.equals(failedAuthHeader, recordedFailedHeader)
                || Objects.equals(currentAuthHeader, recordedFailedHeader);
    }

    private static boolean isPermanentRefreshFailure(Exception e) {
        if (e instanceof McpException me && me.httpStatus() != null) {
            int status = me.httpStatus();
            return status == 400 || status == 401 || status == 403;
        }
        return false;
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
