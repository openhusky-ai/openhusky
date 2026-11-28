package io.github.huskyruntime.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Exposes up to 6 core {@link AgentTool} primitives backed by an {@link AgentSandbox}:
 * {@code read_file}, {@code glob_files}, {@code grep_files}, {@code write_file},
 * {@code edit_file}, and {@code shell_exec}.
 */
public final class SandboxToolkit {

    public static final int DEFAULT_MAX_READ_BYTES = 131_072;
    public static final int DEFAULT_MAX_WRITE_BYTES = 1_048_576;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = OutputTruncator.DEFAULT_MAX_BYTES;
    public static final Duration DEFAULT_EXEC_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration DEFAULT_MAX_EXEC_TIMEOUT = Duration.ofSeconds(300);

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final long PROGRESS_THROTTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    private SandboxToolkit() {}

    public static List<AgentTool> tools(AgentSandbox sandbox) {
        return builder(sandbox).build();
    }

    public static List<AgentTool> readOnlyTools(AgentSandbox sandbox) {
        return builder(sandbox).enableExec(false).enableWrites(false).build();
    }

    public static Builder builder(AgentSandbox sandbox) {
        return new Builder(sandbox);
    }

    public static final class Builder {
        private final AgentSandbox sandbox;
        private boolean enableExec;
        private boolean enableWrites = true;
        private int maxReadBytes = DEFAULT_MAX_READ_BYTES;
        private int maxWriteBytes = DEFAULT_MAX_WRITE_BYTES;
        private int maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES;
        private Duration defaultExecTimeout = DEFAULT_EXEC_TIMEOUT;
        private Duration maxExecTimeout = DEFAULT_MAX_EXEC_TIMEOUT;

        private Builder(AgentSandbox sandbox) {
            this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
            this.enableExec = sandbox.supportsExec();
        }

        public Builder enableExec(boolean enableExec) {
            this.enableExec = enableExec;
            return this;
        }

        public Builder enableWrites(boolean enableWrites) {
            this.enableWrites = enableWrites;
            return this;
        }

        public Builder maxReadBytes(int maxReadBytes) {
            if (maxReadBytes <= 0) {
                throw new IllegalArgumentException("maxReadBytes must be > 0");
            }
            this.maxReadBytes = maxReadBytes;
            return this;
        }

        public Builder maxWriteBytes(int maxWriteBytes) {
            if (maxWriteBytes <= 0) {
                throw new IllegalArgumentException("maxWriteBytes must be > 0");
            }
            this.maxWriteBytes = maxWriteBytes;
            return this;
        }

        public Builder maxOutputBytes(int maxOutputBytes) {
            if (maxOutputBytes <= 0) {
                throw new IllegalArgumentException("maxOutputBytes must be > 0");
            }
            this.maxOutputBytes = maxOutputBytes;
            return this;
        }

        public Builder defaultExecTimeout(Duration defaultExecTimeout) {
            this.defaultExecTimeout = Objects.requireNonNull(defaultExecTimeout, "defaultExecTimeout");
            if (this.defaultExecTimeout.isZero() || this.defaultExecTimeout.isNegative()) {
                throw new IllegalArgumentException("defaultExecTimeout must be positive");
            }
            return this;
        }

        public Builder maxExecTimeout(Duration maxExecTimeout) {
            this.maxExecTimeout = Objects.requireNonNull(maxExecTimeout, "maxExecTimeout");
            if (this.maxExecTimeout.isZero() || this.maxExecTimeout.isNegative()) {
                throw new IllegalArgumentException("maxExecTimeout must be positive");
            }
            return this;
        }

        public List<AgentTool> build() {
            Duration effectiveDefault = defaultExecTimeout.compareTo(maxExecTimeout) > 0
                    ? maxExecTimeout
                    : defaultExecTimeout;
            List<AgentTool> result = new ArrayList<>(6);
            result.add(new ReadFileTool(sandbox, maxReadBytes));
            result.add(new GlobFilesTool(sandbox));
            result.add(new GrepFilesTool(sandbox));
            if (enableWrites) {
                result.add(new WriteFileTool(sandbox, maxWriteBytes));
                result.add(new EditFileTool(sandbox, Math.max(maxReadBytes, maxWriteBytes), maxWriteBytes));
            }
            if (sandbox.supportsExec() && enableExec) {
                result.add(new ShellExecTool(sandbox, maxOutputBytes, effectiveDefault, maxExecTimeout));
            }
            return List.copyOf(result);
        }
    }

    public static final class ReadFileTool implements AgentTool {

        private static final ToolSpec SPEC = buildSpec();

        private final AgentSandbox sandbox;
        @SuppressWarnings("unused")
        private final int maxReadBytes;

