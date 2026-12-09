package dev.openhusky.core.artifact;

/**
 * Thrown by {@link ArtifactStore#put} when an artifact payload exceeds the store's configured byte guardrail.
 */
public final class ArtifactTooLargeException extends ArtifactException {

    private final long maxBytes;
    private final long actualBytes;

    public ArtifactTooLargeException(long maxBytes, long actualBytes) {
        super("Artifact payload exceeds maxObjectBytes limit (" + maxBytes + " bytes"
                + (actualBytes >= 0 ? ", actual=" + actualBytes + " bytes" : "") + ")");
        this.maxBytes = maxBytes;
        this.actualBytes = actualBytes;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public long actualBytes() {
        return actualBytes;
    }
}
