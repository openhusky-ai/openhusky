package io.github.huskyruntime.sandbox;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tier L0 ultra-lightweight virtual workspace backed by a {@link ConcurrentHashMap}.
 * Does not support command execution ({@link #supportsExec()} returns {@code false}).
 */
public final class InMemorySandbox implements AgentSandbox {

    private final String id;
    private final ConcurrentHashMap<String, byte[]> files = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> timestamps = new ConcurrentHashMap<>();

    public InMemorySandbox() {
        this("mem-" + UUID.randomUUID());
    }

    private InMemorySandbox(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        this.id = id;
    }

    public static InMemorySandbox create() {
        return new InMemorySandbox();
    }

    public static InMemorySandbox of(String id) {
        return new InMemorySandbox(id);
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String backendType() {
        return "in-memory";
    }

    @Override
    public String workspaceRoot() {
        return SandboxPaths.ROOT;
    }

    @Override
    public boolean supportsExec() {
        return false;
    }

    @Override
    public byte[] readBytes(String relativePath, int maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be > 0");
        }
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        byte[] data = files.get(norm);
        if (data == null) {
            throw new SandboxException("File not found: " + norm);
        }
        if (data.length > maxBytes) {
            throw new SandboxException("File '" + norm + "' exceeds maxBytes (" + data.length + " > " + maxBytes + ")");
        }
        return data.clone();
    }

    @Override
    public InputStream openReadStream(String relativePath) {
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        byte[] data = files.get(norm);
        if (data == null) {
            throw new SandboxException("File not found: " + norm);
        }
        return new ByteArrayInputStream(data);
    }

    @Override
    public void writeBytes(String relativePath, byte[] content) {
        Objects.requireNonNull(content, "content");
        String norm = SandboxPaths.normalizeRelativePath(relativePath);

        String dirPrefix = norm + "/";
        for (String existing : files.keySet()) {
            if (existing.startsWith(dirPrefix)) {
                throw new SandboxException("Cannot overwrite directory with file: " + norm);
            }
        }
        int slash = norm.indexOf('/');
        while (slash > 0) {
            String ancestor = norm.substring(0, slash);
            if (files.containsKey(ancestor)) {
                throw new SandboxException("Parent path is a file: " + ancestor);
            }
            slash = norm.indexOf('/', slash + 1);
        }

        files.put(norm, content.clone());
        timestamps.put(norm, Instant.now());
    }

    @Override
    public boolean exists(String relativePath) {
        String norm = SandboxPaths.normalizeDirPath(relativePath);
        if (SandboxPaths.ROOT.equals(norm) || files.containsKey(norm)) {
            return true;
        }
        String dirPrefix = norm + "/";
        for (String key : files.keySet()) {
            if (key.startsWith(dirPrefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean delete(String relativePath) {
        String norm = SandboxPaths.normalizeRelativePath(relativePath);
        if (files.remove(norm) != null) {
            timestamps.remove(norm);
            return true;
        }
        String dirPrefix = norm + "/";
        boolean deletedAny = false;
        for (String key : List.copyOf(files.keySet())) {
            if (key.startsWith(dirPrefix)) {
                if (files.remove(key) != null) {
                    timestamps.remove(key);
                    deletedAny = true;
                }
            }
        }
        return deletedAny;
    }

    @Override
    public List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be > 0");
        }
        String dir = SandboxPaths.normalizeDirPath(relativeDir);
        if (!SandboxPaths.ROOT.equals(dir) && files.containsKey(dir)) {
            return List.of();
        }

        String prefix = SandboxPaths.ROOT.equals(dir) ? "" : dir + "/";
        Map<String, FileEntry> sorted = new TreeMap<>();

        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String path = entry.getKey();
            if (!prefix.isEmpty() && !path.startsWith(prefix)) {
                continue;
            }
            String remainder = prefix.isEmpty() ? path : path.substring(prefix.length());
            Instant mtime = timestamps.getOrDefault(path, Instant.EPOCH);
            int slash = remainder.indexOf('/');
            if (slash < 0) {
                sorted.put(path, new FileEntry(path, entry.getValue().length, false, mtime));
            } else if (!recursive) {
                String childDir = prefix + remainder.substring(0, slash);
                sorted.putIfAbsent(childDir, new FileEntry(childDir, 0L, true, mtime));
            } else {
                int idx = slash;
                while (idx >= 0) {
                    String subDir = prefix + remainder.substring(0, idx);
                    sorted.putIfAbsent(subDir, new FileEntry(subDir, 0L, true, mtime));
                    idx = remainder.indexOf('/', idx + 1);
                }
                sorted.put(path, new FileEntry(path, entry.getValue().length, false, mtime));
            }
        }

        List<FileEntry> result = new ArrayList<>();
        for (FileEntry entry : sorted.values()) {
            result.add(entry);
            if (result.size() >= maxEntries) {
                break;
            }
        }
        return result;
    }

    @Override
    public ExecResult exec(ExecRequest request) {
        throw new SandboxException("InMemorySandbox does not support command execution");
    }

    @Override
    public void close() {
        files.clear();
        timestamps.clear();
    }
}
