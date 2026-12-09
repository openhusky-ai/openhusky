package dev.openhusky.devui;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * Transport-agnostic static asset loader serving {@code META-INF/openhusky/devui/*}
 * (or an optional local {@code staticDirOverride} jailed via {@link Path#toRealPath}).
 */
public final class DevUiStaticAssets {

    public static final String CLASSPATH_PREFIX = "META-INF/openhusky/devui/";

    public record StaticAsset(String path, String contentType, byte[] bytes, boolean cacheable) {}

    private final Path staticDirOverride;

    public DevUiStaticAssets() {
        this(null);
    }

    public DevUiStaticAssets(Path staticDirOverride) {
        this.staticDirOverride = staticDirOverride;
    }

    /**
     * Validates a relative asset path against traversal/control characters and resolves the asset.
     *
     * @throws IllegalArgumentException if the path attempts directory traversal or contains invalid characters
     */
    public Optional<StaticAsset> load(String requestedPath) throws IOException {
        String rel = normalizeAndValidate(requestedPath);
        Optional<StaticAsset> found = loadExact(rel);
        if (found.isEmpty() && !rel.contains(".")) {
            found = loadExact("index.html");
        }
        return found;
    }

    static String normalizeAndValidate(String requestedPath) {
        if (requestedPath == null || requestedPath.isEmpty() || "/".equals(requestedPath)) {
            return "index.html";
        }
        if (requestedPath.indexOf('\0') >= 0
                || requestedPath.indexOf('\\') >= 0
                || requestedPath.contains("..")
                || requestedPath.toLowerCase(Locale.ROOT).contains("%2e%2e")
                || requestedPath.toLowerCase(Locale.ROOT).contains("%2f")
                || requestedPath.toLowerCase(Locale.ROOT).contains("%5c")) {
            throw new IllegalArgumentException("Invalid static asset path");
        }
        String rel = requestedPath.startsWith("/") ? requestedPath.substring(1) : requestedPath;
        if (rel.isEmpty()) {
            return "index.html";
        }
        for (String seg : rel.split("/")) {
            if ("..".equals(seg) || ".".equals(seg)) {
                throw new IllegalArgumentException("Invalid static asset path");
            }
        }
        return rel;
    }

    private Optional<StaticAsset> loadExact(String relPath) throws IOException {
        if (staticDirOverride != null && Files.isDirectory(staticDirOverride)) {
            Path realRoot = staticDirOverride.toRealPath();
            Path candidate = realRoot.resolve(relPath).normalize();
            if (!candidate.startsWith(realRoot)) {
                throw new IllegalArgumentException("Invalid static asset path");
            }
            if (Files.exists(candidate)) {
                Path realCandidate = candidate.toRealPath();
                if (!realCandidate.startsWith(realRoot)) {
                    throw new IllegalArgumentException("Invalid static asset path");
                }
                if (Files.isRegularFile(realCandidate)) {
                    return Optional.of(new StaticAsset(
                            relPath,
                            contentTypeFor(relPath),
                            Files.readAllBytes(realCandidate),
                            !"index.html".equals(relPath)
                    ));
                }
            }
        }

        String cpPath = CLASSPATH_PREFIX + relPath;
        try (InputStream is = DevUiStaticAssets.class.getClassLoader().getResourceAsStream(cpPath)) {
            if (is != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                is.transferTo(baos);
                return Optional.of(new StaticAsset(
                        relPath,
                        contentTypeFor(relPath),
                        baos.toByteArray(),
                        !"index.html".equals(relPath)
                ));
            }
        }
        return Optional.empty();
    }

    static String contentTypeFor(String path) {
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
        if (lower.endsWith(".json")) {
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
        return "application/octet-stream";
    }
}
