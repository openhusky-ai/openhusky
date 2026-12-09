package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.transport.ProviderConfig;

import java.util.List;

/**
 * MCP wire protocol constants and JSON-RPC 2.0 payload builders.
 */
public final class McpProtocol {

    public static final String LATEST_PROTOCOL_VERSION = "2025-11-25";
    public static final String JSONRPC_VERSION = "2.0";
    public static final String HEADER_SESSION_ID = "Mcp-Session-Id";
    public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";
    public static final String ACCEPT_STREAMABLE_HTTP = "application/json, text/event-stream";

    public static final int JSONRPC_PARSE_ERROR = -32700;
    public static final int JSONRPC_INVALID_REQUEST = -32600;
    public static final int JSONRPC_METHOD_NOT_FOUND = -32601;
    public static final int JSONRPC_INVALID_PARAMS = -32602;
    public static final int JSONRPC_INTERNAL_ERROR = -32603;
    public static final int JSONRPC_RESOURCE_NOT_FOUND = -32002;
    public static final int JSONRPC_REQUEST_CANCELLED = -32800;

    /** Ordered newest-first protocol versions supported by OpenHusky MCP client and server. */
    public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of(
            "2025-11-25",
            "2025-06-18",
            "2025-03-26",
            "2024-11-05"
    );

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private McpProtocol() {}

    /**
     * Negotiates the MCP protocol version per spec: echoes {@code requestedVersion} when supported,
     * otherwise returns {@link #LATEST_PROTOCOL_VERSION} so the client decides whether to proceed.
     */
    public static String negotiateProtocolVersion(String requestedVersion) {
        if (requestedVersion != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requestedVersion)) {
            return requestedVersion;
        }
        return LATEST_PROTOCOL_VERSION;
    }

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