        ReadFileTool(AgentSandbox sandbox, int maxReadBytes) {
            this.sandbox = sandbox;
            this.maxReadBytes = maxReadBytes;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String path = optionalNonBlankString(arguments, "path");
            if (path == null) {
                return ToolResult.error("Missing required argument: path");
            }
            Integer rawOffset = optionalIntBoxed(arguments, "offset");
            if (rawOffset == null) {
                rawOffset = optionalIntBoxed(arguments, "start_line");
            }
            int startLine = Math.max(1, rawOffset != null ? rawOffset : 1);
            Integer rawLimit = optionalIntBoxed(arguments, "limit");
            Integer userLimit = rawLimit != null ? Math.max(1, rawLimit) : null;

            final StreamSelection selection;
            try {
                selection = selectLinesFromStream(path, startLine - 1, userLimit);
            } catch (BinaryFileException e) {
                return ToolResult.error("Cannot read binary file: '" + path + "'");
            } catch (CharacterCodingException e) {
                return ToolResult.error("File '" + path + "' is not valid UTF-8 text");
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            int totalLines = selection.totalLines();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("path", path);
            details.put("totalLines", totalLines);

            if (totalLines == 0) {
                details.put("startLine", 1);
                details.put("endLine", 0);
                details.put("truncated", false);
                details.put("truncatedBy", null);
                details.put("firstLineExceedsLimit", false);
                return ToolResult.okWithDetails("(empty file)", details);
            }
            if (startLine > totalLines) {
                details.put("startLine", startLine);
                details.put("endLine", totalLines);
                details.put("truncated", false);
                details.put("truncatedBy", null);
                details.put("firstLineExceedsLimit", false);
                return ToolResult.error("Offset " + startLine + " is beyond end of file (" + totalLines + " lines total)", details);
            }

            List<String> stored = selection.storedLines();
            int fromIdx = startLine - 1;
            int maxDisplayedLineNum = fromIdx + Math.min(OutputTruncator.DEFAULT_MAX_LINES, stored.size());
            int numWidth = Math.max(3, String.valueOf(maxDisplayedLineNum).length());
            String fmt = "%" + numWidth + "d | %s";

            List<String> formattedLines = new ArrayList<>(stored.size());
            for (int i = 0; i < stored.size(); i++) {
                formattedLines.add(String.format(fmt, startLine + i, stored.get(i)));
            }

            OutputTruncator.TruncationResult truncation = OutputTruncator.truncateHead(
                    String.join("\n", formattedLines),
                    OutputTruncator.DEFAULT_MAX_LINES,
                    OutputTruncator.DEFAULT_MAX_BYTES
            );

            int endLine = truncation.firstLineExceedsLimit() ? 0 : (startLine + truncation.outputLines() - 1);
            details.put("startLine", startLine);
            details.put("endLine", endLine);
            details.put("truncated", truncation.truncated());
            details.put("truncatedBy", truncation.truncatedBy());
            details.put("firstLineExceedsLimit", truncation.firstLineExceedsLimit());

            String outputText;
            if (truncation.firstLineExceedsLimit()) {
                int firstFormattedBytes = formattedLines.isEmpty() ? 0 : OutputTruncator.utf8Length(formattedLines.getFirst());
                long displayBytes = Math.max(selection.firstLineRawBytes(), firstFormattedBytes);
                outputText = "[Line " + startLine + " is " + OutputTruncator.formatSize(displayBytes)
                        + ", exceeds " + OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES)
                        + " limit. Use shell_exec or a narrower slice to inspect this line.]";
            } else if (truncation.truncated()) {
                int nextOffset = endLine + 1;
                if ("lines".equals(truncation.truncatedBy())) {
                    outputText = truncation.content() + "\n\n[Showing lines " + startLine + "-" + endLine
                            + " of " + totalLines + ". Use offset=" + nextOffset + " to continue.]";
                } else {
                    outputText = truncation.content() + "\n\n[Showing lines " + startLine + "-" + endLine
                            + " of " + totalLines + " (" + OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES)
                            + " limit). Use offset=" + nextOffset + " to continue.]";
                }
            } else if (userLimit != null && endLine < totalLines) {
                int remaining = totalLines - endLine;
                int nextOffset = endLine + 1;
                outputText = truncation.content() + "\n\n[" + remaining
                        + " more lines in file. Use offset=" + nextOffset + " to continue.]";
            } else {
                outputText = truncation.content();
            }

            return ToolResult.okWithDetails(outputText, details);
        }

        private record StreamSelection(List<String> storedLines, int totalLines, long firstLineRawBytes) {}

        private static final class BinaryFileException extends RuntimeException {}

