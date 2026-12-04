package dev.openhusky.session;

/**
 * Thrown when an optimistic CAS ({@link SessionStore#appendToLeafIfMatch}) or fenced
 * ({@link SessionStore#appendToLeafFenced}) write detects that another writer has
 * concurrently advanced the session leaf or fencing epoch.
 */
public final class StaleSessionWriteException extends SessionException {

    private final String sessionId;
    private final String expectedLeafId;
    private final Long expectedEpoch;

    public StaleSessionWriteException(String sessionId,
                                      String expectedLeafId,
                                      Long expectedEpoch,
                                      String message) {
        super(message);
        this.sessionId = sessionId;
        this.expectedLeafId = expectedLeafId;
        this.expectedEpoch = expectedEpoch;
    }

    public StaleSessionWriteException(String sessionId,
                                      String expectedLeafId,
                                      Long expectedEpoch,
                                      String message,
                                      Throwable cause) {
        super(message, cause);
        this.sessionId = sessionId;
        this.expectedLeafId = expectedLeafId;
        this.expectedEpoch = expectedEpoch;
    }

    public String sessionId() {
        return sessionId;
    }

    public String expectedLeafId() {
        return expectedLeafId;
    }

    public Long expectedEpoch() {
        return expectedEpoch;
    }
}
