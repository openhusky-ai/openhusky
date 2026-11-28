package io.github.huskyruntime.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Package-private relative path normalization and {@code toRealPath()} jail helpers.
 */
final class SandboxPaths {

    static final String ROOT = ".";

    private SandboxPaths() {}

    static String normalizeRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new SandboxException("Sandbox path must not be blank");
        }
        List<String> segments = validateAndSplit(rawPath);
        if (segments.isEmpty()) {
            throw new SandboxException("Sandbox file path must not point to workspace root: " + rawPath);
        }
        return String.join("/", segments);
    }

    static String normalizeDirPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return ROOT;
        }
        List<String> segments = validateAndSplit(rawPath);
        return segments.isEmpty() ? ROOT : String.join("/", segments);
    }

    static String normalizeGlobPattern(String pattern) {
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

    static String join(String normalizedDir, String normalizedChild) {
        if (ROOT.equals(normalizedDir)) {
            return normalizedChild;
        }
        return normalizedDir + "/" + normalizedChild;
    }

    static String parentDirOf(String normalizedPath) {
        int idx = normalizedPath.lastIndexOf('/');
        return idx < 0 ? ROOT : normalizedPath.substring(0, idx);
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
