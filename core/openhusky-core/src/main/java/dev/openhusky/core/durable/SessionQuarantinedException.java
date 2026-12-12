package dev.openhusky.core.durable;

/**
 * Thrown when a durable session has been quarantined (fail-closed) due to unrecoverable
 * session branch divergence or corruption (RFC-028 §4.2, §5.2).
 */
public class SessionQuarantinedException extends DurableException {

    private final String sessionId;
    private final String quarantineReason;

    public SessionQuarantinedException(String sessionId, String quarantineReason) {
        super("SESSION_QUARANTINED",
                "Session '" + sessionId + "' is quarantined"
                        + (quarantineReason != null && !quarantineReason.isBlank() ? ": " + quarantineReason : ""));
        this.sessionId = sessionId;
        this.quarantineReason = quarantineReason;
    }

    public String sessionId() {
        return sessionId;
    }

    public String quarantineReason() {
        return quarantineReason;
    }
}
