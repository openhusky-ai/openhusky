package dev.openhusky.eval;

import java.util.List;
import java.util.Objects;

/**
 * Fail-closed exception thrown by {@link ReplayToolInterceptor} when a tool call diverges
 * from recorded trajectory expectations and no passthrough whitelist applies.
 */
public final class ReplayMissException extends RuntimeException {

    private final String toolName;
    private final String actualCanonicalArgs;
    private final List<String> expectedCanonicalArgsForTool;
    private final int remainingStubCount;

    public ReplayMissException(
            String toolName,
            String actualCanonicalArgs,
            List<String> expectedCanonicalArgsForTool,
            int remainingStubCount
    ) {
        super(formatMessage(toolName, actualCanonicalArgs, expectedCanonicalArgsForTool, remainingStubCount));
        this.toolName = Objects.requireNonNull(toolName, "toolName");
        this.actualCanonicalArgs = actualCanonicalArgs != null ? actualCanonicalArgs : "{}";
        this.expectedCanonicalArgsForTool = expectedCanonicalArgsForTool == null
                ? List.of()
                : List.copyOf(expectedCanonicalArgsForTool);
        this.remainingStubCount = Math.max(0, remainingStubCount);
    }

    public String toolName() {
        return toolName;
    }

    public String actualCanonicalArgs() {
        return actualCanonicalArgs;
    }

    public List<String> expectedCanonicalArgsForTool() {
        return expectedCanonicalArgsForTool;
    }

    public int remainingStubCount() {
        return remainingStubCount;
    }

    private static String formatMessage(
            String toolName,
            String actualCanonicalArgs,
            List<String> expectedForTool,
            int remainingStubCount
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Replay miss (fail-closed) for tool '").append(toolName).append("'\n");
        sb.append("  Actual canonical args  : ").append(actualCanonicalArgs).append('\n');
        if (expectedForTool == null || expectedForTool.isEmpty()) {
            sb.append("  Expected remaining args: <none registered or queue exhausted for '").append(toolName).append("'>");
        } else {
            sb.append("  Expected remaining args: ").append(expectedForTool);
        }
        sb.append("\n  Total remaining stubs  : ").append(remainingStubCount);
        return sb.toString();
    }
}
