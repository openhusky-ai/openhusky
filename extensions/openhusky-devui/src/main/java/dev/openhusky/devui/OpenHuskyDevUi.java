package dev.openhusky.devui;

import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiHttpPrincipalResolver;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One-line embedded developer workbench for OpenHusky business agents.
 *
 * <p>Binds strictly to {@code 127.0.0.1} by default and refuses non-loopback hosts unless
 * explicitly authorized via {@link Builder#allowRemote(boolean)} or a
 * {@link Builder#principalResolver(AgUiHttpPrincipalResolver)}.</p>
 *
 * <p><strong>Approval broker note:</strong> When using {@link ApprovalMode#BLOCKING} with an
 * {@link AgentRuntime} that already has its own {@link AgUiApprovalBroker} configured via
 * {@code .approvalHandler(broker)}, pass the same instance via {@link Builder#approvalBroker(AgUiApprovalBroker)}
 * (or pass the {@link AgUiRunner} directly). {@link ApprovalMode#SUSPEND} works automatically across any
 * {@code SessionStore} with zero shared broker.</p>
 */
public final class OpenHuskyDevUi implements AutoCloseable {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 8089;

    private final String host;
    private final String basePath;
    private final DevUiApiService apiService;
    private final DevUiStaticAssets staticAssets;
    private final AgUiHttpPrincipalResolver principalResolver;
    private final Duration heartbeatInterval;
    private final List<AgUiRunner> ownedRunners;
    private final DevUiJdkHttpServer httpServer;

    private OpenHuskyDevUi(Builder builder, boolean startServer) throws IOException {
        if (builder.entries.isEmpty()) {
            throw new IllegalStateException("At least one agent must be registered on OpenHuskyDevUi");
        }
        this.host = (builder.host == null || builder.host.isBlank()) ? DEFAULT_HOST : builder.host.trim();
        this.basePath = normalizeBasePath(builder.basePath);
        if (!isLoopbackHost(this.host) && !builder.allowRemote && builder.principalResolver == null) {
            throw new IllegalStateException(
                    "Refusing to bind OpenHuskyDevUi to non-loopback host '" + this.host
                            + "' without allowRemote(true) or a principalResolver");
        }
        this.principalResolver = builder.principalResolver;
        this.heartbeatInterval = builder.heartbeatInterval != null
                ? builder.heartbeatInterval
                : Duration.ofSeconds(15);

        Map<String, DevUiApiService.AgentRegistration> registrations = new LinkedHashMap<>();
        List<AgUiRunner> createdRunners = new ArrayList<>();
        for (Builder.AgentEntry entry : builder.entries.values()) {
            AgUiRunner runner = entry.existingRunner();
            AgUiApprovalBroker broker = null;
            if (runner != null) {
                broker = runner.approvalBroker() != null ? runner.approvalBroker() : builder.sharedBroker;
            } else {
                if (entry.runtime().approvalHandler() instanceof AgUiApprovalBroker runtimeBroker) {
                    broker = runtimeBroker;
                } else if (builder.sharedBroker != null) {
                    broker = builder.sharedBroker;
                } else if (entry.runtime().approvalMode() == ApprovalMode.BLOCKING
                        && entry.runtime().approvalHandler() == null) {
                    broker = new AgUiApprovalBroker();
                }
                AgUiRunner.Builder rb = AgUiRunner.builder(entry.runtime());
                if (broker != null) {
                    rb.approvalBroker(broker);
                }
                runner = rb.build();
                createdRunners.add(runner);
            }
            registrations.put(entry.name(), new DevUiApiService.AgentRegistration(
                    entry.name(), entry.runtime(), runner, broker));
        }

        this.ownedRunners = List.copyOf(createdRunners);
        this.apiService = new DevUiApiService(
                registrations,
                builder.defaultAgent,
                builder.readOnly,
                builder.evalExportBridge
        );
        this.staticAssets = new DevUiStaticAssets(builder.staticDirOverride);
        if (startServer) {
            this.httpServer = new DevUiJdkHttpServer(
                    this.host,
                    builder.port,
                    this.basePath,
                    this.apiService,
                    this.staticAssets,
                    this.principalResolver,
                    this.heartbeatInterval
            );
            this.httpServer.start();
        } else {
            this.httpServer = null;
        }
    }

    /** One-line launch bound strictly to {@code 127.0.0.1:8089} with a single {@code "default"} agent. */
    public static OpenHuskyDevUi serve(AgentRuntime runtime) throws IOException {
        return serve(runtime, DEFAULT_PORT);
    }

    /** One-line launch bound strictly to {@code 127.0.0.1:<port>} with a single {@code "default"} agent. */
    public static OpenHuskyDevUi serve(AgentRuntime runtime, int port) throws IOException {
        return builder().agent("default", runtime).port(port).start();
    }

    public static Builder builder() {
        return new Builder();
    }

    public int port() {
        return httpServer != null ? httpServer.port() : -1;
    }

    public String host() {
        return host;
    }

    public String basePath() {
        return basePath;
    }

    public String baseUrl() {
        if (httpServer == null) {
            throw new IllegalStateException("OpenHuskyDevUi was built without starting an HTTP server");
        }
        String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return "http://" + formattedHost + ":" + httpServer.port() + basePath;
    }

    public DevUiApiService apiService() {
        return apiService;
    }

    /**
     * Stops HTTP server, aborts active DevUI runs, and closes DevUI-owned {@link AgUiRunner}s &amp; executors.
     * NEVER closes caller-provided {@link AgentRuntime} instances.
     */
    @Override
    public void close() {
        if (httpServer != null) {
            httpServer.stop();
        }
        for (AgUiRunner runner : ownedRunners) {
            try {
                runner.abortAll("DevUI shutting down");
            } catch (RuntimeException ignored) {}
            try {
                runner.close();
            } catch (RuntimeException ignored) {}
        }
    }

    static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String trimmed = host.trim();
        if ("127.0.0.1".equals(trimmed)
                || "localhost".equalsIgnoreCase(trimmed)
                || "::1".equals(trimmed)
                || "[::1]".equals(trimmed)) {
            return true;
        }
        if ("0.0.0.0".equals(trimmed) || "::".equals(trimmed) || "[::]".equals(trimmed)) {
            return false;
        }
        try {
            return InetAddress.getByName(trimmed).isLoopbackAddress();
        } catch (UnknownHostException ignored) {
            return false;
        }
    }

    static String normalizeBasePath(String basePath) {
        if (basePath == null || basePath.isBlank() || "/".equals(basePath.trim())) {
            return "";
        }
        String normalized = basePath.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return "/".equals(normalized) ? "" : normalized;
    }

    public static final class Builder {
        private record AgentEntry(String name, AgentRuntime runtime, AgUiRunner existingRunner) {}

        private final Map<String, AgentEntry> entries = new LinkedHashMap<>();
        private String defaultAgent;
        private String host = DEFAULT_HOST;
        private int port = DEFAULT_PORT;
        private String basePath = "";
        private boolean readOnly = false;
        private boolean allowRemote = false;
        private AgUiHttpPrincipalResolver principalResolver;
        private AgUiApprovalBroker sharedBroker;
        private Duration heartbeatInterval = Duration.ofSeconds(15);
        private Path staticDirOverride;
        private DevUiEvalExportBridge evalExportBridge;

        private Builder() {}

        public Builder agent(String name, AgentRuntime runtime) {
            return agent(name, runtime, null);
        }

        public Builder agent(String name, AgentRuntime runtime, AgUiRunner existingRunner) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Agent name must not be blank");
            }
            Objects.requireNonNull(runtime, "runtime");
            String trimmed = name.trim();
            entries.put(trimmed, new AgentEntry(trimmed, runtime, existingRunner));
            return this;
        }

        public Builder defaultAgent(String name) {
            this.defaultAgent = name;
            return this;
        }

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("port must be in [0, 65535]: " + port);
            }
            this.port = port;
            return this;
        }

        public Builder basePath(String basePath) {
            this.basePath = basePath;
            return this;
        }

        public Builder readOnly(boolean readOnly) {
            this.readOnly = readOnly;
            return this;
        }

        public Builder allowRemote(boolean allowRemote) {
            this.allowRemote = allowRemote;
            return this;
        }

        public Builder principalResolver(AgUiHttpPrincipalResolver resolver) {
            this.principalResolver = resolver;
            return this;
        }

        public Builder approvalBroker(AgUiApprovalBroker sharedBroker) {
            this.sharedBroker = sharedBroker;
            return this;
        }

        public Builder heartbeatInterval(Duration interval) {
            this.heartbeatInterval = interval;
            return this;
        }

        public Builder staticDirOverride(Path devUiDir) {
            this.staticDirOverride = devUiDir;
            return this;
        }

        Builder evalExportBridge(DevUiEvalExportBridge evalExportBridge) {
            this.evalExportBridge = evalExportBridge;
            return this;
        }

        public OpenHuskyDevUi build() {
            try {
                return new OpenHuskyDevUi(this, false);
            } catch (IOException e) {
                throw new IllegalStateException("Unexpected IO error during build()", e);
            }
        }

        public OpenHuskyDevUi start() throws IOException {
            return new OpenHuskyDevUi(this, true);
        }
    }
}
