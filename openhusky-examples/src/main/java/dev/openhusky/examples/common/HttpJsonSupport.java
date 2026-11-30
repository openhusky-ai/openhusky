package dev.openhusky.examples.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.ai.transport.ProviderConfig;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared JSON serialization, request-body parsing, and CORS utilities for JDK {@code HttpServer} handlers.
 */
public final class HttpJsonSupport {

    public static final String CORS_ALLOW_HEADERS =
            "Content-Type, Authorization, Accept, X-OpenHusky-Provider, X-OpenHusky-Base-Url, "
                    + "X-OpenHusky-Model, X-OpenHusky-Api-Key, X-OpenHusky-Lang";

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private HttpJsonSupport() {}

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static boolean handlePreflight(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            applyCors(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return true;
        }
        return false;
    }

    public static void applyCors(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", CORS_ALLOW_HEADERS);
    }

    public static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    public static JsonNode readJsonObject(HttpExchange exchange) throws IOException {
        String body = readBody(exchange);
        if (body.isBlank()) {
            return MAPPER.createObjectNode();
        }
        JsonNode node = MAPPER.readTree(body);
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }
        return node;
    }

    public static <T> T readJson(HttpExchange exchange, Class<T> type) throws IOException {
        String body = readBody(exchange);
        if (body.isBlank()) {
            throw new IllegalArgumentException("Request body must not be empty");
        }
        return MAPPER.readValue(body, type);
    }

    public static void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
        applyCors(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = MAPPER.writeValueAsBytes(payload);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    public static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        exchange.getResponseHeaders().set("Connection", "close");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", (message == null || message.isBlank()) ? "Request failed" : message);
        body.put("status", status);
        sendJson(exchange, status, body);
    }

    public static String relativePath(HttpExchange exchange) {
        String contextPath = exchange.getHttpContext().getPath();
        String fullPath = exchange.getRequestURI().getPath();
        if (fullPath == null) {
            return "";
        }
        if (contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
            return fullPath;
        }
        String normalized = contextPath.endsWith("/")
                ? contextPath.substring(0, contextPath.length() - 1)
                : contextPath;
        return fullPath.startsWith(normalized) ? fullPath.substring(normalized.length()) : fullPath;
    }

    public static String queryParam(HttpExchange exchange, String name) {
        String rawQuery = exchange.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isBlank() || name == null) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                return eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }
}
