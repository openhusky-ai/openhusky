package dev.openhusky.mcp.server;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.util.HuskyExecutors;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone pure-JDK {@link HttpServer} hosting an {@link McpServer} over MCP Streamable HTTP.
 *
 * <p>Binds {@code 127.0.0.1} by default and enforces Fail-Closed authentication: binding a
 * non-loopback address without {@link McpHttpPrincipalResolver} or explicit
 * {@code allowUnauthenticatedRemote(true)} throws {@link IllegalStateException}.</p>
 */
public final class McpHttpServer implements AutoCloseable {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 8088;

    private final McpServer server;
    private final String host;
    private final String endpointPath;
    private final HttpServer httpServer;
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private McpHttpServer(Builder builder) throws IOException {
        this.server = Objects.requireNonNull(builder.server, "server");
        this.host = (builder.host == null || builder.host.isBlank()) ? DEFAULT_HOST : builder.host.trim();
        this.endpointPath = JdkHttpMcpServerHandler.normalizePath(builder.endpointPath);

        if (!isLoopbackHost(this.host)
                && !builder.allowUnauthenticatedRemote
                && builder.principalResolver == null) {
            throw new IllegalStateException(
                    "Refusing to bind McpHttpServer to non-loopback host '" + this.host
                            + "' without principalResolver or explicit allowUnauthenticatedRemote(true)");
        }

        JdkHttpMcpServerHandler.Builder handlerBuilder = JdkHttpMcpServerHandler.builder(server)
                .endpointPath(this.endpointPath)
                .principalResolver(builder.principalResolver)
                .maxRequestBodyBytes(builder.maxRequestBodyBytes)
                .validateOrigin(builder.validateOrigin)
                .allowedOrigins(builder.allowedOrigins)
                .corsAllowOrigin(builder.corsAllowOrigin)
                .heartbeatInterval(builder.heartbeatInterval);

        this.executor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-http-server-");
        try {
            this.httpServer = HttpServer.create(new InetSocketAddress(this.host, builder.port), 0);
            this.httpServer.setExecutor(this.executor);
            this.httpServer.createContext("/", handlerBuilder.build());
            this.httpServer.start();
        } catch (IOException | RuntimeException ex) {
            HuskyExecutors.close(this.executor);
            throw ex;
        }
    }

    public static McpHttpServer start(McpServer server, int port) throws IOException {
        return builder(server).port(port).start();
    }

    public static Builder builder(McpServer server) {
        return new Builder(server);
    }

    public int port() {
        return httpServer.getAddress().getPort();
    }

    public String host() {
        return host;
    }

    public String endpointPath() {
        return endpointPath;
    }

    public String endpointUrl() {
        String urlHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return "http://" + urlHost + ":" + port() + endpointPath;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            httpServer.stop(0);
        } finally {
            server.close();
            HuskyExecutors.close(executor);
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

    public static final class Builder {
        private final McpServer server;
        private String host = DEFAULT_HOST;
        private int port = DEFAULT_PORT;
        private String endpointPath = JdkHttpMcpServerHandler.DEFAULT_ENDPOINT_PATH;
        private McpHttpPrincipalResolver principalResolver;
        private boolean allowUnauthenticatedRemote = false;
        private int maxRequestBodyBytes = JdkHttpMcpServerHandler.DEFAULT_MAX_REQUEST_BODY_BYTES;
        private boolean validateOrigin = true;
        private Collection<String> allowedOrigins = java.util.List.of();
        private String corsAllowOrigin;
        private Duration heartbeatInterval = Duration.ofSeconds(15);

        private Builder(McpServer server) {
            this.server = Objects.requireNonNull(server, "server");
        }

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("port must be between 0 and 65535, got: " + port);
            }
            this.port = port;
            return this;
        }

        public Builder endpointPath(String endpointPath) {
            this.endpointPath = endpointPath;
            return this;
        }

        public Builder principalResolver(McpHttpPrincipalResolver resolver) {
            this.principalResolver = resolver;
            return this;
        }

        public Builder allowUnauthenticatedRemote(boolean allow) {
            this.allowUnauthenticatedRemote = allow;
            return this;
        }

        public Builder maxRequestBodyBytes(int maxBytes) {
            if (maxBytes <= 0) {
                throw new IllegalArgumentException("maxRequestBodyBytes must be positive: " + maxBytes);
            }
            this.maxRequestBodyBytes = maxBytes;
            return this;
        }

        public Builder validateOrigin(boolean validateOrigin) {
            this.validateOrigin = validateOrigin;
            return this;
        }

        public Builder allowedOrigins(Collection<String> origins) {
            this.allowedOrigins = origins == null ? java.util.List.of() : origins;
            return this;
        }

        public Builder corsAllowOrigin(String corsAllowOrigin) {
            this.corsAllowOrigin = corsAllowOrigin;
            return this;
        }

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public McpHttpServer start() throws IOException {
            return new McpHttpServer(this);
        }
    }
}
