package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;
import dev.openhusky.sandbox.remote.RemoteSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;
import dev.openhusky.sandbox.remote.SandboxHandle;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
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

    private static final Pattern HTTP_SCHEME_PATTERN =
            Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    private final InstaBoxWireClient wireClient;
    private final boolean autoWakeOnAttach;
    private final boolean autoWakeOnConflict;
    private final String defaultWorkspaceRoot;

    private InstaBoxSandboxProvider(Builder builder) {
        String resolvedBaseUrl = trimTrailingSlash(builder.baseUrl);
        if (resolvedBaseUrl.isBlank() || !HTTP_SCHEME_PATTERN.matcher(resolvedBaseUrl).find()) {
            throw new IllegalArgumentException("baseUrl must start with http:// or https://");
        }
        String resolvedKey = builder.apiKey != null ? builder.apiKey : System.getenv(ENV_API_KEY);
        if (resolvedKey == null || resolvedKey.isBlank()) {
            throw new IllegalArgumentException(
                    "InstaBox API key must be provided via builder.apiKey(...) or " + ENV_API_KEY);
        }
        HttpClient resolvedHttpClient = builder.httpClient != null
                ? builder.httpClient
                : ProviderConfig.builder(PROVIDER_ID, resolvedBaseUrl)
                        .connectTimeout(builder.connectTimeout)
                        .build()
                        .effectiveHttpClient();
        this.wireClient = new InstaBoxWireClient(
                resolvedBaseUrl,
                resolvedKey.trim(),
                resolvedHttpClient,
                builder.requestTimeout,
                builder.operationTimeout,
                builder.operationPollWaitSeconds
        );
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
        return wireClient.baseUrl();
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
        ObjectNode body = InstaBoxWireClient.mapper().createObjectNode();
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

        HttpRequest req = wireClient.newRequest("/v1/machines", wireClient.requestTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(InstaBoxWireClient.HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(InstaBoxWireClient.writeJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = wireClient.sendString(req);
        int status = resp.statusCode();
        if (status != 200 && status != 201 && status != 202) {
            throw InstaBoxWireClient.apiException("create machine", status, resp.body());
        }

        JsonNode root = InstaBoxWireClient.parseJson(resp.body(), "create machine response");
        final String machineId;
        InstaBoxWireClient.MachineInfo machineInfo;
        if (status == 202 || root.has("machineId")) {
            InstaBoxWireClient.OperationInfo op = InstaBoxWireClient.parseOperation(root);
            if (!op.isTerminal()) {
                op = wireClient.pollOperation(op.id(), wireClient.operationTimeout());
            }
            if (op.isFailed()) {
                throw new SandboxException("InstaBox create operation '" + op.id() + "' failed: " + op.errorSummary());
            }
            machineId = op.machineId();
            machineInfo = op.machine() != null ? op.machine() : wireClient.getMachine(machineId);
        } else {
            machineInfo = InstaBoxWireClient.parseMachine(root);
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
                wireClient.baseUrl(),
                expiresAt,
                mergedMeta
        );
        return new InstaBoxSandbox(wireClient, autoWakeOnConflict, handle);
    }

    @Override
    public InstaBoxSandbox attach(SandboxHandle handle) {
        Objects.requireNonNull(handle, "handle");
        if (!PROVIDER_ID.equals(handle.provider())) {
            throw new IllegalArgumentException(
                    "SandboxHandle provider mismatch: expected '" + PROVIDER_ID + "', got '" + handle.provider() + "'");
        }
        InstaBoxWireClient.MachineInfo machine = wireClient.getMachine(handle.sandboxId());
        InstaBoxSandbox sandbox = new InstaBoxSandbox(wireClient, autoWakeOnConflict, handle);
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
        HttpRequest req = wireClient.newRequest(
                        "/v1/machines/" + InstaBoxWireClient.urlEncodePathSegment(machineId),
                        wireClient.requestTimeout())
                .header("Accept", "application/json")
                .header(InstaBoxWireClient.HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .header(InstaBoxWireClient.HEADER_CONFIRM_DELETE, machineId)
                .DELETE()
                .build();

        HttpResponse<String> resp = wireClient.sendString(req);
        int status = resp.statusCode();
        if (status == 200 || status == 204 || status == 404) {
            return;
        }
        if (status == 202) {
            InstaBoxWireClient.OperationInfo op = InstaBoxWireClient.parseOperation(
                    InstaBoxWireClient.parseJson(resp.body(), "delete machine response"));
            if (!op.isTerminal()) {
                op = wireClient.pollOperation(op.id(), wireClient.operationTimeout());
            }
            if (op.isFailed()) {
                throw new SandboxException("InstaBox delete operation '" + op.id() + "' failed: " + op.errorSummary());
            }
            return;
        }
        throw InstaBoxWireClient.apiException("delete machine '" + machineId + "'", status, resp.body());
    }

    @Override
    public String toString() {
        return "InstaBoxSandboxProvider{baseUrl='" + wireClient.baseUrl()
                + "', defaultWorkspaceRoot='" + defaultWorkspaceRoot + "'}";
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
