package io.github.huskyruntime.session;

/**
 * Thrown when a persisted session file or database uses a format version newer than supported
 * by the current runtime (fail-closed version gate).
 */
public class SessionFormatException extends SessionException {

    public SessionFormatException(String message) {
        super(message);
    }

    public SessionFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