        private StreamSelection selectLinesFromStream(String path, int startIdx, Integer userLimit)
                throws BinaryFileException, CharacterCodingException {
            long endIdxExclusive = userLimit == null ? Long.MAX_VALUE : (long) startIdx + userLimit;
            int lineCapWithSentinel = OutputTruncator.DEFAULT_MAX_LINES + 1;
            int byteCapWithMargin = OutputTruncator.DEFAULT_MAX_BYTES + 4096;

            List<String> storedLines = new ArrayList<>();
            int storedApproxBytes = 0;
            boolean storedPastCaps = false;
            long firstLineRawBytes = 0;

            int lineIndex = 0;
            boolean sawAnyChar = false;
            boolean endedWithNewline = false;

            StringBuilder lineBuf = new StringBuilder();
            int lineBufUtf8Bytes = 0;
            long currentLineRawBytes = 0;

            try (InputStream rawIn = sandbox.openReadStream(path)) {
                byte[] chunk = new byte[8192];
                int binaryChecked = 0;
                CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
                ByteBuffer inBuf = ByteBuffer.allocate(8192);
                CharBuffer outBuf = CharBuffer.allocate(8192);

                while (true) {
                    int read = rawIn.read(chunk);
                    boolean eof = read == -1;
                    if (!eof) {
                        int checkEnd = Math.min(read, Math.max(0, 8192 - binaryChecked));
                        for (int i = 0; i < checkEnd; i++) {
                            if (chunk[i] == 0) {
                                throw new BinaryFileException();
                            }
                        }
                        binaryChecked += read;
                        if (inBuf.remaining() < read) {
                            ByteBuffer grown = ByteBuffer.allocate(Math.max(inBuf.capacity() * 2, inBuf.position() + read));
                            inBuf.flip();
                            grown.put(inBuf);
                            inBuf = grown;
                        }
                        inBuf.put(chunk, 0, read);
                    }

                    inBuf.flip();
                    while (true) {
                        outBuf.clear();
                        CoderResult cr = decoder.decode(inBuf, outBuf, eof);
                        if (cr.isMalformed() || cr.isUnmappable()) {
                            cr.throwException();
                        }
                        outBuf.flip();
                        while (outBuf.hasRemaining()) {
                            char c = outBuf.get();
                            sawAnyChar = true;
                            if (c == '\n') {
                                boolean selected = lineIndex >= startIdx && lineIndex < endIdxExclusive;
                                if (selected && !storedPastCaps) {
                                    int len = lineBuf.length();
                                    if (len > 0 && lineBuf.charAt(len - 1) == '\r') {
                                        lineBuf.setLength(len - 1);
                                        currentLineRawBytes = Math.max(0L, currentLineRawBytes - 1L);
                                    }
                                    if (storedLines.isEmpty()) {
                                        firstLineRawBytes = currentLineRawBytes;
                                    }
                                    String finished = lineBuf.toString();
                                    storedApproxBytes += OutputTruncator.utf8Length(finished) + (storedLines.isEmpty() ? 0 : 1);
                                    storedLines.add(finished);
                                    if (storedLines.size() >= lineCapWithSentinel || storedApproxBytes > byteCapWithMargin) {
                                        storedPastCaps = true;
                                    }
                                }
                                lineBuf.setLength(0);
                                lineBufUtf8Bytes = 0;
                                currentLineRawBytes = 0;
                                lineIndex++;
                                endedWithNewline = true;
                            } else {
                                endedWithNewline = false;
                                boolean selected = lineIndex >= startIdx && lineIndex < endIdxExclusive;
                                if (selected && !storedPastCaps) {
                                    int charBytes = utf8CharBytes(c);
                                    currentLineRawBytes += charBytes;
                                    if (lineBufUtf8Bytes <= OutputTruncator.DEFAULT_MAX_BYTES + 256) {
                                        lineBuf.append(c);
                                        lineBufUtf8Bytes += charBytes;
                                    }
                                }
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
                            flush.throwException();
                        }
                        break;
                    }
                }
            } catch (CharacterCodingException e) {
                throw e;
            } catch (IOException e) {
                throw new SandboxException("Failed to read file '" + path + "': " + e.getMessage(), e);
            }

            if (sawAnyChar && !endedWithNewline) {
                boolean selected = lineIndex >= startIdx && lineIndex < endIdxExclusive;
                if (selected && !storedPastCaps) {
                    int len = lineBuf.length();
                    if (len > 0 && lineBuf.charAt(len - 1) == '\r') {
                        lineBuf.setLength(len - 1);
                        currentLineRawBytes = Math.max(0L, currentLineRawBytes - 1L);
                    }
                    if (storedLines.isEmpty()) {
                        firstLineRawBytes = currentLineRawBytes;
                    }
                    storedLines.add(lineBuf.toString());
                }
                lineIndex++;
            }

            int totalLines = sawAnyChar ? lineIndex : 0;
            return new StreamSelection(storedLines, totalLines, firstLineRawBytes);
        }

        private static int utf8CharBytes(char c) {
            if (c < 0x80) {
                return 1;
            }
            if (c < 0x800) {
                return 2;
            }
            if (Character.isSurrogate(c)) {
                return 2;
            }
            return 3;
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Relative path to the UTF-8 text file inside the sandbox workspace.");
            props.putObject("offset")
                    .put("type", "integer")
                    .put("description", "1-based line number to start reading from (default: 1).");
            props.putObject("start_line")
                    .put("type", "integer")
                    .put("description", "Backward-compatible alias for offset (1-based line number).");
            props.putObject("limit")
                    .put("type", "integer")
                    .put("description", "Maximum number of lines to read (default: up to 2000 lines or 50KB).");
            ArrayNode req = schema.putArray("required");
            req.add("path");
            return new ToolSpec(
                    "read_file",
                    "Read a UTF-8 text file from the sandbox workspace and return 1-based line-numbered content (supports offset/limit pagination with 2000-line / 50KB truncation).",
                    schema
            );
        }
    }

    public static final class GlobFilesTool implements AgentTool {

