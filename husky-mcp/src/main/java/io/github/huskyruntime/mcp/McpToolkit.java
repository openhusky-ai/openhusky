package io.github.huskyruntime.mcp;

import io.github.huskyruntime.core.tool.AgentTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Multi-server MCP lifecycle manager that initializes configured servers, aggregates their
 * tools into a flat {@code List<AgentTool>} for {@code AgentRuntime.Builder.tools(...)},
 * and supports resilient startup as well as dynamic tool list refresh.
 */
public final class McpToolkit implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpToolkit.class);

    private final McpToolNaming naming;
    private final Map<String, McpClient> clients;
    private final Map<String, Throwable> startupErrors;
    private final AtomicReference<List<AgentTool>> cachedTools = new AtomicReference<>(List.of());

    private McpToolkit(Builder builder) {
        this.naming = builder.naming;
        Map<String, McpClient> activeClients = new LinkedHashMap<>();
        Map<String, Throwable> errors = new LinkedHashMap<>();
        List<AgentTool> discoveredTools = new ArrayList<>();

        List<McpClient> candidates = new ArrayList<>(builder.clients);
        for (McpServerConfig config : builder.servers) {
            candidates.add(createClient(config, builder.authProviderFactory));
        }

        for (McpClient client : candidates) {
            String name = client.serverName();
            try {
                client.initialize();
                List<AgentTool> serverTools = client.toAgentTools(naming);
                activeClients.put(name, client);
                discoveredTools.addAll(serverTools);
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

        this.clients = Map.copyOf(activeClients);
        this.startupErrors = Map.copyOf(errors);
        this.cachedTools.set(List.copyOf(discoveredTools));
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

    public void refreshAllTools() {
        List<AgentTool> refreshed = new ArrayList<>();
        for (McpClient client : clients.values()) {
            refreshed.addAll(client.toAgentTools(naming));
        }
        cachedTools.set(List.copyOf(refreshed));
    }

    @Override
    public void close() {
        for (McpClient client : clients.values()) {
            closeQuietly(client);
        }
    }

    private static McpClient createClient(
            McpServerConfig config,
            Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory
    ) {
        return switch (config) {
            case McpServerConfig.Stdio stdio -> {
                StdioMcpTransport transport = StdioMcpTransport.builder(stdio.command())
                        .environment(stdio.env())
                        .workingDirectory(stdio.workingDirectory())
                        .build();
                McpClient.Builder cb = McpClient.builder(stdio.name(), transport)
                        .trustReadOnlyHint(stdio.trustReadOnlyHint());
                if (stdio.timeout() != null) {
                    cb.defaultTimeout(stdio.timeout());
                }
                yield cb.build();
            }
            case McpServerConfig.StreamableHttp http -> {
                StreamableHttpMcpTransport.Builder tb = StreamableHttpMcpTransport.builder(http.url())
                        .headers(http.headers());
                if (authProviderFactory != null) {
                    McpAuthProvider authProvider = authProviderFactory.apply(http);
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
                yield cb.build();
            }
        };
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

        public McpToolkit build() {
            return new McpToolkit(this);
        }
    }
}
