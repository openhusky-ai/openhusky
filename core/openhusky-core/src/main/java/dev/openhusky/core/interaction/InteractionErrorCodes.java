package dev.openhusky.core.interaction;

/**
 * Stable error codes for resumable interactions (RFC-033 §6.1, §6.2).
 */
public final class InteractionErrorCodes {

    public static final String UNAUTHENTICATED = "INTERACTION_UNAUTHENTICATED";
    public static final String NOT_FOUND = "INTERACTION_NOT_FOUND";
    public static final String INVALID = "INTERACTION_INVALID";
    public static final String PAYLOAD_TOO_LARGE = "INTERACTION_PAYLOAD_TOO_LARGE";
    public static final String CONFLICT = "INTERACTION_CONFLICT";
    public static final String EXPIRED = "INTERACTION_EXPIRED";
    public static final String UNAVAILABLE = "INTERACTION_UNAVAILABLE";
    public static final String TIMEOUT = "INTERACTION_TIMEOUT";
    public static final String UNSUPPORTED = "INTERACTION_UNSUPPORTED";
    public static final String STORAGE_INCONSISTENT = "INTERACTION_STORAGE_INCONSISTENT";
    public static final String PERMISSION_REVOKED = "INTERACTION_PERMISSION_REVOKED";
    public static final String DISCLOSURE_DENIED = "INTERACTION_DISCLOSURE_DENIED";

    private InteractionErrorCodes() {}
}
