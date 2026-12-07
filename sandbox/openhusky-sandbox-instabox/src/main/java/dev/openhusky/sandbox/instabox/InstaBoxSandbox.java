package dev.openhusky.sandbox.instabox;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.sandbox.ExecRequest;
import dev.openhusky.sandbox.ExecResult;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;
import dev.openhusky.sandbox.remote.RemoteAgentSandbox;
import dev.openhusky.sandbox.remote.SandboxHandle;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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

    private static final Duration DELETE_EXEC_TIMEOUT = Duration.ofSeconds(30);
    private static final int DELETE_EXEC_MAX_OUTPUT_BYTES = 65_536;

    private final SandboxHandle handle;
    private final String machineId;
    private final String workspaceRoot;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<Closeable> activeStreams = ConcurrentHashMap.newKeySet();

    private final InstaBoxMachineLifecycle lifecycle;
    private final InstaBoxFileClient fileClient;
    private final InstaBoxExecClient execClient;

    InstaBoxSandbox(InstaBoxWireClient wireClient, boolean autoWakeOnConflict, SandboxHandle handle) {
        Objects.requireNonNull(wireClient, "wireClient");
        this.handle = Objects.requireNonNull(handle, "handle");
        this.machineId = handle.sandboxId();
        String encodedMachineId = InstaBoxWireClient.urlEncodePathSegment(machineId);
        this.workspaceRoot = SandboxPaths.normalizePosixRoot(handle.workspaceRoot());
        this.lifecycle = new InstaBoxMachineLifecycle(wireClient, machineId, encodedMachineId, autoWakeOnConflict);
        this.fileClient = new InstaBoxFileClient(
                wireClient, lifecycle, encodedMachineId, workspaceRoot, this::trackStream);
        this.execClient = new InstaBoxExecClient(
                wireClient, lifecycle, encodedMachineId, workspaceRoot, this::trackStream);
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
        return lifecycle.isRunning();
    }

    @Override
    public void suspend() {
        ensureOpen();
        lifecycle.suspend();
    }

    @Override
    public void resume() {
        ensureOpen();
        lifecycle.ensureRunning(null);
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
        return lifecycle.acquireActivityLease(leaseId, ttlSeconds);
    }

    /**
     * Releases a previously acquired InstaBox activity lease (idempotent if already absent).
     */
    public void releaseActivityLease(String leaseId) {
        ensureOpen();
        lifecycle.releaseActivityLease(leaseId);
    }

    @Override
    public byte[] readBytes(String relativePath, int maxBytes) {
        ensureOpen();
        return fileClient.readBytes(relativePath, maxBytes);
    }

    @Override
    public InputStream openReadStream(String relativePath) {
        ensureOpen();
        return fileClient.openReadStream(relativePath);
    }

    @Override
    public void writeBytes(String relativePath, byte[] content) {
        ensureOpen();
        fileClient.writeBytes(relativePath, content);
    }

    @Override
    public boolean exists(String relativePath) {
        ensureOpen();
        return fileClient.exists(relativePath);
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
        if (!fileClient.exists(norm)) {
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
        return fileClient.list(relativeDir, recursive, maxEntries);
    }

    @Override
    public ExecResult exec(ExecRequest request) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        return execClient.executeInternal(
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
        return execClient.executeInternal(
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
                InstaBoxWireClient.closeQuietly(stream);
            }
            activeStreams.clear();
        }
    }

    @Override
    public String toString() {
        return "InstaBoxSandbox{id='" + machineId + "', workspaceRoot='" + workspaceRoot + "'}";
    }

    void ensureRunning(InstaBoxWireClient.MachineInfo initial) {
        lifecycle.ensureRunning(initial);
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
}
