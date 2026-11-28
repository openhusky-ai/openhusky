package io.github.huskyruntime.mcp;

/**
 * Unchecked exception thrown for MCP protocol, transport, JSON-RPC, or HTTP failures.
 */
public class McpException extends RuntimeException {

    private final Integer jsonRpcCode;
    private final Integer httpStatus;
    private final String wwwAuthenticate;

    public McpException(String message) {
        this(message, null, null, null, null);
    }

    public McpException(String message, Throwable cause) {
        this(message, null, null, null, cause);
    }

    public McpException(String message, Integer jsonRpcCode, Integer httpStatus, Throwable cause) {
        this(message, jsonRpcCode, httpStatus, null, cause);
    }

    public McpException(
            String message,
            Integer jsonRpcCode,
            Integer httpStatus,
            String wwwAuthenticate,
            Throwable cause
    ) {
        super(message, cause);
        this.jsonRpcCode = jsonRpcCode;
        this.httpStatus = httpStatus;
        this.wwwAuthenticate = wwwAuthenticate;
    }

    public Integer jsonRpcCode() {
        return jsonRpcCode;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    public String wwwAuthenticate() {
        return wwwAuthenticate;
    }
}
