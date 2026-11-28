package io.github.huskyruntime.sandbox;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    /**
     * Opens a streaming {@link InputStream} for {@code relativePath} so large files can be read
     * line-by-line with bounded memory.
     */
    default InputStream openReadStream(String relativePath) {
        return new ByteArrayInputStream(readBytes(relativePath, Integer.MAX_VALUE));
    }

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
        List<PathMatcher> matchers = buildFileFilterMatchers(normalizedPattern);

        List<FileEntry> entries = list(baseDir, true, Integer.MAX_VALUE);
        List<FileEntry> matched = new ArrayList<>();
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
                matched.add(entry);
            }
        }
        matched.sort(Comparator.comparing(FileEntry::lastModified).reversed()
                .thenComparing(FileEntry::relativePath));
        int limit = Math.min(maxResults, matched.size());
        List<String> paths = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            paths.add(matched.get(i).relativePath());
        }
        return paths;
    }

    default List<GrepMatch> grep(String pattern, String relativePath, String fileGlob, int maxMatches) {
        GrepResult result = grep(pattern, relativePath, fileGlob, GrepOptions.of(maxMatches));
        List<GrepMatch> matches = new ArrayList<>(result.matchCount());
        for (GrepResult.GrepEntry entry : result.entries()) {
            if (entry.match()) {
                matches.add(new GrepMatch(entry.relativePath(), entry.lineNumber(), entry.lineText()));
            }
        }
        return matches;
    }

    default GrepResult grep(String pattern, String relativePath, String fileGlob, GrepOptions options) {
        if (pattern == null || pattern.isEmpty()) {
            throw new SandboxException("Grep pattern must not be empty");
        }
        Objects.requireNonNull(options, "options");
        String effectiveRegex = options.literal() ? Pattern.quote(pattern) : pattern;
        int flags = options.ignoreCase() ? (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE) : 0;
        final Pattern regex;
        try {
            regex = Pattern.compile(effectiveRegex, flags);
        } catch (PatternSyntaxException e) {
            throw new SandboxException("Invalid grep regex pattern: " + e.getMessage(), e);
        }

        String target = SandboxPaths.normalizeDirPath(relativePath);
        List<PathMatcher> globMatchers = (fileGlob != null && !fileGlob.isBlank())
                ? buildFileFilterMatchers(SandboxPaths.normalizeGlobPattern(fileGlob))
                : List.of();

        List<String> candidateFiles = resolveGrepTargetFiles(target, globMatchers);
        List<GrepResult.GrepEntry> entries = new ArrayList<>();
        int effectiveLimit = options.maxMatches();
        int contextValue = options.contextLines();

        int matchCount = 0;
        boolean limitHit = false;
        boolean matchLimitReached = false;
        String limitFile = null;
        int trailingContextEnd = 0;
        Matcher matcher = regex.matcher("");

        for (String filePath : candidateFiles) {
            List<String> lines;
            try {
                lines = readTextLinesForGrep(filePath);
            } catch (SandboxException ignored) {
                continue;
            }
            if (lines == null) {
                continue;
            }

            record BufferedLine(int lineNumber, String text) {}
            ArrayDeque<BufferedLine> beforeContext = contextValue > 0 ? new ArrayDeque<>(contextValue) : null;
            int trailingUntil = 0;

            for (int i = 0; i < lines.size(); i++) {
                int lineNumber = i + 1;
                String line = lines.get(i);
                boolean isMatch = matcher.reset(line).find();

                if (!limitHit) {
                    if (isMatch) {
                        if (beforeContext != null) {
                            while (!beforeContext.isEmpty()) {
                                BufferedLine ctx = beforeContext.pollFirst();
                                entries.add(new GrepResult.GrepEntry(filePath, ctx.lineNumber(), ctx.text(), false));
                            }
                        }
                        entries.add(new GrepResult.GrepEntry(filePath, lineNumber, line, true));
                        matchCount++;
                        trailingUntil = lineNumber + contextValue;
                        if (matchCount >= effectiveLimit) {
                            limitHit = true;
                            limitFile = filePath;
                            trailingContextEnd = lineNumber + contextValue;
                        }
                    } else if (lineNumber <= trailingUntil) {
                        entries.add(new GrepResult.GrepEntry(filePath, lineNumber, line, false));
                    } else if (beforeContext != null) {
                        if (beforeContext.size() >= contextValue) {
                            beforeContext.pollFirst();
                        }
                        beforeContext.addLast(new BufferedLine(lineNumber, line));
                    }
                } else {
                    boolean inWindow = filePath.equals(limitFile) && lineNumber <= trailingContextEnd;
                    if (inWindow) {
                        entries.add(new GrepResult.GrepEntry(filePath, lineNumber, line, false));
                    }
                    if (isMatch) {
                        matchLimitReached = true;
                    }
                    if (matchLimitReached && !(inWindow && lineNumber < trailingContextEnd)) {
                        return new GrepResult(entries, matchCount, true);
                    }
                }
            }
        }
        return new GrepResult(entries, matchCount, matchLimitReached);
    }

    ExecResult exec(ExecRequest request);

    @Override
    void close();

    private List<String> readTextLinesForGrep(String filePath) {
        try (InputStream rawIn = openReadStream(filePath)) {
            byte[] buf = new byte[8192];
            int totalBinaryChecked = 0;
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer inBuf = ByteBuffer.allocate(8192);
            CharBuffer outBuf = CharBuffer.allocate(8192);
            List<String> lines = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean sawAnyChar = false;
            boolean endedWithNewline = false;

            while (true) {
                int read = rawIn.read(buf);
                boolean eof = read == -1;
                if (!eof) {
                    int checkEnd = Math.min(read, Math.max(0, 8192 - totalBinaryChecked));
                    for (int i = 0; i < checkEnd; i++) {
                        if (buf[i] == 0) {
                            return null;
                        }
                    }
                    totalBinaryChecked += read;
                    if (inBuf.remaining() < read) {
                        ByteBuffer grown = ByteBuffer.allocate(Math.max(inBuf.capacity() * 2, inBuf.position() + read));
                        inBuf.flip();
                        grown.put(inBuf);
                        inBuf = grown;
                    }
                    inBuf.put(buf, 0, read);
                }

                inBuf.flip();
                while (true) {
                    outBuf.clear();
                    CoderResult cr = decoder.decode(inBuf, outBuf, eof);
                    if (cr.isError()) {
                        return null;
                    }
                    outBuf.flip();
                    while (outBuf.hasRemaining()) {
                        char c = outBuf.get();
                        sawAnyChar = true;
                        if (c == '\n') {
                            int len = current.length();
                            if (len > 0 && current.charAt(len - 1) == '\r') {
                                current.setLength(len - 1);
                            }
                            lines.add(current.toString());
                            current.setLength(0);
                            endedWithNewline = true;
                        } else {
                            current.append(c);
                            endedWithNewline = false;
                        }
                    }
                    if (!cr.isOverflow()) {
                        break;
                    }
                }
                inBuf.compact();

                if (eof) {
                    CoderResult flush = decoder.flush(outBuf);
                    if (flush.isError()) {
                        return null;
                    }
                    break;
                }
            }

            if (sawAnyChar && !endedWithNewline) {
                int len = current.length();
                if (len > 0 && current.charAt(len - 1) == '\r') {
                    current.setLength(len - 1);
                }
                lines.add(current.toString());
            }
            return lines;
        } catch (CharacterCodingException e) {
            return null;
        } catch (IOException e) {
            throw new SandboxException("Failed to read file '" + filePath + "': " + e.getMessage(), e);
        }
    }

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
}