        private static final int DEFAULT_LIMIT = 1000;
        private static final ToolSpec SPEC = buildSpec();

        private final AgentSandbox sandbox;

        GlobFilesTool(AgentSandbox sandbox) {
            this.sandbox = sandbox;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String pattern = optionalNonBlankString(arguments, "pattern");
            if (pattern == null) {
                return ToolResult.error("Missing required argument: pattern");
            }
            String basePath = optionalNonBlankString(arguments, "path");
            if (basePath == null) {
                basePath = SandboxPaths.ROOT;
            }
            Integer rawLimit = optionalIntBoxed(arguments, "limit");
            if (rawLimit == null) {
                rawLimit = optionalIntBoxed(arguments, "max_results");
            }
            int effectiveLimit = Math.max(1, rawLimit != null ? rawLimit : DEFAULT_LIMIT);

            try {
                List<String> matches = sandbox.glob(pattern, basePath, effectiveLimit + 1);
                boolean resultLimitReached = matches.size() > effectiveLimit;
                List<String> shown = resultLimitReached ? matches.subList(0, effectiveLimit) : matches;

                Map<String, Object> details = new LinkedHashMap<>();
                details.put("pattern", pattern);
                details.put("path", basePath);
                details.put("count", shown.size());

                if (shown.isEmpty()) {
                    return ToolResult.okWithDetails("No files found matching pattern", details);
                }

                String rawOutput = String.join("\n", shown);
                OutputTruncator.TruncationResult truncation = OutputTruncator.truncateHead(
                        rawOutput,
                        Integer.MAX_VALUE,
                        OutputTruncator.DEFAULT_MAX_BYTES
                );

                String resultOutput = truncation.content();
                List<String> notices = new ArrayList<>();
                if (resultLimitReached) {
                    notices.add(effectiveLimit + " results limit reached. Use limit=" + (effectiveLimit * 2) + " for more, or refine pattern");
                    details.put("resultLimitReached", effectiveLimit);
                }
                if (truncation.truncated()) {
                    notices.add(OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES) + " limit reached");
                    details.put("truncated", true);
                    details.put("truncationBytes", truncation.outputBytes());
                }
                if (!notices.isEmpty()) {
                    resultOutput += "\n\n[" + String.join(". ", notices) + "]";
                }
                return ToolResult.okWithDetails(resultOutput, details);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("pattern")
                    .put("type", "string")
                    .put("description", "Glob pattern relative to search directory, e.g. 'src/**/*.java'. Without '/', e.g. '*.java', matches file names at any depth.");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Optional relative base directory (default: '.').");
            props.putObject("limit")
                    .put("type", "integer")
                    .put("description", "Maximum number of results (default: 1000).");
            props.putObject("max_results")
                    .put("type", "integer")
                    .put("description", "Backward-compatible alias for limit.");
            ArrayNode req = schema.putArray("required");
            req.add("pattern");
            return new ToolSpec(
                    "glob_files",
                    "Find files (not directories) matching a glob pattern inside the sandbox workspace, sorted by modification time descending.",
                    schema
            );
        }
    }

    public static final class GrepFilesTool implements AgentTool {

        private static final int DEFAULT_LIMIT = 100;
        private static final ToolSpec SPEC = buildSpec();

        private final AgentSandbox sandbox;

