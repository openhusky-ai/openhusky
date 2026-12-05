package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;
import dev.openhusky.sandbox.remote.RemoteSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;
import dev.openhusky.sandbox.remote.SandboxHandle;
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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Pure-JDK {@link RemoteSandboxProvider} targeting the InstaBox REST/SSE API
 * ({@code https://api.instabox.sh}, OpenAPI 3.1).
 *
 * <p>Uses only {@link HttpClient}, Jackson, and SLF4J with zero framework dependencies.
 * Credentials ({@code X-API-Key}) remain strictly in memory on the provider instance and are
 * NEVER persisted into {@link SandboxHandle} or logged.</p>
 */
public final class InstaBoxSandboxProvider implements RemoteSandboxProvider {

    public static final String PROVIDER_ID = "instabox";
    public static final String DEFAULT_BASE_URL = "https://api.instabox.sh";
    public static final String DEFAULT_WORKSPACE_ROOT = "/data/home";
    public static final String ENV_API_KEY = "INSTABOX_API_KEY";
    public static final String ENV_BASE_URL = "INSTABOX_BASE_URL";

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration DEFAULT_OPERATION_TIMEOUT = Duration.ofSeconds(180);
    public static final int DEFAULT_OPERATION_POLL_WAIT_SECONDS = 25;

    static final String HEADER_API_KEY = "X-API-Key";
    static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String HEADER_CONFIRM_DELETE = "X-Confirm-Delete";
    static final String USER_AGENT = "openhusky-sandbox-instabox/0.4";

    private static final Logger log = LoggerFactory.getLogger(InstaBoxSandboxProvider.class);
    private static final Pattern HTTP_SCHEME_PATTERN =
            Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final Duration operationTimeout;
    private final int operationPollWaitSeconds;
    private final boolean autoWakeOnAttach;
    private final boolean autoWakeOnConflict;
    private final String defaultWorkspaceRoot;

    private InstaBoxSandboxProvider(Builder builder) {
        this.baseUrl = trimTrailingSlash(builder.baseUrl);
        if (this.baseUrl.isBlank() || !HTTP_SCHEME_PATTERN.matcher(this.baseUrl).find()) {
            throw new IllegalArgumentException("baseUrl must start with http:// or https://");
        }
        String resolvedKey = builder.apiKey != null ? builder.apiKey : System.getenv(ENV_API_KEY);
        if (resolvedKey == null || resolvedKey.isBlank()) {
            throw new IllegalArgumentException(
                    "InstaBox API key must be provided via builder.apiKey(...) or " + ENV_API_KEY);
        }
        this.apiKey = resolvedKey.trim();
        this.httpClient = builder.httpClient != null
                ? builder.httpClient
                : ProviderConfig.builder(PROVIDER_ID, this.baseUrl)
                        .connectTimeout(builder.connectTimeout)
                        .build()
                        .effectiveHttpClient();
        this.requestTimeout = builder.requestTimeout;
        this.operationTimeout = builder.operationTimeout;
        this.operationPollWaitSeconds = builder.operationPollWaitSeconds;
        this.autoWakeOnAttach = builder.autoWakeOnAttach;
        this.autoWakeOnConflict = builder.autoWakeOnConflict;
        this.defaultWorkspaceRoot = SandboxPaths.normalizePosixRoot(builder.defaultWorkspaceRoot);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static InstaBoxSandboxProvider fromEnv() {
        Builder b = builder();
        String envBase = System.getenv(ENV_BASE_URL);
        if (envBase != null && !envBase.isBlank()) {
            b.baseUrl(envBase);
        }
        return b.build();
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String defaultWorkspaceRoot() {
        return defaultWorkspaceRoot;
    }

    public boolean autoWakeOnAttach() {
        return autoWakeOnAttach;
    }

    public boolean autoWakeOnConflict() {
        return autoWakeOnConflict;
    }

    @Override
    public InstaBoxSandbox create(RemoteSandboxSpec spec) {
        RemoteSandboxSpec effective = spec == null ? RemoteSandboxSpec.defaults() : spec;
        ObjectNode body = MAPPER.createObjectNode();
        if (effective.name() != null) {
            body.put("name", effective.name());
        }
        if (effective.image() != null) {
            body.put("templateId", effective.image());
        }
        if (effective.vcpus() != null) {
            body.put("vcpus", effective.vcpus());
        }
        if (effective.memoryMb() != null) {
            body.put("memMiB", effective.memoryMb());
        }
        if (effective.diskGb() != null) {
            body.put("persistentDiskGiB", effective.diskGb());
        }
        if (effective.autoSuspendAfterSeconds() != null) {
            body.put("autoSuspendAfterSeconds", effective.autoSuspendAfterSeconds());
        }
        if (!effective.env().isEmpty()) {
            ObjectNode envNode = body.putObject("env");
            effective.env().forEach(envNode::put);
        }
        if (!effective.metadata().isEmpty()) {
            ObjectNode metaNode = body.putObject("metadata");
            effective.metadata().forEach(metaNode::put);
        }

        HttpRequest req = newRequest("/v1/machines", requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = sendString(req);
        int status = resp.statusCode();
        if (status != 200 && status != 201 && status != 202) {
            throw apiException("create machine", status, resp.body());
        }

        JsonNode root = parseJson(resp.body(), "create machine response");
        final String machineId;
        MachineInfo machineInfo;
        if (status == 202 || root.has("machineId")) {
            OperationInfo op = parseOperation(root);
            if (!op.isTerminal()) {
                op = pollOperation(op.id(), operationTimeout);
            }
            if (op.isFailed()) {
                throw new SandboxException("InstaBox create operation '" + op.id() + "' failed: " + op.errorSummary());
            }
            machineId = op.machineId();
            machineInfo = op.machine() != null ? op.machine() : getMachine(machineId);
        } else {
            machineInfo = parseMachine(root);
            machineId = machineInfo.id();
        }

        if (machineId == null || machineId.isBlank()) {
            throw new SandboxException("InstaBox create machine returned empty machineId");
        }

        String wsRoot = effective.workspaceRoot() != null ? effective.workspaceRoot() : defaultWorkspaceRoot;
        Map<String, String> mergedMeta = new LinkedHashMap<>();
        mergedMeta.putAll(effective.metadata());
        if (machineInfo != null && !machineInfo.metadata().isEmpty()) {
            mergedMeta.putAll(machineInfo.metadata());
        }
        Instant expiresAt = machineInfo != null
                ? (machineInfo.deleteAt() != null ? machineInfo.deleteAt() : machineInfo.archiveAt())
                : null;

        SandboxHandle handle = new SandboxHandle(
                PROVIDER_ID,
                machineId,
                wsRoot,
                baseUrl,
                expiresAt,
                mergedMeta
        );
        return new InstaBoxSandbox(this, handle);
    }

    @Override
    public InstaBoxSandbox attach(SandboxHandle handle) {
        Objects.requireNonNull(handle, "handle");
        if (!PROVIDER_ID.equals(handle.provider())) {
            throw new IllegalArgumentException(
                    "SandboxHandle provider mismatch: expected '" + PROVIDER_ID + "', got '" + handle.provider() + "'");
        }
        MachineInfo machine = getMachine(handle.sandboxId());
        InstaBoxSandbox sandbox = new InstaBoxSandbox(this, handle);
        if (autoWakeOnAttach && !machine.isRunning()) {
            sandbox.ensureRunning(machine);
        }
        return sandbox;
    }

    @Override
    public void destroy(SandboxHandle handle) {
        Objects.requireNonNull(handle, "handle");
        if (!PROVIDER_ID.equals(handle.provider())) {
            throw new IllegalArgumentException(
                    "SandboxHandle provider mismatch: expected '" + PROVIDER_ID + "', got '" + handle.provider() + "'");
        }
        String machineId = handle.sandboxId();
        HttpRequest req = newRequest("/v1/machines/" + urlEncodePathSegment(machineId), requestTimeout)
                .header("Accept", "application/json")
                .header(HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .header(HEADER_CONFIRM_DELETE, machineId)
                .DELETE()
                .build();

        HttpResponse<String> resp = sendString(req);
        int status = resp.statusCode();
        if (status == 200 || status == 204 || status == 404) {
            return;
        }
        if (status == 202) {
            OperationInfo op = parseOperation(parseJson(resp.body(), "delete machine response"));
            if (!op.isTerminal()) {
                op = pollOperation(op.id(), operationTimeout);
            }
            if (op.isFailed()) {
                throw new SandboxException("InstaBox delete operation '" + op.id() + "' failed: " + op.errorSummary());
            }
            return;
        }
        throw apiException("delete machine '" + machineId + "'", status, resp.body());
    }

    @Override
    public String toString() {
        return "InstaBoxSandboxProvider{baseUrl='" + baseUrl + "', defaultWorkspaceRoot='" + defaultWorkspaceRoot + "'}";
    }

    // ---- Package-private wire helpers shared with InstaBoxSandbox ----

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

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        String s = url.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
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

    public static final class Builder {
        private String baseUrl = DEFAULT_BASE_URL;
        private String apiKey;
        private HttpClient httpClient;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private Duration operationTimeout = DEFAULT_OPERATION_TIMEOUT;
        private int operationPollWaitSeconds = DEFAULT_OPERATION_POLL_WAIT_SECONDS;
        private boolean autoWakeOnAttach = true;
        private boolean autoWakeOnConflict = true;
        private String defaultWorkspaceRoot = DEFAULT_WORKSPACE_ROOT;

        private Builder() {}

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
            return this;
        }

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = requirePositive(connectTimeout, "connectTimeout");
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requirePositive(requestTimeout, "requestTimeout");
            return this;
        }

        public Builder operationTimeout(Duration operationTimeout) {
            this.operationTimeout = requirePositive(operationTimeout, "operationTimeout");
            return this;
        }

        public Builder operationPollWaitSeconds(int seconds) {
            if (seconds < 1 || seconds > 30) {
                throw new IllegalArgumentException("operationPollWaitSeconds must be between 1 and 30");
            }
            this.operationPollWaitSeconds = seconds;
            return this;
        }

        public Builder autoWakeOnAttach(boolean autoWakeOnAttach) {
            this.autoWakeOnAttach = autoWakeOnAttach;
            return this;
        }

        public Builder autoWakeOnConflict(boolean autoWakeOnConflict) {
            this.autoWakeOnConflict = autoWakeOnConflict;
            return this;
        }

        public Builder defaultWorkspaceRoot(String defaultWorkspaceRoot) {
            this.defaultWorkspaceRoot = SandboxPaths.normalizePosixRoot(defaultWorkspaceRoot);
            return this;
        }

        public InstaBoxSandboxProvider build() {
            return new InstaBoxSandboxProvider(this);
        }

        private static Duration requirePositive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isZero() || value.isNegative()) {
                throw new IllegalArgumentException(name + " must be positive");
            }
            return value;
        }
    }
}
