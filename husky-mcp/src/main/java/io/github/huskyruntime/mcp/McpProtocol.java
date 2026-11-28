package io.github.huskyruntime.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.transport.ProviderConfig;

/**
 * MCP wire protocol constants and JSON-RPC 2.0 payload builders.
 */
public final class McpProtocol {

    public static final String LATEST_PROTOCOL_VERSION = "2025-11-25";
    public static final String JSONRPC_VERSION = "2.0";
    public static final String HEADER_SESSION_ID = "Mcp-Session-Id";
    public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";
    public static final String ACCEPT_STREAMABLE_HTTP = "application/json, text/event-stream";

    public static final int JSONRPC_METHOD_NOT_FOUND = -32601;

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private McpProtocol() {}

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static ObjectNode objectNode() {
        return MAPPER.createObjectNode();
    }

    public static ObjectNode request(long id, String method, JsonNode params) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", JSONRPC_VERSION);
        node.put("id", id);
        node.put("method", method);
        if (params != null && !params.isNull() && !params.isMissingNode()) {
            node.set("params", params);
        }
        return node;
    }

    public static ObjectNode notification(String method, JsonNode params) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", JSONRPC_VERSION);
        node.put("method", method);
        if (params != null && !params.isNull() && !params.isMissingNode()) {
            node.set("params", params);
        }
        return node;
    }

    public static ObjectNode responseResult(JsonNode id, JsonNode result) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", JSONRPC_VERSION);
        node.set("id", id);
        node.set("result", result == null ? MAPPER.createObjectNode() : result);
        return node;
    }

    public static ObjectNode responseError(JsonNode id, int code, String message) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", JSONRPC_VERSION);
        node.set("id", id);
        ObjectNode error = node.putObject("error");
        error.put("code", code);
        error.put("message", message == null ? "Unknown error" : message);
        return node;
    }
}