        GrepFilesTool(AgentSandbox sandbox) {
            this.sandbox = sandbox;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String pattern = optionalRawString(arguments, "pattern");
            if (pattern == null || pattern.isEmpty()) {
                return ToolResult.error("Missing required argument: pattern");
            }
            String basePath = optionalNonBlankString(arguments, "path");
            if (basePath == null) {
                basePath = SandboxPaths.ROOT;
            }
            String fileGlob = optionalNonBlankString(arguments, "glob");
            boolean ignoreCase = optionalBooleanAny(arguments, false, "ignore_case", "ignoreCase", "case_insensitive");
            boolean literal = optionalBoolean(arguments, "literal", false);

            Integer rawContext = optionalIntBoxed(arguments, "context");
            if (rawContext == null) {
                rawContext = optionalIntBoxed(arguments, "context_lines");
            }
            int contextLines = Math.max(0, rawContext != null ? rawContext : 0);

            Integer rawLimit = optionalIntBoxed(arguments, "limit");
            if (rawLimit == null) {
                rawLimit = optionalIntBoxed(arguments, "max_matches");
            }
            int effectiveLimit = Math.max(1, rawLimit != null ? rawLimit : DEFAULT_LIMIT);

            GrepOptions options = GrepOptions.builder()
                    .ignoreCase(ignoreCase)
                    .literal(literal)
                    .contextLines(contextLines)
                    .maxMatches(effectiveLimit)
                    .build();

            try {
                GrepResult result = sandbox.grep(pattern, basePath, fileGlob, options);
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("pattern", pattern);
                details.put("path", basePath);
                details.put("literal", literal);
                details.put("ignoreCase", ignoreCase);
                details.put("context", contextLines);
                details.put("matchCount", result.matchCount());

                if (result.matchCount() == 0) {
                    return ToolResult.okWithDetails("No matches found", details);
                }

                boolean linesTruncated = false;
                List<String> formatted = new ArrayList<>(result.entries().size());
                for (GrepResult.GrepEntry entry : result.entries()) {
                    OutputTruncator.LineTruncation lt = OutputTruncator.truncateLine(entry.lineText());
                    if (lt.wasTruncated()) {
                        linesTruncated = true;
                    }
                    String line = entry.match()
                            ? entry.relativePath() + ":" + entry.lineNumber() + ": " + lt.text()
                            : entry.relativePath() + "-" + entry.lineNumber() + "- " + lt.text();
                    formatted.add(line);
                }

                OutputTruncator.TruncationResult truncation = OutputTruncator.truncateHead(
                        String.join("\n", formatted),
                        Integer.MAX_VALUE,
                        OutputTruncator.DEFAULT_MAX_BYTES
                );

                String output = truncation.content();
                List<String> notices = new ArrayList<>();
                if (result.matchLimitReached()) {
                    notices.add(effectiveLimit + " matches limit reached. Use limit=" + (effectiveLimit * 2) + " for more, or refine pattern");
                    details.put("matchLimitReached", effectiveLimit);
                }
                if (truncation.truncated()) {
                    notices.add(OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES) + " limit reached");
                    details.put("truncated", true);
                    details.put("truncationBytes", truncation.outputBytes());
                }
                if (linesTruncated) {
                    notices.add("Some lines truncated to " + OutputTruncator.GREP_MAX_LINE_LENGTH + " chars. Use read_file tool to see full lines");
                    details.put("linesTruncated", true);
                }
                if (!notices.isEmpty()) {
                    output += "\n\n[" + String.join(". ", notices) + "]";
                }
                return ToolResult.okWithDetails(output, details);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("pattern")
                    .put("type", "string")
                    .put("description", "Regular expression (or literal string when literal=true) to search for.");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Optional relative file or directory path (default: '.').");
            props.putObject("glob")
                    .put("type", "string")
                    .put("description", "Optional file filter glob such as '*.java' or 'src/**/*.java'.");
            props.putObject("ignore_case")
                    .put("type", "boolean")
                    .put("description", "Case-insensitive search (default: false).");
            props.putObject("literal")
                    .put("type", "boolean")
                    .put("description", "When true, treats pattern as a literal substring instead of regex (default: false).");
            props.putObject("context")
                    .put("type", "integer")
                    .put("description", "Number of lines to show before and after each match (default: 0).");
            props.putObject("limit")
                    .put("type", "integer")
                    .put("description", "Maximum matches to return (default: 100).");
            props.putObject("max_matches")
                    .put("type", "integer")
                    .put("description", "Backward-compatible alias for limit.");
            ArrayNode req = schema.putArray("required");
            req.add("pattern");
            return new ToolSpec(
                    "grep_files",
                    "Search UTF-8 text files inside the sandbox workspace with a regular expression (or literal substring when literal=true). Returns matching lines with 1-based line numbers and optional context.",
                    schema
            );
        }
    }

    public static final class WriteFileTool implements AgentTool {

        private static final ToolSpec SPEC = buildSpec();

        private final AgentSandbox sandbox;
        private final int maxWriteBytes;

        WriteFileTool(AgentSandbox sandbox, int maxWriteBytes) {
            this.sandbox = sandbox;
            this.maxWriteBytes = maxWriteBytes;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String path = optionalNonBlankString(arguments, "path");
            if (path == null) {
                return ToolResult.error("Missing required argument: path");
            }
            String content = optionalRawString(arguments, "content");
            if (content == null) {
                return ToolResult.error("Missing required argument: content");
            }
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > maxWriteBytes) {
                return ToolResult.error("Content exceeds maxWriteBytes (" + bytes.length + " > " + maxWriteBytes + ")");
            }
            try {
                sandbox.writeBytes(path, bytes);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            int lines = splitLines(content).size();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("path", path);
            details.put("bytes", bytes.length);
            details.put("lines", lines);
            return ToolResult.okWithDetails(
                    "Wrote " + bytes.length + " bytes (" + lines + " lines) to '" + path + "'.",
                    details);
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Relative file path inside the sandbox workspace.");
            props.putObject("content")
                    .put("type", "string")
                    .put("description", "Full UTF-8 text content to write.");
            ArrayNode req = schema.putArray("required");
            req.add("path");
            req.add("content");
            return new ToolSpec(
                    "write_file",
                    "Create or fully replace a UTF-8 text file in the sandbox workspace, creating parent directories automatically. Read an existing file before overwriting and prefer edit_file for targeted changes.",
                    schema
            );
        }
    }

    public static final class EditFileTool implements AgentTool {

        private static final ToolSpec SPEC = buildSpec();

        private final AgentSandbox sandbox;
        private final int maxReadBytes;
        private final int maxWriteBytes;

