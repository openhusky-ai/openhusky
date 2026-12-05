package dev.openhusky.a2a.codec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * JSON-RPC 2.0 request envelope for A2A methods ({@code message/send}, {@code message/stream},
 * {@code tasks/get}, {@code tasks/cancel}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aJsonRpcRequest(
        String jsonrpc,
        JsonNode id,
        String method,
        JsonNode params
) {
    public static final String JSONRPC_VERSION = "2.0";

    public A2aJsonRpcRequest {
        jsonrpc = (jsonrpc == null || jsonrpc.isBlank()) ? JSONRPC_VERSION : jsonrpc;
        method = Objects.requireNonNull(method, "method");
    }
}
