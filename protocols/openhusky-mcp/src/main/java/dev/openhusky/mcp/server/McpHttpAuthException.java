package dev.openhusky.mcp.server;

/**
 * Authentication or authorization exception thrown by {@link McpHttpPrincipalResolver}
 * to return a specific HTTP status code ({@code 401}/{@code 403}) and optional
 * {@code WWW-Authenticate} header.
 */
public class McpHttpAuthException extends RuntimeException {

    private final int statusCode;
    private final String wwwAuthenticate;

    public McpHttpAuthException(int statusCode, String message) {
        this(statusCode, message, null);
    }

    public McpHttpAuthException(int statusCode, String message, String wwwAuthenticate) {
        super(message);
        if (statusCode != 401 && statusCode != 403) {
            throw new IllegalArgumentException("statusCode must be 401 or 403, got: " + statusCode);
        }
        this.statusCode = statusCode;
        this.wwwAuthenticate = wwwAuthenticate;
    }

    public int statusCode() {
        return statusCode;
    }

    public String wwwAuthenticate() {
        return wwwAuthenticate;
    }
}
