package dev.openhusky.core.artifact;

/**
 * Base runtime exception for {@link ArtifactStore} storage and I/O failures.
 */
public class ArtifactException extends RuntimeException {

    public ArtifactException(String message) {
        super(message);
    }

    public ArtifactException(String message, Throwable cause) {
        super(message, cause);
    }
}
