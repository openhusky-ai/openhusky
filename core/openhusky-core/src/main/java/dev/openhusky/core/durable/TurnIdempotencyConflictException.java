package dev.openhusky.core.durable;

/**
 * Thrown when a turn submission reuses an existing {@code (sessionId, idempotencyKey)} with a
 * different canonical payload digest (HTTP 409 semantics, RFC-028 §4.4).
 */
public class TurnIdempotencyConflictException extends DurableException {

    private final String sessionId;
    private final String idempotencyKey;
    private final String existingTurnId;

    public TurnIdempotencyConflictException(String sessionId, String idempotencyKey, String existingTurnId) {
        super("TURN_IDEMPOTENCY_CONFLICT",
                "Idempotency key '" + idempotencyKey + "' for session '" + sessionId
                        + "' was already used by turn '" + existingTurnId + "' with a different payload");
        this.sessionId = sessionId;
        this.idempotencyKey = idempotencyKey;
        this.existingTurnId = existingTurnId;
    }

    public String sessionId() {
        return sessionId;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public String existingTurnId() {
        return existingTurnId;
    }
}
