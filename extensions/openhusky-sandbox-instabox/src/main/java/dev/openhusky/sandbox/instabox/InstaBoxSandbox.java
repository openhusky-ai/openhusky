package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.sandbox.AgentSandbox;
import dev.openhusky.sandbox.ExecRequest;
import dev.openhusky.sandbox.ExecResult;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;
import dev.openhusky.sandbox.remote.RemoteAgentSandbox;
import dev.openhusky.sandbox.remote.SandboxHandle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Tier L4 pure-JDK {@link RemoteAgentSandbox} backed by InstaBox REST &amp; SSE APIs.
 *
 * <p>All paths passed to file and execution operations are strictly validated through
 * {@link SandboxPaths} and confined under {@link #workspaceRoot()}. Calling {@link #close()}
 * releases only local client state and leaves the remote machine intact so another stateless
 * Brain Pod can reattach via {@link InstaBoxSandboxProvider#attach(SandboxHandle)}.</p>
 */
public final class InstaBoxSandbox implements RemoteAgentSandbox {

    public static final String BACKEND_TYPE = "l4-instabox";

    private static final Logger log = LoggerFactory.getLogger(InstaBoxSandbox.class);
    private static final String HEADER_FILE_PATH = "X-Instabox-File-Path";
    private static final int MAX_LIFECYCLE_TRANSITIONS = 5;
    private static final int MAX_INSTABOX_EXEC_TIMEOUT_SECONDS = 600;
    private static final Duration DELETE_EXEC_TIMEOUT = Duration.ofSeconds(30);
    private static final int DELETE_EXEC_MAX_OUTPUT_BYTES = 65_536;

    private final InstaBoxSandboxProvider provider;
    private final SandboxHandle handle;
    private final String machineId;
    private final String encodedMachineId;
    private final String workspaceRoot;

    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<Closeable> activeStreams = ConcurrentHashMap.newKeySet();
    private volatile String canonicalWorkspaceRoot;

    InstaBoxSandbox(InstaBoxSandboxProvider provider, SandboxHandle handle) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.handle = Objects.requireNonNull(handle, "handle");
        this.machineId = handle.sandboxId();
        this.encodedMachineId = InstaBoxSandboxProvider.urlEncodePathSegment(machineId);
        this.workspaceRoot = SandboxPaths.normalizePosixRoot(handle.workspaceRoot());
    }

    @Override
    public String id() {
        return machineId;
    }

    @Override
    public String backendType() {
        return BACKEND_TYPE;
    }

    @Override
    public String workspaceRoot() {
        return workspaceRoot;
    }

    @Override
    public boolean supportsExec() {
        return true;
    }

    @Override
    public SandboxHandle handle() {
        return handle;
    }

    @Override
    public boolean isRunning() {
        ensureOpen();
        return provider.getMachine(machineId).isRunning();
    }

    @Override
    public void suspend() {
        ensureOpen();
        lifecycleLock.lock();
        try {
            InstaBoxSandboxProvider.MachineInfo current = provider.getMachine(machineId);
            String state = current.state().toLowerCase(Locale.ROOT);
            if ("suspended".equals(state) || "stopped".equals(state)) {
                return;
            }
            if ("suspending".equals(state)) {
                if (current.operationId() != null) {
                    waitOperationSuccess(current.operationId(), "suspend");
                }
                return;
            }
            if ("deleting".equals(state) || "deleted".equals(state) || "error".equals(state)) {
                throw new SandboxException("Cannot suspend InstaBox machine '" + machineId + "' in state '" + state + "'");
            }

            HttpRequest req = provider.newRequest("/v1/machines/" + encodedMachineId + "/suspend", provider.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(InstaBoxSandboxProvider.HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = provider.sendString(req);
            int status = resp.statusCode();
            if (status == 200 || status == 204) {
                return;
            }
            if (status == 202) {
                InstaBoxSandboxProvider.OperationInfo op = InstaBoxSandboxProvider.parseOperation(
                        InstaBoxSandboxProvider.parseJson(resp.body(), "suspend machine response"));
                waitOperationSuccess(op, "suspend");
                return;
            }
            if (status == 409) {
                InstaBoxSandboxProvider.ApiError err = InstaBoxSandboxProvider.parseError(resp.body());
                if (err.operationId() != null) {
                    waitOperationSuccess(err.operationId(), "suspend");
                    return;
                }
                InstaBoxSandboxProvider.MachineInfo refreshed = provider.getMachine(machineId);
                if ("suspended".equalsIgnoreCase(refreshed.state()) || "stopped".equalsIgnoreCase(refreshed.state())) {
                    return;
                }
            }
            throw InstaBoxSandboxProvider.apiException("suspend machine '" + machineId + "'", status, resp.body());
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public void resume() {
        ensureOpen();
        ensureRunning(null);
    }

    /**
     * Acquires or renews an InstaBox activity lease that prevents idle auto-suspend while
     * long-running agent work is active.
     *
     * @param leaseId    caller-chosen non-blank task identifier
     * @param ttlSeconds lease duration in seconds ({@code 0} uses server default 300, or {@code 30..3600})
     * @return lease expiration timestamp reported by InstaBox
     */
    public Instant acquireActivityLease(String leaseId, int ttlSeconds) {
        ensureOpen();
        if (leaseId == null || leaseId.isBlank()) {
            throw new IllegalArgumentException("leaseId must not be blank");
        }
        if (ttlSeconds < 0 || ttlSeconds > 3600) {
            throw new IllegalArgumentException("ttlSeconds must be between 0 and 3600");
        }
        ObjectNode body = InstaBoxSandboxProvider.mapper().createObjectNode();
        body.put("ttlSeconds", ttlSeconds);
        String payload = InstaBoxSandboxProvider.writeJson(body);
        String path = "/v1/machines/" + encodedMachineId + "/activity-leases/"
                + InstaBoxSandboxProvider.urlEncodePathSegment(leaseId.trim());

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = provider.newRequest(path, provider.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = provider.sendString(req);
            if (resp.statusCode() == 200) {
                JsonNode root = InstaBoxSandboxProvider.parseJson(resp.body(), "activity lease response");
                Instant expiresAt = InstaBoxSandboxProvider.parseInstantOrNull(
                        InstaBoxSandboxProvider.textOrNull(root, "expiresAt"));
                return expiresAt != null ? expiresAt : Instant.now().plusSeconds(ttlSeconds == 0 ? 300L : ttlSeconds);
            }
            if (attempt == 0 && shouldAutoWake(resp.statusCode(), resp.body())) {
                ensureRunning(null);
                continue;
            }
            throw InstaBoxSandboxProvider.apiException("acquire activity lease '" + leaseId + "'",
                    resp.statusCode(), resp.body());
        }
        throw new SandboxException("Failed to acquire activity lease '" + leaseId + "' after retry");
    }

    /**
     * Releases a previously acquired InstaBox activity lease (idempotent if already absent).
     */
    public void releaseActivityLease(String leaseId) {
        ensureOpen();
        if (leaseId == null || leaseId.isBlank()) {
            throw new IllegalArgumentException("leaseId must not be blank");
        }
        String path = "/v1/machines/" + encodedMachineId + "/activity-leases/"
                + InstaBoxSandboxProvider.urlEncodePathSegment(leaseId.trim());
        HttpRequest req = provider.newRequest(path, provider.requestTimeout())
                .header("Accept", "application/json")
                .DELETE()
                .build();
        HttpResponse<String> resp = provider.sendString(req);
        int status = resp.statusCode();
        if (status == 200 || status == 204 || status == 404) {
            return;
        }
        throw InstaBoxSandboxProvider.apiException("release activity lease '" + leaseId + "'", status, resp.body());
    }

    @Override
    public byte[] readBytes(String relativePath, int maxBytes) {
        ensureOpen();
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be > 0");
        }
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        String queryPath = "/v1/machines/" + encodedMachineId + "/files/content?path="
                + InstaBoxSandboxProvider.urlEncodeQuery(absPath);
        long rangeEnd = (long) maxBytes - 1L;
        String rangeHeader = "bytes=0-" + rangeEnd;

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = provider.newRequest(queryPath, provider.requestTimeout())
                    .header("Range", rangeHeader)
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = provider.sendBytes(req);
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
                InstaBoxSandboxProvider.ApiError err = InstaBoxSandboxProvider.parseError(errBody);
                if ("not_a_file".equalsIgnoreCase(err.code())) {
                    throw new SandboxException("Not a regular file: " + norm);
                }
                if (attempt == 0 && shouldAutoWakeError(err)) {
                    ensureRunning(null);
                    continue;
                }
            }
            throw InstaBoxSandboxProvider.apiException("read file '" + norm + "'", status, errBody);
        }
        throw new SandboxException("Failed to read file '" + norm + "' after auto-wake retry");
    }

    @Override
    public InputStream openReadStream(String relativePath) {
        ensureOpen();
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        String queryPath = "/v1/machines/" + encodedMachineId + "/files/content?path="
                + InstaBoxSandboxProvider.urlEncodeQuery(absPath);

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = provider.newRequest(queryPath, provider.requestTimeout())
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = provider.sendStream(req);
            int status = resp.statusCode();
            if (status == 200) {
                try {
                    verifyResponseFilePathHeader(resp);
                } catch (RuntimeException e) {
                    closeQuietly(resp.body());
                    throw e;
                }
                return trackStream(resp.body());
            }
            String errBody = readAndCloseStream(resp.body());
            if (status == 404) {
                throw new SandboxException("File not found: " + norm);
            }
            if (status == 409) {
                InstaBoxSandboxProvider.ApiError err = InstaBoxSandboxProvider.parseError(errBody);
                if ("not_a_file".equalsIgnoreCase(err.code())) {
                    throw new SandboxException("Not a regular file: " + norm);
                }
                if (attempt == 0 && shouldAutoWakeError(err)) {
                    ensureRunning(null);
                    continue;
                }
            }
            throw InstaBoxSandboxProvider.apiException("stream file '" + norm + "'", status, errBody);
        }
        throw new SandboxException("Failed to open stream for '" + norm + "' after auto-wake retry");
    }

    @Override
    public void writeBytes(String relativePath, byte[] content) {
        ensureOpen();
        Objects.requireNonNull(content, "content");
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        String queryPath = "/v1/machines/" + encodedMachineId + "/files?path="
                + InstaBoxSandboxProvider.urlEncodeQuery(absPath) + "&parents=true";

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = provider.newRequest(queryPath, provider.requestTimeout())
                    .header("Content-Type", "application/octet-stream")
                    .header("Accept", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(content))
                    .build();
            HttpResponse<String> resp = provider.sendString(req);
            int status = resp.statusCode();
            if (status == 200 || status == 201) {
                if (resp.body() != null && !resp.body().isBlank()) {
                    try {
                        JsonNode root = InstaBoxSandboxProvider.mapper().readTree(resp.body());
                        String writtenPath = InstaBoxSandboxProvider.textOrNull(root, "path");
                        verifyResolvedPathWithinWorkspace(writtenPath);
                    } catch (SandboxException e) {
                        throw e;
                    } catch (Exception ignored) {
                        // Best-effort response inspection.
                    }
                }
                return;
            }
            if (attempt == 0 && shouldAutoWake(status, resp.body())) {
                ensureRunning(null);
                continue;
            }
            throw InstaBoxSandboxProvider.apiException("write file '" + norm + "'", status, resp.body());
        }
        throw new SandboxException("Failed to write file '" + norm + "' after auto-wake retry");
    }

    @Override
    public boolean exists(String relativePath) {
        ensureOpen();
        String norm = SandboxPaths.normalizeDirPath(relativePath);
        String absPath = SandboxPaths.resolveRemoteDirPath(workspaceRoot, norm);
        JsonNode filesNode = fetchFilesMetadataOrNull(absPath, norm);
        return filesNode != null;
    }

    @Override
    public boolean delete(String relativePath) {
        ensureOpen();
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String absPath = SandboxPaths.resolveRemoteFilePath(workspaceRoot, norm);
        if (absPath.equals(workspaceRoot) || "/".equals(absPath)
                || !SandboxPaths.isConfinedPosixPath(workspaceRoot, absPath)) {
            throw new SandboxException("Refusing to delete workspace root or unconfined path: " + relativePath);
        }
        if (!exists(norm)) {
            return false;
        }
        ExecResult result = execArgv(
                List.of("rm", "-rf", "--", absPath),
                SandboxPaths.ROOT,
                Map.of(),
                DELETE_EXEC_TIMEOUT,
                AbortSignal.none(),
                DELETE_EXEC_MAX_OUTPUT_BYTES,
                null,
                true
        );
        if (result.timedOut() || result.exitCode() != 0) {
            throw new SandboxException("Failed to delete '" + norm + "' in InstaBox sandbox: "
                    + result.stderr().trim());
        }
        return true;
    }

    @Override
    public List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
        ensureOpen();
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
                Instant mtime = InstaBoxSandboxProvider.parseInstantOrNull(
                        InstaBoxSandboxProvider.textOrNull(entry, "modTime"));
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

    @Override
    public ExecResult exec(ExecRequest request) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        return executeInternal(
                request.command(),
                null,
                request.workingDirectory(),
                request.env(),
                request.timeout(),
                request.abortSignal(),
                request.maxOutputBytes(),
                request.onOutputLine(),
                false
        );
    }

    /**
     * Executes a program directly with {@code argv} (no shell parsing) inside this sandbox.
     */
    public ExecResult execArgv(
            List<String> argv,
            String relativeWorkingDir,
            Map<String, String> env,
            Duration timeout,
            AbortSignal abortSignal,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            boolean noHistory
    ) {
        ensureOpen();
        if (argv == null || argv.isEmpty()) {
            throw new IllegalArgumentException("argv must not be empty");
        }
        return executeInternal(
                null,
                argv,
                relativeWorkingDir,
                env,
                timeout,
                abortSignal,
                maxOutputBytes,
                onOutputLine,
                noHistory
        );
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            // Release ONLY local streams/client state — never destroy or suspend the remote sandbox.
            for (Closeable stream : activeStreams) {
                closeQuietly(stream);
            }
            activeStreams.clear();
        }
    }

    @Override
    public String toString() {
        return "InstaBoxSandbox{id='" + machineId + "', workspaceRoot='" + workspaceRoot + "'}";
    }

    // ---- Lifecycle helpers ----

    void ensureRunning(InstaBoxSandboxProvider.MachineInfo initial) {
        lifecycleLock.lock();
        try {
            InstaBoxSandboxProvider.MachineInfo current = initial;
            for (int step = 0; step < MAX_LIFECYCLE_TRANSITIONS; step++) {
                InstaBoxSandboxProvider.MachineInfo m = current != null ? current : provider.getMachine(machineId);
                current = null;
                String state = m.state().toLowerCase(Locale.ROOT);
                if ("running".equals(state)) {
                    return;
                }
                if ("creating".equals(state) || "starting".equals(state) || "resuming".equals(state)
                        || "suspending".equals(state) || "stopping".equals(state)) {
                    if (m.operationId() != null) {
                        InstaBoxSandboxProvider.OperationInfo op = provider.pollOperation(
                                m.operationId(), provider.operationTimeout());
                        if (op.isFailed()) {
                            throw new SandboxException("InstaBox operation '" + op.id()
                                    + "' failed while waiting for machine '" + machineId + "': " + op.errorSummary());
                        }
                        if (op.machine() != null && op.machine().isRunning()) {
                            return;
                        }
                        current = op.machine();
                    } else {
                        sleepQuietly(200L);
                    }
                    continue;
                }
                if ("suspended".equals(state) || "paused".equals(state)) {
                    if (m.autoSuspendedAt() != null && tryWake()) {
                        return;
                    }
                    current = triggerLifecycleTransition("resume");
                    continue;
                }
                if ("stopped".equals(state)) {
                    current = triggerLifecycleTransition("start");
                    continue;
                }
                throw new SandboxException("Cannot wake/resume InstaBox machine '" + machineId
                        + "' in terminal state '" + state + "'");
            }
            if (!provider.getMachine(machineId).isRunning()) {
                throw new SandboxException("InstaBox machine '" + machineId
                        + "' did not reach running state after lifecycle transitions");
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    private boolean tryWake() {
        HttpRequest req = provider.newRequest("/v1/machines/" + encodedMachineId + "/wake", provider.operationTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = provider.sendString(req);
        if (resp.statusCode() == 200) {
            InstaBoxSandboxProvider.MachineInfo woken = InstaBoxSandboxProvider.parseMachine(
                    InstaBoxSandboxProvider.parseJson(resp.body(), "wake machine response"));
            return woken.isRunning();
        }
        if (resp.statusCode() == 409) {
            InstaBoxSandboxProvider.ApiError err = InstaBoxSandboxProvider.parseError(resp.body());
            if (err.operationId() != null) {
                InstaBoxSandboxProvider.OperationInfo op = provider.pollOperation(
                        err.operationId(), provider.operationTimeout());
                if (op.isFailed()) {
                    throw new SandboxException("InstaBox wake operation '" + op.id() + "' failed: " + op.errorSummary());
                }
                return op.machine() != null && op.machine().isRunning();
            }
            // Manual suspend returns 409 on /wake; caller falls back to /resume.
            return false;
        }
        log.debug("InstaBox /wake returned HTTP {} for '{}'; falling back to /resume", resp.statusCode(), machineId);
        return false;
    }

    private InstaBoxSandboxProvider.MachineInfo triggerLifecycleTransition(String action) {
        HttpRequest req = provider.newRequest("/v1/machines/" + encodedMachineId + "/" + action, provider.requestTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(InstaBoxSandboxProvider.HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = provider.sendString(req);
        int status = resp.statusCode();
        if (status == 200) {
            JsonNode root = InstaBoxSandboxProvider.parseJson(resp.body(), action + " machine response");
            return root.has("state") && root.has("id") && !root.has("machineId")
                    ? InstaBoxSandboxProvider.parseMachine(root)
                    : null;
        }
        if (status == 202) {
            InstaBoxSandboxProvider.OperationInfo op = InstaBoxSandboxProvider.parseOperation(
                    InstaBoxSandboxProvider.parseJson(resp.body(), action + " machine response"));
            InstaBoxSandboxProvider.OperationInfo completed = waitOperationSuccess(op, action);
            return completed.machine();
        }
        if (status == 409) {
            InstaBoxSandboxProvider.ApiError err = InstaBoxSandboxProvider.parseError(resp.body());
            if (err.operationId() != null) {
                InstaBoxSandboxProvider.OperationInfo completed = waitOperationSuccess(err.operationId(), action);
                return completed.machine();
            }
            return null;
        }
        throw InstaBoxSandboxProvider.apiException(action + " machine '" + machineId + "'", status, resp.body());
    }

    private InstaBoxSandboxProvider.OperationInfo waitOperationSuccess(String operationId, String action) {
        InstaBoxSandboxProvider.OperationInfo op = provider.pollOperation(operationId, provider.operationTimeout());
        if (op.isFailed()) {
            throw new SandboxException("InstaBox " + action + " operation '" + op.id() + "' failed: " + op.errorSummary());
        }
        return op;
    }

    private InstaBoxSandboxProvider.OperationInfo waitOperationSuccess(
            InstaBoxSandboxProvider.OperationInfo initial,
            String action
    ) {
        InstaBoxSandboxProvider.OperationInfo op = initial.isTerminal()
                ? initial
                : provider.pollOperation(initial.id(), provider.operationTimeout());
        if (op.isFailed()) {
            throw new SandboxException("InstaBox " + action + " operation '" + op.id() + "' failed: " + op.errorSummary());
        }
        return op;
    }

    // ---- Exec implementation (SSE streaming + JSON fallback + cooperative AbortSignal) ----

    private ExecResult executeInternal(
            String cmd,
            List<String> argv,
            String relativeWorkingDir,
            Map<String, String> env,
            Duration timeout,
            AbortSignal abortSignal,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            boolean noHistory
    ) {
        AbortSignal effectiveSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        effectiveSignal.throwIfAborted();

        Duration effectiveTimeout = timeout == null ? ExecRequest.DEFAULT_TIMEOUT : timeout;
        if (effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        int effectiveMaxBytes = maxOutputBytes > 0 ? maxOutputBytes : ExecRequest.DEFAULT_MAX_OUTPUT_BYTES;
        String absCwd = SandboxPaths.resolveRemoteDirPath(workspaceRoot, relativeWorkingDir);

        int timeoutSec = (int) Math.max(
                1L,
                Math.min(MAX_INSTABOX_EXEC_TIMEOUT_SECONDS, (effectiveTimeout.toMillis() + 999L) / 1000L));

        ObjectNode payload = InstaBoxSandboxProvider.mapper().createObjectNode();
        if (argv != null) {
            ArrayNode arr = payload.putArray("argv");
            for (String arg : argv) {
                arr.add(Objects.requireNonNull(arg, "argv element must not be null"));
            }
        } else {
            payload.put("cmd", cmd);
        }
        payload.put("cwd", absCwd);
        if (env != null && !env.isEmpty()) {
            ObjectNode envsNode = payload.putObject("envs");
            env.forEach(envsNode::put);
        }
        payload.put("timeoutSeconds", timeoutSec);
        if (noHistory) {
            payload.put("noHistory", true);
        }
        String jsonBody = InstaBoxSandboxProvider.writeJson(payload);
        Duration httpHeaderTimeout = effectiveTimeout.plusSeconds(15L);

        for (int attempt = 0; attempt < 2; attempt++) {
            effectiveSignal.throwIfAborted();
            long startNanos = System.nanoTime();

            HttpRequest req = provider.newRequest("/v1/machines/" + encodedMachineId + "/exec", httpHeaderTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            AtomicBoolean abortedBySignal = new AtomicBoolean(false);
            AtomicReference<InputStream> activeBodyStream = new AtomicReference<>();
            CompletableFuture<HttpResponse<InputStream>> future =
                    provider.httpClient().sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());

            AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
                abortedBySignal.set(true);
                future.cancel(true);
                InputStream s = activeBodyStream.getAndSet(null);
                closeQuietly(s);
            });

            HttpResponse<InputStream> resp = null;
            InputStream tracked = null;
            try {
                try {
                    resp = future.get(httpHeaderTimeout.toMillis(), TimeUnit.MILLISECONDS);
                } catch (CancellationException e) {
                    if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                        throw abortedException(effectiveSignal);
                    }
                    throw new SandboxException("InstaBox exec request was cancelled", e);
                } catch (InterruptedException e) {
                    future.cancel(true);
                    Thread.currentThread().interrupt();
                    if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                        throw abortedException(effectiveSignal);
                    }
                    throw new AbortSignal.AbortedException("Exec interrupted");
                } catch (TimeoutException e) {
                    future.cancel(true);
                    long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    return new ExecResult(124, "", "Exec timed out waiting for InstaBox response", durationMs, true, false);
                } catch (ExecutionException e) {
                    if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                        throw abortedException(effectiveSignal);
                    }
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    throw new SandboxException("InstaBox exec HTTP request failed: " + cause.getMessage(), cause);
                }

                tracked = trackStream(resp.body());
                activeBodyStream.set(tracked);
                if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                    closeQuietly(tracked);
                    throw abortedException(effectiveSignal);
                }

                int status = resp.statusCode();
                if (status != 200) {
                    String errBody = readAndCloseStream(tracked);
                    tracked = null;
                    activeBodyStream.set(null);
                    if (attempt == 0 && shouldAutoWake(status, errBody)) {
                        ensureRunning(null);
                        continue;
                    }
                    throw InstaBoxSandboxProvider.apiException("exec command", status, errBody);
                }

                String contentType = resp.headers().firstValue("Content-Type").orElse("");
                if (contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                    return readSseExecResponse(
                            tracked,
                            startNanos,
                            effectiveMaxBytes,
                            onOutputLine,
                            effectiveSignal,
                            abortedBySignal
                    );
                } else {
                    String jsonResp = readAndCloseStream(tracked);
                    tracked = null;
                    activeBodyStream.set(null);
                    return parseJsonExecResponse(jsonResp, startNanos, effectiveMaxBytes, onOutputLine);
                }
            } finally {
                closeQuietly(abortReg);
                InputStream remaining = activeBodyStream.getAndSet(null);
                closeQuietly(remaining);
                if (tracked != null && tracked != remaining) {
                    closeQuietly(tracked);
                }
            }
        }
        throw new SandboxException("InstaBox exec failed after auto-wake retry");
    }

    private ExecResult readSseExecResponse(
            InputStream stream,
            long startNanos,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            AbortSignal abortSignal,
            AtomicBoolean abortedBySignal
    ) {
        BoundedTailBuffer stdoutBuf = new BoundedTailBuffer(maxOutputBytes);
        BoundedTailBuffer stderrBuf = new BoundedTailBuffer(maxOutputBytes);
        LineEmitter stdoutLines = onOutputLine != null ? new LineEmitter(onOutputLine) : null;
        LineEmitter stderrLines = onOutputLine != null ? new LineEmitter(onOutputLine) : null;

        int exitCode = 0;
        boolean timedOut = false;
        boolean serverTruncated = false;
        boolean sawExit = false;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String currentEvent = "";
            StringBuilder dataBuf = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (abortedBySignal.get() || abortSignal.isAborted()) {
                    throw abortedException(abortSignal);
                }
                if (line.isEmpty()) {
                    if (!currentEvent.isEmpty() || dataBuf.length() > 0) {
                        SseExit exit = dispatchSseEvent(
                                currentEvent,
                                dataBuf.toString(),
                                stdoutBuf,
                                stderrBuf,
                                stdoutLines,
                                stderrLines
                        );
                        if (exit != null) {
                            exitCode = exit.exitCode();
                            timedOut = exit.timedOut();
                            serverTruncated = exit.truncated();
                            sawExit = true;
                        }
                        currentEvent = "";
                        dataBuf.setLength(0);
                    }
                    continue;
                }
                if (line.charAt(0) == ':') {
                    // SSE comment (e.g. ": ping")
                    continue;
                }
                if (line.startsWith("event:")) {
                    currentEvent = stripSingleLeadingSpace(line.substring(6)).trim();
                } else if (line.startsWith("data:")) {
                    if (dataBuf.length() > 0) {
                        dataBuf.append('\n');
                    }
                    dataBuf.append(stripSingleLeadingSpace(line.substring(5)));
                }
            }
            if (!currentEvent.isEmpty() || dataBuf.length() > 0) {
                SseExit exit = dispatchSseEvent(
                        currentEvent,
                        dataBuf.toString(),
                        stdoutBuf,
                        stderrBuf,
                        stdoutLines,
                        stderrLines
                );
                if (exit != null) {
                    exitCode = exit.exitCode();
                    timedOut = exit.timedOut();
                    serverTruncated = exit.truncated();
                    sawExit = true;
                }
            }
        } catch (IOException e) {
            if (abortedBySignal.get() || abortSignal.isAborted()) {
                throw abortedException(abortSignal);
            }
            throw new SandboxException("InstaBox exec SSE stream failed: " + e.getMessage(), e);
        }

        if (abortedBySignal.get() || abortSignal.isAborted()) {
            throw abortedException(abortSignal);
        }
        if (stdoutLines != null) {
            stdoutLines.flush();
        }
        if (stderrLines != null) {
            stderrLines.flush();
        }
        if (!sawExit) {
            throw new SandboxException("InstaBox exec SSE stream closed without an exit event");
        }

        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        boolean truncated = serverTruncated || stdoutBuf.truncated() || stderrBuf.truncated();
        return new ExecResult(
                exitCode,
                stdoutBuf.toUtf8String(),
                stderrBuf.toUtf8String(),
                durationMs,
                timedOut,
                truncated
        );
    }

    private SseExit dispatchSseEvent(
            String eventName,
            String payload,
            BoundedTailBuffer stdoutBuf,
            BoundedTailBuffer stderrBuf,
            LineEmitter stdoutLines,
            LineEmitter stderrLines
    ) {
        if ("stdout".equals(eventName)) {
            String chunk = extractStreamChunk(payload);
            if (!chunk.isEmpty()) {
                stdoutBuf.append(chunk);
                if (stdoutLines != null) {
                    stdoutLines.accept(chunk);
                }
            }
            return null;
        }
        if ("stderr".equals(eventName)) {
            String chunk = extractStreamChunk(payload);
            if (!chunk.isEmpty()) {
                stderrBuf.append(chunk);
                if (stderrLines != null) {
                    stderrLines.accept(chunk);
                }
            }
            return null;
        }
        if ("exit".equals(eventName)) {
            JsonNode node = InstaBoxSandboxProvider.parseJson(payload, "SSE exit event");
            String fallbackStdout = node.path("stdout").asText("");
            String fallbackStderr = node.path("stderr").asText("");
            if (stdoutBuf.isEmpty() && !fallbackStdout.isEmpty()) {
                stdoutBuf.append(fallbackStdout);
                if (stdoutLines != null) {
                    stdoutLines.accept(fallbackStdout);
                }
            }
            if (stderrBuf.isEmpty() && !fallbackStderr.isEmpty()) {
                stderrBuf.append(fallbackStderr);
                if (stderrLines != null) {
                    stderrLines.accept(fallbackStderr);
                }
            }
            return new SseExit(
                    node.path("exitCode").asInt(0),
                    node.path("timedOut").asBoolean(false),
                    node.path("truncated").asBoolean(false)
            );
        }
        if ("error".equals(eventName)) {
            InstaBoxSandboxProvider.ApiError err = InstaBoxSandboxProvider.parseError(payload);
            String msg = !err.code().isEmpty()
                    ? "[" + err.code() + "] " + err.message()
                    : (err.message().isEmpty() ? payload : err.message());
            throw new SandboxException("InstaBox exec stream error: " + msg);
        }
        return null;
    }

    private ExecResult parseJsonExecResponse(
            String jsonBody,
            long startNanos,
            int maxOutputBytes,
            Consumer<String> onOutputLine
    ) {
        JsonNode root = InstaBoxSandboxProvider.parseJson(jsonBody, "exec JSON response");
        if (root.has("error") && !root.get("error").isNull()) {
            int status = root.path("status").asInt(500);
            throw InstaBoxSandboxProvider.apiException("exec command", status, jsonBody);
        }
        String rawStdout = root.path("stdout").asText("");
        String rawStderr = root.path("stderr").asText("");
        int exitCode = root.path("exitCode").asInt(0);
        boolean timedOut = root.path("timedOut").asBoolean(false);
        boolean serverTruncated = root.path("truncated").asBoolean(false);

        BoundedTailBuffer stdoutBuf = new BoundedTailBuffer(maxOutputBytes);
        BoundedTailBuffer stderrBuf = new BoundedTailBuffer(maxOutputBytes);
        stdoutBuf.append(rawStdout);
        stderrBuf.append(rawStderr);

        if (onOutputLine != null) {
            LineEmitter outEmitter = new LineEmitter(onOutputLine);
            outEmitter.accept(rawStdout);
            outEmitter.flush();
            LineEmitter errEmitter = new LineEmitter(onOutputLine);
            errEmitter.accept(rawStderr);
            errEmitter.flush();
        }

        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        boolean truncated = serverTruncated || stdoutBuf.truncated() || stderrBuf.truncated();
        return new ExecResult(
                exitCode,
                stdoutBuf.toUtf8String(),
                stderrBuf.toUtf8String(),
                durationMs,
                timedOut,
                truncated
        );
    }

    private static String extractStreamChunk(String payload) {
        if (payload == null || payload.isEmpty()) {
            return "";
        }
        try {
            JsonNode node = InstaBoxSandboxProvider.mapper().readTree(payload);
            if (node.isObject() && node.has("data")) {
                return node.path("data").asText("");
            }
            if (node.isTextual()) {
                return node.asText("");
            }
        } catch (Exception ignored) {
            // Fall back to raw text if payload is not JSON-wrapped.
        }
        return payload;
    }

    // ---- File metadata & confinement helpers ----

    private JsonNode fetchFilesMetadataOrNull(String absPath, String displayRel) {
        String queryPath = "/v1/machines/" + encodedMachineId + "/files?path="
                + InstaBoxSandboxProvider.urlEncodeQuery(absPath);
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = provider.newRequest(queryPath, provider.requestTimeout())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = provider.sendString(req);
            int status = resp.statusCode();
            if (status == 200) {
                JsonNode root = InstaBoxSandboxProvider.parseJson(resp.body(), "files response");
                verifyResolvedPathWithinWorkspace(InstaBoxSandboxProvider.textOrNull(root, "path"));
                return root;
            }
            if (status == 404) {
                return null;
            }
            if (attempt == 0 && shouldAutoWake(status, resp.body())) {
                ensureRunning(null);
                continue;
            }
            throw InstaBoxSandboxProvider.apiException("inspect path '" + displayRel + "'", status, resp.body());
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
                    + InstaBoxSandboxProvider.urlEncodeQuery(workspaceRoot);
            HttpRequest req = provider.newRequest(queryPath, provider.requestTimeout())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = provider.sendString(req);
            if (resp.statusCode() == 200) {
                JsonNode root = InstaBoxSandboxProvider.mapper().readTree(resp.body());
                String resolved = InstaBoxSandboxProvider.textOrNull(root, "path");
                if (resolved != null) {
                    return SandboxPaths.normalizePosixRoot(resolved);
                }
            }
        } catch (Exception ignored) {
            // Fall back to declared workspaceRoot.
        }
        return null;
    }

    private boolean shouldAutoWake(int statusCode, String body) {
        if (!provider.autoWakeOnConflict() || statusCode != 409) {
            return false;
        }
        return shouldAutoWakeError(InstaBoxSandboxProvider.parseError(body));
    }

    private boolean shouldAutoWakeError(InstaBoxSandboxProvider.ApiError err) {
        if (!provider.autoWakeOnConflict()) {
            return false;
        }
        if ("machine_not_running".equalsIgnoreCase(err.code())) {
            return true;
        }
        return "operation_conflict".equalsIgnoreCase(err.code()) && err.operationId() != null;
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new SandboxException("InstaBoxSandbox '" + machineId + "' is closed");
        }
    }

    private InputStream trackStream(InputStream raw) {
        if (raw == null) {
            return InputStream.nullInputStream();
        }
        InputStream tracked = new FilterInputStream(raw) {
            @Override
            public void close() throws IOException {
                activeStreams.remove(this);
                super.close();
            }
        };
        activeStreams.add(tracked);
        return tracked;
    }

    private static String readAndCloseStream(InputStream in) {
        if (in == null) {
            return "";
        }
        try (InputStream s = in) {
            return new String(s.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static AbortSignal.AbortedException abortedException(AbortSignal signal) {
        String reason = signal != null && signal.reason() != null ? signal.reason() : "Aborted";
        return new AbortSignal.AbortedException(reason);
    }

    private static String stripSingleLeadingSpace(String s) {
        return !s.isEmpty() && s.charAt(0) == ' ' ? s.substring(1) : s;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Interrupted while waiting for InstaBox machine state", e);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Best-effort cleanup.
        }
    }

    private record DirNode(String relativeDir, JsonNode metadata) {}

    private record SseExit(int exitCode, boolean timedOut, boolean truncated) {}

    /**
     * Bounded circular tail UTF-8 byte buffer matching {@code ProcessRunner}'s tail-retention semantics.
     */
    private static final class BoundedTailBuffer {
        private final int maxBytes;
        private byte[] ring;
        private int writePos = 0;
        private int count = 0;
        private long totalBytes = 0;

        BoundedTailBuffer(int maxBytes) {
            this.maxBytes = maxBytes;
            this.ring = new byte[Math.min(maxBytes, 4096)];
        }

        void append(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            byte[] src = text.getBytes(StandardCharsets.UTF_8);
            int len = src.length;
            totalBytes += len;
            if (len >= maxBytes) {
                if (ring.length < maxBytes) {
                    ring = new byte[maxBytes];
                }
                System.arraycopy(src, len - maxBytes, ring, 0, maxBytes);
                writePos = 0;
                count = maxBytes;
                return;
            }
            if (count + len > ring.length && ring.length < maxBytes) {
                int newCap = Math.min(maxBytes, Math.max(ring.length * 2, count + len));
                byte[] grown = new byte[newCap];
                System.arraycopy(ring, 0, grown, 0, count);
                ring = grown;
                writePos = count;
            }
            int remaining = ring.length - writePos;
            if (len <= remaining) {
                System.arraycopy(src, 0, ring, writePos, len);
                writePos = (writePos + len) % ring.length;
            } else {
                System.arraycopy(src, 0, ring, writePos, remaining);
                int second = len - remaining;
                System.arraycopy(src, remaining, ring, 0, second);
                writePos = second % ring.length;
            }
            count = Math.min(ring.length, count + len);
        }

        boolean isEmpty() {
            return count == 0;
        }

        boolean truncated() {
            return totalBytes > maxBytes;
        }

        String toUtf8String() {
            if (count == 0) {
                return "";
            }
            byte[] out = new byte[count];
            int start = (writePos - count + ring.length) % ring.length;
            int first = Math.min(count, ring.length - start);
            System.arraycopy(ring, start, out, 0, first);
            if (first < count) {
                System.arraycopy(ring, 0, out, first, count - first);
            }
            int utf8Start = 0;
            if (totalBytes > maxBytes) {
                while (utf8Start < out.length && (out[utf8Start] & 0xC0) == 0x80) {
                    utf8Start++;
                }
            }
            return new String(out, utf8Start, out.length - utf8Start, StandardCharsets.UTF_8);
        }
    }

    private static final class LineEmitter {
        private final Consumer<String> consumer;
        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();

        LineEmitter(Consumer<String> consumer) {
            this.consumer = consumer;
        }

        void accept(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
            for (byte b : bytes) {
                if (b == '\n') {
                    emitCurrent();
                } else {
                    lineBuf.write(b);
                }
            }
        }

        void flush() {
            if (lineBuf.size() > 0) {
                emitCurrent();
            }
        }

        private void emitCurrent() {
            byte[] raw = lineBuf.toByteArray();
            lineBuf.reset();
            int len = (raw.length > 0 && raw[raw.length - 1] == '\r') ? raw.length - 1 : raw.length;
            String line = new String(raw, 0, len, StandardCharsets.UTF_8);
            try {
                consumer.accept(line);
            } catch (Exception ignored) {
                // Callback exceptions must not break stream draining.
            }
        }
    }
}
