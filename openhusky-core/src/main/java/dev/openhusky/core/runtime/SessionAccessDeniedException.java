package dev.openhusky.core.runtime;

/**
 * Thrown when a caller attempts to access, list, or control a session outside its
 * {@link SessionAccessPolicy} boundary. Error messages intentionally omit owning
 * {@code tenantId} and {@code principalId} values to prevent cross-tenant metadata leakage.
 */
public final class SessionAccessDeniedException extends RuntimeException {

    private final String sessionId;
    private final SessionAccessPolicy policy;

    public SessionAccessDeniedException(String sessionId, SessionAccessPolicy policy) {
        super("Access denied to session '" + sessionId + "' under policy " + policy);
        this.sessionId = sessionId;
        this.policy = policy;
    }

    public String sessionId() {
        return sessionId;
    }

    public SessionAccessPolicy policy() {
        return policy;
    }
}
