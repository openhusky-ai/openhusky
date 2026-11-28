package io.github.huskyruntime.sandbox;

import io.github.huskyruntime.ai.provider.AbortSignal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Tier L3 ephemeral containerized sandbox powered purely by JDK 21 and the {@code docker} CLI
 * (zero {@code docker-java} or Netty dependencies).
 */
public final class DockerSandbox implements AgentSandbox {

    @FunctionalInterface
    interface CommandExecutor {
        ProcessRunner.RawResult execute(
                List<String> command,
                Map<String, String> env,
                Duration timeout,
                AbortSignal abortSignal,
                int maxOutputBytes,
                Consumer<String> onOutputLine,
                byte[] stdinBytes
        );

        default ProcessRunner.RawResult execute(
                List<String> command,
                Map<String, String> env,
                Duration timeout,
                AbortSignal abortSignal,
                int maxOutputBytes,
                Consumer<String> onOutputLine,
                byte[] stdinBytes,
                boolean keepTail
        ) {
            return execute(command, env, timeout, abortSignal, maxOutputBytes, onOutputLine, stdinBytes);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DockerSandbox.class);
    private static final int EXIT_NOT_FOUND = 44;
    private static final Duration FILE_OP_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(10);
    private static final int DEFAULT_CONTROL_OUTPUT_BYTES = 1_048_576;

    private final String id;
    private final String image;
    private final String dockerBinary;
    private final String workspaceDir;
    private final boolean networkAccess;
    private final String memoryLimit;
    private final String cpuLimit;
    private final int pidsLimit;
    private final boolean readOnlyRootFs;
    private final Map<String, String> extraEnv;
    private final Duration startupTimeout;
    private final CommandExecutor commandExecutor;

    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile String containerId;

    private DockerSandbox(Builder builder) {
        this.id = "docker-" + UUID.randomUUID();
        this.image = builder.image;
        this.dockerBinary = builder.dockerBinary;
        this.workspaceDir = builder.workspaceDir;
        this.networkAccess = builder.networkAccess;
        this.memoryLimit = builder.memoryLimit;
        this.cpuLimit = builder.cpuLimit;
        this.pidsLimit = builder.pidsLimit;
        this.readOnlyRootFs = builder.readOnlyRootFs;
        this.extraEnv = Map.copyOf(builder.extraEnv);
        this.startupTimeout = builder.startupTimeout;
        this.commandExecutor = builder.commandExecutor != null
                ? builder.commandExecutor
                : new CommandExecutor() {
                    @Override
                    public ProcessRunner.RawResult execute(
                            List<String> cmd,
                            Map<String, String> env,
                            Duration timeout,
                            AbortSignal signal,
                            int maxOut,
                            Consumer<String> onLine,
                            byte[] stdin
                    ) {
                        return ProcessRunner.runRaw(cmd, null, env, timeout, signal, maxOut, onLine, stdin, true);
                    }

                    @Override
                    public ProcessRunner.RawResult execute(
                            List<String> cmd,
                            Map<String, String> env,
                            Duration timeout,
                            AbortSignal signal,
                            int maxOut,
                            Consumer<String> onLine,
                            byte[] stdin,
                            boolean keepTail
                    ) {
                        return ProcessRunner.runRaw(cmd, null, env, timeout, signal, maxOut, onLine, stdin, keepTail);
                    }
                };
    }

    public static Builder builder(String image) {
        return new Builder(image);
    }

    public void start() {
        ensureStarted();
    }

    public String containerId() {
        return containerId;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String backendType() {
        return "docker";
    }

    @Override
    public String workspaceRoot() {
        return workspaceDir;
    }

    @Override
    public boolean supportsExec() {
        return true;
    }

    @Override
    public byte[] readBytes(String relativePath, int maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be > 0");
        }
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String cid = ensureStarted();
        String target = containerPath(norm);

        long headCount = (long) maxBytes + 1L;
        int captureLimit = maxBytes > Integer.MAX_VALUE - 4096 ? Integer.MAX_VALUE : maxBytes + 4096;
        List<String> cmd = List.of(
                dockerBinary, "exec", cid,
                "sh", "-c",
                "if [ ! -f \"$1\" ]; then exit 44; fi; head -c \"$2\" \"$1\"",
                "_", target, String.valueOf(headCount)
        );
        ProcessRunner.RawResult raw = commandExecutor.execute(
                cmd, Map.of(), FILE_OP_TIMEOUT, AbortSignal.none(), captureLimit, null, null, false);
        if (raw.exitCode() == EXIT_NOT_FOUND) {
            throw new SandboxException("File not found: " + norm);
        }
        if (raw.exitCode() != 0 || raw.timedOut()) {
            throw new SandboxException("Failed to read file '" + norm + "' from container: " + raw.stderrString().trim());
        }
        byte[] bytes = raw.stdoutBytes();
        if (bytes.length > maxBytes) {
            throw new SandboxException("File '" + norm + "' exceeds maxBytes (>" + maxBytes + ")");
        }
        return bytes;
    }

