package dev.openhusky.mcp;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResolutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Multi-server MCP lifecycle manager and {@link ToolProvider} that initializes configured servers,
 * aggregates their tools in deterministic server registration order, supports resilient startup,
 * debounced single-server virtual-thread auto-refresh on {@code notifications/tools/list_changed},
 * and optional non-blocking Stale-While-Revalidate {@code refreshTtl}.
 */
public final class McpToolkit implements AutoCloseable, ToolProvider {

    private static final Logger log = LoggerFactory.getLogger(McpToolkit.class);
    private static final Duration DEFAULT_REFRESH_DEBOUNCE = Duration.ofMillis(200);

    private final McpToolNaming naming;
    private final Map<String, McpClient> clients;
    private final Map<String, Throwable> startupErrors;
    private final ConcurrentHashMap<String, List<AgentTool>> toolsByServer = new ConcurrentHashMap<>();
    private final ReentrantLock snapshotLock = new ReentrantLock();
    private final AtomicReference<List<AgentTool>> cachedTools = new AtomicReference<>(List.of());
    private final Map<String, ServerRefreshCoordinator> refreshCoordinators;
    private final List<AutoCloseable> listenerHandles;
    private final long refreshDebounceNanos;
    private final long refreshTtlNanos;
    private final AtomicBoolean ttlRefreshInFlight = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile long lastGlobalRefreshNanos;