        EditFileTool(AgentSandbox sandbox, int maxReadBytes, int maxWriteBytes) {
            this.sandbox = sandbox;
            this.maxReadBytes = maxReadBytes;
            this.maxWriteBytes = maxWriteBytes;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String path = optionalNonBlankString(arguments, "path");
            if (path == null) {
                return ToolResult.error("Missing required argument: path");
            }

            List<EditEngine.Edit> edits = new ArrayList<>();
            String parseError = parseEdits(arguments, edits);
            if (parseError != null) {
                return ToolResult.error(parseError);
            }
            if (edits.isEmpty()) {
                return ToolResult.error("Edit tool input is invalid. Provide 'edits' or 'old_text' and 'new_text'.");
            }

            boolean replaceAll = optionalBoolean(arguments, "replace_all", false);

            final byte[] bytes;
            try {
                bytes = sandbox.readBytes(path, maxReadBytes);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            if (hasNullByte(bytes)) {
                return ToolResult.error("Cannot edit binary file: '" + path + "'");
            }
            final String content;
            try {
                content = decodeStrictUtf8(bytes);
            } catch (CharacterCodingException e) {
                return ToolResult.error("File '" + path + "' is not valid UTF-8 text");
            }

            final EditEngine.FullEditOutcome outcome;
            try {
                outcome = EditEngine.applyEdits(content, edits, replaceAll, path);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            byte[] updatedBytes = outcome.finalContent().getBytes(StandardCharsets.UTF_8);
            if (updatedBytes.length > maxWriteBytes) {
                return ToolResult.error("Edited content exceeds maxWriteBytes ("
                        + updatedBytes.length + " > " + maxWriteBytes + ")");
            }

            try {
                sandbox.writeBytes(path, updatedBytes);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("path", path);
            details.put("replacements", outcome.replacementCount());
            details.put("bytes", updatedBytes.length);
            details.put("diff", outcome.editDiff().diff());
            if (outcome.editDiff().firstChangedLine() != null) {
                details.put("firstChangedLine", outcome.editDiff().firstChangedLine());
            }

            StringBuilder summary = new StringBuilder();
            summary.append("Successfully replaced ").append(outcome.replacementCount())
                    .append(" block(s) in ").append(path).append('.');
            String diff = outcome.editDiff().diff();
            if (!diff.isEmpty()) {
                OutputTruncator.TruncationResult diffTrunc = OutputTruncator.truncateHead(diff);
                summary.append("\n\n").append(diffTrunc.content());
                if (diffTrunc.truncated()) {
                    summary.append("\n... [diff truncated]");
                }
            }
            return ToolResult.okWithDetails(summary.toString(), details);
        }

        private static String parseEdits(Map<String, Object> arguments, List<EditEngine.Edit> out) {
            if (arguments == null) {
                return null;
            }
            Object rawEdits = arguments.get("edits");
            if (rawEdits instanceof String jsonStr) {
                String trimmed = jsonStr.trim();
                if (!trimmed.isEmpty()) {
                    try {
                        JsonNode node = MAPPER.readTree(trimmed);
                        if (node.isArray()) {
                            for (JsonNode item : node) {
                                EditEngine.Edit parsed = extractEditFromJson(item);
                                if (parsed == null) {
                                    return "Invalid item in edits: each item must have string old_text/oldText and new_text/newText.";
                                }
                                out.add(parsed);
                            }
                        } else if (node.isObject()) {
                            EditEngine.Edit parsed = extractEditFromJson(node);
                            if (parsed == null) {
                                return "Invalid edits object: must have string old_text/oldText and new_text/newText.";
                            }
                            out.add(parsed);
                        }
                    } catch (Exception ignored) {
                        return "Invalid JSON string for edits.";
                    }
                }
            } else if (rawEdits instanceof Map<?, ?> singleMap) {
                EditEngine.Edit parsed = extractEditFromMap(singleMap);
                if (parsed == null) {
                    return "Invalid edits object: must have string old_text/oldText and new_text/newText.";
                }
                out.add(parsed);
            } else if (rawEdits instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> map)) {
                        return "Invalid item in edits: expected object with old_text/oldText and new_text/newText.";
                    }
                    EditEngine.Edit parsed = extractEditFromMap(map);
                    if (parsed == null) {
                        return "Invalid item in edits: each item must have string old_text/oldText and new_text/newText.";
                    }
                    out.add(parsed);
                }
            }

            String legacyOld = optionalRawStringAny(arguments, "old_text", "oldText");
            String legacyNew = optionalRawStringAny(arguments, "new_text", "newText");
            if (legacyOld != null || legacyNew != null) {
                if (legacyOld == null) {
                    return "Missing required argument: old_text";
                }
                if (legacyNew == null) {
                    return "Missing required argument: new_text";
                }
                out.add(new EditEngine.Edit(legacyOld, legacyNew));
            }
            return null;
        }

        private static EditEngine.Edit extractEditFromMap(Map<?, ?> map) {
            Object oldObj = map.containsKey("old_text") ? map.get("old_text") : map.get("oldText");
            Object newObj = map.containsKey("new_text") ? map.get("new_text") : map.get("newText");
            if (oldObj instanceof String oldStr && newObj instanceof String newStr) {
                return new EditEngine.Edit(oldStr, newStr);
            }
            return null;
        }

