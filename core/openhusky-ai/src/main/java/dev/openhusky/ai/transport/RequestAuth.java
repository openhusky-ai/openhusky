package dev.openhusky.ai.transport;

import dev.openhusky.ai.error.AuthException;

import java.net.URI;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Dynamic per-request HTTP authentication and request-signing hook for wire-level {@code LlmProvider}s.
 *
 * <p>Invoked once per HTTP attempt (including retries) after the JSON request payload has been serialized
 * and immediately before the {@link java.net.http.HttpRequest} is built. Implementations MUST be
 * thread-safe and virtual-thread friendly (never hold {@code synchronized} locks across token-refresh I/O).</p>
 */
@FunctionalInterface
public interface RequestAuth {

    /**
     * Immutable per-attempt signing context.
     *
     * <p>{@code body} is the exact UTF-8 JSON payload bytes about to be transmitted. To avoid multi-MB
     * allocations on multimodal requests, {@code body} is not defensively copied; implementations MUST
     * treat it as strictly read-only.</p>
     */
    record RequestContext(
            String providerId,
            String method,
            URI uri,
            byte[] body
    ) {
        private static final byte[] EMPTY_BODY = new byte[0];

        public RequestContext {
            providerId = Objects.requireNonNull(providerId, "providerId");
            method = Objects.requireNonNull(method, "method");
            uri = Objects.requireNonNull(uri, "uri");
            body = body == null ? EMPTY_BODY : body;
        }

        @Override
        public String toString() {
            return "RequestContext[providerId=" + providerId
                    + ", method=" + method
                    + ", uri=" + uri
                    + ", bodyBytes=" + body.length + "]";
        }
    }

    /**
     * Computes dynamic HTTP headers (e.g. {@code Authorization}, {@code api-key}, HMAC signatures)
     * for the given outbound request attempt. Returning {@code null} or an empty map adds no headers.
     */
    Map<String, String> headers(RequestContext context);

    /**
     * Produces {@code Authorization: Bearer <token>} from a dynamic token supplier (e.g. Azure Entra ID,
     * GCP ADC, OAuth2 client-credentials cache). Strips an accidental leading {@code "Bearer "} prefix
     * and fails closed with {@link AuthException} if the supplied token is null or blank.
     */
    static RequestAuth bearer(Supplier<String> tokenSupplier) {
        Objects.requireNonNull(tokenSupplier, "tokenSupplier");
        return ctx -> {
            String raw = tokenSupplier.get();
            String token = normalizeBearerToken(raw);
            if (token == null) {
                throw new AuthException(
                        "RequestAuth bearer token supplier returned null or blank token",
                        ctx.providerId(), 401, null, null);
            }
            return Map.of("Authorization", "Bearer " + token);
        };
    }

    /**
     * Produces a single dynamic header {@code <headerName>: <value>}. Fails closed with
     * {@link AuthException} if the supplied value is null or blank.
     */
    static RequestAuth header(String headerName, Supplier<String> valueSupplier) {
        Objects.requireNonNull(headerName, "headerName");
        String trimmedName = headerName.trim();
        if (trimmedName.isEmpty()) {
            throw new IllegalArgumentException("headerName must not be blank");
        }
        Objects.requireNonNull(valueSupplier, "valueSupplier");
        return ctx -> {
            String value = valueSupplier.get();
            if (value == null || value.isBlank()) {
                throw new AuthException(
                        "RequestAuth header supplier for '" + trimmedName + "' returned null or blank value",
                        ctx.providerId(), 401, null, null);
            }
            return Map.of(trimmedName, value.trim());
        };
    }

    /**
     * Produces a dynamic header map per request (e.g. multi-header STS or corporate gateway auth).
     */
    static RequestAuth dynamicHeaders(Supplier<Map<String, String>> headersSupplier) {
        Objects.requireNonNull(headersSupplier, "headersSupplier");
        return ctx -> {
            Map<String, String> headers = headersSupplier.get();
            return (headers == null || headers.isEmpty()) ? Map.of() : headers;
        };
    }

    /**
     * Explicit no-op auth that suppresses static {@code apiKey} headers (useful for mTLS or
     * IAM-authenticated sidecar proxies).
     */
    static RequestAuth none() {
        return ignored -> Map.of();
    }

    private static String normalizeBearerToken(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.equalsIgnoreCase("Bearer")) {
            return null;
        }
        if (trimmed.length() >= 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            trimmed = trimmed.substring(7).trim();
        }
        return trimmed.isEmpty() ? null : trimmed;
    }
}
