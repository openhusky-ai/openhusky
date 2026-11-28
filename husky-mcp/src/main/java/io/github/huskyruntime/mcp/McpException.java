package io.github.huskyruntime.mcp;

/**
 * Unchecked exception thrown for MCP protocol, transport, JSON-RPC, or HTTP failures.
 */
public class McpException extends RuntimeException {

    private final Integer jsonRpcCode;
    private final Integer httpStatus;

    public McpException(String message) {
        this(message, null, null, null);
    }

    public McpException(String message, Throwable cause) {
        this(message, null, null, cause);
    }

    public McpException(String message, Integer jsonRpcCode, Integer httpStatus, Throwable cause) {
        super(message, cause);
        this.jsonRpcCode = jsonRpcCode;
        this.httpStatus = httpStatus;
    }

    public Integer jsonRpcCode() {
        return jsonRpcCode;
    }

    public Integer httpStatus() {
        return httpStatus;
    }
}