        private static EditEngine.Edit extractEditFromJson(JsonNode node) {
            if (node == null || !node.isObject()) {
                return null;
            }
            JsonNode oldNode = node.has("old_text") ? node.get("old_text") : node.get("oldText");
            JsonNode newNode = node.has("new_text") ? node.get("new_text") : node.get("newText");
            if (oldNode != null && oldNode.isTextual() && newNode != null && newNode.isTextual()) {
                return new EditEngine.Edit(oldNode.asText(), newNode.asText());
            }
            return null;
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Relative path to the UTF-8 text file to edit.");
            ObjectNode editsProp = props.putObject("edits");
            editsProp.put("type", "array")
                    .put("description", "One or more targeted replacements matched against the original file (non-overlapping).");
            ObjectNode itemSchema = editsProp.putObject("items");
            itemSchema.put("type", "object");
            ObjectNode itemProps = itemSchema.putObject("properties");
            itemProps.putObject("old_text")
                    .put("type", "string")
                    .put("description", "Text anchor to replace (also accepts oldText).");
            itemProps.putObject("new_text")
                    .put("type", "string")
                    .put("description", "Replacement text (also accepts newText).");
            itemSchema.putArray("required").add("old_text").add("new_text");

            props.putObject("old_text")
                    .put("type", "string")
                    .put("description", "Single-edit text anchor to replace (backward-compatible alternative to edits).");
            props.putObject("new_text")
                    .put("type", "string")
                    .put("description", "Single-edit replacement text.");
            props.putObject("replace_all")
                    .put("type", "boolean")
                    .put("description", "Replace all occurrences in single-edit mode (default: false).");
            ArrayNode req = schema.putArray("required");
            req.add("path");
            return new ToolSpec(
                    "edit_file",
                    "Edit an existing UTF-8 text file by replacing literal text (supports batch edits[], replace_all, BOM/CRLF preservation, fuzzy Unicode/whitespace fallback, and unified diff output). When replace_all is false, old_text must match uniquely; use an empty new_text to delete a match.",
                    schema
            );
        }
    }

    public static final class ShellExecTool implements AgentTool {

        private static final ToolSpec SPEC = buildSpec();

        private final AgentSandbox sandbox;
        private final int maxOutputBytes;
        private final Duration defaultExecTimeout;
        private final Duration maxExecTimeout;

