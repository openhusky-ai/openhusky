package dev.openhusky.cluster.redis;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Immutable connection configuration for standalone, Sentinel, and Cluster Redis topologies
 * (RFC-031 §2.2, §4.3).
 *
 * <p>Credentials and URI userinfo are strictly redacted in {@link #toString()}.</p>
 */
public final class RedisClientConfig {

    public enum Mode {
        STANDALONE,
        SENTINEL,
        CLUSTER
    }

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(2);
    public static final Duration DEFAULT_SOCKET_TIMEOUT = Duration.ofSeconds(2);
    public static final Duration DEFAULT_POOL_WAIT_TIMEOUT = Duration.ofSeconds(2);
    public static final int DEFAULT_MAX_POOL_SIZE = 32;
    public static final int DEFAULT_MAX_IDLE = 16;
    public static final int DEFAULT_MAX_RETRIES = 3;

    private final Mode mode;
    private final URI uri;
    private final List<String> nodes;
    private final String sentinelMaster;
    private final String username;
    private final String password;
    private final String sentinelUsername;
    private final String sentinelPassword;
    private final boolean ssl;
    private final int database;
    private final Duration connectTimeout;
    private final Duration socketTimeout;
    private final Duration poolWaitTimeout;
    private final int maxPoolSize;
    private final int maxIdle;
    private final int maxRetries;
    private final String clientName;

    private RedisClientConfig(Builder builder) {
        this.mode = Objects.requireNonNull(builder.mode, "mode");
        this.uri = builder.uri;
        this.nodes = builder.nodes == null ? List.of() : List.copyOf(builder.nodes);
        this.sentinelMaster = blankToNull(builder.sentinelMaster);
        this.username = blankToNull(builder.username);
        this.password = builder.password == null || builder.password.isEmpty() ? null : builder.password;
        this.sentinelUsername = blankToNull(builder.sentinelUsername);
        this.sentinelPassword = builder.sentinelPassword == null || builder.sentinelPassword.isEmpty()
                ? null : builder.sentinelPassword;
        this.ssl = builder.ssl || (this.uri != null && "rediss".equalsIgnoreCase(this.uri.getScheme()));
        this.database = Math.max(0, builder.database);
        this.connectTimeout = requirePositive(builder.connectTimeout, "connectTimeout");
        this.socketTimeout = requirePositive(builder.socketTimeout, "socketTimeout");
        this.poolWaitTimeout = requirePositive(builder.poolWaitTimeout, "poolWaitTimeout");
        if (builder.maxPoolSize <= 0) {
            throw new IllegalArgumentException("maxPoolSize must be positive: " + builder.maxPoolSize);
        }
        if (builder.maxIdle < 0) {
            throw new IllegalArgumentException("maxIdle must be >= 0: " + builder.maxIdle);
        }
        if (builder.maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0: " + builder.maxRetries);
        }
        this.maxPoolSize = builder.maxPoolSize;
        this.maxIdle = Math.min(builder.maxIdle, builder.maxPoolSize);
        this.maxRetries = builder.maxRetries;
        this.clientName = blankToNull(builder.clientName);

        validateTopology();
    }

    private void validateTopology() {
        switch (mode) {
            case STANDALONE -> {
                if (uri == null) {
                    throw new IllegalArgumentException("Redis standalone mode requires openhusky.cluster.redis.uri");
                }
                String scheme = uri.getScheme();
                if (scheme == null || (!"redis".equalsIgnoreCase(scheme) && !"rediss".equalsIgnoreCase(scheme))) {
                    throw new IllegalArgumentException("Redis URI scheme must be redis:// or rediss://");
                }
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new IllegalArgumentException("Redis URI must include a host");
                }
            }
            case SENTINEL -> {
                if (sentinelMaster == null) {
                    throw new IllegalArgumentException("Redis sentinel mode requires 'sentinelMaster'");
                }
                if (nodes.isEmpty()) {
                    throw new IllegalArgumentException("Redis sentinel mode requires at least one node in 'nodes'");
                }
            }
            case CLUSTER -> {
                if (nodes.isEmpty()) {
                    throw new IllegalArgumentException("Redis cluster mode requires at least one seed node in 'nodes'");
                }
            }
        }
    }

    public static RedisClientConfig uri(String uri) {
        return builder().mode(Mode.STANDALONE).uri(uri).build();
    }

    public static RedisClientConfig uri(URI uri) {
        return builder().mode(Mode.STANDALONE).uri(uri).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Mode mode() { return mode; }
    public URI uri() { return uri; }
    public List<String> nodes() { return nodes; }
    public String sentinelMaster() { return sentinelMaster; }
    public String username() { return username; }
    public String password() { return password; }
    public String sentinelUsername() { return sentinelUsername; }
    public String sentinelPassword() { return sentinelPassword; }
    public boolean ssl() { return ssl; }
    public int database() { return database; }
    public Duration connectTimeout() { return connectTimeout; }
    public Duration socketTimeout() { return socketTimeout; }
    public Duration poolWaitTimeout() { return poolWaitTimeout; }
    public int maxPoolSize() { return maxPoolSize; }
    public int maxIdle() { return maxIdle; }
    public int maxRetries() { return maxRetries; }
    public String clientName() { return clientName; }

    /**
     * Returns a sanitized URI string safe for logs and exception messages (userinfo stripped).
     */
    public static String redactUri(URI uri) {
        if (uri == null) {
            return "<none>";
        }
        String scheme = uri.getScheme() != null ? uri.getScheme() : "redis";
        String host = uri.getHost() != null ? uri.getHost() : "";
        int port = uri.getPort();
        String path = uri.getRawPath() != null ? uri.getRawPath() : "";
        String userPrefix = uri.getRawUserInfo() != null ? "***@" : "";
        return scheme + "://" + userPrefix + host + (port > 0 ? ":" + port : "") + path;
    }

    public static String redactNode(String node) {
        if (node == null || node.isBlank()) {
            return "<empty>";
        }
        int at = node.lastIndexOf('@');
        return at >= 0 ? "***@" + node.substring(at + 1) : node;
    }

    @Override
    public String toString() {
        return "RedisClientConfig{"
                + "mode=" + mode
                + (uri != null ? ", uri=" + redactUri(uri) : "")
                + (!nodes.isEmpty() ? ", nodes=" + nodes.stream().map(RedisClientConfig::redactNode).toList() : "")
                + (sentinelMaster != null ? ", sentinelMaster='" + sentinelMaster + '\'' : "")
                + ", ssl=" + ssl
                + ", connectTimeout=" + connectTimeout
                + ", socketTimeout=" + socketTimeout
                + ", poolWaitTimeout=" + poolWaitTimeout
                + ", maxPoolSize=" + maxPoolSize
                + ", maxIdle=" + maxIdle
                + '}';
    }

    private static Duration requirePositive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive: " + d);
        }
        return d;
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    public static final class Builder {
        private Mode mode = Mode.STANDALONE;
        private URI uri;
        private List<String> nodes = List.of();
        private String sentinelMaster;
        private String username;
        private String password;
        private String sentinelUsername;
        private String sentinelPassword;
        private boolean ssl;
        private int database;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration socketTimeout = DEFAULT_SOCKET_TIMEOUT;
        private Duration poolWaitTimeout = DEFAULT_POOL_WAIT_TIMEOUT;
        private int maxPoolSize = DEFAULT_MAX_POOL_SIZE;
        private int maxIdle = DEFAULT_MAX_IDLE;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private String clientName = "openhusky";

        private Builder() {}

        public Builder mode(Mode mode) {
            this.mode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        public Builder uri(String uri) {
            if (uri == null || uri.isBlank()) {
                this.uri = null;
                return this;
            }
            try {
                return uri(URI.create(uri.trim()));
            } catch (IllegalArgumentException invalidUri) {
                throw new IllegalArgumentException("Invalid openhusky.cluster.redis.uri");
            }
        }

        public Builder uri(URI uri) {
            this.uri = uri;
            return this;
        }

        public Builder nodes(List<String> nodes) {
            this.nodes = nodes == null ? List.of() : nodes.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(String::trim)
                    .toList();
            return this;
        }

        public Builder sentinelMaster(String sentinelMaster) {
            this.sentinelMaster = sentinelMaster;
            return this;
        }

        public Builder username(String username) {
            this.username = username;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder sentinelUsername(String sentinelUsername) {
            this.sentinelUsername = sentinelUsername;
            return this;
        }

        public Builder sentinelPassword(String sentinelPassword) {
            this.sentinelPassword = sentinelPassword;
            return this;
        }

        public Builder ssl(boolean ssl) {
            this.ssl = ssl;
            return this;
        }

        public Builder database(int database) {
            this.database = database;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        public Builder socketTimeout(Duration socketTimeout) {
            this.socketTimeout = socketTimeout;
            return this;
        }

        public Builder poolWaitTimeout(Duration poolWaitTimeout) {
            this.poolWaitTimeout = poolWaitTimeout;
            return this;
        }

        public Builder maxPoolSize(int maxPoolSize) {
            this.maxPoolSize = maxPoolSize;
            return this;
        }

        public Builder maxIdle(int maxIdle) {
            this.maxIdle = maxIdle;
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder clientName(String clientName) {
            this.clientName = clientName;
            return this;
        }

        public RedisClientConfig build() {
            return new RedisClientConfig(this);
        }
    }
}
