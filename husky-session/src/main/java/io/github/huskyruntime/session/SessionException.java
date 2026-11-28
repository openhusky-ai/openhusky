package io.github.huskyruntime.session;

/**
 * Root runtime exception for session storage, projection, and serialization failures.
 */
public class SessionException extends RuntimeException {

    public SessionException(String message) {
        super(message);
    }

    public SessionException(String message, Throwable cause) {
        super(message, cause);
    }
}
