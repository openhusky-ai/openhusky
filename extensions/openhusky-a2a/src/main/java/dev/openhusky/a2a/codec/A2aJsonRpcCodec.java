package dev.openhusky.a2a.codec;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.ai.transport.ProviderConfig;

import java.util.Objects;

/**
 * Shared JSON-RPC 2.0 and SSE codec for {@code openhusky-a2a}.
 *
 * <p>Uses a dedicated {@link ObjectMapper} copied from {@link ProviderConfig#sharedObjectMapper()}
 * so it never mutates the global instance while keeping zero per-request allocation overhead.</p>
 */
public final class A2aJsonRpcCodec {

    public static final String METHOD_MESSAGE_SEND = "message/send";
    public static final String METHOD_MESSAGE_STREAM = "message/stream";
    public static final String METHOD_TASKS_GET = "tasks/get";
    public static final String METHOD_TASKS_CANCEL = "tasks/cancel";

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private A2aJsonRpcCodec() {}

    public static ObjectMapper objectMapper() {
        return MAPPER;
    }

    /**
     * Parses and validates a JSON-RPC 2.0 request envelope.
     *
     * @throws A2aException with {@link A2aJsonRpcError#PARSE_ERROR} or {@link A2aJsonRpcError#INVALID_REQUEST}
     */
    public static A2aJsonRpcRequest parseRequest(String json) {
        if (json == null || json.isBlank()) {
            throw A2aException.invalidRequest("Request body must not be empty");
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw A2aException.parseError(e.getOriginalMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw A2aException.invalidRequest("JSON-RPC request must be a JSON object");
        }
        JsonNode versionNode = root.get("jsonrpc");
        if (versionNode == null || !versionNode.isTextual()
                || !A2aJsonRpcRequest.JSONRPC_VERSION.equals(versionNode.asText())) {
            throw A2aException.invalidRequest("Field 'jsonrpc' must be \"2.0\"");
        }
        JsonNode methodNode = root.get("method");
        if (methodNode == null || !methodNode.isTextual() || methodNode.asText().isBlank()) {
            throw A2aException.invalidRequest("Field 'method' must be a non-blank string");
        }
        JsonNode idNode = root.has("id") ? root.get("id") : NullNode.getInstance();
        JsonNode paramsNode = root.get("params");
        if (paramsNode != null && !paramsNode.isNull() && !paramsNode.isObject()) {
            throw A2aException.invalidParams("Field 'params' must be a JSON object");
        }
        return new A2aJsonRpcRequest(
                A2aJsonRpcRequest.JSONRPC_VERSION,
                idNode,
                methodNode.asText().trim(),
                paramsNode
        );
    }

    public static A2aJsonRpcResponse parseResponse(String json) {
        if (json == null || json.isBlank()) {
            throw A2aException.parseError("Empty JSON-RPC response", null);
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !root.isObject()) {
                throw A2aException.parseError("JSON-RPC response must be a JSON object", null);
            }
            JsonNode id = root.has("id") ? root.get("id") : NullNode.getInstance();
            JsonNode result = root.get("result");
            A2aJsonRpcError error = null;
            if (root.has("error") && !root.get("error").isNull()) {
                error = MAPPER.treeToValue(root.get("error"), A2aJsonRpcError.class);
            }
            String version = root.has("jsonrpc") && root.get("jsonrpc").isTextual()
                    ? root.get("jsonrpc").asText()
                    : A2aJsonRpcRequest.JSONRPC_VERSION;
            return new A2aJsonRpcResponse(version, id, result, error);
        } catch (A2aException e) {
            throw e;
        } catch (JsonProcessingException e) {
            throw A2aException.parseError(e.getOriginalMessage(), e);
        }
    }

    public static String writeRequest(Object id, String method, Object params) {
        Objects.requireNonNull(method, "method");
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jsonrpc", A2aJsonRpcRequest.JSONRPC_VERSION);
        root.set("id", id == null ? NullNode.getInstance() : MAPPER.valueToTree(id));
        root.put("method", method);
        if (params != null) {
            root.set("params", MAPPER.valueToTree(params));
        }
        return toJson(root);
    }

    public static String writeSuccessResponse(JsonNode id, Object result) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jsonrpc", A2aJsonRpcRequest.JSONRPC_VERSION);
        root.set("id", id == null ? NullNode.getInstance() : id);
        root.set("result", result == null ? NullNode.getInstance() : MAPPER.valueToTree(result));
        return toJson(root);
    }

    public static String writeErrorResponse(JsonNode id, A2aJsonRpcError error) {
        Objects.requireNonNull(error, "error");
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jsonrpc", A2aJsonRpcRequest.JSONRPC_VERSION);
        root.set("id", id == null ? NullNode.getInstance() : id);
        root.set("error", MAPPER.valueToTree(error));
        return toJson(root);
    }

    /**
     * Encodes an {@link A2aStreamEvent} as a standard A2A JSON-RPC 2.0 SSE frame:
     * {@code data: {"jsonrpc":"2.0","id":...,"result":{...}}\n\n}.
     */
    public static String encodeSseFrame(JsonNode id, A2aStreamEvent event) {
        Objects.requireNonNull(event, "event");
        return "data: " + writeSuccessResponse(id, event) + "\n\n";
    }

    /**
     * Encodes a JSON-RPC 2.0 error as an SSE {@code data:} frame.
     */
    public static String encodeSseErrorFrame(JsonNode id, A2aJsonRpcError error) {
        Objects.requireNonNull(error, "error");
        return "data: " + writeErrorResponse(id, error) + "\n\n";
    }

    /**
     * Parses a single SSE {@code data:} payload (either wrapped in a JSON-RPC 2.0 response envelope
     * or as a raw {@link A2aStreamEvent} JSON object).
     *
     * @throws A2aException if the frame carries a JSON-RPC {@code error} or malformed JSON
     */
    public static A2aStreamEvent parseSseData(String data) {
        if (data == null || data.isBlank()) {
            throw A2aException.parseError("Empty SSE data payload", null);
        }
        try {
            JsonNode root = MAPPER.readTree(data);
            if (root == null || !root.isObject()) {
                throw A2aException.parseError("SSE data payload must be a JSON object", null);
            }
            if (root.has("error") && !root.get("error").isNull()) {
                A2aJsonRpcError err = MAPPER.treeToValue(root.get("error"), A2aJsonRpcError.class);
                throw A2aException.rpc(err);
            }
            JsonNode eventNode = root.has("result") ? root.get("result") : root;
            if (eventNode == null || !eventNode.isObject()) {
                throw A2aException.parseError("SSE JSON-RPC result must be a JSON object", null);
            }
            return MAPPER.treeToValue(eventNode, A2aStreamEvent.class);
        } catch (A2aException e) {
            throw e;
        } catch (JsonProcessingException e) {
            throw A2aException.parseError(e.getOriginalMessage(), e);
        }
    }

    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new A2aException("Failed to serialize JSON: " + e.getMessage(), e);
        }
    }

    public static <T> T fromJson(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw A2aException.parseError(e.getOriginalMessage(), e);
        }
    }

    public static <T> T treeToValue(JsonNode node, Class<T> type) {
        try {
            return MAPPER.treeToValue(node, type);
        } catch (JsonProcessingException e) {
            throw A2aException.invalidParams("Failed to deserialize " + type.getSimpleName() + ": " + e.getOriginalMessage());
        }
    }
}
