package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.sandbox.AgentSandbox;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;

import java.io.InputStream;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Package-private collaborator for workspace-confined remote file I/O, directory traversal, and
 * canonical root confinement checks against the InstaBox Files API.
 */
final class InstaBoxFileClient {

    private static final String HEADER_FILE_PATH = "X-Instabox-File-Path";

    private final InstaBoxWireClient wireClient;
    private final InstaBoxMachineLifecycle lifecycle;
    private final String encodedMachineId;
    private final String workspaceRoot;
    private final UnaryOperator<InputStream> streamTracker;
    private volatile String canonicalWorkspaceRoot;

    InstaBoxFileClient(
            InstaBoxWireClient wireClient,
            InstaBoxMachineLifecycle lifecycle,
            String encodedMachineId,
            String workspaceRoot,
            UnaryOperator<InputStream> streamTracker
    ) {
        this.wireClient = Objects.requireNonNull(wireClient, "wireClient");
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.encodedMachineId = Objects.requireNonNull(encodedMachineId, "encodedMachineId");
        this.workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot");
        this.streamTracker = Objects.requireNonNull(streamTracker, "streamTracker");
    }

    byte[] readBytes(String relativePath, int maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be > 0");
        }
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        String queryPath = "/v1/machines/" + encodedMachineId + "/files/content?path="
                + InstaBoxWireClient.urlEncodeQuery(absPath);
        long rangeEnd = (long) maxBytes - 1L;
        String rangeHeader = "bytes=0-" + rangeEnd;

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = wireClient.newRequest(queryPath, wireClient.requestTimeout())
                    .header("Range", rangeHeader)
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = wireClient.sendBytes(req);
            int status = resp.statusCode();
            if (status == 200 || status == 206) {
                verifyResponseFilePathHeader(resp);
                byte[] body = resp.body();
                if (body == null) {
                    return new byte[0];
                }
                return body.length > maxBytes ? Arrays.copyOf(body, maxBytes) : body;
            }
            if (status == 416) {
                // RFC 9110: empty 0-byte file with Range: bytes=0-N responds 416 with Content-Range: bytes */0.
                String contentRange = resp.headers().firstValue("Content-Range").orElse("");
                if (contentRange.trim().endsWith("/0")) {
                    verifyResponseFilePathHeader(resp);
                    return new byte[0];
                }
                throw new SandboxException("Range not satisfiable while reading '" + norm + "'");
            }
            String errBody = resp.body() != null ? new String(resp.body(), StandardCharsets.UTF_8) : "";
            if (status == 404) {
                throw new SandboxException("File not found: " + norm);
            }
            if (status == 409) {
                InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(errBody);
                if ("not_a_file".equalsIgnoreCase(err.code())) {
                    throw new SandboxException("Not a regular file: " + norm);
                }
                if (attempt == 0 && lifecycle.shouldAutoWakeError(err)) {
                    lifecycle.ensureRunning(null);
                    continue;
                }
            }
            throw InstaBoxWireClient.apiException("read file '" + norm + "'", status, errBody);
        }
        throw new SandboxException("Failed to read file '" + norm + "' after auto-wake retry");
    }

    InputStream openReadStream(String relativePath) {
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        String queryPath = "/v1/machines/" + encodedMachineId + "/files/content?path="
                + InstaBoxWireClient.urlEncodeQuery(absPath);

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = wireClient.newRequest(queryPath, wireClient.requestTimeout())
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = wireClient.sendStream(req);
            int status = resp.statusCode();
            if (status == 200) {
                try {
                    verifyResponseFilePathHeader(resp);
                } catch (RuntimeException e) {
                    InstaBoxWireClient.closeQuietly(resp.body());
                    throw e;
                }
                return streamTracker.apply(resp.body());
            }
            String errBody = InstaBoxWireClient.readAndCloseStream(resp.body());
            if (status == 404) {
                throw new SandboxException("File not found: " + norm);
            }
            if (status == 409) {
                InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(errBody);
                if ("not_a_file".equalsIgnoreCase(err.code())) {
                    throw new SandboxException("Not a regular file: " + norm);
                }
                if (attempt == 0 && lifecycle.shouldAutoWakeError(err)) {
                    lifecycle.ensureRunning(null);
                    continue;
                }
            }
            throw InstaBoxWireClient.apiException("stream file '" + norm + "'", status, errBody);
        }
        throw new SandboxException("Failed to open stream for '" + norm + "' after auto-wake retry");
    }

    void writeBytes(String relativePath, byte[] content) {
        Objects.requireNonNull(content, "content");
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        String queryPath = "/v1/machines/" + encodedMachineId + "/files?path="
                + InstaBoxWireClient.urlEncodeQuery(absPath) + "&parents=true";

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = wireClient.newRequest(queryPath, wireClient.requestTimeout())
                    .header("Content-Type", "application/octet-stream")
                    .header("Accept", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(content))
                    .build();
            HttpResponse<String> resp = wireClient.sendString(req);
            int status = resp.statusCode();
            if (status == 200 || status == 201) {
                if (resp.body() != null && !resp.body().isBlank()) {
                    try {
                        JsonNode root = InstaBoxWireClient.mapper().readTree(resp.body());
                        String writtenPath = InstaBoxWireClient.textOrNull(root, "path");
                        verifyResolvedPathWithinWorkspace(writtenPath);
                    } catch (SandboxException e) {
                        throw e;
                    } catch (Exception ignored) {
                        // Best-effort response inspection.
                    }
                }
                return;
            }
            if (attempt == 0 && lifecycle.shouldAutoWake(status, resp.body())) {
                lifecycle.ensureRunning(null);
                continue;
            }
            throw InstaBoxWireClient.apiException("write file '" + norm + "'", status, resp.body());
        }
        throw new SandboxException("Failed to write file '" + norm + "' after auto-wake retry");
    }

    boolean exists(String relativePath) {
        String norm = SandboxPaths.normalizeDirPath(relativePath);
        String absPath = SandboxPaths.resolveRemoteDirPath(workspaceRoot, norm);
        JsonNode filesNode = fetchFilesMetadataOrNull(absPath, norm);
        return filesNode != null;
    }

    List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be > 0");
        }
        String norm = SandboxPaths.normalizeDirPath(relativeDir);
        String startAbs = SandboxPaths.resolveRemoteDirPath(workspaceRoot, norm);
        JsonNode rootMeta = fetchFilesMetadataOrNull(startAbs, norm);
        if (rootMeta == null || !"dir".equalsIgnoreCase(rootMeta.path("type").asText(""))) {
            return List.of();
        }

        List<FileEntry> collected = new ArrayList<>();
        ArrayDeque<DirNode> queue = new ArrayDeque<>();
        Set<String> visitedDirs = new HashSet<>();
        visitedDirs.add(norm);
        queue.addLast(new DirNode(norm, rootMeta));

        while (!queue.isEmpty() && collected.size() < maxEntries) {
            DirNode current = queue.pollFirst();
            JsonNode dirNode = current.metadata();
            if (dirNode == null) {
                String dirAbs = SandboxPaths.resolveRemoteDirPath(workspaceRoot, current.relativeDir());
                dirNode = fetchFilesMetadataOrNull(dirAbs, current.relativeDir());
                if (dirNode == null || !"dir".equalsIgnoreCase(dirNode.path("type").asText(""))) {
                    continue;
                }
            }

            JsonNode entriesNode = dirNode.get("entries");
            if (entriesNode == null || !entriesNode.isArray()) {
                continue;
            }
            for (JsonNode entry : entriesNode) {
                if (collected.size() >= maxEntries) {
                    break;
                }
                String name = entry.path("name").asText("");
                if (name.isBlank() || ".".equals(name) || "..".equals(name)
                        || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
                    continue;
                }
                String type = entry.path("type").asText("");
                boolean isDir = "dir".equalsIgnoreCase(type);
                if (recursive && isDir && AgentSandbox.DEFAULT_IGNORED_DIRS.contains(name)) {
                    continue;
                }

                String childRel = SandboxPaths.join(current.relativeDir(), name);
                long size = isDir ? 0L : Math.max(0L, entry.path("size").asLong(0L));
                Instant mtime = InstaBoxWireClient.parseInstantOrNull(
                        InstaBoxWireClient.textOrNull(entry, "modTime"));
                collected.add(new FileEntry(childRel, size, isDir, mtime != null ? mtime : Instant.EPOCH));

                if (recursive && isDir && visitedDirs.add(childRel)) {
                    queue.addLast(new DirNode(childRel, null));
                }
            }
        }

        collected.sort(Comparator.comparing(FileEntry::relativePath));
        if (collected.size() > maxEntries) {
            return List.copyOf(collected.subList(0, maxEntries));
        }
        return collected;
    }

    private JsonNode fetchFilesMetadataOrNull(String absPath, String displayRel) {
        String queryPath = "/v1/machines/" + encodedMachineId + "/files?path="
                + InstaBoxWireClient.urlEncodeQuery(absPath);
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = wireClient.newRequest(queryPath, wireClient.requestTimeout())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = wireClient.sendString(req);
            int status = resp.statusCode();
            if (status == 200) {
                JsonNode root = InstaBoxWireClient.parseJson(resp.body(), "files response");
                verifyResolvedPathWithinWorkspace(InstaBoxWireClient.textOrNull(root, "path"));
                return root;
            }
            if (status == 404) {
                return null;
            }
            if (attempt == 0 && lifecycle.shouldAutoWake(status, resp.body())) {
                lifecycle.ensureRunning(null);
                continue;
            }
            throw InstaBoxWireClient.apiException("inspect path '" + displayRel + "'", status, resp.body());
        }
        throw new SandboxException("Failed to inspect path '" + displayRel + "' after auto-wake retry");
    }

    private void verifyResponseFilePathHeader(HttpResponse<?> response) {
        String encodedHeader = response.headers().firstValue(HEADER_FILE_PATH).orElse(null);
        if (encodedHeader == null || encodedHeader.isBlank()) {
            return;
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(encodedHeader, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            decoded = encodedHeader;
        }
        verifyResolvedPathWithinWorkspace(decoded);
    }

    private void verifyResolvedPathWithinWorkspace(String resolvedPath) {
        if (resolvedPath == null || resolvedPath.isBlank()) {
            return;
        }
        String effectiveRoot = canonicalWorkspaceRoot != null ? canonicalWorkspaceRoot : workspaceRoot;
        if (SandboxPaths.isConfinedPosixPath(effectiveRoot, resolvedPath)) {
            return;
        }
        if (canonicalWorkspaceRoot == null) {
            String probed = probeCanonicalWorkspaceRoot();
            if (probed != null) {
                canonicalWorkspaceRoot = probed;
                if (SandboxPaths.isConfinedPosixPath(probed, resolvedPath)) {
                    return;
                }
            }
        }
        throw new SandboxException("Resolved remote path escapes workspace root: " + resolvedPath);
    }

    private String probeCanonicalWorkspaceRoot() {
        try {
            String queryPath = "/v1/machines/" + encodedMachineId + "/files?path="
                    + InstaBoxWireClient.urlEncodeQuery(workspaceRoot);
            HttpRequest req = wireClient.newRequest(queryPath, wireClient.requestTimeout())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = wireClient.sendString(req);
            if (resp.statusCode() == 200) {
                JsonNode root = InstaBoxWireClient.mapper().readTree(resp.body());
                String resolved = InstaBoxWireClient.textOrNull(root, "path");
                if (resolved != null) {
                    return SandboxPaths.normalizePosixRoot(resolved);
                }
            }
        } catch (Exception ignored) {
            // Fall back to declared workspaceRoot.
        }
        return null;
    }

    private record DirNode(String relativeDir, JsonNode metadata) {}
}
