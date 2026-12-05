package dev.openhusky.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Relative path normalization, remote POSIX workspace confinement, and {@code toRealPath()} jail helpers.
 */
public final class SandboxPaths {

    public static final String ROOT = ".";

    private SandboxPaths() {}

    public static String normalizeRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new SandboxException("Sandbox path must not be blank");
        }
        List<String> segments = validateAndSplit(rawPath);
        if (segments.isEmpty()) {
            throw new SandboxException("Sandbox file path must not point to workspace root: " + rawPath);
        }
        return String.join("/", segments);
    }

    public static String normalizeDirPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return ROOT;
        }
        List<String> segments = validateAndSplit(rawPath);
        return segments.isEmpty() ? ROOT : String.join("/", segments);
    }

    public static String normalizeGlobPattern(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new SandboxException("Glob pattern must not be blank");
        }
        if (pattern.indexOf('\0') >= 0) {
            throw new SandboxException("Glob pattern contains illegal null byte");
        }
        if (pattern.startsWith("/") || pattern.startsWith("\\")) {
            throw new SandboxException("Glob pattern must be relative: " + pattern);
        }
        if (pattern.indexOf('\\') >= 0) {
            throw new SandboxException("Glob pattern must use forward slashes: " + pattern);
        }
        String normalized = pattern;
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isBlank() || ".".equals(normalized)) {
            throw new SandboxException("Glob pattern must not be blank");
        }
        for (String seg : normalized.split("/", -1)) {
            if ("..".equals(seg)) {
                throw new SandboxException("Path traversal ('..') is not allowed in glob pattern: " + pattern);
            }
        }
        return normalized;
    }

    public static String join(String normalizedDir, String normalizedChild) {
        if (ROOT.equals(normalizedDir)) {
            return normalizedChild;
        }
        return normalizedDir + "/" + normalizedChild;
    }

    public static String parentDirOf(String normalizedPath) {
        int idx = normalizedPath.lastIndexOf('/');
        return idx < 0 ? ROOT : normalizedPath.substring(0, idx);
    }

    /**
     * Validates and normalizes an absolute POSIX workspace root (e.g. {@code /data/home} or {@code /workspace}).
     * Rejects null bytes, backslashes, relative paths, and any {@code ..} segment.
     */
    public static String normalizePosixRoot(String rawRoot) {
        if (rawRoot == null || rawRoot.isBlank()) {
            throw new SandboxException("Workspace root must not be blank");
        }
        if (rawRoot.indexOf('\0') >= 0) {
            throw new SandboxException("Workspace root contains illegal null byte");
        }
        if (rawRoot.indexOf('\\') >= 0) {
            throw new SandboxException("Workspace root must use forward slashes: " + rawRoot);
        }
        if (!rawRoot.startsWith("/")) {
            throw new SandboxException("Workspace root must be an absolute POSIX path: " + rawRoot);
        }
        String[] segments = rawRoot.split("/", -1);
        List<String> clean = new ArrayList<>(segments.length);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new SandboxException("Path traversal ('..') is not allowed in workspace root: " + rawRoot);
            }
            clean.add(seg);
        }
        return clean.isEmpty() ? "/" : "/" + String.join("/", clean);
    }

    /**
     * Resolves a relative file path strictly under {@code posixRoot}, rejecting workspace root and escapes.
     */
    public static String resolveRemoteFilePath(String posixRoot, String relativePath) {
        String root = normalizePosixRoot(posixRoot);
        String norm = normalizeRelativePath(relativePath);
        String resolved = "/".equals(root) ? "/" + norm : root + "/" + norm;
        if (!isConfinedPosixPath(root, resolved) || resolved.equals(root)) {
            throw new SandboxException("Path escapes workspace root: " + relativePath);
        }
        return resolved;
    }

    /**
     * Resolves a relative directory path (allowing {@code "."} or blank for the workspace root) strictly
     * under {@code posixRoot}.
     */
    public static String resolveRemoteDirPath(String posixRoot, String relativeDir) {
        String root = normalizePosixRoot(posixRoot);
        String norm = normalizeDirPath(relativeDir);
        if (ROOT.equals(norm)) {
            return root;
        }
        String resolved = "/".equals(root) ? "/" + norm : root + "/" + norm;
        if (!isConfinedPosixPath(root, resolved)) {
            throw new SandboxException("Path escapes workspace root: " + relativeDir);
        }
        return resolved;
    }

    /**
     * Returns {@code true} if {@code candidateAbsolutePath} is a clean absolute POSIX path strictly
     * equal to or contained within {@code posixRoot}.
     */
    public static boolean isConfinedPosixPath(String posixRoot, String candidateAbsolutePath) {
        if (candidateAbsolutePath == null || candidateAbsolutePath.isBlank()) {
            return false;
        }
        final String root;
        final String candidate;
        try {
            root = normalizePosixRoot(posixRoot);
            candidate = normalizePosixRoot(candidateAbsolutePath);
        } catch (SandboxException e) {
            return false;
        }
        if ("/".equals(root)) {
            return true;
        }
        return candidate.equals(root) || candidate.startsWith(root + "/");
    }

    static Path resolveExisting(Path realRoot, Path rootDir, String normalizedRel) {
        if (ROOT.equals(normalizedRel)) {
            return realRoot;
        }
        Path candidate = realRoot.resolve(normalizedRel);
        try {
            Path realTarget = candidate.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new SandboxException("Path escapes workspace root: " + normalizedRel);
            }
            return realTarget;
        } catch (NoSuchFileException e) {
            throw new SandboxException("Path does not exist: " + normalizedRel, e);
        } catch (IOException e) {
            throw new SandboxException("Failed to resolve path '" + normalizedRel + "': " + e.getMessage(), e);
        }
    }

    static Path resolveWritable(Path realRoot, Path rootDir, String normalizedRel) {
        Path target = realRoot.resolve(normalizedRel);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Path realTarget = target.toRealPath();
                if (!realTarget.startsWith(realRoot)) {
                    throw new SandboxException("Symlink target escapes workspace root: " + normalizedRel);
                }
                return realTarget;
            } catch (IOException e) {
                throw new SandboxException("Cannot write through invalid or broken symlink '" + normalizedRel + "'", e);
            }
        }

        Path ancestor = target.getParent();
        while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            throw new SandboxException("No existing ancestor within workspace root for: " + normalizedRel);
        }
        try {
            Path realAncestor = ancestor.toRealPath();
            if (!realAncestor.startsWith(realRoot)) {
                throw new SandboxException("Ancestor symlink escapes workspace root: " + normalizedRel);
            }
            if (!Files.isDirectory(realAncestor)) {
                throw new SandboxException("Parent path is not a directory: " + normalizedRel);
            }
            Path suffix = ancestor.relativize(target);
            return realAncestor.resolve(suffix);
        } catch (IOException e) {
            throw new SandboxException("Failed to resolve writable path '" + normalizedRel + "': " + e.getMessage(), e);
        }
    }

    static boolean isWithinRoot(Path realRoot, Path path) {
        try {
            return path.toRealPath().startsWith(realRoot);
        } catch (IOException e) {
            return false;
        }
    }

    private static List<String> validateAndSplit(String rawPath) {
        if (rawPath.indexOf('\0') >= 0) {
            throw new SandboxException("Sandbox path contains illegal null byte");
        }
        if (rawPath.startsWith("/") || rawPath.startsWith("\\")) {
            throw new SandboxException("Sandbox path must be relative: " + rawPath);
        }
        if (rawPath.indexOf('\\') >= 0) {
            throw new SandboxException("Sandbox path must use forward slashes: " + rawPath);
        }
        String[] segments = rawPath.split("/", -1);
        List<String> clean = new ArrayList<>(segments.length);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new SandboxException("Path traversal ('..') is not allowed in sandbox path: " + rawPath);
            }
            clean.add(seg);
        }
        return clean;
    }
}
