package dev.openhusky.core.runtime;

/**
 * Thrown when a {@code promptStructured(...)} run fails to produce valid JSON matching the target type
 * or terminates early before producing structured output.
 */
public final class StructuredOutputException extends RuntimeException {

    private final String rawText;
    private final RunResult runResult;

    public StructuredOutputException(String message, String rawText, RunResult runResult) {
        super(message);
        this.rawText = rawText == null ? "" : rawText;
        this.runResult = runResult;
    }

    public StructuredOutputException(String message, String rawText, RunResult runResult, Throwable cause) {
        super(message, cause);
        this.rawText = rawText == null ? "" : rawText;
        this.runResult = runResult;
    }

    public String rawText() {
        return rawText;
    }

    public RunResult runResult() {
        return runResult;
    }
}