    @Override
    public void writeBytes(String relativePath, byte[] content) {
        Objects.requireNonNull(content, "content");
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String cid = ensureStarted();
        String target = containerPath(norm);

        List<String> cmd = List.of(
                dockerBinary, "exec", "-i", cid,
                "sh", "-c",
                "mkdir -p \"$(dirname \"$1\")\" && cat > \"$1\"",
                "_", target
        );
        ProcessRunner.RawResult raw = commandExecutor.execute(
                cmd, Map.of(), FILE_OP_TIMEOUT, AbortSignal.none(), DEFAULT_CONTROL_OUTPUT_BYTES, null, content);
        if (raw.exitCode() != 0 || raw.timedOut()) {
            throw new SandboxException("Failed to write file '" + norm + "' in container: " + raw.stderrString().trim());
        }
    }

    @Override
    public boolean exists(String relativePath) {
        String norm = SandboxPaths.normalizeDirPath(relativePath);
        String cid = ensureStarted();
        String target = containerPath(norm);

        List<String> cmd = List.of(dockerBinary, "exec", cid, "test", "-e", target);
        ProcessRunner.RawResult raw = commandExecutor.execute(
                cmd, Map.of(), FILE_OP_TIMEOUT, AbortSignal.none(), DEFAULT_CONTROL_OUTPUT_BYTES, null, null);
        return raw.exitCode() == 0 && !raw.timedOut();
    }

    @Override
    public boolean delete(String relativePath) {
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        String cid = ensureStarted();
        String target = containerPath(norm);

        List<String> cmd = List.of(
                dockerBinary, "exec", cid,
                "sh", "-c",
                "if [ ! -e \"$1\" ]; then exit 44; fi; rm -rf -- \"$1\"",
                "_", target
        );
        ProcessRunner.RawResult raw = commandExecutor.execute(
                cmd, Map.of(), FILE_OP_TIMEOUT, AbortSignal.none(), DEFAULT_CONTROL_OUTPUT_BYTES, null, null);
        if (raw.exitCode() == EXIT_NOT_FOUND) {
            return false;
        }
        if (raw.exitCode() != 0 || raw.timedOut()) {
            throw new SandboxException("Failed to delete '" + norm + "' in container: " + raw.stderrString().trim());
        }
        return true;
    }

    @Override
    public List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be > 0");
        }
        String norm = SandboxPaths.normalizeDirPath(relativeDir);
        String cid = ensureStarted();
        String target = containerPath(norm);

        String depthClause = recursive ? "" : " -maxdepth 1";
        String script = "if [ ! -d \"$1\" ]; then exit 0; fi; "
                + "find \"$1\" -mindepth 1" + depthClause + " | while IFS= read -r p; do "
                + "if [ -d \"$p\" ]; then t=d; s=0; else t=f; s=$(wc -c < \"$p\" 2>/dev/null || echo 0); fi; "
                + "printf '%s\\t%s\\t%s\\n' \"$t\" \"$s\" \"$p\"; "
                + "done";

        List<String> cmd = List.of(dockerBinary, "exec", cid, "sh", "-c", script, "_", target);
        ProcessRunner.RawResult raw = commandExecutor.execute(
                cmd, Map.of(), FILE_OP_TIMEOUT, AbortSignal.none(), DEFAULT_CONTROL_OUTPUT_BYTES, null, null);
        if (raw.exitCode() != 0 || raw.timedOut()) {
            throw new SandboxException("Failed to list '" + norm + "' in container: " + raw.stderrString().trim());
        }

