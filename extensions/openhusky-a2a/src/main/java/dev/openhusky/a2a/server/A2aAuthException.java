package dev.openhusky.a2a.server;

/**
 * Authentication or authorization failure thrown by {@link A2aHttpPrincipalResolver}
 * before dispatching an A2A HTTP request.
 */
public final class A2aAuthException extends RuntimeException {

    private final int statusCode;

    private A2aAuthException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public static A2aAuthException unauthorized(String message) {
        return new A2aAuthException(401, (message == null || message.isBlank()) ? "Unauthorized" : message);
    }

    public static A2aAuthException forbidden(String message) {
        return new A2aAuthException(403, (message == null || message.isBlank()) ? "Forbidden" : message);
    }

    public int statusCode() {
        return statusCode;
    }
}
