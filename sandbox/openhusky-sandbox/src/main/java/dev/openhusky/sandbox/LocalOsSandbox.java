package dev.openhusky.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Tier L2 OS-level sandbox wrapping command execution in Linux {@code bubblewrap (bwrap)}
 * or macOS {@code sandbox-exec} (Seatbelt SBPL), with {@link FallbackPolicy#FAIL_CLOSED} by default.
 * File operations delegate to an internal {@link LocalHostSandbox} with the same {@code toRealPath()} jail.
 */
public final class LocalOsSandbox implements AgentSandbox {

    public enum Capability {
        BUBBLEWRAP,
        SEATBELT,
        UNAVAILABLE
    }

    public enum FallbackPolicy {
        FAIL_CLOSED,
        ALLOW_HOST_FALLBACK
    }

    private static final Logger log = LoggerFactory.getLogger(LocalOsSandbox.class);
    private static final String MACOS_SANDBOX_EXEC = "/usr/bin/sandbox-exec";

    private final String id;
    private final LocalHostSandbox hostSandbox;
    private final Capability capability;
    private final FallbackPolicy fallbackPolicy;
    private final boolean networkAccess;
    private final List<Path> extraReadOnlyPaths;
    private final Map<String, String> defaultEnv;

    private LocalOsSandbox(Builder builder) {
        this.id = "os-" + UUID.randomUUID();
        this.hostSandbox = LocalHostSandbox.builder(builder.workspaceRoot)
                .deleteOnClose(builder.deleteOnClose)
                .defaultEnv(builder.defaultEnv)
                .build();
        this.capability = builder.capabilityOverride != null ? builder.capabilityOverride : detectCapability();
        this.fallbackPolicy = builder.fallbackPolicy;
        this.networkAccess = builder.networkAccess;
        this.extraReadOnlyPaths = resolveExtraPaths(builder.extraReadOnlyPaths);
        this.defaultEnv = Map.copyOf(builder.defaultEnv);
    }

    public static LocalOsSandbox of(Path workspaceRoot) {
        return builder(workspaceRoot).build();
    }

    public static LocalOsSandbox ephemeral() {
        try {
            Path tempDir = Files.createTempDirectory("openhusky-os-sandbox-");
            return builder(tempDir).deleteOnClose(true).build();
        } catch (IOException e) {
            throw new SandboxException("Failed to create ephemeral OS sandbox directory", e);
        }
    }

    public static Builder builder(Path workspaceRoot) {
        return new Builder(workspaceRoot);
    }

    public static Capability detectCapability() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            return probeBwrap() ? Capability.BUBBLEWRAP : Capability.UNAVAILABLE;
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return Files.isExecutable(Path.of(MACOS_SANDBOX_EXEC)) && probeSeatbelt()
                    ? Capability.SEATBELT
                    : Capability.UNAVAILABLE;
        }
        return Capability.UNAVAILABLE;
    }

    public Capability capability() {
        return capability;
    }

    public FallbackPolicy fallbackPolicy() {
        return fallbackPolicy;
    }

    public boolean networkAccess() {
        return networkAccess;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String backendType() {
        return "local-os";
    }

    @Override
    public String workspaceRoot() {
        return hostSandbox.workspaceRoot();
    }

    @Override
    public boolean supportsExec() {
        return true;
    }

    @Override
    public byte[] readBytes(String relativePath, int maxBytes) {
        return hostSandbox.readBytes(relativePath, maxBytes);
    }

    @Override
    public InputStream openReadStream(String relativePath) {
        return hostSandbox.openReadStream(relativePath);
    }

    @Override
    public void writeBytes(String relativePath, byte[] content) {
        hostSandbox.writeBytes(relativePath, content);
    }

    @Override
    public boolean exists(String relativePath) {
        return hostSandbox.exists(relativePath);
    }

    @Override
    public boolean delete(String relativePath) {
        return hostSandbox.delete(relativePath);
    }

    @Override
    public List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
        return hostSandbox.list(relativeDir, recursive, maxEntries);
    }

    @Override
    public ExecResult exec(ExecRequest request) {
        Objects.requireNonNull(request, "request");
        Path realWorkspace = hostSandbox.realRootPath();
        Path realCwd = SandboxPaths.ROOT.equals(request.workingDirectory())
                ? realWorkspace
                : SandboxPaths.resolveExisting(realWorkspace, realWorkspace, request.workingDirectory());
        if (!Files.isDirectory(realCwd)) {
            throw new SandboxException("Working directory is not a directory: " + request.workingDirectory());
        }

        Map<String, String> mergedEnv = LocalHostSandbox.mergeEnv(defaultEnv, request.env());
        return switch (capability) {
            case BUBBLEWRAP -> {
                List<String> cmd = buildBwrapCommand(
                        realWorkspace, realCwd, extraReadOnlyPaths, networkAccess, request.command());
                yield ProcessRunner.run(
                        cmd, realCwd, mergedEnv, request.timeout(), request.abortSignal(),
                        request.maxOutputBytes(), request.onOutputLine(), null);
            }
            case SEATBELT -> {
                Path realTmp = resolveRealTmpDir();
                String profile = buildSeatbeltProfile(realWorkspace, realTmp, extraReadOnlyPaths, networkAccess);
                List<String> cmd = List.of(MACOS_SANDBOX_EXEC, "-p", profile, "/bin/sh", "-c", request.command());
                yield ProcessRunner.run(
                        cmd, realCwd, mergedEnv, request.timeout(), request.abortSignal(),
                        request.maxOutputBytes(), request.onOutputLine(), null);
            }
            case UNAVAILABLE -> {
                if (fallbackPolicy == FallbackPolicy.ALLOW_HOST_FALLBACK) {
                    log.warn("OS sandbox unavailable; falling back to unsandboxed host execution (ALLOW_HOST_FALLBACK)");
                    yield hostSandbox.exec(request);
                }
                throw new SandboxException(
                        "OS sandbox unavailable (no bwrap or sandbox-exec detected) and fallbackPolicy is FAIL_CLOSED");
            }
        };
    }

    @Override
    public void close() {
        hostSandbox.close();
    }

    static List<String> buildBwrapCommand(
            Path realWorkspace,
            Path realCwd,
            List<Path> extraReadOnlyPaths,
            boolean networkAccess,
            String command
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add("bwrap");
        cmd.add("--ro-bind");
        cmd.add("/");
        cmd.add("/");
        cmd.add("--dev");
        cmd.add("/dev");
        cmd.add("--proc");
        cmd.add("/proc");
        cmd.add("--tmpfs");
        cmd.add("/tmp");

        if (extraReadOnlyPaths != null) {
            for (Path extra : extraReadOnlyPaths) {
                String p = extra.toString();
                cmd.add("--ro-bind");
                cmd.add(p);
                cmd.add(p);
            }
        }

        String ws = realWorkspace.toString();
        cmd.add("--bind");
        cmd.add(ws);
        cmd.add(ws);

        if (!networkAccess) {
            cmd.add("--unshare-net");
        }
        cmd.add("--die-with-parent");
        cmd.add("--chdir");
        cmd.add(realCwd.toString());
        cmd.add("--");
        cmd.add("/bin/sh");
        cmd.add("-c");
        cmd.add(command);
        return List.copyOf(cmd);
    }

    static String buildSeatbeltProfile(
            Path realWorkspace,
            Path realTmpDir,
            List<Path> extraReadOnlyPaths,
            boolean networkAccess
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("(version 1)\n");
        sb.append("(deny default)\n");
        sb.append("(allow process-exec)\n");
        sb.append("(allow process-fork)\n");
        sb.append("(allow sysctl-read)\n");
        sb.append("(allow file-read-metadata)\n");
        sb.append("(allow file-read-data (literal \"/\"))\n");
        sb.append("(allow file-read*\n");
        sb.append("  (subpath \"/usr\")\n");
        sb.append("  (subpath \"/bin\")\n");
        sb.append("  (subpath \"/sbin\")\n");
        sb.append("  (subpath \"/System\")\n");
        sb.append("  (subpath \"/Library\")\n");
        sb.append("  (subpath \"/opt\")\n");
        sb.append("  (subpath \"/private/var/db\")\n");
        sb.append("  (subpath \"/dev\")");
        if (extraReadOnlyPaths != null) {
            for (Path extra : extraReadOnlyPaths) {
                sb.append("\n  (subpath \"").append(escapeSbplString(extra.toString())).append("\")");
            }
        }
        sb.append(")\n");
        sb.append("(allow file-read* file-write*\n");
        sb.append("  (subpath \"").append(escapeSbplString(realWorkspace.toString())).append("\")\n");
        sb.append("  (subpath \"").append(escapeSbplString(realTmpDir.toString())).append("\"))\n");
        sb.append(networkAccess ? "(allow network*)\n" : "(deny network*)\n");
        return sb.toString();
    }

    static String escapeSbplString(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\0' -> throw new SandboxException("SBPL path must not contain null byte");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean probeBwrap() {
        try {
            Process p = new ProcessBuilder(
                    "bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "--", "/bin/true")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean probeSeatbelt() {
        try {
            Process p = new ProcessBuilder(
                    MACOS_SANDBOX_EXEC, "-p", "(version 1)(allow default)", "/usr/bin/true")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static List<Path> resolveExtraPaths(List<Path> rawPaths) {
        if (rawPaths == null || rawPaths.isEmpty()) {
            return List.of();
        }
        List<Path> resolved = new ArrayList<>(rawPaths.size());
        for (Path p : rawPaths) {
            Objects.requireNonNull(p, "extraReadOnlyPath");
            if (Files.exists(p)) {
                try {
                    resolved.add(p.toRealPath());
                } catch (IOException e) {
                    resolved.add(p.toAbsolutePath().normalize());
                }
            } else {
                resolved.add(p.toAbsolutePath().normalize());
            }
        }
        return List.copyOf(resolved);
    }

    private static Path resolveRealTmpDir() {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir", "/tmp"));
        try {
            return tmp.toRealPath();
        } catch (IOException e) {
            return tmp.toAbsolutePath().normalize();
        }
    }

    public static final class Builder {
        private final Path workspaceRoot;
        private boolean networkAccess = false;
        private FallbackPolicy fallbackPolicy = FallbackPolicy.FAIL_CLOSED;
        private boolean deleteOnClose = false;
        private List<Path> extraReadOnlyPaths = List.of();
        private final Map<String, String> defaultEnv = new LinkedHashMap<>();
        private Capability capabilityOverride;

        private Builder(Path workspaceRoot) {
            this.workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot");
        }

        public Builder networkAccess(boolean networkAccess) {
            this.networkAccess = networkAccess;
            return this;
        }

        public Builder fallbackPolicy(FallbackPolicy fallbackPolicy) {
            this.fallbackPolicy = Objects.requireNonNull(fallbackPolicy, "fallbackPolicy");
            return this;
        }

        public Builder deleteOnClose(boolean deleteOnClose) {
            this.deleteOnClose = deleteOnClose;
            return this;
        }

        public Builder extraReadOnlyPaths(List<Path> extraReadOnlyPaths) {
            this.extraReadOnlyPaths = extraReadOnlyPaths == null ? List.of() : List.copyOf(extraReadOnlyPaths);
            return this;
        }

        public Builder defaultEnv(Map<String, String> defaultEnv) {
            this.defaultEnv.clear();
            if (defaultEnv != null) {
                defaultEnv.forEach((k, v) -> {
                    Objects.requireNonNull(k, "env key");
                    Objects.requireNonNull(v, "env value");
                    this.defaultEnv.put(k, v);
                });
            }
            return this;
        }

        Builder capabilityOverride(Capability capabilityOverride) {
            this.capabilityOverride = capabilityOverride;
            return this;
        }

        public LocalOsSandbox build() {
            return new LocalOsSandbox(this);
        }
    }
}