        String out = raw.stdoutString();
        if (out.isBlank()) {
            return List.of();
        }
        String wsPrefix = "/".equals(workspaceDir) ? "/" : workspaceDir + "/";
        List<FileEntry> entries = new ArrayList<>();
        for (String line : out.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t", 3);
            if (parts.length < 3) {
                continue;
            }
            boolean isDir = "d".equals(parts[0]);
            long size = 0L;
            if (!isDir) {
                try {
                    size = Long.parseLong(parts[1].trim());
                } catch (NumberFormatException ignored) {
                    size = 0L;
                }
            }
            String rawPath = parts[2];
            String relPath = rawPath.startsWith(wsPrefix) ? rawPath.substring(wsPrefix.length()) : rawPath;
            if (relPath.isEmpty() || relPath.startsWith("/")) {
                continue;
            }
            entries.add(new FileEntry(relPath, Math.max(0L, size), isDir, Instant.EPOCH));
        }
        entries.sort(Comparator.comparing(FileEntry::relativePath));
        if (entries.size() > maxEntries) {
            return List.copyOf(entries.subList(0, maxEntries));
        }
        return entries;
    }

    @Override
    public ExecResult exec(ExecRequest request) {
        Objects.requireNonNull(request, "request");
        String cid = ensureStarted();
        String cwd = containerPath(request.workingDirectory());

        List<String> cmd = new ArrayList<>();
        cmd.add(dockerBinary);
        cmd.add("exec");
        cmd.add("-w");
        cmd.add(cwd);
        for (Map.Entry<String, String> entry : request.env().entrySet()) {
            cmd.add("-e");
            cmd.add(entry.getKey() + "=" + entry.getValue());
        }
        cmd.add(cid);
        cmd.add("sh");
        cmd.add("-c");
        cmd.add(request.command());

        ProcessRunner.RawResult raw = commandExecutor.execute(
                cmd,
                Map.of(),
                request.timeout(),
                request.abortSignal(),
                request.maxOutputBytes(),
                request.onOutputLine(),
                null
        );
        return new ExecResult(
                raw.exitCode(),
                raw.stdoutString(),
                raw.stderrString(),
                raw.durationMs(),
                raw.timedOut(),
                raw.truncated()
        );
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            lifecycleLock.lock();
            try {
                String cid = this.containerId;
                this.containerId = null;
                if (cid != null && !cid.isBlank()) {
                    try {
                        commandExecutor.execute(
                                List.of(dockerBinary, "rm", "-f", cid),
                                Map.of(),
                                CLEANUP_TIMEOUT,
                                AbortSignal.none(),
                                DEFAULT_CONTROL_OUTPUT_BYTES,
                                null,
                                null
                        );
                    } catch (Exception e) {
                        log.warn("Best-effort docker rm -f '{}' failed: {}", cid, e.getMessage());
                    }
                }
            } finally {
                lifecycleLock.unlock();
            }
        }
    }

    private String ensureStarted() {
        if (closed.get()) {
            throw new SandboxException("DockerSandbox is closed");
        }
        String existing = this.containerId;
        if (existing != null) {
            return existing;
        }
        lifecycleLock.lock();
        try {
            if (closed.get()) {
                throw new SandboxException("DockerSandbox is closed");
            }
            if (this.containerId != null) {
                return this.containerId;
            }
            List<String> runCmd = buildRunCommand();
            ProcessRunner.RawResult runResult = commandExecutor.execute(
                    runCmd,
                    Map.of(),
                    startupTimeout,
                    AbortSignal.none(),
                    DEFAULT_CONTROL_OUTPUT_BYTES,
                    null,
                    null
            );
            if (runResult.timedOut() || runResult.exitCode() != 0) {
                throw new SandboxException("Failed to start Docker container for image '" + image + "': "
                        + runResult.stderrString().trim());
            }
            String cid = runResult.stdoutString().trim();
            if (cid.isEmpty()) {
                throw new SandboxException("Docker run returned empty container ID for image '" + image + "'");
            }

            List<String> mkdirCmd = List.of(
                    dockerBinary, "exec", cid, "sh", "-c", "mkdir -p \"$1\"", "_", workspaceDir);
            ProcessRunner.RawResult mkdirResult = commandExecutor.execute(
                    mkdirCmd,
                    Map.of(),
                    startupTimeout,
                    AbortSignal.none(),
                    DEFAULT_CONTROL_OUTPUT_BYTES,
                    null,
                    null
            );
            if (mkdirResult.timedOut() || mkdirResult.exitCode() != 0) {
                bestEffortRemove(cid);
                throw new SandboxException("Failed to initialize workspace '" + workspaceDir
                        + "' in container: " + mkdirResult.stderrString().trim());
            }

            this.containerId = cid;
            return cid;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void bestEffortRemove(String cid) {
        try {
            commandExecutor.execute(
                    List.of(dockerBinary, "rm", "-f", cid),
                    Map.of(),
                    CLEANUP_TIMEOUT,
                    AbortSignal.none(),
                    DEFAULT_CONTROL_OUTPUT_BYTES,
                    null,
                    null
            );
        } catch (Exception ignored) {
            // Best-effort cleanup on startup failure.
        }
    }

    List<String> buildRunCommand() {
        List<String> cmd = new ArrayList<>();
        cmd.add(dockerBinary);
        cmd.add("run");
        cmd.add("-d");
        cmd.add("--rm");
        cmd.add("--init");
        if (!networkAccess) {
            cmd.add("--network");
            cmd.add("none");
        }
        cmd.add("--cap-drop");
        cmd.add("ALL");
        cmd.add("--security-opt");
        cmd.add("no-new-privileges");
        if (memoryLimit != null && !memoryLimit.isBlank()) {
            cmd.add("--memory");
            cmd.add(memoryLimit);
        }
        if (cpuLimit != null && !cpuLimit.isBlank()) {
            cmd.add("--cpus");
            cmd.add(cpuLimit);
        }
        if (pidsLimit > 0) {
            cmd.add("--pids-limit");
            cmd.add(String.valueOf(pidsLimit));
        }
        if (readOnlyRootFs) {
            cmd.add("--read-only");
            cmd.add("--tmpfs");
            cmd.add("/tmp");
            cmd.add("--tmpfs");
            cmd.add(workspaceDir);
        }
        for (Map.Entry<String, String> entry : extraEnv.entrySet()) {
            cmd.add("-e");
            cmd.add(entry.getKey() + "=" + entry.getValue());
        }
        cmd.add("-w");
        cmd.add(workspaceDir);
        cmd.add(image);
        cmd.add("sleep");
        cmd.add("infinity");
        return List.copyOf(cmd);
    }

    private String containerPath(String normalizedRel) {
        if (SandboxPaths.ROOT.equals(normalizedRel)) {
            return workspaceDir;
        }
        return "/".equals(workspaceDir) ? "/" + normalizedRel : workspaceDir + "/" + normalizedRel;
    }

    public static final class Builder {
        private final String image;
        private String dockerBinary = "docker";
        private String workspaceDir = "/workspace";
        private boolean networkAccess = false;
        private String memoryLimit = "512m";
        private String cpuLimit = "1";
        private int pidsLimit = 128;
        private boolean readOnlyRootFs = false;
        private final Map<String, String> extraEnv = new LinkedHashMap<>();
        private Duration startupTimeout = Duration.ofSeconds(30);
        private CommandExecutor commandExecutor;

        private Builder(String image) {
            if (image == null || image.isBlank()) {
                throw new IllegalArgumentException("image must not be blank");
            }
            this.image = image.trim();
        }

        public Builder dockerBinary(String dockerBinary) {
            if (dockerBinary == null || dockerBinary.isBlank()) {
                throw new IllegalArgumentException("dockerBinary must not be blank");
            }
            this.dockerBinary = dockerBinary.trim();
            return this;
        }

        public Builder workspaceDir(String workspaceDir) {
            if (workspaceDir == null || !workspaceDir.startsWith("/") || workspaceDir.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("workspaceDir must be an absolute POSIX container path");
            }
            String trimmed = workspaceDir.length() > 1 && workspaceDir.endsWith("/")
                    ? workspaceDir.substring(0, workspaceDir.length() - 1)
                    : workspaceDir;
            this.workspaceDir = trimmed;
            return this;
        }

        public Builder networkAccess(boolean networkAccess) {
            this.networkAccess = networkAccess;
            return this;
        }

        public Builder memoryLimit(String memoryLimit) {
            this.memoryLimit = memoryLimit;
            return this;
        }

        public Builder cpuLimit(String cpuLimit) {
            this.cpuLimit = cpuLimit;
            return this;
        }

        public Builder pidsLimit(int pidsLimit) {
            if (pidsLimit <= 0) {
                throw new IllegalArgumentException("pidsLimit must be > 0");
            }
            this.pidsLimit = pidsLimit;
            return this;
        }

        public Builder readOnlyRootFs(boolean readOnlyRootFs) {
            this.readOnlyRootFs = readOnlyRootFs;
            return this;
        }

        public Builder extraEnv(Map<String, String> extraEnv) {
            this.extraEnv.clear();
            if (extraEnv != null) {
                extraEnv.forEach((k, v) -> {
                    Objects.requireNonNull(k, "env key");
                    Objects.requireNonNull(v, "env value");
                    this.extraEnv.put(k, v);
                });
            }
            return this;
        }

        public Builder startupTimeout(Duration startupTimeout) {
            this.startupTimeout = Objects.requireNonNull(startupTimeout, "startupTimeout");
            if (this.startupTimeout.isZero() || this.startupTimeout.isNegative()) {
                throw new IllegalArgumentException("startupTimeout must be positive");
            }
            return this;
        }

        Builder commandExecutor(CommandExecutor commandExecutor) {
            this.commandExecutor = Objects.requireNonNull(commandExecutor, "commandExecutor");
            return this;
        }

        public DockerSandbox build() {
            return new DockerSandbox(this);
        }
    }
}
