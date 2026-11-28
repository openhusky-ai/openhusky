package io.github.huskyruntime.sandbox;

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

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Exposes up to 6 core {@link AgentTool} primitives backed by an {@link AgentSandbox}:
 * {@code read_file}, {@code glob_files}, {@code grep_files}, {@code write_file},
 * {@code edit_file}, and {@code shell_exec}.
 */
public final class SandboxToolkit {

    public static final int DEFAULT_MAX_READ_BYTES = 131_072;
    public static final int DEFAULT_MAX_WRITE_BYTES = 1_048_576;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 32_768;
    public static final Duration DEFAULT_EXEC_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration DEFAULT_MAX_EXEC_TIMEOUT = Duration.ofSeconds(300);

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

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
            int startLine = Math.max(1, optionalInt(arguments, "start_line", 1));
            int limit = clamp(optionalInt(arguments, "limit", 200), 1, 2000);

            final byte[] bytes;
            try {
                bytes = sandbox.readBytes(path, maxReadBytes);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            if (hasNullByte(bytes)) {
                return ToolResult.error("Cannot read binary file: '" + path + "'");
            }
            final String text;
            try {
                text = decodeStrictUtf8(bytes);
            } catch (CharacterCodingException e) {
                return ToolResult.error("File '" + path + "' is not valid UTF-8 text");
            }

            List<String> lines = splitLines(text);
            int totalLines = lines.size();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("path", path);
            details.put("totalLines", totalLines);

            if (totalLines == 0) {
                details.put("startLine", 1);
                details.put("endLine", 0);
                details.put("truncated", false);
                return ToolResult.okWithDetails("(empty file)", details);
            }
            if (startLine > totalLines) {
                details.put("startLine", startLine);
                details.put("endLine", totalLines);
                details.put("truncated", false);
                return ToolResult.okWithDetails(
                        "start_line " + startLine + " is beyond end of file (" + totalLines + " lines).",
                        details);
            }

            int fromIdx = startLine - 1;
            int toIdxExclusive = Math.min(totalLines, fromIdx + limit);
            int numWidth = Math.max(3, String.valueOf(toIdxExclusive).length());
            String fmt = "%" + numWidth + "d | %s";

            StringBuilder out = new StringBuilder();
            for (int i = fromIdx; i < toIdxExclusive; i++) {
                if (i > fromIdx) {
                    out.append('\n');
                }
                out.append(String.format(fmt, i + 1, lines.get(i)));
            }

            boolean truncated = toIdxExclusive < totalLines;
            if (truncated) {
                out.append("\nShowing lines ").append(startLine).append('-').append(toIdxExclusive)
                        .append(" of ").append(totalLines)
                        .append(". Call read_file with start_line=").append(toIdxExclusive + 1).append(" to continue.");
            }

            details.put("startLine", startLine);
            details.put("endLine", toIdxExclusive);
            details.put("truncated", truncated);
            return ToolResult.okWithDetails(out.toString(), details);
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Relative path to the UTF-8 text file inside the sandbox workspace.");
            props.putObject("start_line")
                    .put("type", "integer")
                    .put("description", "1-based line number to start reading from (default: 1).");
            props.putObject("limit")
                    .put("type", "integer")
                    .put("description", "Maximum number of lines to return (default: 200, range: 1..2000).");
            ArrayNode req = schema.putArray("required");
            req.add("path");
            return new ToolSpec(
                    "read_file",
                    "Reads a UTF-8 text file from the sandbox workspace with 1-based line numbers and pagination.",
                    schema
            );
        }
    }

    public static final class GlobFilesTool implements AgentTool {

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
            int maxResults = clamp(optionalInt(arguments, "max_results", 200), 1, 1000);

            try {
                List<String> matches = sandbox.glob(pattern, basePath, maxResults);
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("pattern", pattern);
                details.put("path", basePath);
                details.put("count", matches.size());
                String output = matches.isEmpty()
                        ? "No files matched pattern '" + pattern + "'."
                        : String.join("\n", matches);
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
                    .put("description", "Relative glob pattern such as '**/*.java' or 'src/*.md'.");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Optional relative base directory (default: '.').");
            props.putObject("max_results")
                    .put("type", "integer")
                    .put("description", "Maximum file paths to return (default: 200, range: 1..1000).");
            ArrayNode req = schema.putArray("required");
            req.add("pattern");
            return new ToolSpec(
                    "glob_files",
                    "Finds workspace files matching a glob pattern.",
                    schema
            );
        }
    }

    public static final class GrepFilesTool implements AgentTool {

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
            boolean literal = optionalBoolean(arguments, "literal", false);
            int maxMatches = clamp(optionalInt(arguments, "max_matches", 100), 1, 500);

            String effectivePattern = literal ? Pattern.quote(pattern) : pattern;
            try {
                List<GrepMatch> matches = sandbox.grep(effectivePattern, basePath, fileGlob, maxMatches);
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("pattern", pattern);
                details.put("path", basePath);
                details.put("literal", literal);
                details.put("matchCount", matches.size());
                if (matches.isEmpty()) {
                    return ToolResult.okWithDetails("No matches found.", details);
                }
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < matches.size(); i++) {
                    if (i > 0) {
                        out.append('\n');
                    }
                    GrepMatch m = matches.get(i);
                    out.append(m.relativePath()).append(':').append(m.lineNumber()).append(": ").append(m.lineText());
                }
                return ToolResult.okWithDetails(out.toString(), details);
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
                    .put("description", "Optional file filter glob such as '*.java'.");
            props.putObject("literal")
                    .put("type", "boolean")
                    .put("description", "When true, treats pattern as a literal substring instead of regex (default: false).");
            props.putObject("max_matches")
                    .put("type", "integer")
                    .put("description", "Maximum matches to return (default: 100, range: 1..500).");
            ArrayNode req = schema.putArray("required");
            req.add("pattern");
            return new ToolSpec(
                    "grep_files",
                    "Searches UTF-8 text files inside the sandbox workspace for matching lines.",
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
                    "Writes or overwrites a UTF-8 text file in the sandbox workspace, creating parent directories automatically.",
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
            String oldText = optionalRawString(arguments, "old_text");
            if (oldText == null || oldText.isEmpty()) {
                return ToolResult.error("Missing or empty required argument: old_text");
            }
            String newText = optionalRawString(arguments, "new_text");
            if (newText == null) {
                return ToolResult.error("Missing required argument: new_text");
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

            int count = countOccurrences(content, oldText);
            if (count == 0) {
                return ToolResult.error("old_text not found in '" + path + "'");
            }
            if (count > 1 && !replaceAll) {
                return ToolResult.error("old_text matched " + count + " occurrences in '" + path
                        + "'; provide more surrounding context or set replace_all=true");
            }

            String updated = replaceLiteral(content, oldText, newText, replaceAll);
            byte[] updatedBytes = updated.getBytes(StandardCharsets.UTF_8);
            if (updatedBytes.length > maxWriteBytes) {
                return ToolResult.error("Edited content exceeds maxWriteBytes ("
                        + updatedBytes.length + " > " + maxWriteBytes + ")");
            }

            try {
                sandbox.writeBytes(path, updatedBytes);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            int replacements = replaceAll ? count : 1;
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("path", path);
            details.put("replacements", replacements);
            details.put("bytes", updatedBytes.length);
            return ToolResult.okWithDetails(
                    "Edited '" + path + "': replaced " + replacements + " occurrence(s).",
                    details);
        }

        private static int countOccurrences(String text, String needle) {
            int count = 0;
            int idx = 0;
            while ((idx = text.indexOf(needle, idx)) >= 0) {
                count++;
                idx += needle.length();
            }
            return count;
        }

        private static String replaceLiteral(String text, String oldText, String newText, boolean replaceAll) {
            if (!replaceAll) {
                int idx = text.indexOf(oldText);
                return text.substring(0, idx) + newText + text.substring(idx + oldText.length());
            }
            StringBuilder sb = new StringBuilder(text.length());
            int pos = 0;
            int idx;
            while ((idx = text.indexOf(oldText, pos)) >= 0) {
                sb.append(text, pos, idx).append(newText);
                pos = idx + oldText.length();
            }
            sb.append(text, pos, text.length());
            return sb.toString();
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("path")
                    .put("type", "string")
                    .put("description", "Relative path to the UTF-8 text file to edit.");
            props.putObject("old_text")
                    .put("type", "string")
                    .put("description", "Exact non-empty text anchor to replace.");
            props.putObject("new_text")
                    .put("type", "string")
                    .put("description", "Replacement text.");
            props.putObject("replace_all")
                    .put("type", "boolean")
                    .put("description", "Replace all occurrences instead of requiring a unique match (default: false).");
            ArrayNode req = schema.putArray("required");
            req.add("path");
            req.add("old_text");
            req.add("new_text");
            return new ToolSpec(
                    "edit_file",
                    "Performs a surgical exact-match replacement in a UTF-8 text file.",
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
            String cwd = optionalNonBlankString(arguments, "cwd");
            int defaultSec = (int) Math.max(1L, defaultExecTimeout.toSeconds());
            int maxSec = (int) Math.max(1L, maxExecTimeout.toSeconds());
            int timeoutSeconds = clamp(optionalInt(arguments, "timeout_seconds", defaultSec), 1, maxSec);

            ExecRequest req = ExecRequest.builder(command)
                    .workingDirectory(cwd == null ? SandboxPaths.ROOT : cwd)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .abortSignal(context != null ? context.abortSignal() : null)
                    .maxOutputBytes(maxOutputBytes)
                    .build();

            final ExecResult result;
            try {
                result = sandbox.exec(req);
            } catch (SandboxException e) {
                return ToolResult.error(e.getMessage());
            }

            StringBuilder out = new StringBuilder();
            out.append("exitCode=").append(result.exitCode());
            if (result.timedOut()) {
                out.append(" [TIMED OUT]");
            }
            if (result.truncated()) {
                out.append(" [OUTPUT TRUNCATED]");
            }
            out.append(" (duration=").append(result.durationMs()).append("ms)");
            if (!result.stdout().isEmpty()) {
                out.append("\n--- stdout ---\n").append(result.stdout());
            }
            if (!result.stderr().isEmpty()) {
                out.append("\n--- stderr ---\n").append(result.stderr());
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("exitCode", result.exitCode());
            details.put("durationMs", result.durationMs());
            details.put("timedOut", result.timedOut());
            details.put("truncated", result.truncated());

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
                    "Executes a shell command inside the sandbox workspace.",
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

    private static int optionalInt(Map<String, Object> args, String key, int defaultValue) {
        if (args == null) {
            return defaultValue;
        }
        Object raw = args.get(key);
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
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
