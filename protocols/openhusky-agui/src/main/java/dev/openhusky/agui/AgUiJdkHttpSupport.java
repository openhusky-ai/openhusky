package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Package-private JDK {@link HttpExchange} transport utilities for {@link AgUiJdkHttpHandler}:
 * bounded UTF-8 body reading (with HTTP 413 enforcement), JSON I/O, CORS headers, and URL routing helpers.
 */
final class AgUiJdkHttpSupport {

    private final String corsAllowOrigin;
    private final String corsAllowHeaders;
    private final int maxRequestBodyBytes;

    AgUiJdkHttpSupport(String corsAllowOrigin, String corsAllowHeaders, int maxRequestBodyBytes) {
        this.corsAllowOrigin = corsAllowOrigin;
        this.corsAllowHeaders = corsAllowHeaders;
        this.maxRequestBodyBytes = maxRequestBodyBytes;
    }

    void applyCorsHeaders(Headers headers) {
        if (corsAllowOrigin != null && !corsAllowOrigin.isBlank()) {
            headers.set("Access-Control-Allow-Origin", corsAllowOrigin);
        }
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", corsAllowHeaders);
    }

    void sendMethodNotAllowed(HttpExchange exchange, String method, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        exchange.getResponseHeaders().set("Connection", "close");
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + method));
    }

    void sendError(HttpExchange exchange, AgUiHttpProtocol.HttpError error) throws IOException {
        if (error.headers() != null && !error.headers().isEmpty()) {
            Headers responseHeaders = exchange.getResponseHeaders();
            for (Map.Entry<String, String> entry : error.headers().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    responseHeaders.set(entry.getKey(), entry.getValue());
                }
            }
            if (error.headers().containsKey("Retry-After")) {
                responseHeaders.set("Access-Control-Expose-Headers", "Retry-After");
            }
        }
        sendJson(exchange, error.statusCode(), Map.of("error", error.message()));
    }

    void sendJson(HttpExchange exchange, int status, Map<String, Object> payload) throws IOException {
        sendJsonObject(exchange, status, new LinkedHashMap<>(payload));
    }

    void sendJsonObject(HttpExchange exchange, int status, Object payload) throws IOException {
        applyCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = AgUiSseCodec.objectMapper().writeValueAsBytes(payload);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    String readRequestBodyUtf8(HttpExchange exchange) throws IOException {
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            try {
                long declaredLength = Long.parseLong(contentLengthHeader.trim());
                if (declaredLength > maxRequestBodyBytes) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    sendJson(exchange, 413, Map.of(
                            "error", "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes"));
                    return null;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to bounded stream read.
            }
        }
        int readLimit = maxRequestBodyBytes == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxRequestBodyBytes + 1;
        byte[] bytes = exchange.getRequestBody().readNBytes(readLimit);
        if (bytes.length > maxRequestBodyBytes) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 413, Map.of(
                    "error", "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes"));
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    JsonNode parseJsonObject(HttpExchange exchange) throws IOException {
        String body = readRequestBodyUtf8(exchange);
        if (body == null) {
            return null;
        }
        try {
            return AgUiHttpProtocol.parseJsonObject(body);
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", AgUiHttpProtocol.messageOrDefault(ex, "Bad Request")));
            return null;
        }
    }

    static String relativePath(HttpExchange exchange) {
        String contextPath = exchange.getHttpContext().getPath();
        String fullPath = exchange.getRequestURI().getPath();
        if (fullPath == null) {
            return "";
        }
        if (contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
            return fullPath;
        }
        String normalizedContext = contextPath.endsWith("/")
                ? contextPath.substring(0, contextPath.length() - 1)
                : contextPath;
        if (fullPath.startsWith(normalizedContext)) {
            return fullPath.substring(normalizedContext.length());
        }
        return fullPath;
    }

    static boolean isKnownPostRoute(String relPath) {
        return switch (relPath) {
            case "", "/", "/run", "/steer", "/follow-up", "/abort", "/approve", "/turns" -> true;
            default -> false;
        };
    }

    static String matchSingleSegmentPrefix(String relPath, String prefix) {
        if (relPath == null || !relPath.startsWith(prefix)) {
            return null;
        }
        String segment = relPath.substring(prefix.length());
        if (segment.isBlank() || segment.indexOf('/') >= 0) {
            return null;
        }
        return URLDecoder.decode(segment, StandardCharsets.UTF_8);
    }

    static String matchSegmentRoute(String relPath, String prefix, String suffix) {
        if (relPath == null || !relPath.startsWith(prefix) || !relPath.endsWith(suffix)) {
            return null;
        }
        int start = prefix.length();
        int end = relPath.length() - suffix.length();
        if (end <= start) {
            return null;
        }
        String segment = relPath.substring(start, end);
        if (segment.indexOf('/') >= 0 || segment.isBlank()) {
            return null;
        }
        return URLDecoder.decode(segment, StandardCharsets.UTF_8);
    }

    static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> params = new LinkedHashMap<>();
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String val = eq >= 0 ? pair.substring(eq + 1) : "";
            params.put(
                    URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(val, StandardCharsets.UTF_8));
        }
        return params;
    }
}
