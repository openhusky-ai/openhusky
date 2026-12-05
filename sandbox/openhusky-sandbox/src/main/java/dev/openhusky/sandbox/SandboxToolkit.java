package dev.openhusky.sandbox;

import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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

        private final SandboxFileReader reader;

        ReadFileTool(AgentSandbox sandbox, int maxReadBytes) {
            this.reader = new SandboxFileReader(sandbox, maxReadBytes);
        }

        @Override
        public ToolSpec spec() {
            return SandboxFileReader.SPEC;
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
            return reader.execute(arguments);
        }
    }

    public static final class GlobFilesTool implements AgentTool {

        private final SandboxFileSearch search;

        GlobFilesTool(AgentSandbox sandbox) {
            this.search = new SandboxFileSearch(sandbox);
        }

        @Override
        public ToolSpec spec() {
            return SandboxFileSearch.GLOB_SPEC;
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
            return search.globFiles(arguments);
        }
    }

    public static final class GrepFilesTool implements AgentTool {

        private final SandboxFileSearch search;

        GrepFilesTool(AgentSandbox sandbox) {
            this.search = new SandboxFileSearch(sandbox);
        }

        @Override
        public ToolSpec spec() {
            return SandboxFileSearch.GREP_SPEC;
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
            return search.grepFiles(arguments);
        }
    }

    public static final class WriteFileTool implements AgentTool {

        private final SandboxFileWriter writer;

        WriteFileTool(AgentSandbox sandbox, int maxWriteBytes) {
            this.writer = new SandboxFileWriter(sandbox, 0, maxWriteBytes);
        }

        @Override
        public ToolSpec spec() {
            return SandboxFileWriter.WRITE_SPEC;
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
            return writer.writeFile(arguments);
        }
    }

    public static final class EditFileTool implements AgentTool {

        private final SandboxFileWriter writer;

        EditFileTool(AgentSandbox sandbox, int maxReadBytes, int maxWriteBytes) {
            this.writer = new SandboxFileWriter(sandbox, maxReadBytes, maxWriteBytes);
        }

        @Override
        public ToolSpec spec() {
            return SandboxFileWriter.EDIT_SPEC;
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
            return writer.editFile(arguments);
        }
    }

    public static final class ShellExecTool implements AgentTool {

        private final SandboxShellRunner runner;

        ShellExecTool(
                AgentSandbox sandbox,
                int maxOutputBytes,
                Duration defaultExecTimeout,
                Duration maxExecTimeout
        ) {
            this.runner = new SandboxShellRunner(sandbox, maxOutputBytes, defaultExecTimeout, maxExecTimeout);
        }

        @Override
        public ToolSpec spec() {
            return SandboxShellRunner.SPEC;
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
            return runner.timeout();
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            return runner.execute(context, arguments);
        }
    }
}
