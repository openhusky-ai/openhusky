package io.github.huskyruntime.sandbox;

/**
 * Immutable result of executing a command inside an {@link AgentSandbox}.
 */
public record ExecResult(
        int exitCode,
        String stdout,
        String stderr,
        long durationMs,
        boolean timedOut,
        boolean truncated
) {
    public ExecResult {
        stdout = stdout == null ? "" : stdout;
        stderr = stderr == null ? "" : stderr;
        durationMs = Math.max(0L, durationMs);
    }
}
