package dev.openhusky.core.artifact;

import dev.openhusky.core.tool.Principal;

import java.util.Objects;

/**
 * Fail-Closed multi-tenant scope for artifact storage and access checks.
 *
 * <p>Canonicalizes optional components according to {@link #visibility()}:
 * {@code USER} clears {@code sessionId}, and {@code TENANT} clears both
 * {@code principalId} and {@code sessionId}.</p>
 */
public record ArtifactScope(
        String tenantId,
        String principalId,
        String sessionId,
        ArtifactVisibility visibility
) {
    public ArtifactScope {
        tenantId = requireNonBlank(tenantId, "tenantId");
        visibility = Objects.requireNonNull(visibility, "visibility");
        principalId = normalizeOptional(principalId);
        sessionId = normalizeOptional(sessionId);
        if (visibility == ArtifactVisibility.SESSION) {
            requireNonBlank(principalId, "principalId (required for SESSION visibility)");
            requireNonBlank(sessionId, "sessionId (required for SESSION visibility)");
        } else if (visibility == ArtifactVisibility.USER) {
            requireNonBlank(principalId, "principalId (required for USER visibility)");
            sessionId = null;
        } else {
            principalId = null;
            sessionId = null;
        }
    }

    public static ArtifactScope forSession(Principal principal, String sessionId) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new ArtifactScope(p.tenantId(), p.id(), sessionId, ArtifactVisibility.SESSION);
    }

    public static ArtifactScope forUser(Principal principal) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new ArtifactScope(p.tenantId(), p.id(), null, ArtifactVisibility.USER);
    }

    public static ArtifactScope forTenant(Principal principal) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new ArtifactScope(p.tenantId(), null, null, ArtifactVisibility.TENANT);
    }

    /**
     * Fail-Closed authorization check: returns {@code true} ONLY when {@code this} caller scope
     * is permitted to read or delete an artifact owned by {@code ownerScope}.
     */
    public boolean canAccess(ArtifactScope ownerScope) {
        if (ownerScope == null) {
            return false;
        }
        if (!this.tenantId.equals(ownerScope.tenantId)) {
            return false;
        }
        if (ownerScope.visibility == ArtifactVisibility.TENANT) {
            return true;
        }
        if (ownerScope.visibility == ArtifactVisibility.USER) {
            return this.principalId != null && this.principalId.equals(ownerScope.principalId);
        }
        return this.principalId != null
                && this.principalId.equals(ownerScope.principalId)
                && this.sessionId != null
                && this.sessionId.equals(ownerScope.sessionId);
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException(fieldName + " contains control characters");
            }
        }
        return trimmed;
    }

    private static String normalizeOptional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException("Scope identifier contains control characters");
            }
        }
        return trimmed;
    }
}
