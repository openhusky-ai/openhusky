package io.github.huskyruntime.sandbox;

import java.time.Instant;
import java.util.Objects;

/**
 * Metadata descriptor for a file or directory inside an {@link AgentSandbox}.
 */
public record FileEntry(
        String relativePath,
        long sizeBytes,
        boolean directory,
        Instant lastModified
) {
    public FileEntry {
        relativePath = Objects.requireNonNull(relativePath, "relativePath");
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("sizeBytes must be >= 0");
        }
        lastModified = lastModified == null ? Instant.EPOCH : lastModified;
    }
}
