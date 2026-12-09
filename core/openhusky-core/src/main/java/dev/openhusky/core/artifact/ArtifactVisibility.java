package dev.openhusky.core.artifact;

/**
 * Access visibility boundary for stored {@link ArtifactMetadata} and payloads.
 */
public enum ArtifactVisibility {
    /** Visible only within the owning {@code (tenantId, principalId, sessionId)}. */
    SESSION,
    /** Visible across all sessions of the owning {@code (tenantId, principalId)}. */
    USER,
    /** Visible across all principals and sessions within the owning {@code tenantId}. */
    TENANT
}
