package dev.openhusky.harness;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Serves static React SPA assets from {@code --web-dir} or {@code classpath:/static/} with SPA fallback.
 */
final class HarnessStaticHandler implements HttpHandler {

    private final Path webDir;

    HarnessStaticHandler(Path webDir) {
        this.webDir = webDir;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            HarnessHttp.sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        String reqPath = exchange.getRequestURI().getPath();
        if (reqPath == null || reqPath.isEmpty() || "/".equals(reqPath)) {
            reqPath = "/index.html";
        }

        if (reqPath.contains("..") || reqPath.indexOf('\\') >= 0 || reqPath.indexOf('\0') >= 0) {
            HarnessHttp.sendJson(exchange, 400, Map.of("error", "Invalid path"));
            return;
        }

        String rel = reqPath.startsWith("/") ? reqPath.substring(1) : reqPath;
        Optional<StaticAsset> asset = loadStaticAsset(rel);
        if (asset.isEmpty() && !rel.contains(".")) {
            asset = loadStaticAsset("index.html");
        }
        if (asset.isEmpty()) {
            byte[] fallback = ("OpenHusky Harness UI bundle not found. Run `pnpm run build` in `openhusky-harness/web/`.\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(404, fallback.length);
            if ("GET".equals(method)) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(fallback);
                }
            }
            exchange.close();
            return;
        }

        StaticAsset found = asset.get();
        exchange.getResponseHeaders().set("Content-Type", found.contentType());
        exchange.getResponseHeaders().set("Cache-Control",
                "index.html".equals(found.path()) ? "no-cache" : "public, max-age=3600");
        if ("HEAD".equals(method)) {
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(found.bytes().length));
            exchange.sendResponseHeaders(200, -1);
        } else {
            exchange.sendResponseHeaders(200, found.bytes().length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(found.bytes());
            }
        }
        exchange.close();
    }

    private record StaticAsset(String path, String contentType, byte[] bytes) {}

    private Optional<StaticAsset> loadStaticAsset(String relPath) throws IOException {
        if (webDir != null && Files.isDirectory(webDir)) {
            Path realRoot = webDir.toRealPath();
            Path candidate = realRoot.resolve(relPath).normalize();
            if (candidate.startsWith(realRoot) && Files.exists(candidate)) {
                Path realCandidate = candidate.toRealPath();
                if (realCandidate.startsWith(realRoot) && Files.isRegularFile(realCandidate)) {
                    return Optional.of(new StaticAsset(
                            relPath, contentTypeFor(relPath), Files.readAllBytes(realCandidate)));
                }
            }
        }
        String cpPath = "static/" + relPath;
        try (InputStream is = HarnessStaticHandler.class.getClassLoader().getResourceAsStream(cpPath)) {
            if (is != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                is.transferTo(baos);
                return Optional.of(new StaticAsset(relPath, contentTypeFor(relPath), baos.toByteArray()));
            }
        }
        return Optional.empty();
    }

    private static String contentTypeFor(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".json") || lower.endsWith(".map")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (lower.endsWith(".woff2")) {
            return "font/woff2";
        }
        return "application/octet-stream";
    }
}
