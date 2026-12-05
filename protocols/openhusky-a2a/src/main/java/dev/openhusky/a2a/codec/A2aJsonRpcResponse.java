package dev.openhusky.a2a.codec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;

/**
 * JSON-RPC 2.0 response envelope for A2A unary and streamed SSE frames.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aJsonRpcResponse(
        String jsonrpc,
        JsonNode id,
        JsonNode result,
        A2aJsonRpcError error
) {
    public A2aJsonRpcResponse {
        jsonrpc = (jsonrpc == null || jsonrpc.isBlank()) ? A2aJsonRpcRequest.JSONRPC_VERSION : jsonrpc;
        id = id == null ? NullNode.getInstance() : id;
    }

    public boolean isError() {
        return error != null;
    }

    public static A2aJsonRpcResponse success(JsonNode id, JsonNode result) {
        return new A2aJsonRpcResponse(A2aJsonRpcRequest.JSONRPC_VERSION, id, result, null);
    }

    public static A2aJsonRpcResponse error(JsonNode id, A2aJsonRpcError error) {
        return new A2aJsonRpcResponse(A2aJsonRpcRequest.JSONRPC_VERSION, id, null, error);
    }
}
