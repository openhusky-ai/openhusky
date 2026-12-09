package dev.openhusky.core.artifact;

/**
 * UTF-8 character-paginated slice returned by {@link ArtifactStore#readUtf8Slice}.
 */
public record ArtifactSlice(
        String artifactId,
        String name,
        String contentType,
        long totalBytes,
        int charOffset,
        int charCount,
        String text,
        boolean hasMore,
        int nextCharOffset
) {}
