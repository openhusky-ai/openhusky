package io.github.huskyruntime.sandbox;

/**
 * Unchecked exception thrown by {@link AgentSandbox} implementations on path violations,
 * I/O failures, backend unavailability, or invalid execution requests.
 */
public class SandboxException extends RuntimeException {

    public SandboxException(String message) {
        super(message);
    }

    public SandboxException(String message, Throwable cause) {
        super(message, cause);
    }
}
