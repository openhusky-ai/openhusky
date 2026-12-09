package dev.openhusky.core.artifact;

/**
 * Bounded query criteria for listing artifacts within a single {@link ArtifactScope}.
 */
public record ArtifactListQuery(
        String namePrefix,
        int limit
) {
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    public ArtifactListQuery {
        namePrefix = (namePrefix == null || namePrefix.isBlank()) ? null : namePrefix.trim();
        limit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
    }

    public static ArtifactListQuery defaults() {
        return new ArtifactListQuery(null, DEFAULT_LIMIT);
    }
}
