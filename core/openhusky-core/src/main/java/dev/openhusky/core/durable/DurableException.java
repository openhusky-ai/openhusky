package dev.openhusky.core.durable;

/**
 * Base runtime exception for durable turn runtime and store failures (RFC-028).
 */
public class DurableException extends RuntimeException {

    private final String errorCode;

    public DurableException(String message) {
        this("DURABLE_ERROR", message, null);
    }

    public DurableException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public DurableException(String message, Throwable cause) {
        this("DURABLE_ERROR", message, cause);
    }

    public DurableException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = (errorCode == null || errorCode.isBlank()) ? "DURABLE_ERROR" : errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
