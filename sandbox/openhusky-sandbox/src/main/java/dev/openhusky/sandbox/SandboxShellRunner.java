package dev.openhusky.sandbox;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Shell execution implementation backing {@link SandboxToolkit.ShellExecTool}.
 */
final class SandboxShellRunner {

    private static final long PROGRESS_THROTTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    static final ToolSpec SPEC = buildSpec();

    private final AgentSandbox sandbox;
    private final int maxOutputBytes;
    private final Duration defaultExecTimeout;
    private final Duration maxExecTimeout;

    SandboxShellRunner(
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

    Duration timeout() {
        return maxExecTimeout.plusSeconds(5);
    }

    ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        String command = SandboxToolArgs.optionalNonBlankString(arguments, "command");
        if (command == null) {
            return ToolResult.error("Missing required argument: command");
        }
        String description = SandboxToolArgs.optionalNonBlankString(arguments, "description");
        String cwd = SandboxToolArgs.optionalNonBlankString(arguments, "cwd");
        int defaultSec = (int) Math.max(1L, defaultExecTimeout.toSeconds());
        int maxSec = (int) Math.max(1L, maxExecTimeout.toSeconds());
        Integer rawTimeout = SandboxToolArgs.optionalIntBoxed(arguments, "timeout_seconds");
        if (rawTimeout == null) {
            rawTimeout = SandboxToolArgs.optionalIntBoxed(arguments, "timeout");
        }
        int timeoutSeconds = SandboxToolArgs.clamp(rawTimeout != null ? rawTimeout : defaultSec, 1, maxSec);

        Consumer<String> onOutputLine = null;
        if (context != null && context.hasProgressEmitter()) {
            AtomicLong lastProgressNanos = new AtomicLong(0L);
            onOutputLine = line -> {
                if (line == null || line.isBlank()) {
                    return;
                }
                long now = System.nanoTime();
                long prev = lastProgressNanos.get();
                if ((prev == 0L || now - prev >= PROGRESS_THROTTLE_NANOS)
                        && lastProgressNanos.compareAndSet(prev, now)) {
                    context.emitProgress(OutputTruncator.truncateLine(line, 240).text());
                }
            };
        }
        ExecRequest req = ExecRequest.builder(command)
                .workingDirectory(cwd == null ? SandboxPaths.ROOT : cwd)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .abortSignal(context != null ? context.abortSignal() : null)
                .maxOutputBytes(maxOutputBytes)
                .onOutputLine(onOutputLine)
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
        ObjectNode schema = SandboxToolArgs.MAPPER.createObjectNode();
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
