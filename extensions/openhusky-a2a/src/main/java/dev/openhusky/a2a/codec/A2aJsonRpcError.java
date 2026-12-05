package dev.openhusky.a2a.codec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Objects;

/**
 * JSON-RPC 2.0 error payload carrying standard JSON-RPC and A2A protocol error codes.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aJsonRpcError(
        int code,
        String message,
        Object data
) {
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;
    public static final int TASK_NOT_FOUND = -32001;
    public static final int TASK_NOT_CANCELABLE = -32002;
    public static final int UNSUPPORTED_OPERATION = -32004;

    public A2aJsonRpcError {
        message = (message == null || message.isBlank()) ? "JSON-RPC error " + code : message;
    }

    public static A2aJsonRpcError of(int code, String message) {
        return new A2aJsonRpcError(code, message, null);
    }

    public static A2aJsonRpcError parseError(String detail) {
        return of(PARSE_ERROR, detail == null || detail.isBlank() ? "Parse error" : "Parse error: " + detail);
    }

    public static A2aJsonRpcError invalidRequest(String detail) {
        return of(INVALID_REQUEST, detail == null || detail.isBlank() ? "Invalid Request" : detail);
    }

    public static A2aJsonRpcError methodNotFound(String method) {
        return of(METHOD_NOT_FOUND, "Method not found: " + Objects.requireNonNullElse(method, ""));
    }

    public static A2aJsonRpcError invalidParams(String detail) {
        return of(INVALID_PARAMS, detail == null || detail.isBlank() ? "Invalid params" : detail);
    }

    public static A2aJsonRpcError internalError(String detail) {
        return of(INTERNAL_ERROR, detail == null || detail.isBlank() ? "Internal error" : detail);
    }

    public static A2aJsonRpcError taskNotFound(String taskId) {
        return of(TASK_NOT_FOUND, "Task not found: " + taskId);
    }

    public static A2aJsonRpcError taskNotCancelable(String detail) {
        return of(TASK_NOT_CANCELABLE, detail == null || detail.isBlank() ? "Task not cancelable" : detail);
    }

    public static A2aJsonRpcError unsupportedOperation(String detail) {
        return of(UNSUPPORTED_OPERATION, detail == null || detail.isBlank() ? "Unsupported operation" : detail);
    }
}
