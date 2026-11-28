package io.github.huskyruntime.sandbox;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Unified Execution Plane SPI decoupling the Agent Control Plane ({@code husky-core}, {@code husky-skills})
 * from concrete isolation backends (L0 in-memory, L1 host, L2 OS sandbox, L3 Docker, L4 cloud).
 */
public interface AgentSandbox extends AutoCloseable {

    Set<String> DEFAULT_IGNORED_DIRS = Set.of(".git", "node_modules", "target", "build", ".idea");

    String id();

    String backendType();

    String workspaceRoot();

    boolean supportsExec();

    byte[] readBytes(String relativePath, int maxBytes);

    void writeBytes(String relativePath, byte[] content);

    boolean exists(String relativePath);

    boolean delete(String relativePath);

    List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries);

    /**
     * Mounts a flat map of relative file paths to byte payloads under {@code targetRelativeDir}.
     */
    default void mountFiles(String targetRelativeDir, Map<String, byte[]> files) {
        String targetDir = SandboxPaths.normalizeDirPath(targetRelativeDir);
        if (files == null || files.isEmpty()) {
            return;
        }
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String relFile = SandboxPaths.normalizeRelativePath(entry.getKey());
            String dest = SandboxPaths.join(targetDir, relFile);
            byte[] payload = entry.getValue() != null ? entry.getValue() : new byte[0];
            writeBytes(dest, payload);
        }
    }

    /**
     * Mounts named file bundles (such as {@code SkillRegistry#exportAllFiles()}) under {@code targetBaseDir/<bundleName>/}.
     */
    default void mountBundles(String targetBaseDir, Map<String, Map<String, byte[]>> bundles) {
        String baseDir = SandboxPaths.normalizeDirPath(targetBaseDir);
        if (bundles == null || bundles.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Map<String, byte[]>> bundle : bundles.entrySet()) {
            String bundleName = SandboxPaths.normalizeRelativePath(bundle.getKey());
            String bundleDir = SandboxPaths.join(baseDir, bundleName);
            mountFiles(bundleDir, bundle.getValue());
        }
    }

    default List<String> glob(String pattern, String relativeBaseDir, int maxResults) {
        if (maxResults <= 0) {
            throw new IllegalArgumentException("maxResults must be > 0");
        }
        String normalizedPattern = SandboxPaths.normalizeGlobPattern(pattern);
        String baseDir = SandboxPaths.normalizeDirPath(relativeBaseDir);
        List<PathMatcher> matchers = buildGlobMatchers(normalizedPattern);

        List<FileEntry> entries = list(baseDir, true, Integer.MAX_VALUE);
        List<String> matched = new ArrayList<>();
        for (FileEntry entry : entries) {
            if (entry.directory()) {
                continue;
            }
            String relToBase = relativizeToBase(entry.relativePath(), baseDir);
            if (relToBase == null || containsIgnoredDir(relToBase)) {
                continue;
            }
            Path candidate = Path.of(relToBase);
            if (matchesAny(matchers, candidate)) {
                matched.add(entry.relativePath());
                if (matched.size() >= maxResults) {
                    break;
                }
            }
        }
        return matched;
    }

    default List<GrepMatch> grep(String pattern, String relativePath, String fileGlob, int maxMatches) {
        if (pattern == null || pattern.isEmpty()) {
            throw new SandboxException("Grep pattern must not be empty");
        }
        if (maxMatches <= 0) {
            throw new IllegalArgumentException("maxMatches must be > 0");
        }
        final Pattern regex;
        try {
            regex = Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            throw new SandboxException("Invalid grep regex pattern: " + e.getMessage(), e);
        }

        String target = SandboxPaths.normalizeDirPath(relativePath);
        List<PathMatcher> globMatchers = (fileGlob != null && !fileGlob.isBlank())
                ? buildFileFilterMatchers(SandboxPaths.normalizeGlobPattern(fileGlob))
                : List.of();

        List<String> candidateFiles = resolveGrepTargetFiles(target, globMatchers);
        List<GrepMatch> matches = new ArrayList<>();
        int maxFileBytes = 1_048_576;

        for (String filePath : candidateFiles) {
            byte[] bytes;
            try {
                bytes = readBytes(filePath, maxFileBytes);
            } catch (SandboxException ignored) {
                continue;
            }
            if (isBinary(bytes)) {
                continue;
            }
            String text = decodeStrictUtf8(bytes);
            if (text == null) {
                continue;
            }
            Matcher matcher = regex.matcher("");
            int lineNum = 1;
            int lineStart = 0;
            int len = text.length();
            while (lineStart <= len) {
                int nl = text.indexOf('\n', lineStart);
                String line;
                if (nl < 0) {
                    if (lineStart == len && lineNum > 1) {
                        break;
                    }
                    line = text.substring(lineStart);
                    if (line.endsWith("\r")) {
                        line = line.substring(0, line.length() - 1);
                    }
                    if (!line.isEmpty() || lineNum == 1) {
                        if (matcher.reset(line).find()) {
                            matches.add(new GrepMatch(filePath, lineNum, line));
                            if (matches.size() >= maxMatches) {
                                return matches;
                            }
                        }
                    }
                    break;
                } else {
                    int end = (nl > lineStart && text.charAt(nl - 1) == '\r') ? nl - 1 : nl;
                    line = text.substring(lineStart, end);
                    if (matcher.reset(line).find()) {
                        matches.add(new GrepMatch(filePath, lineNum, line));
                        if (matches.size() >= maxMatches) {
                            return matches;
                        }
                    }
                    lineStart = nl + 1;
                    lineNum++;
                }
            }
        }
        return matches;
    }

    ExecResult exec(ExecRequest request);

    @Override
    void close();

    private List<String> resolveGrepTargetFiles(String target, List<PathMatcher> globMatchers) {
        List<String> files = new ArrayList<>();
        if (!SandboxPaths.ROOT.equals(target) && exists(target)) {
            String parent = SandboxPaths.parentDirOf(target);
            for (FileEntry entry : list(parent, false, Integer.MAX_VALUE)) {
                if (entry.relativePath().equals(target) && !entry.directory()) {
                    if (globMatchers.isEmpty() || matchesAny(globMatchers, Path.of(target))) {
                        files.add(target);
                    }
                    return files;
                }
            }
        }

        List<FileEntry> entries = list(target, true, Integer.MAX_VALUE);
        for (FileEntry entry : entries) {
            if (entry.directory()) {
                continue;
            }
            String relToBase = relativizeToBase(entry.relativePath(), target);
            if (relToBase == null || containsIgnoredDir(relToBase)) {
                continue;
            }
            if (globMatchers.isEmpty() || matchesAny(globMatchers, Path.of(relToBase))) {
                files.add(entry.relativePath());
            }
        }
        return files;
    }

    private static List<PathMatcher> buildGlobMatchers(String pattern) {
        FileSystem fs = FileSystems.getDefault();
        List<PathMatcher> matchers = new ArrayList<>(3);
        matchers.add(fs.getPathMatcher("glob:" + pattern));
        if (pattern.startsWith("**/")) {
            matchers.add(fs.getPathMatcher("glob:" + pattern.substring(3)));
        }
        if (pattern.contains("/**/")) {
            matchers.add(fs.getPathMatcher("glob:" + pattern.replace("/**/", "/")));
        }
        return matchers;
    }

    private static List<PathMatcher> buildFileFilterMatchers(String fileGlob) {
        if (!fileGlob.contains("/") && !fileGlob.startsWith("**/")) {
            return buildGlobMatchers("**/" + fileGlob);
        }
        return buildGlobMatchers(fileGlob);
    }

    private static boolean matchesAny(List<PathMatcher> matchers, Path path) {
        for (PathMatcher matcher : matchers) {
            if (matcher.matches(path)) {
                return true;
            }
        }
        return false;
    }

    private static String relativizeToBase(String relativePath, String baseDir) {
        if (SandboxPaths.ROOT.equals(baseDir)) {
            return relativePath;
        }
        String prefix = baseDir + "/";
        if (relativePath.startsWith(prefix)) {
            return relativePath.substring(prefix.length());
        }
        return null;
    }

    private static boolean containsIgnoredDir(String relToBase) {
        String[] segments = relToBase.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            if (DEFAULT_IGNORED_DIRS.contains(segments[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, 8192);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static String decodeStrictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
