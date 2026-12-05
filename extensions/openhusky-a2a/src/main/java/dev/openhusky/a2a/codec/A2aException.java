package dev.openhusky.a2a.codec;

import dev.openhusky.a2a.model.A2aTaskState;

/**
 * Unchecked exception representing an A2A protocol, JSON-RPC, or HTTP transport error.
 */
public final class A2aException extends RuntimeException {

    private final Integer errorCode;
    private final Integer httpStatus;
    private final Object errorData;

    public A2aException(String message) {
        this(message, null, null, null, null);
    }

    public A2aException(String message, Throwable cause) {
        this(message, cause, null, null, null);
    }

    public A2aException(String message, Throwable cause, Integer errorCode, Integer httpStatus, Object errorData) {
        super(message, cause);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus;
        this.errorData = errorData;
    }

    public static A2aException rpc(A2aJsonRpcError error) {
        return new A2aException(error.message(), null, error.code(), null, error.data());
    }

    public static A2aException rpc(int code, String message) {
        return new A2aException(message, null, code, null, null);
    }

    public static A2aException parseError(String detail, Throwable cause) {
        A2aJsonRpcError err = A2aJsonRpcError.parseError(detail);
        return new A2aException(err.message(), cause, err.code(), null, null);
    }

    public static A2aException invalidRequest(String detail) {
        return rpc(A2aJsonRpcError.invalidRequest(detail));
    }

    public static A2aException methodNotFound(String method) {
        return rpc(A2aJsonRpcError.methodNotFound(method));
    }

    public static A2aException invalidParams(String detail) {
        return rpc(A2aJsonRpcError.invalidParams(detail));
    }

    public static A2aException taskNotFound(String taskId) {
        return rpc(A2aJsonRpcError.taskNotFound(taskId));
    }

    public static A2aException taskNotCancelable(String taskId, A2aTaskState state) {
        String stateText = state != null ? state.wireValue() : "unknown";
        return rpc(A2aJsonRpcError.taskNotCancelable(
                "Task '" + taskId + "' cannot be canceled in terminal state '" + stateText + "'"));
    }

    public static A2aException unsupportedOperation(String detail) {
        return rpc(A2aJsonRpcError.unsupportedOperation(detail));
    }

    public static A2aException http(int statusCode, String message) {
        return new A2aException(message, null, null, statusCode, null);
    }

    public static A2aException http(int statusCode, String message, Integer rpcCode) {
        return new A2aException(message, null, rpcCode, statusCode, null);
    }

    public Integer errorCode() {
        return errorCode;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    public Object errorData() {
        return errorData;
    }

    public A2aJsonRpcError toJsonRpcError() {
        int code = errorCode != null ? errorCode : A2aJsonRpcError.INTERNAL_ERROR;
        String msg = getMessage() != null && !getMessage().isBlank() ? getMessage() : "Internal error";
        return new A2aJsonRpcError(code, msg, errorData);
    }
}
