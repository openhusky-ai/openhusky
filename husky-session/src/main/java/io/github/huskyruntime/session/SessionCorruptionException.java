package io.github.huskyruntime.session;

/**
 * Thrown when persisted session data is malformed, missing required fields, or has an unsafe session ID.
 */
public class SessionCorruptionException extends SessionException {

    public SessionCorruptionException(String message) {
        super(message);
    }

    public SessionCorruptionException(String message, Throwable cause) {
        super(message, cause);
    }
}