        ShellExecTool(
                AgentSandbox sandbox,
                int maxOutputBytes,
                Duration defaultExecTimeout,
                Duration maxExecTimeout
        ) {
            this.sandbox = sandbox;
            this.maxOutputBytes = maxOutputBytes;
            this.defaultExecTimeout = defaultExecTimeout;
            this.maxExecTimeout = maxExecTimeout;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public Duration timeout() {
            return maxExecTimeout.plusSeconds(5);
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String command = optionalNonBlankString(arguments, "command");
            if (command == null) {
                return ToolResult.error("Missing required argument: command");
            }
            String description = optionalNonBlankString(arguments, "description");
            String cwd = optionalNonBlankString(arguments, "cwd");
            int defaultSec = (int) Math.max(1L, defaultExecTimeout.toSeconds());
            int maxSec = (int) Math.max(1L, maxExecTimeout.toSeconds());
            Integer rawTimeout = optionalIntBoxed(arguments, "timeout_seconds");
            if (rawTimeout == null) {
                rawTimeout = optionalIntBoxed(arguments, "timeout");
            }
            int timeoutSeconds = clamp(rawTimeout != null ? rawTimeout : defaultSec, 1, maxSec);

            AtomicLong lastProgressNanos = new AtomicLong(0L);
            ExecRequest req = ExecRequest.builder(command)
                    .workingDirectory(cwd == null ? SandboxPaths.ROOT : cwd)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .abortSignal(context != null ? context.abortSignal() : null)
                    .maxOutputBytes(maxOutputBytes)
                    .onOutputLine(line -> {
                        if (context == null || line == null || line.isBlank()) {
                            return;
                        }
                        long now = System.nanoTime();
                        long prev = lastProgressNanos.get();
                        if ((prev == 0L || now - prev >= PROGRESS_THROTTLE_NANOS)
                                && lastProgressNanos.compareAndSet(prev, now)) {
                            context.emitProgress(OutputTruncator.truncateLine(line, 240).text());
                        }
                    })
                    .build();

            final ExecResult result;
            try {
                result = sandbox.exec(req);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            StringBuilder bodyBuilder = new StringBuilder();
            if (!result.stdout().isEmpty()) {
                bodyBuilder.append("--- stdout ---\n").append(result.stdout());
            }
            if (!result.stderr().isEmpty()) {
                if (!bodyBuilder.isEmpty()) {
                    bodyBuilder.append('\n');
                }
                bodyBuilder.append("--- stderr ---\n").append(result.stderr());
            }

            String rawBody = bodyBuilder.toString();
            OutputTruncator.TruncationResult truncation = OutputTruncator.truncateTail(
                    rawBody,
                    OutputTruncator.DEFAULT_MAX_LINES,
                    maxOutputBytes
            );
            boolean effectiveTruncated = truncation.truncated() || result.truncated();

            StringBuilder out = new StringBuilder();
            out.append("exitCode=").append(result.exitCode());
            if (result.timedOut()) {
                out.append(" [TIMED OUT]");
            }
            if (effectiveTruncated) {
                out.append(" [OUTPUT TRUNCATED]");
            }
            out.append(" (duration=").append(result.durationMs()).append("ms)");
            if (!truncation.content().isEmpty()) {
                out.append('\n').append(truncation.content());
            }

            if (truncation.truncated()) {
                int startLine = truncation.totalLines() - truncation.outputLines() + 1;
                int endLine = truncation.totalLines();
                if (truncation.lastLinePartial()) {
                    List<String> origLines = OutputTruncator.splitLinesForCounting(rawBody);
                    int partialIdx = Math.max(0, truncation.totalLines() - truncation.outputLines());
                    int lastLineBytes = partialIdx < origLines.size()
                            ? OutputTruncator.utf8Length(origLines.get(partialIdx))
                            : truncation.outputBytes();
                    out.append("\n\n[Showing last ")
                            .append(OutputTruncator.formatSize(truncation.outputBytes()))
                            .append(" of line ").append(startLine)
                            .append(" (line is ").append(OutputTruncator.formatSize(lastLineBytes)).append(").]");
                } else if ("lines".equals(truncation.truncatedBy())) {
                    out.append("\n\n[Showing lines ").append(startLine).append('-').append(endLine)
                            .append(" of ").append(truncation.totalLines()).append(".]");
                } else {
                    out.append("\n\n[Showing lines ").append(startLine).append('-').append(endLine)
                            .append(" of ").append(truncation.totalLines())
                            .append(" (").append(OutputTruncator.formatSize(maxOutputBytes)).append(" limit).]");
                }
            } else if (result.truncated()) {
                out.append("\n\n[Output truncated to last ")
                        .append(OutputTruncator.formatSize(maxOutputBytes)).append(" limit.]");
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("exitCode", result.exitCode());
            details.put("durationMs", result.durationMs());
            details.put("timedOut", result.timedOut());
            details.put("truncated", effectiveTruncated);
            if (description != null) {
                details.put("description", description);
            }
            if (truncation.truncated()) {
                details.put("truncatedBy", truncation.truncatedBy());
                details.put("totalLines", truncation.totalLines());
                details.put("outputLines", truncation.outputLines());
                details.put("lastLinePartial", truncation.lastLinePartial());
            }

            boolean isError = result.exitCode() != 0 || result.timedOut();
            return new ToolResult(
                    List.of(new ContentBlock.TextBlock(out.toString())),
                    isError,
                    null,
                    Map.of(),
                    details
            );
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("command")
                    .put("type", "string")
                    .put("description", "Shell command to execute inside the sandbox.");
            props.putObject("description")
                    .put("type", "string")
                    .put("description", "Optional clear, concise description of what this command does in active voice (5-10 words, shown in UI).");
            props.putObject("cwd")
                    .put("type", "string")
                    .put("description", "Optional relative working directory inside the workspace (default: '.').");
            props.putObject("timeout_seconds")
                    .put("type", "integer")
                    .put("description", "Execution timeout in seconds.");
            ArrayNode req = schema.putArray("required");
            req.add("command");
            return new ToolSpec(
                    "shell_exec",
                    "Execute a shell command inside the sandbox workspace and return exitCode, stdout, and stderr (preserving the tail \u2014 last 2000 lines or 50KB \u2014 on truncation). Prefer read_file, edit_file, glob_files, and grep_files over shell equivalents.",
                    schema
            );
        }
    }

    private static String optionalNonBlankString(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object raw = args.get(key);
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    private static String optionalRawString(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object raw = args.get(key);
        return raw instanceof String s ? s : null;
    }

    private static String optionalRawStringAny(Map<String, Object> args, String... keys) {
        if (args == null) {
            return null;
        }
        for (String key : keys) {
            Object raw = args.get(key);
            if (raw instanceof String s) {
                return s;
            }
        }
        return null;
    }

    private static Integer optionalIntBoxed(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object raw = args.get(key);
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean optionalBoolean(Map<String, Object> args, String key, boolean defaultValue) {
        if (args == null) {
            return defaultValue;
        }
        Object raw = args.get(key);
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s && !s.isBlank()) {
            return Boolean.parseBoolean(s.trim());
        }
        return defaultValue;
    }

    private static boolean optionalBooleanAny(Map<String, Object> args, boolean defaultValue, String... keys) {
        if (args == null) {
            return defaultValue;
        }
        for (String key : keys) {
            if (args.containsKey(key) && args.get(key) != null) {
                return optionalBoolean(args, key, defaultValue);
            }
        }
        return defaultValue;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static boolean hasNullByte(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    private static String decodeStrictUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    private static List<String> splitLines(String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        int start = 0;
        int len = text.length();
        while (start < len) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) {
                int end = text.charAt(len - 1) == '\r' ? len - 1 : len;
                lines.add(text.substring(start, end));
                break;
            }
            int end = (nl > start && text.charAt(nl - 1) == '\r') ? nl - 1 : nl;
            lines.add(text.substring(start, end));
            start = nl + 1;
        }
        return lines;
    }
}
