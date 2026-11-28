package io.github.huskyruntime.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Tier L1 host-directory sandbox with strict {@code toRealPath()} jail enforcement
 * and JDK 21 {@link ProcessBuilder} execution.
 */
public final class LocalHostSandbox implements AgentSandbox {

    private static final Logger log = LoggerFactory.getLogger(LocalHostSandbox.class);

    private final String id;
    private final Path rootDir;
    private final Path realRoot;
    private final boolean deleteOnClose;
    private final Map<String, String> defaultEnv;
    private final List<String> shellCommandPrefix;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private LocalHostSandbox(Builder builder) {
        this.id = "host-" + UUID.randomUUID();
        this.rootDir = Objects.requireNonNull(builder.workspaceRoot, "workspaceRoot");
        if (!Files.isDirectory(rootDir)) {
            throw new SandboxException("Workspace root is not an existing directory: " + rootDir);
        }
        try {
            this.realRoot = rootDir.toRealPath();
        } catch (IOException e) {
            throw new SandboxException("Failed to resolve workspace root: " + rootDir, e);
        }
        this.deleteOnClose = builder.deleteOnClose;
        this.defaultEnv = Map.copyOf(builder.defaultEnv);
        this.shellCommandPrefix = builder.shellCommandPrefix != null
                ? List.copyOf(builder.shellCommandPrefix)
                : defaultShellPrefix();
    }

    public static LocalHostSandbox of(Path workspaceRoot) {
        return builder(workspaceRoot).build();
    }

    public static LocalHostSandbox ephemeral() {
        try {
            Path tempDir = Files.createTempDirectory("husky-sandbox-");
            return builder(tempDir).deleteOnClose(true).build();
        } catch (IOException e) {
            throw new SandboxException("Failed to create ephemeral workspace directory", e);
        }
    }

