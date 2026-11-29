package dev.openhusky.agui;

/**
 * Authentication or authorization failure thrown by {@link AgUiHttpPrincipalResolver}
 * before dispatching an AG-UI HTTP request.
 */
public final class AgUiAuthException extends RuntimeException {

    private final int statusCode;

    private AgUiAuthException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public static AgUiAuthException unauthorized(String message) {
        return new AgUiAuthException(401, (message == null || message.isBlank()) ? "Unauthorized" : message);
    }

    public static AgUiAuthException forbidden(String message) {
        return new AgUiAuthException(403, (message == null || message.isBlank()) ? "Forbidden" : message);
    }

    public int statusCode() {
        return statusCode;
    }
}