    private McpToolkit(Builder builder) {
        this.naming = builder.naming;
        this.refreshDebounceNanos = builder.refreshDebounce.toNanos();
        this.refreshTtlNanos = builder.refreshTtl != null ? builder.refreshTtl.toNanos() : 0L;

        Map<String, McpClient> activeClients = new LinkedHashMap<>();
        Map<String, Throwable> errors = new LinkedHashMap<>();

        List<McpClient> candidates = new ArrayList<>(builder.clients);
        for (McpServerConfig config : builder.servers) {
            candidates.add(createClient(config, builder));
        }

        for (McpClient client : candidates) {
            String name = client.serverName();
            try {
                client.initialize();
                List<AgentTool> serverTools = supportsTools(client) ? client.toAgentTools(naming) : List.of();
                activeClients.put(name, client);
                toolsByServer.put(name, serverTools);
            } catch (Throwable ex) {
                closeQuietly(client);
                if (!builder.resilientStartup) {
                    activeClients.values().forEach(McpToolkit::closeQuietly);
                    if (ex instanceof RuntimeException re) {
                        throw re;
                    }
                    if (ex instanceof Error err) {
                        throw err;
                    }
                    throw new McpException("Failed to initialize MCP server '" + name + "'", ex);
                }
                log.warn("MCP server '{}' failed during resilient startup: {}", name, ex.getMessage());
                errors.put(name, ex);
            }
        }

        this.clients = activeClients.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(activeClients));
        this.startupErrors = errors.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(errors));
        rebuildCachedTools();
        this.lastGlobalRefreshNanos = System.nanoTime();

        if (builder.autoRefreshOnToolsChanged && !this.clients.isEmpty()) {
            Map<String, ServerRefreshCoordinator> coords = new LinkedHashMap<>(this.clients.size());
            List<AutoCloseable> handles = new ArrayList<>(this.clients.size());
            for (Map.Entry<String, McpClient> entry : this.clients.entrySet()) {
                String serverName = entry.getKey();
                McpClient client = entry.getValue();
                ServerRefreshCoordinator coord = new ServerRefreshCoordinator(serverName, client);
                coords.put(serverName, coord);
                handles.add(client.addOnToolsChangedListener(coord::schedule));
            }
            this.refreshCoordinators = Collections.unmodifiableMap(coords);
            this.listenerHandles = List.copyOf(handles);
        } else {
            this.refreshCoordinators = Map.of();
            this.listenerHandles = List.of();
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static McpToolkit fromJsonFile(Path mcpJsonPath) {
        Objects.requireNonNull(mcpJsonPath, "mcpJsonPath");
        try {
            String json = Files.readString(mcpJsonPath, StandardCharsets.UTF_8);
            return fromJson(json);
        } catch (IOException e) {
            throw new McpException("Failed to read MCP configuration file: " + mcpJsonPath, e);
        }
    }

    public static McpToolkit fromJson(String json) {
        return builder().servers(McpServerConfig.parseMcpJson(json)).build();
    }

    /** Returns this toolkit as a {@link ToolProvider} for {@code AgentRuntime.Builder.toolProvider(...)}. */
    public ToolProvider asToolProvider() {
        return this;
    }

    @Override
    public List<AgentTool> resolve(ToolResolutionContext context) {
        maybeTriggerLazyTtlRefresh();
        return cachedTools.get();
    }

    public List<AgentTool> tools() {
        return cachedTools.get();
    }

    public Optional<McpClient> client(String serverName) {
        return Optional.ofNullable(clients.get(serverName));
    }

    public Map<String, McpClient> clients() {
        return clients;
    }

    public Map<String, Throwable> startupErrors() {
        return startupErrors;
    }

    /** Refreshes a single server's tool snapshot without touching other servers. */
    public void refreshServer(String serverName) {
        McpClient client = requireClient(serverName);
        List<AgentTool> fresh = supportsTools(client) ? client.toAgentTools(naming) : List.of();
        toolsByServer.put(serverName, fresh);
        rebuildCachedTools();
    }

    public void refreshAllTools() {
        for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
            McpClient client = entry.getValue();
            List<AgentTool> fresh = supportsTools(client) ? client.toAgentTools(naming) : List.of();
            toolsByServer.put(entry.getKey(), fresh);
        }
        lastGlobalRefreshNanos = System.nanoTime();
        rebuildCachedTools();
    }

    /**
     * Returns connected servers' non-blank {@code initialize.instructions} in deterministic
     * server registration order.
     */
    public Map<String, String> serverInstructionsByName() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
            McpModels.ServerInfo info = entry.getValue().serverInfo();
            if (info != null && info.instructions() != null && !info.instructions().isBlank()) {
                result.put(entry.getKey(), info.instructions().trim());
            }
        }
        return result.isEmpty() ? Map.of() : Collections.unmodifiableMap(result);
    }

    /**
     * Returns formatted aggregated instructions from all connected servers that declared
     * non-blank {@code instructions}, or {@code ""} if none did.
     */
    public String serverInstructions() {
        return serverInstructions(null);
    }

    /**
     * Filtered variant aggregating instructions only for servers matching {@code serverFilter}.
     */
    public String serverInstructions(Predicate<String> serverFilter) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
            String serverName = entry.getKey();
            if (serverFilter != null && !serverFilter.test(serverName)) {
                continue;
            }
            McpModels.ServerInfo info = entry.getValue().serverInfo();
            if (info == null || info.instructions() == null || info.instructions().isBlank()) {
                continue;
            }
            if (sb.isEmpty()) {
                sb.append("## Connected MCP Server Instructions\n\n");
            } else {
                sb.append("\n\n");
            }
            sb.append("### MCP Server: ").append(serverName).append('\n')
                    .append(info.instructions().trim());
        }
        return sb.toString();
    }

    /**
     * Convenience helper appending {@link #serverInstructions()} to {@code baseSystemPrompt}
     * (returning {@code baseSystemPrompt} unchanged if no server provided instructions).
     */
    public String appendServerInstructions(String baseSystemPrompt) {
        String instructions = serverInstructions();
        if (instructions.isEmpty()) {
            return baseSystemPrompt;
        }
        if (baseSystemPrompt == null || baseSystemPrompt.isBlank()) {
            return instructions;
        }
        return baseSystemPrompt.stripTrailing() + "\n\n" + instructions;
    }

    public McpResourceToolkit resourceToolkit() {
        return McpResourceToolkit.of(this);
    }

    public McpResourceToolkit.Builder resourceToolkitBuilder() {
        return McpResourceToolkit.builder(this);
    }

    public List<AgentTool> resourceTools() {
        return resourceToolkit().tools();
    }

    public ToolProvider resourceToolProvider() {
        return resourceToolkit();
    }

    public List<McpModels.ResourceInfo> listResources(String serverName) {
        return requireClient(serverName).listResources();
    }

    public List<McpModels.ResourceInfo> listResources(String serverName, McpRequestContext requestContext) {
        return requireClient(serverName).listResources(scopedContext(serverName, requestContext));
    }

    public List<McpModels.ResourceTemplate> listResourceTemplates(String serverName) {
        return requireClient(serverName).listResourceTemplates();
    }

    public List<McpModels.ResourceTemplate> listResourceTemplates(String serverName, McpRequestContext requestContext) {
        return requireClient(serverName).listResourceTemplates(scopedContext(serverName, requestContext));
    }

    public List<McpModels.ResourceContent> readResource(String serverName, String uri) {
        return requireClient(serverName).readResource(uri);
    }

    public List<McpModels.ResourceContent> readResource(String serverName,
                                                        String uri,
                                                        McpRequestContext requestContext) {
        return requireClient(serverName).readResource(uri, scopedContext(serverName, requestContext));
    }

    public List<McpModels.PromptInfo> listPrompts(String serverName) {
        return requireClient(serverName).listPrompts();
    }

    public List<McpModels.PromptInfo> listPrompts(String serverName, McpRequestContext requestContext) {
        return requireClient(serverName).listPrompts(scopedContext(serverName, requestContext));
    }

    public Map<String, List<McpModels.PromptInfo>> listAllPrompts() {
        return listAllPrompts(McpRequestContext.SYSTEM);
    }

    public Map<String, List<McpModels.PromptInfo>> listAllPrompts(McpRequestContext requestContext) {
        McpRequestContext baseCtx = requestContext == null ? McpRequestContext.SYSTEM : requestContext;
        Map<String, List<McpModels.PromptInfo>> all = new LinkedHashMap<>();
        for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
            String serverName = entry.getKey();
            McpClient client = entry.getValue();
            McpModels.ServerInfo info = client.serverInfo();
            if (info != null && info.capabilities().prompts()) {
                McpRequestContext scoped = new McpRequestContext(
                        serverName, baseCtx.principal(), baseCtx.toolAttributes());
                all.put(serverName, client.listPrompts(scoped));
            }
        }
        return all.isEmpty() ? Map.of() : Collections.unmodifiableMap(all);
    }

    public McpModels.PromptResult getPrompt(String serverName, String promptName, Map<String, String> arguments) {
        return requireClient(serverName).getPrompt(promptName, arguments);
    }

    public McpModels.PromptResult getPrompt(String serverName,
                                            String promptName,
                                            Map<String, String> arguments,
                                            McpRequestContext requestContext) {
        return requireClient(serverName).getPrompt(
                promptName, arguments, scopedContext(serverName, requestContext));
    }

    private McpClient requireClient(String serverName) {
        Objects.requireNonNull(serverName, "serverName");
        McpClient client = clients.get(serverName);
        if (client == null) {
            throw new IllegalArgumentException("Unknown MCP server: " + serverName);
        }
        return client;
    }

    private static McpRequestContext scopedContext(String serverName, McpRequestContext requestContext) {
        if (requestContext == null) {
            return McpRequestContext.forServer(serverName);
        }
        return new McpRequestContext(serverName, requestContext.principal(), requestContext.toolAttributes());
    }

    private static boolean supportsTools(McpClient client) {
        McpModels.ServerInfo info = client.serverInfo();
        return info == null || info.capabilities().tools();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (ServerRefreshCoordinator coord : refreshCoordinators.values()) {
            coord.signalShutdown();
        }
        for (AutoCloseable handle : listenerHandles) {
            try {
                handle.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
        for (McpClient client : clients.values()) {
            closeQuietly(client);
        }
    }

    private void rebuildCachedTools() {
        snapshotLock.lock();
        try {
            List<AgentTool> combined = new ArrayList<>();
            for (String serverName : clients.keySet()) {
                List<AgentTool> serverTools = toolsByServer.get(serverName);
                if (serverTools != null && !serverTools.isEmpty()) {
                    combined.addAll(serverTools);
                }
            }
            cachedTools.set(combined.isEmpty() ? List.of() : List.copyOf(combined));
        } finally {
            snapshotLock.unlock();
        }
    }

    private void maybeTriggerLazyTtlRefresh() {
        if (refreshTtlNanos <= 0L || closed.get() || clients.isEmpty()) {
            return;
        }
        if (System.nanoTime() - lastGlobalRefreshNanos < refreshTtlNanos) {
            return;
        }
        if (!ttlRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        HuskyExecutors.startThread("mcp-ttl-refresh", () -> {
            try {
                boolean anyUpdated = false;
                for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
                    if (closed.get()) {
                        return;
                    }
                    String serverName = entry.getKey();
                    try {
                        McpClient client = entry.getValue();
                        List<AgentTool> fresh = supportsTools(client) ? client.toAgentTools(naming) : List.of();
                        toolsByServer.put(serverName, fresh);
                        anyUpdated = true;
                    } catch (Exception ex) {
                        log.warn("Lazy TTL refresh failed for MCP server '{}'; preserving previous snapshot: {}",
                                serverName, ex.getMessage());
                    }
                }
                if (!closed.get()) {
                    if (anyUpdated) {
                        rebuildCachedTools();
                    }
                    lastGlobalRefreshNanos = System.nanoTime();
                }
            } finally {
                ttlRefreshInFlight.set(false);
            }
        });
    }

    private final class ServerRefreshCoordinator {
        private final String serverName;
        private final McpClient client;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition wake = lock.newCondition();
        private boolean dirty;
        private boolean workerActive;
        private long debounceUntilNanos;

        ServerRefreshCoordinator(String serverName, McpClient client) {
            this.serverName = serverName;
            this.client = client;
        }

        void schedule() {
            boolean launchWorker = false;
            lock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                dirty = true;
                debounceUntilNanos = System.nanoTime() + refreshDebounceNanos;
                if (!workerActive) {
                    workerActive = true;
                    launchWorker = true;
                } else {
                    wake.signalAll();
                }
            } finally {
                lock.unlock();
            }
            if (launchWorker) {
                HuskyExecutors.startThread("mcp-refresh-" + serverName, this::runLoop);
            }
        }

        void signalShutdown() {
            lock.lock();
            try {
                wake.signalAll();
            } finally {
                lock.unlock();
            }
        }

        private void runLoop() {
            while (true) {
                lock.lock();
                try {
                    while (!closed.get()) {
                        long remaining = debounceUntilNanos - System.nanoTime();
                        if (remaining <= 0L) {
                            break;
                        }
                        try {
                            wake.awaitNanos(remaining);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            workerActive = false;
                            return;
                        }
                    }
                    if (closed.get()) {
                        workerActive = false;
                        return;
                    }
                    dirty = false;
                } finally {
                    lock.unlock();
                }

                // Perform RPC strictly outside lock so stdout reader / callers never block.
                try {
                    List<AgentTool> fresh = supportsTools(client) ? client.toAgentTools(naming) : List.of();
                    if (!closed.get()) {
                        toolsByServer.put(serverName, fresh);
                        rebuildCachedTools();
                    }
                } catch (Exception ex) {
                    log.warn("Auto-refresh failed for MCP server '{}'; preserving previous tool snapshot: {}",
                            serverName, ex.getMessage());
                }

                lock.lock();
                try {
                    if (closed.get() || !dirty) {
                        workerActive = false;
                        return;
                    }
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    private static McpClient createClient(McpServerConfig config, Builder builder) {
        if (config instanceof McpServerConfig.Stdio stdio) {
            StdioMcpTransport transport = StdioMcpTransport.builder(stdio.command())
                    .environment(stdio.env())
                    .workingDirectory(stdio.workingDirectory())
                    .build();
            McpClient.Builder cb = McpClient.builder(stdio.name(), transport)
                    .trustReadOnlyHint(stdio.trustReadOnlyHint());
            if (stdio.timeout() != null) {
                cb.defaultTimeout(stdio.timeout());
            }
            return cb.build();
        } else if (config instanceof McpServerConfig.StreamableHttp http) {
            StreamableHttpMcpTransport.Builder tb = StreamableHttpMcpTransport.builder(http.url())
                    .headers(http.headers());
            if (builder.httpClient != null) {
                tb.httpClient(builder.httpClient);
            }
            if (builder.sessionMode != null) {
                tb.sessionMode(builder.sessionMode);
            }
            if (builder.maxScopedSessions != null) {
                tb.maxScopedSessions(builder.maxScopedSessions);
            }
            if (builder.sessionIdleTtl != null) {
                tb.sessionIdleTtl(builder.sessionIdleTtl);
            }
            if (builder.authProviderFactory != null) {
                McpAuthProvider authProvider = builder.authProviderFactory.apply(http);
                if (authProvider != null) {
                    tb.authProvider(authProvider);
                }
            }
            if (http.timeout() != null) {
                tb.requestTimeout(http.timeout());
            }
            McpClient.Builder cb = McpClient.builder(http.name(), tb.build())
                    .trustReadOnlyHint(http.trustReadOnlyHint());
            if (http.timeout() != null) {
                cb.defaultTimeout(http.timeout());
            }
            return cb.build();
        } else {
            throw new IllegalStateException("Unhandled McpServerConfig: " + config);
        }
    }

    private static void closeQuietly(McpClient client) {
        try {
            client.close();
        } catch (Exception e) {
            log.debug("Ignoring close error for MCP server '{}': {}", client.serverName(), e.getMessage());
        }
    }

    public static final class Builder {
        private final List<McpServerConfig> servers = new ArrayList<>();
        private final List<McpClient> clients = new ArrayList<>();
        private McpToolNaming naming = McpToolNaming.MCP_PREFIXED;
        private boolean resilientStartup = false;
        private Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory;
        private HttpClient httpClient;
        private StreamableHttpMcpTransport.SessionMode sessionMode;
        private Integer maxScopedSessions;
        private Duration sessionIdleTtl;
        private boolean autoRefreshOnToolsChanged = true;
        private Duration refreshDebounce = DEFAULT_REFRESH_DEBOUNCE;
        private Duration refreshTtl;

        public Builder server(McpServerConfig server) {
            this.servers.add(Objects.requireNonNull(server, "server"));
            return this;
        }

        public Builder servers(Collection<? extends McpServerConfig> servers) {
            if (servers != null) {
                servers.forEach(this::server);
            }
            return this;
        }

        public Builder stdioServer(String name, List<String> command) {
            return server(new McpServerConfig.Stdio(name, command, Map.of(), null, null));
        }

        public Builder httpServer(String name, String url, Map<String, String> headers) {
            return server(new McpServerConfig.StreamableHttp(name, url, headers, null));
        }

        public Builder client(McpClient client) {
            this.clients.add(Objects.requireNonNull(client, "client"));
            return this;
        }

        public Builder naming(McpToolNaming naming) {
            this.naming = naming == null ? McpToolNaming.MCP_PREFIXED : naming;
            return this;
        }

        public Builder resilientStartup(boolean resilientStartup) {
            this.resilientStartup = resilientStartup;
            return this;
        }

        public Builder authProviderFactory(Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory) {
            this.authProviderFactory = authProviderFactory;
            return this;
        }

        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public Builder sessionMode(StreamableHttpMcpTransport.SessionMode sessionMode) {
            this.sessionMode = sessionMode;
            return this;
        }

        public Builder maxScopedSessions(int maxScopedSessions) {
            if (maxScopedSessions <= 0) {
                throw new IllegalArgumentException("maxScopedSessions must be positive: " + maxScopedSessions);
            }
            this.maxScopedSessions = maxScopedSessions;
            return this;
        }

        public Builder sessionIdleTtl(Duration sessionIdleTtl) {
            if (sessionIdleTtl == null || sessionIdleTtl.isZero() || sessionIdleTtl.isNegative()) {
                throw new IllegalArgumentException("sessionIdleTtl must be positive: " + sessionIdleTtl);
            }
            this.sessionIdleTtl = sessionIdleTtl;
            return this;
        }

        public Builder autoRefreshOnToolsChanged(boolean autoRefreshOnToolsChanged) {
            this.autoRefreshOnToolsChanged = autoRefreshOnToolsChanged;
            return this;
        }

        public Builder refreshDebounce(Duration refreshDebounce) {
            if (refreshDebounce == null || refreshDebounce.isNegative()) {
                throw new IllegalArgumentException("refreshDebounce must be non-negative: " + refreshDebounce);
            }
            this.refreshDebounce = refreshDebounce;
            return this;
        }

        public Builder refreshTtl(Duration refreshTtl) {
            if (refreshTtl != null && (refreshTtl.isZero() || refreshTtl.isNegative())) {
                throw new IllegalArgumentException("refreshTtl must be positive: " + refreshTtl);
            }
            this.refreshTtl = refreshTtl;
            return this;
        }

        public McpToolkit build() {
            return new McpToolkit(this);
        }
    }
}
