package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.ai.transport.ProviderConfig;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stateless HTTP, JSON, query-string, and string helpers shared by Harness REST handlers.
 */
final class HarnessHttp {

    static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    static final String READONLY_ERROR = "Configuration is locked in read-only demo mode";
    static final int MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;

    private HarnessHttp() {
    }

    static JsonNode readOptionalJsonBody(HttpExchange exchange) throws IOException {
        return readOptionalJsonBody(exchange, MAX_REQUEST_BODY_BYTES);
    }

    static JsonNode readOptionalJsonBody(HttpExchange exchange, int maxBytes) throws IOException {
        String raw = readRequestBodyUtf8(exchange, maxBytes);
        if (raw == null) {
            return null;
        }
        if (raw.isBlank()) {
            return MAPPER.createObjectNode();
        }
        return parseJsonObject(exchange, raw);
    }

    static JsonNode readRequiredJsonBody(HttpExchange exchange) throws IOException {
        return readRequiredJsonBody(exchange, MAX_REQUEST_BODY_BYTES);
    }

    static JsonNode readRequiredJsonBody(HttpExchange exchange, int maxBytes) throws IOException {
        String raw = readRequestBodyUtf8(exchange, maxBytes);
        if (raw == null) {
            return null;
        }
        if (raw.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Request body must not be empty"));
            return null;
        }
        return parseJsonObject(exchange, raw);
    }

    private static String readRequestBodyUtf8(HttpExchange exchange, int maxBytes) throws IOException {
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            try {
                long declaredLength = Long.parseLong(contentLengthHeader.trim());
                if (declaredLength > maxBytes) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    sendJson(exchange, 413, Map.of(
                            "error", "Request body exceeds maximum size of " + maxBytes + " bytes"));
                    return null;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to bounded stream read.
            }
        }
        int readLimit = maxBytes == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxBytes + 1;
        byte[] bytes = exchange.getRequestBody().readNBytes(readLimit);
        if (bytes.length > maxBytes) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 413, Map.of(
                    "error", "Request body exceeds maximum size of " + maxBytes + " bytes"));
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static JsonNode parseJsonObject(HttpExchange exchange, String raw) throws IOException {
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node == null || !node.isObject()) {
                sendJson(exchange, 400, Map.of("error", "Request body must be a JSON object"));
                return null;
            }
            return node;
        } catch (IOException e) {
            sendJson(exchange, 400, Map.of("error", "Invalid JSON body: " + e.getMessage()));
            return null;
        }
    }

    static void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
        applyCors(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = MAPPER.writeValueAsBytes(payload);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }

    static void sendHtml(HttpExchange exchange, int status, String html) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }

    static void sendMethodNotAllowed(HttpExchange exchange, String allowHeader) throws IOException {
        exchange.getResponseHeaders().set("Allow", allowHeader);
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + exchange.getRequestMethod()));
    }

    static void applyCors(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization, Accept");
    }

    static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? urlDecode(pair.substring(0, eq)) : urlDecode(pair);
            String val = eq >= 0 ? urlDecode(pair.substring(eq + 1)) : "";
            params.put(key, val);
        }
        return params;
    }

    static String urlDecode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    static Map<String, String> readStringMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> f = fields.next();
            String k = nonBlank(f.getKey());
            if (k != null && f.getValue() != null && !f.getValue().isNull()) {
                map.put(k, f.getValue().asText());
            }
        }
        return map;
    }

    static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual()) {
                list.add(item.asText());
            }
        }
        return list;
    }

    static int parseIntOrDefault(String raw, int defaultVal) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer parameter: " + raw);
        }
    }

    static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    static String trimTrailingSlashes(String s) {
        if (s == null) {
            return "";
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    static String slugify(String raw) {
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
        s = s.replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "custom-provider" : s;
    }

    static String capitalize(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
