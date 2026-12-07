package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.sandbox.SandboxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Package-private HTTP wire client, operation poller, and JSON codec for the InstaBox REST/SSE API.
 */
final class InstaBoxWireClient {

    static final String HEADER_API_KEY = "X-API-Key";
    static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String HEADER_CONFIRM_DELETE = "X-Confirm-Delete";
    static final String USER_AGENT = "openhusky-sandbox-instabox/0.4";

    private static final Logger log = LoggerFactory.getLogger(InstaBoxWireClient.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final Duration operationTimeout;
    private final int operationPollWaitSeconds;

    InstaBoxWireClient(
            String baseUrl,
            String apiKey,
            HttpClient httpClient,
            Duration requestTimeout,
            Duration operationTimeout,
            int operationPollWaitSeconds
    ) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.operationTimeout = Objects.requireNonNull(operationTimeout, "operationTimeout");
        this.operationPollWaitSeconds = operationPollWaitSeconds;
    }

    String baseUrl() {
        return baseUrl;
    }

    HttpClient httpClient() {
        return httpClient;
    }

    Duration requestTimeout() {
        return requestTimeout;
    }

    Duration operationTimeout() {
        return operationTimeout;
    }

    HttpRequest.Builder newRequest(String pathAndQuery, Duration timeout) {
        Duration effectiveTimeout = timeout != null ? timeout : requestTimeout;
        return HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + pathAndQuery))
                .timeout(effectiveTimeout)
                .header(HEADER_API_KEY, apiKey)
                .header("User-Agent", USER_AGENT);
    }

    HttpResponse<String> sendString(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Interrupted while calling InstaBox API", e);
        } catch (IOException e) {
            throw new SandboxException("InstaBox HTTP request failed: " + e.getMessage(), e);
        }
    }

    HttpResponse<byte[]> sendBytes(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Interrupted while calling InstaBox API", e);
        } catch (IOException e) {
            throw new SandboxException("InstaBox HTTP request failed: " + e.getMessage(), e);
        }
    }

    HttpResponse<InputStream> sendStream(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Interrupted while calling InstaBox API", e);
        } catch (IOException e) {
            throw new SandboxException("InstaBox HTTP request failed: " + e.getMessage(), e);
        }
    }

    MachineInfo getMachine(String machineId) {
        HttpRequest req = newRequest("/v1/machines/" + urlEncodePathSegment(machineId), requestTimeout)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = sendString(req);
        if (resp.statusCode() == 404) {
            throw new SandboxException("InstaBox machine not found: " + machineId);
        }
        if (resp.statusCode() != 200) {
            throw apiException("get machine '" + machineId + "'", resp.statusCode(), resp.body());
        }
        return parseMachine(parseJson(resp.body(), "get machine response"));
    }

    OperationInfo pollOperation(String operationId, Duration timeout) {
        if (operationId == null || operationId.isBlank()) {
            throw new SandboxException("Cannot poll blank InstaBox operationId");
        }
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        long backoffMs = 50L;

        while (true) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                throw new SandboxException("Timed out waiting for InstaBox operation '" + operationId + "'");
            }
            int waitSec = (int) Math.min(operationPollWaitSeconds, Math.max(1L, (remainingMs + 999L) / 1000L));
            Duration httpTimeout = Duration.ofSeconds(waitSec + 15L);
            String path = "/v1/operations/" + urlEncodePathSegment(operationId) + "?wait=" + waitSec + "s";

            long beforeNanos = System.nanoTime();
            HttpRequest req = newRequest(path, httpTimeout)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = sendString(req);
            if (resp.statusCode() != 200) {
                throw apiException("poll operation '" + operationId + "'", resp.statusCode(), resp.body());
            }

            OperationInfo op = parseOperation(parseJson(resp.body(), "operation response"));
            if (op.isTerminal()) {
                return op;
            }

            // If server answered quickly without long-polling, apply small bounded backoff.
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beforeNanos);
            if (elapsedMs < 200L) {
                long sleepMs = Math.min(backoffMs, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())));
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SandboxException("Interrupted while polling InstaBox operation '" + operationId + "'", e);
                }
                backoffMs = Math.min(500L, backoffMs * 2L);
            }
        }
    }

    static ObjectMapper mapper() {
        return MAPPER;
    }

    static String writeJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new SandboxException("Failed to encode JSON request: " + e.getMessage(), e);
        }
    }

    static JsonNode parseJson(String body, String context) {
        if (body == null || body.isBlank()) {
            throw new SandboxException("Empty JSON body in " + context);
        }
        try {
            return MAPPER.readTree(body);
        } catch (Exception e) {
            throw new SandboxException("Invalid JSON in " + context + ": " + e.getMessage(), e);
        }
    }

    static ApiError parseError(String body) {
        if (body == null || body.isBlank()) {
            return new ApiError("", "", null, false);
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode err = root.has("error") && root.get("error").isObject() ? root.get("error") : root;
            String code = err.path("code").asText("");
            String message = err.path("message").asText("");
            JsonNode opNode = err.get("operationId");
            String opId = (opNode != null && !opNode.isNull() && !opNode.asText("").isBlank())
                    ? opNode.asText()
                    : null;
            boolean retryable = err.path("retryable").asBoolean(false);
            return new ApiError(code, message, opId, retryable);
        } catch (Exception ignored) {
            String snippet = body.length() > 300 ? body.substring(0, 300) + "..." : body;
            return new ApiError("", snippet.trim(), null, false);
        }
    }

    static SandboxException apiException(String action, int statusCode, String body) {
        ApiError err = parseError(body);
        StringBuilder msg = new StringBuilder("InstaBox ")
                .append(action)
                .append(" failed (HTTP ")
                .append(statusCode)
                .append(")");
        if (!err.code().isEmpty()) {
            msg.append(" [").append(err.code()).append("]");
        }
        if (!err.message().isEmpty()) {
            msg.append(": ").append(err.message());
        }
        return new SandboxException(msg.toString());
    }

    static MachineInfo parseMachine(JsonNode node) {
        String id = node.path("id").asText("");
        String state = node.path("state").asText("");
        JsonNode opNode = node.get("operationId");
        String opId = (opNode != null && !opNode.isNull() && !opNode.asText("").isBlank())
                ? opNode.asText()
                : null;
        Instant autoSuspendedAt = parseInstantOrNull(textOrNull(node, "autoSuspendedAt"));
        Instant archiveAt = parseInstantOrNull(textOrNull(node, "archiveAt"));
        Instant deleteAt = parseInstantOrNull(textOrNull(node, "deleteAt"));
        Map<String, String> metadata = new LinkedHashMap<>();
        JsonNode metaNode = node.get("metadata");
        if (metaNode != null && metaNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = metaNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (entry.getValue() != null && !entry.getValue().isNull()) {
                    metadata.put(entry.getKey(), entry.getValue().asText());
                }
            }
        }
        return new MachineInfo(id, state, opId, autoSuspendedAt, archiveAt, deleteAt, metadata);
    }

    static OperationInfo parseOperation(JsonNode node) {
        String id = node.path("id").asText("");
        String machineId = node.path("machineId").asText("");
        String type = node.path("type").asText("");
        String state = node.path("state").asText("");
        JsonNode errNode = node.get("error");
        ApiError error = null;
        if (errNode != null && errNode.isObject()) {
            JsonNode opNode = errNode.get("operationId");
            String opId = (opNode != null && !opNode.isNull() && !opNode.asText("").isBlank())
                    ? opNode.asText()
                    : null;
            error = new ApiError(
                    errNode.path("code").asText(""),
                    errNode.path("message").asText(""),
                    opId,
                    errNode.path("retryable").asBoolean(false)
            );
        }
        JsonNode machineNode = node.get("machine");
        MachineInfo machine = (machineNode != null && machineNode.isObject()) ? parseMachine(machineNode) : null;
        return new OperationInfo(id, machineId, type, state, error, machine);
    }

    static Instant parseInstantOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            log.debug("Ignoring unparseable InstaBox timestamp '{}'", raw);
            return null;
        }
    }

    static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        String text = child.asText();
        return text == null || text.isBlank() ? null : text;
    }

    static String urlEncodeQuery(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String urlEncodePathSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String readAndCloseStream(InputStream in) {
        if (in == null) {
            return "";
        }
        try (InputStream s = in) {
            return new String(s.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Best-effort cleanup.
        }
    }

    record ApiError(String code, String message, String operationId, boolean retryable) {}

    record MachineInfo(
            String id,
            String state,
            String operationId,
            Instant autoSuspendedAt,
            Instant archiveAt,
            Instant deleteAt,
            Map<String, String> metadata
    ) {
        boolean isRunning() {
            return "running".equalsIgnoreCase(state);
        }
    }

    record OperationInfo(
            String id,
            String machineId,
            String type,
            String state,
            ApiError error,
            MachineInfo machine
    ) {
        boolean isTerminal() {
            return "succeeded".equalsIgnoreCase(state) || "failed".equalsIgnoreCase(state);
        }

        boolean isFailed() {
            return "failed".equalsIgnoreCase(state);
        }

        String errorSummary() {
            if (error == null) {
                return "unknown error";
            }
            if (!error.code().isEmpty() && !error.message().isEmpty()) {
                return "[" + error.code() + "] " + error.message();
            }
            if (!error.message().isEmpty()) {
                return error.message();
            }
            return error.code().isEmpty() ? "unknown error" : error.code();
        }
    }
}
