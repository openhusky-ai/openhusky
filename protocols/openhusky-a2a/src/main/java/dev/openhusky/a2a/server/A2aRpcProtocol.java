package dev.openhusky.a2a.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.codec.A2aJsonRpcRequest;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.core.runtime.SessionAccessDeniedException;

/**
 * Container-agnostic A2A JSON-RPC 2.0 protocol helpers shared across HTTP server adapters
 * (pure JDK {@link A2aJdkHttpHandler} and outer Spring MVC adapters).
 *
 * <p>Uses only JDK standard library, Jackson, and {@code openhusky-a2a} / {@code openhusky-core}
 * types — zero servlet API and zero {@code com.sun.net.httpserver} dependencies.</p>
 */
public final class A2aRpcProtocol {

    public static final String WELL_KNOWN_AGENT_CARD_PATH = "/.well-known/agent-card.json";
    public static final String WELL_KNOWN_LEGACY_AGENT_CARD_PATH = "/.well-known/agent.json";
    public static final String DEFAULT_RPC_PATH = "/a2a";

    private static final int HTTP_OK = 200;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int SERVER_ERROR_CODE = -32000;

    private A2aRpcProtocol() {}

    /**
     * Parsed parameters for {@code tasks/get}.
     */
    public record TasksGetParams(String taskId, Integer historyLength) {}

    /**
     * Parsed parameters for {@code tasks/cancel}.
     */
    public record TasksCancelParams(String taskId, String reason) {}

    /**
     * Container-agnostic HTTP status + JSON-RPC error pair produced by {@link #mapException(Throwable)}.
     */
    public record RpcErrorResponse(int httpStatus, A2aJsonRpcError error) {

        /**
         * Serializes this error as a JSON-RPC 2.0 error response envelope for {@code id}.
         */
        public String toJson(JsonNode id) {
            return A2aJsonRpcCodec.writeErrorResponse(id, error);
        }
    }

    /**
     * Parses and validates a JSON-RPC 2.0 request envelope.
     *
     * @throws A2aException with {@link A2aJsonRpcError#PARSE_ERROR},
     *                      {@link A2aJsonRpcError#INVALID_REQUEST}, or {@link A2aJsonRpcError#INVALID_PARAMS}
     */
    public static A2aJsonRpcRequest parseRequest(String rawBody) {
        return A2aJsonRpcCodec.parseRequest(rawBody);
    }

    /**
     * Parses and validates parameters for {@code message/send} and {@code message/stream}.
     *
     * @throws A2aException with {@link A2aJsonRpcError#INVALID_PARAMS} when invalid
     */
    public static A2aSendParams parseSendParams(JsonNode params) {
        if (params == null || !params.isObject()) {
            throw A2aException.invalidParams("Field 'params' must be a JSON object");
        }
        if (!params.has("message") || !params.get("message").isObject()) {
            throw A2aException.invalidParams("Field 'params.message' is required");
        }
        return A2aJsonRpcCodec.treeToValue(params, A2aSendParams.class);
    }

    /**
     * Parses and validates parameters for {@code tasks/get}.
     *
     * @throws A2aException with {@link A2aJsonRpcError#INVALID_PARAMS} when invalid
     */
    public static TasksGetParams parseTasksGetParams(JsonNode params) {
        if (params == null || !params.isObject()) {
            throw A2aException.invalidParams("Field 'params' is required");
        }
        String taskId = textOrNull(params, "id");
        if (taskId == null || taskId.isBlank()) {
            throw A2aException.invalidParams("Field 'id' is required");
        }
        Integer historyLength = null;
        if (params.has("historyLength") && !params.get("historyLength").isNull()) {
            if (!params.get("historyLength").isIntegralNumber()) {
                throw A2aException.invalidParams("Field 'historyLength' must be an integer");
            }
            historyLength = params.get("historyLength").asInt();
        }
        return new TasksGetParams(taskId, historyLength);
    }

    /**
     * Parses and validates parameters for {@code tasks/cancel}.
     *
     * @throws A2aException with {@link A2aJsonRpcError#INVALID_PARAMS} when invalid
     */
    public static TasksCancelParams parseTasksCancelParams(JsonNode params) {
        if (params == null || !params.isObject()) {
            throw A2aException.invalidParams("Field 'params' is required");
        }
        String taskId = textOrNull(params, "id");
        if (taskId == null || taskId.isBlank()) {
            throw A2aException.invalidParams("Field 'id' is required");
        }
        String reason = textOrNull(params, "reason");
        if ((reason == null || reason.isBlank()) && params.has("metadata") && params.get("metadata").isObject()) {
            reason = textOrNull(params.get("metadata"), "reason");
        }
        return new TasksCancelParams(taskId, reason);
    }

    /**
     * Verifies that {@code agentCard} advertises streaming support, throwing an
     * {@link A2aJsonRpcError#UNSUPPORTED_OPERATION} {@link A2aException} when disabled.
     */
    public static void requireStreamingEnabled(AgentCard agentCard) {
        if (agentCard != null && agentCard.capabilities() != null && !agentCard.capabilities().streaming()) {
            throw A2aException.unsupportedOperation(
                    "Streaming is disabled on agent '" + agentCard.name() + "'");
        }
    }

    /**
     * Maps server-side exceptions to their canonical HTTP status code and JSON-RPC 2.0 error payload:
     * <ul>
     *   <li>{@link SessionAccessDeniedException} &rarr; HTTP 403 / code {@code -32000}</li>
     *   <li>{@link A2aAuthException} &rarr; HTTP {@code ex.statusCode()} / code {@code -32000}</li>
     *   <li>{@link A2aException} &rarr; HTTP 200 / {@code ex.toJsonRpcError()}</li>
     *   <li>{@link IllegalArgumentException} &rarr; HTTP 200 / {@link A2aJsonRpcError#INVALID_PARAMS}</li>
     *   <li>Any other {@link Throwable} &rarr; HTTP 200 / {@link A2aJsonRpcError#INTERNAL_ERROR}</li>
     * </ul>
     */
    public static RpcErrorResponse mapException(Throwable ex) {
        if (ex instanceof SessionAccessDeniedException) {
            return new RpcErrorResponse(HTTP_FORBIDDEN,
                    A2aJsonRpcError.of(SERVER_ERROR_CODE, messageOrDefault(ex, "Forbidden")));
        }
        if (ex instanceof A2aAuthException authEx) {
            return new RpcErrorResponse(authEx.statusCode(),
                    A2aJsonRpcError.of(SERVER_ERROR_CODE, messageOrDefault(authEx, "Unauthorized")));
        }
        if (ex instanceof A2aException a2aEx) {
            return new RpcErrorResponse(HTTP_OK, a2aEx.toJsonRpcError());
        }
        if (ex instanceof IllegalArgumentException) {
            return new RpcErrorResponse(HTTP_OK,
                    A2aJsonRpcError.invalidParams(messageOrDefault(ex, "Invalid params")));
        }
        return new RpcErrorResponse(HTTP_OK,
                A2aJsonRpcError.internalError(messageOrDefault(ex, "Internal error")));
    }

    /**
     * Normalizes an A2A JSON-RPC HTTP path to a leading-slash, no-trailing-slash path,
     * falling back to {@link #DEFAULT_RPC_PATH} when {@code path} is null or blank.
     */
    public static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return DEFAULT_RPC_PATH;
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Returns {@code ex.getMessage()} if non-null and non-blank, otherwise {@code fallback}.
     */
    public static String messageOrDefault(Throwable ex, String fallback) {
        if (ex == null) {
            return fallback;
        }
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }
}