    public static Builder builder(Path workspaceRoot) {
        return new Builder(workspaceRoot);
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String backendType() {
        return "local-host";
    }

    @Override
    public String workspaceRoot() {
        return realRoot.toString();
    }

    Path realRootPath() {
        return realRoot;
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
        Path realTarget = SandboxPaths.resolveExisting(realRoot, rootDir, norm);
        if (!Files.isRegularFile(realTarget)) {
            throw new SandboxException("Not a regular file: " + norm);
        }
        try {
            long size = Files.size(realTarget);
            if (size > maxBytes) {
                throw new SandboxException("File '" + norm + "' exceeds maxBytes (" + size + " > " + maxBytes + ")");
            }
            return Files.readAllBytes(realTarget);
        } catch (IOException e) {
            throw new SandboxException("Failed to read file '" + norm + "': " + e.getMessage(), e);
        }
    }

    @Override
    public InputStream openReadStream(String relativePath) {
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        Path realTarget = SandboxPaths.resolveExisting(realRoot, rootDir, norm);
        if (!Files.isRegularFile(realTarget)) {
            throw new SandboxException("Not a regular file: " + norm);
        }
        try {
            return Files.newInputStream(realTarget);
        } catch (IOException e) {
            throw new SandboxException("Failed to open stream for '" + norm + "': " + e.getMessage(), e);
        }
    }

    @Override
    public void writeBytes(String relativePath, byte[] content) {
        Objects.requireNonNull(content, "content");
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        Path safeTarget = SandboxPaths.resolveWritable(realRoot, rootDir, norm);
        try {
            Path parent = safeTarget.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
                if (!parent.toRealPath().startsWith(realRoot)) {
                    throw new SandboxException("Parent directory escapes workspace root: " + norm);
                }
            }
            Path tempDir = parent != null ? parent : realRoot;
            Path tmp = Files.createTempFile(tempDir, ".husky-write-", ".tmp");
            try {
                Files.write(tmp, content);
                try {
                    Files.move(tmp, safeTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, safeTarget, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new SandboxException("Failed to write file '" + norm + "': " + e.getMessage(), e);
        }
    }

    @Override
    public boolean exists(String relativePath) {
        String norm = SandboxPaths.normalizeDirPath(relativePath);
        if (SandboxPaths.ROOT.equals(norm)) {
            return Files.isDirectory(realRoot);
        }
        Path candidate = realRoot.resolve(norm);
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            Path realTarget = candidate.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new SandboxException("Path escapes workspace root: " + norm);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public boolean delete(String relativePath) {
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        Path candidate = realRoot.resolve(norm);
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            Path parent = candidate.getParent();
            if (parent != null && !parent.toRealPath().startsWith(realRoot)) {
                throw new SandboxException("Path escapes workspace root: " + norm);
            }
            if (Files.isSymbolicLink(candidate)) {
                return Files.deleteIfExists(candidate);
            }
            Path realTarget = candidate.toRealPath();
            if (!realTarget.startsWith(realRoot) || realTarget.equals(realRoot)) {
                throw new SandboxException("Path escapes workspace root: " + norm);
            }
            if (Files.isDirectory(realTarget, LinkOption.NOFOLLOW_LINKS)) {
                deleteRecursively(realTarget);
                return true;
            }
            return Files.deleteIfExists(realTarget);
        } catch (IOException e) {
            throw new SandboxException("Failed to delete '" + norm + "': " + e.getMessage(), e);
        }
    }

    @Override
    public List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be > 0");
        }
        String norm = SandboxPaths.normalizeDirPath(relativeDir);
        Path dir;
        if (SandboxPaths.ROOT.equals(norm)) {
            dir = realRoot;
        } else {
            Path candidate = realRoot.resolve(norm);
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return List.of();
            }
            dir = SandboxPaths.resolveExisting(realRoot, rootDir, norm);
        }
        if (!Files.isDirectory(dir)) {
            return List.of();
        }

        int maxDepth = recursive ? Integer.MAX_VALUE : 1;
        List<FileEntry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dir, maxDepth)) {
            List<Path> paths = stream
                    .filter(p -> !p.equals(dir))
                    .filter(p -> SandboxPaths.isWithinRoot(realRoot, p))
                    .sorted(Comparator.comparing(p -> toRelSlash(realRoot, p)))
                    .limit(maxEntries)
                    .toList();
            for (Path p : paths) {
                try {
                    Path realP = p.toRealPath();
                    if (!realP.startsWith(realRoot)) {
                        continue;
                    }
                    boolean isDir = Files.isDirectory(realP);
                    long size = isDir ? 0L : Files.size(realP);
                    Instant mtime = Files.getLastModifiedTime(realP).toInstant();
                    entries.add(new FileEntry(toRelSlash(realRoot, p), size, isDir, mtime));
                } catch (NoSuchFileException ignored) {
                    // Skip transient files (e.g. SQLite journals or atomic-write temp files) deleted mid-walk
                }
            }
        } catch (IOException e) {
            throw new SandboxException("Failed to list directory '" + norm + "': " + e.getMessage(), e);
        }
        return entries;
    }

    @Override
    public ExecResult exec(ExecRequest request) {
        Objects.requireNonNull(request, "request");
        Path cwd = SandboxPaths.ROOT.equals(request.workingDirectory())
                ? realRoot
                : SandboxPaths.resolveExisting(realRoot, rootDir, request.workingDirectory());
        if (!Files.isDirectory(cwd)) {
            throw new SandboxException("Working directory is not a directory: " + request.workingDirectory());
        }

        List<String> command = new ArrayList<>(shellCommandPrefix.size() + 1);
        command.addAll(shellCommandPrefix);
        command.add(request.command());

        Map<String, String> mergedEnv = mergeEnv(defaultEnv, request.env());
        return ProcessRunner.run(
                command,
                cwd,
                mergedEnv,
                request.timeout(),
                request.abortSignal(),
                request.maxOutputBytes(),
                request.onOutputLine(),
                null
        );
    }

    @Override
    public void close() {
        if (deleteOnClose && closed.compareAndSet(false, true)) {
            try {
                if (Files.exists(realRoot)) {
                    deleteRecursively(realRoot);
                }
            } catch (Exception e) {
                log.warn("Failed to clean up ephemeral sandbox directory '{}': {}", realRoot, e.getMessage());
            }
        }
    }

    static Map<String, String> mergeEnv(Map<String, String> defaults, Map<String, String> overrides) {
        if (defaults.isEmpty() && overrides.isEmpty()) {
            return Map.of();
        }
        Map<String, String> merged = new LinkedHashMap<>(defaults);
        merged.putAll(overrides);
        return merged;
    }

    private static String toRelSlash(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static List<String> defaultShellPrefix() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return List.of("cmd.exe", "/c");
        }
        return List.of("/bin/sh", "-c");
    }

    private static void deleteRecursively(Path target) throws IOException {
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static final class Builder {
        private final Path workspaceRoot;
        private boolean deleteOnClose = false;
        private final Map<String, String> defaultEnv = new LinkedHashMap<>();
        private List<String> shellCommandPrefix;

        private Builder(Path workspaceRoot) {
            this.workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot");
        }

        public Builder deleteOnClose(boolean deleteOnClose) {
            this.deleteOnClose = deleteOnClose;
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

        public Builder shellCommandPrefix(List<String> shellCommandPrefix) {
            if (shellCommandPrefix == null || shellCommandPrefix.isEmpty()) {
                throw new IllegalArgumentException("shellCommandPrefix must not be empty");
            }
            this.shellCommandPrefix = List.copyOf(shellCommandPrefix);
            return this;
        }

        public LocalHostSandbox build() {
            return new LocalHostSandbox(this);
        }
    }
}
