package dev.openhusky.examples.common;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.Objects;

/**
 * Lightweight classpath static asset handler serving the zero-build showcase frontend.
 */
public final class StaticResourceHandler implements HttpHandler {

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            ".html", "text/html; charset=utf-8",
            ".css", "text/css; charset=utf-8",
            ".js", "application/javascript; charset=utf-8",
            ".svg", "image/svg+xml",
            ".json", "application/json; charset=utf-8"
    );

    private final String resourcePrefix;

    public StaticResourceHandler(String resourcePrefix) {
        String normalized = Objects.requireNonNull(resourcePrefix, "resourcePrefix").replaceAll("^/+|/+$", "");
        this.resourcePrefix = normalized;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
            return;
        }
        String rawPath = exchange.getRequestURI().getPath();
        String target = (rawPath == null || "/".equals(rawPath) || rawPath.isBlank())
                ? "index.html"
                : rawPath.replaceFirst("^/+", "");

        if (target.contains("..") || target.contains("\\")) {
            HttpJsonSupport.sendError(exchange, 400, "Invalid path");
            return;
        }

        String resourcePath = resourcePrefix + "/" + target;
        byte[] bytes;
        try (InputStream is = StaticResourceHandler.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                HttpJsonSupport.sendError(exchange, 404, "Not Found: " + rawPath);
                return;
            }
            bytes = is.readAllBytes();
        }

        exchange.getResponseHeaders().set("Content-Type", contentTypeFor(target));
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if ("HEAD".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(200, -1);
        } else {
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
    }

    private static String contentTypeFor(String path) {
        int dot = path.lastIndexOf('.');
        if (dot >= 0) {
            String ext = path.substring(dot);
            String mapped = CONTENT_TYPES.get(ext);
            if (mapped != null) {
                return mapped;
            }
        }
        return "application/octet-stream";
    }
}
