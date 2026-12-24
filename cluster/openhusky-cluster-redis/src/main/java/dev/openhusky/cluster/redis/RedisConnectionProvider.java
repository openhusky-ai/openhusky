package dev.openhusky.cluster.redis;

import dev.openhusky.core.durable.DurableInfrastructureException;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Connection;
import redis.clients.jedis.ConnectionPool;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisCluster;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisSentinelPool;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.providers.ClusterConnectionProvider;
import redis.clients.jedis.exceptions.JedisAskDataException;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisMovedDataException;
import redis.clients.jedis.exceptions.JedisNoScriptException;
import redis.clients.jedis.util.SafeEncoder;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Separates pooled command execution from dedicated Pub/Sub subscriber connections across
 * standalone, Sentinel, and Cluster topologies (RFC-031 §2.2).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Borrowed {@link JedisPool} is allowed strictly for standalone mode, MUST be paired with
 *       matching subscriber connection config or factory, and is NEVER closed by this provider.</li>
 *   <li>Write Lua scripts execute directly on raw slot/node {@link Connection}s with transparent
 *       replay disabled: only explicitly non-executed {@code MOVED}, {@code ASK}, and {@code NOSCRIPT}
 *       responses trigger bounded redirection or script reload. Ambiguous network/timeout failures
 *       throw {@link RedisAmbiguousWriteException}.</li>
 *   <li>Subscriber connections are always created fresh (never checked out permanently from the
 *       command pool). Sentinel re-resolves the current master on reconnect; Cluster rotates across
 *       reachable nodes using regular Pub/Sub.</li>
 * </ul>
 */
public final class RedisConnectionProvider implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RedisConnectionProvider.class);
    private static final int MAX_CLUSTER_REDIRECTS = 5;

    private final RedisClientConfig.Mode mode;
    private final RedisClientConfig config;
    private final JedisPool standalonePool;
    private final boolean ownsCommandClient;
    private final JedisSentinelPool sentinelPool;
    private final JedisCluster clusterClient;
    private final ClusterConnectionProvider clusterConnectionProvider;
    private final DefaultJedisClientConfig nodeClientConfig;
    private final Supplier<Jedis> subscriberFactory;
    private final AtomicInteger clusterSubNodeCursor = new AtomicInteger();
    private final ConcurrentHashMap<String, String> shaCache = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private RedisConnectionProvider(
            RedisClientConfig.Mode mode,
            RedisClientConfig config,
            JedisPool standalonePool,
            boolean ownsCommandClient,
            JedisSentinelPool sentinelPool,
            JedisCluster clusterClient,
            ClusterConnectionProvider clusterConnectionProvider,
            DefaultJedisClientConfig nodeClientConfig,
            Supplier<Jedis> subscriberFactory
    ) {
        this.mode = mode;
        this.config = config;
        this.standalonePool = standalonePool;
        this.ownsCommandClient = ownsCommandClient;
        this.sentinelPool = sentinelPool;
        this.clusterClient = clusterClient;
        this.clusterConnectionProvider = clusterConnectionProvider;
        this.nodeClientConfig = nodeClientConfig;
        this.subscriberFactory = subscriberFactory;
    }

    /**
     * Creates an owned provider from {@link RedisClientConfig} for standalone, Sentinel, or Cluster.
     */
    public static RedisConnectionProvider create(RedisClientConfig config) {
        Objects.requireNonNull(config, "config");
        JedisPoolConfig poolConfig = buildPoolConfig(config);
        return switch (config.mode()) {
            case STANDALONE -> createStandaloneOwned(config, poolConfig);
            case SENTINEL -> createSentinelOwned(config, poolConfig);
            case CLUSTER -> createClusterOwned(config, poolConfig);
        };
    }

    /**
     * Wraps a caller-owned standalone {@link JedisPool} without taking ownership of the pool.
     * Caller MUST supply matching subscriber connection config via {@code subscriberConfig} or
     * {@code subscriberFactory}; silently connecting to localhost is forbidden.
     */
    public static RedisConnectionProvider fromBorrowedPool(
            JedisPool borrowedPool,
            RedisClientConfig subscriberConfig
    ) {
        Objects.requireNonNull(borrowedPool, "borrowedPool");
        Objects.requireNonNull(subscriberConfig, "subscriberConfig");
        if (subscriberConfig.mode() != RedisClientConfig.Mode.STANDALONE) {
            throw new IllegalArgumentException(
                    "Borrowed JedisPool is only supported for STANDALONE mode (got " + subscriberConfig.mode() + ")");
        }
        DefaultJedisClientConfig subCfg = buildClientConfig(subscriberConfig, false);
        HostAndPort target = parseUriHostAndPort(subscriberConfig.uri());
        return new RedisConnectionProvider(
                RedisClientConfig.Mode.STANDALONE,
                subscriberConfig,
                borrowedPool,
                false,
                null,
                null,
                null,
                subCfg,
                () -> new Jedis(target, subCfg)
        );
    }

    /**
     * Wraps a caller-owned standalone {@link JedisPool} paired with an explicit dedicated
     * subscriber {@link Jedis} factory. The borrowed pool is never closed by this provider.
     */
    public static RedisConnectionProvider fromBorrowedPool(
            JedisPool borrowedPool,
            Supplier<Jedis> subscriberFactory
    ) {
        Objects.requireNonNull(borrowedPool, "borrowedPool");
        Objects.requireNonNull(subscriberFactory, "subscriberFactory");
        return new RedisConnectionProvider(
                RedisClientConfig.Mode.STANDALONE,
                null,
                borrowedPool,
                false,
                null,
                null,
                null,
                null,
                subscriberFactory
        );
    }

    private static RedisConnectionProvider createStandaloneOwned(RedisClientConfig config, JedisPoolConfig poolConfig) {
        HostAndPort target = parseUriHostAndPort(config.uri());
        DefaultJedisClientConfig clientCfg = buildClientConfig(config, false);
        JedisPool pool = new JedisPool(poolConfig, target, clientCfg);
        return new RedisConnectionProvider(
                RedisClientConfig.Mode.STANDALONE,
                config,
                pool,
                true,
                null,
                null,
                null,
                clientCfg,
                () -> new Jedis(target, clientCfg)
        );
    }

    private static RedisConnectionProvider createSentinelOwned(RedisClientConfig config, JedisPoolConfig poolConfig) {
        Set<HostAndPort> sentinels = parseHostAndPorts(config.nodes(), 26379);
        DefaultJedisClientConfig masterCfg = buildClientConfig(config, false);
        DefaultJedisClientConfig sentinelCfg = buildSentinelClientConfig(config);
        JedisSentinelPool pool = new JedisSentinelPool(
                config.sentinelMaster(), sentinels, poolConfig, masterCfg, sentinelCfg);
        return new RedisConnectionProvider(
                RedisClientConfig.Mode.SENTINEL,
                config,
                null,
                true,
                pool,
                null,
                null,
                masterCfg,
                () -> {
                    HostAndPort master = pool.getCurrentHostMaster();
                    if (master == null) {
                        throw new DurableInfrastructureException("Sentinel returned no current master");
                    }
                    return new Jedis(master, masterCfg);
                }
        );
    }

    private static RedisConnectionProvider createClusterOwned(RedisClientConfig config, JedisPoolConfig poolConfig) {
        Set<HostAndPort> seedNodes = parseHostAndPorts(config.nodes(), 6379);
        DefaultJedisClientConfig nodeCfg = buildClientConfig(config, true);
        GenericObjectPoolConfig<Connection> connPoolConfig = buildConnectionPoolConfig(config);
        ClusterConnectionProvider clusterProvider = new ClusterConnectionProvider(seedNodes, nodeCfg, connPoolConfig);
        int maxAttempts = Math.max(1, config.maxRetries() + 1);
        Duration maxRetriesDuration = config.socketTimeout().multipliedBy(maxAttempts);
        JedisCluster cluster = new JedisCluster(clusterProvider, maxAttempts, maxRetriesDuration);
        return new RedisConnectionProvider(
                RedisClientConfig.Mode.CLUSTER,
                config,
                null,
                true,
                null,
                cluster,
                clusterProvider,
                nodeCfg,
                null
        );
    }

    public RedisClientConfig.Mode mode() {
        return mode;
    }

    public boolean ownsCommandClient() {
        return ownsCommandClient;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public RedisClientConfig config() {
        return config;
    }

    public int maxRetries() {
        return config != null ? config.maxRetries() : RedisClientConfig.DEFAULT_MAX_RETRIES;
    }

    public Duration socketTimeout() {
        return config != null ? config.socketTimeout() : RedisClientConfig.DEFAULT_SOCKET_TIMEOUT;
    }

    public Duration poolWaitTimeout() {
        return config != null ? config.poolWaitTimeout() : RedisClientConfig.DEFAULT_POOL_WAIT_TIMEOUT;
    }

    /**
     * Opens a fresh dedicated {@link Jedis} connection exclusively for Pub/Sub subscription.
     * Caller owns and must close the returned connection.
     */
    public Jedis openSubscriberConnection() {
        ensureOpen();
        if (mode == RedisClientConfig.Mode.CLUSTER) {
            return openClusterSubscriberConnection();
        }
        return subscriberFactory.get();
    }

    private Jedis openClusterSubscriberConnection() {
        List<HostAndPort> candidates = discoverClusterNodeAddresses();
        if (candidates.isEmpty()) {
            throw new DurableInfrastructureException("No reachable Redis Cluster nodes discovered");
        }
        int start = Math.floorMod(clusterSubNodeCursor.getAndIncrement(), candidates.size());
        RuntimeException lastError = null;
        for (int i = 0; i < candidates.size(); i++) {
            HostAndPort node = candidates.get((start + i) % candidates.size());
            Jedis candidate = null;
            try {
                candidate = new Jedis(node, nodeClientConfig);
                candidate.connect();
                return candidate;
            } catch (RuntimeException ex) {
                lastError = ex;
                if (candidate != null) {
                    closeQuietly(candidate);
                }
            }
        }
        throw new DurableInfrastructureException(
                "Failed to open Redis Cluster Pub/Sub connection to any node", lastError);
    }

    private List<HostAndPort> discoverClusterNodeAddresses() {
        Set<HostAndPort> nodes = new LinkedHashSet<>();
        try {
            Map<String, ConnectionPool> map = clusterClient.getClusterNodes();
            if (map != null) {
                for (String key : map.keySet()) {
                    try {
                        nodes.add(parseHostAndPort(key, 6379));
                    } catch (IllegalArgumentException ignored) {
                        // Skip malformed key
                    }
                }
            }
        } catch (RuntimeException ex) {
            LOG.debug("Failed to list cluster nodes from JedisCluster: {}", ex.getMessage());
        }
        if (nodes.isEmpty() && config != null) {
            nodes.addAll(parseHostAndPorts(config.nodes(), 6379));
        }
        return new ArrayList<>(nodes);
    }

    /**
     * Publishes a best-effort Pub/Sub notification on {@code channel}.
     */
    public long publish(String channel, String message) {
        ensureOpen();
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(message, "message");
        try {
            if (mode == RedisClientConfig.Mode.CLUSTER) {
                return clusterClient.publish(channel, message);
            }
            try (Jedis jedis = borrowPoolResource()) {
                return jedis.publish(channel, message);
            }
        } catch (RuntimeException ex) {
            throw wrapInfra("Redis PUBLISH failed", ex);
        }
    }

    /**
     * Reads a standalone String key (e.g., {@code Pquota:ready}).
     */
    public String getString(String key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        try {
            if (mode == RedisClientConfig.Mode.CLUSTER) {
                return clusterClient.get(key);
            }
            try (Jedis jedis = borrowPoolResource()) {
                return jedis.get(key);
            }
        } catch (RuntimeException ex) {
            throw wrapInfra("Redis GET failed", ex);
        }
    }

    /**
     * Reads Redis server time in epoch milliseconds (used by quota & stream tests/health checks).
     */
    public long serverTimeMillis() {
        ensureOpen();
        try {
            List<String> time;
            if (mode == RedisClientConfig.Mode.CLUSTER) {
                int slot = 0;
                try (Connection conn = clusterClient.getConnectionFromSlot(slot)) {
                    Object raw = conn.executeCommand(Protocol.Command.TIME);
                    time = decodeStringList(raw);
                }
            } else {
                try (Jedis jedis = borrowPoolResource()) {
                    time = jedis.time();
                }
            }
            if (time == null || time.size() < 2) {
                throw new DurableInfrastructureException("Redis TIME returned unexpected payload");
            }
            long seconds = Long.parseLong(time.get(0));
            long micros = Long.parseLong(time.get(1));
            return seconds * 1000L + micros / 1000L;
        } catch (DurableInfrastructureException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw wrapInfra("Redis TIME failed", ex);
        }
    }

    /**
     * Deletes a key (used by tests and explicit maintenance).
     */
    public long del(String key) {
        ensureOpen();
        try {
            if (mode == RedisClientConfig.Mode.CLUSTER) {
                return clusterClient.del(key);
            }
            try (Jedis jedis = borrowPoolResource()) {
                return jedis.del(key);
            }
        } catch (RuntimeException ex) {
            throw wrapInfra("Redis DEL failed", ex);
        }
    }

    /**
     * Executes a standalone Lua READ script via {@code EVALSHA} (falling back to {@code SCRIPT LOAD}
     * on {@code NOSCRIPT}). Bounded retry on {@code MOVED}/{@code ASK} and read-safe connection resets.
     */
    public Object evalRead(String script, List<String> keys, List<String> args) {
        ensureOpen();
        verifySameSlot(keys);
        String sha = cachedSha1(script);
        int maxAttempts = Math.max(1, maxRetries() + 1);
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                return executeLuaOnce(script, sha, keys, args, true);
            } catch (JedisConnectionException ex) {
                lastError = ex;
                if (attempt + 1 >= maxAttempts) {
                    throw wrapInfra("Redis Lua read script failed", ex);
                }
            } catch (DurableInfrastructureException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw wrapInfra("Redis Lua read script failed", ex);
            }
        }
        throw wrapInfra("Redis Lua read script failed", lastError);
    }

    /**
     * Executes a Lua WRITE script via {@code EVALSHA} with transparent replay STRICTLY DISABLED:
     * <ul>
     *   <li>{@code NOSCRIPT} → {@code SCRIPT LOAD} on that exact node and retry {@code EVALSHA} (bounded).</li>
     *   <li>{@code MOVED} → renew slot cache / route to target node and retry (bounded).</li>
     *   <li>{@code ASK} → send {@code ASKING} + {@code EVALSHA} on target node (bounded).</li>
     *   <li>Any connection reset / timeout / ambiguous error → immediately throw
     *       {@link RedisAmbiguousWriteException} without replaying.</li>
     * </ul>
     */
    public Object evalWrite(String script, List<String> keys, List<String> args) {
        ensureOpen();
        verifySameSlot(keys);
        String sha = cachedSha1(script);
        return executeLuaOnce(script, sha, keys, args, false);
    }

    /**
     * Executes an arbitrary single-key command via a borrowed {@link Jedis} or cluster client
     * (helper for tests & simple standalone operations).
     */
    public void setString(String key, String value) {
        ensureOpen();
        try {
            if (mode == RedisClientConfig.Mode.CLUSTER) {
                clusterClient.set(key, value);
                return;
            }
            try (Jedis jedis = borrowPoolResource()) {
                jedis.set(key, value);
            }
        } catch (RuntimeException ex) {
            throw wrapInfra("Redis SET failed", ex);
        }
    }

    /**
     * Runs a ZRANGEBYSCORE scan on a bucket index key (bounded pagination for the stale reaper).
     */
    public List<String> zrangeByScore(String key, double min, double max, int offset, int count) {
        ensureOpen();
        if (count <= 0) {
            return List.of();
        }
        try {
            if (mode == RedisClientConfig.Mode.CLUSTER) {
                return clusterClient.zrangeByScore(key, min, max, offset, count);
            }
            try (Jedis jedis = borrowPoolResource()) {
                return jedis.zrangeByScore(key, min, max, offset, count);
            }
        } catch (RuntimeException ex) {
            throw wrapInfra("Redis ZRANGEBYSCORE failed", ex);
        }
    }

    /**
     * Returns raw {@code Connection} pool map for Cluster topology diagnostics / live tests.
     */
    public Map<String, ConnectionPool> clusterNodes() {
        return clusterClient != null ? clusterClient.getClusterNodes() : Collections.emptyMap();
    }

    public JedisPool standalonePool() {
        return standalonePool;
    }

    public JedisSentinelPool sentinelPool() {
        return sentinelPool;
    }

    public JedisCluster clusterClient() {
        return clusterClient;
    }

    private Object executeLuaOnce(
            String script,
            String sha,
            List<String> keys,
            List<String> args,
            boolean isRead
    ) {
        if (mode == RedisClientConfig.Mode.CLUSTER) {
            return executeClusterLuaDirect(script, sha, keys, args, isRead);
        }
        try (Jedis jedis = borrowPoolResource()) {
            Connection conn = jedis.getConnection();
            try {
                return sendEvalSha(conn, sha, keys, args);
            } catch (JedisNoScriptException noScript) {
                loadScriptOnConnection(conn, script);
                return sendEvalSha(conn, sha, keys, args);
            }
        } catch (JedisConnectionException ex) {
            if (isRead) {
                throw ex;
            }
            throw new RedisAmbiguousWriteException("Redis write script failed with ambiguous outcome", ex);
        } catch (RuntimeException ex) {
            if (!isRead && isAmbiguousCause(ex)) {
                throw new RedisAmbiguousWriteException("Redis write script failed with ambiguous outcome", ex);
            }
            throw wrapInfra("Redis Lua script execution failed", ex);
        }
    }

    private Object executeClusterLuaDirect(
            String script,
            String sha,
            List<String> keys,
            List<String> args,
            boolean isRead
    ) {
        int slot = keys.isEmpty() ? 0 : RedisKeySchema.clusterSlot(keys.get(0));
        HostAndPort targetOverride = null;
        boolean sendAsking = false;

        for (int redirect = 0; redirect <= MAX_CLUSTER_REDIRECTS; redirect++) {
            Connection conn = null;
            boolean tempDirectConn = false;
            try {
                if (targetOverride != null) {
                    ConnectionPool pool = clusterClient.getClusterNodes()
                            .get(targetOverride.getHost() + ":" + targetOverride.getPort());
                    if (pool != null) {
                        conn = pool.getResource();
                    } else {
                        conn = new Connection(targetOverride, nodeClientConfig);
                        tempDirectConn = true;
                    }
                } else {
                    conn = clusterClient.getConnectionFromSlot(slot);
                }

                boolean wasAsking = sendAsking;
                if (sendAsking) {
                    conn.executeCommand(Protocol.Command.ASKING);
                    sendAsking = false;
                }
                try {
                    return sendEvalSha(conn, sha, keys, args);
                } catch (JedisNoScriptException noScript) {
                    // SCRIPT LOAD is safe (idempotent script caching) and does not execute write logic.
                    loadScriptOnConnection(conn, script);
                    if (wasAsking) {
                        conn.executeCommand(Protocol.Command.ASKING);
                    }
                    return sendEvalSha(conn, sha, keys, args);
                }
            } catch (JedisMovedDataException moved) {
                if (clusterConnectionProvider != null) {
                    try {
                        if (conn != null && !tempDirectConn) {
                            clusterConnectionProvider.renewSlotCache(conn);
                        } else {
                            clusterConnectionProvider.renewSlotCache();
                        }
                    } catch (RuntimeException ignored) {
                        // Best-effort cache refresh; targetOverride routes explicitly
                    }
                }
                targetOverride = moved.getTargetNode();
                sendAsking = false;
                if (redirect == MAX_CLUSTER_REDIRECTS) {
                    throw new DurableInfrastructureException("Too many MOVED redirects executing Lua script", moved);
                }
            } catch (JedisAskDataException ask) {
                targetOverride = ask.getTargetNode();
                sendAsking = true;
                if (redirect == MAX_CLUSTER_REDIRECTS) {
                    throw new DurableInfrastructureException("Too many ASK redirects executing Lua script", ask);
                }
            } catch (JedisConnectionException ex) {
                if (isRead) {
                    throw ex;
                }
                throw new RedisAmbiguousWriteException(
                        "Redis Cluster write script failed with ambiguous outcome", ex);
            } catch (JedisDataException ex) {
                throw new DurableInfrastructureException("Redis Cluster Lua script error: " + ex.getMessage(), ex);
            } catch (RuntimeException ex) {
                if (!isRead && isAmbiguousCause(ex)) {
                    throw new RedisAmbiguousWriteException(
                            "Redis Cluster write script failed with ambiguous outcome", ex);
                }
                throw wrapInfra("Redis Cluster Lua script failed", ex);
            } finally {
                if (conn != null) {
                    closeQuietly(conn);
                }
            }
        }
        throw new DurableInfrastructureException("Exhausted cluster redirects executing Lua script");
    }

    private static Object sendEvalSha(Connection conn, String sha, List<String> keys, List<String> args) {
        CommandArguments cmd = new CommandArguments(Protocol.Command.EVALSHA)
                .add(sha)
                .add(Integer.toString(keys.size()));
        for (String key : keys) {
            cmd.add(key);
        }
        for (String arg : args) {
            cmd.add(arg);
        }
        return conn.executeCommand(cmd);
    }

    private static void loadScriptOnConnection(Connection conn, String script) {
        CommandArguments cmd = new CommandArguments(Protocol.Command.SCRIPT)
                .add("LOAD")
                .add(script);
        conn.executeCommand(cmd);
    }

    public static String sha1Hex(String script) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(script.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                int v = b & 0xFF;
                sb.append(Character.forDigit(v >>> 4, 16));
                sb.append(Character.forDigit(v & 0x0F, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 unavailable", ex);
        }
    }

    public String cachedSha1(String script) {
        return shaCache.computeIfAbsent(script, RedisConnectionProvider::sha1Hex);
    }

    public static void verifySameSlot(List<String> keys) {
        if (keys == null || keys.size() <= 1) {
            return;
        }
        int expectedSlot = RedisKeySchema.clusterSlot(keys.get(0));
        for (int i = 1; i < keys.size(); i++) {
            int slot = RedisKeySchema.clusterSlot(keys.get(i));
            if (slot != expectedSlot) {
                throw new IllegalArgumentException(
                        "Redis Lua KEYS span multiple hash slots (" + expectedSlot + " vs " + slot + "): "
                                + keys.get(0) + ", " + keys.get(i));
            }
        }
    }

    private Jedis borrowPoolResource() {
        if (mode == RedisClientConfig.Mode.SENTINEL) {
            return sentinelPool.getResource();
        }
        return standalonePool.getResource();
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("RedisConnectionProvider is closed");
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (!ownsCommandClient) {
            return;
        }
        if (standalonePool != null) {
            closeQuietly(standalonePool);
        }
        if (sentinelPool != null) {
            closeQuietly(sentinelPool);
        }
        if (clusterClient != null) {
            closeQuietly(clusterClient);
        }
    }

    private static boolean isAmbiguousCause(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SocketTimeoutException || cur instanceof JedisConnectionException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static DurableInfrastructureException wrapInfra(String prefix, RuntimeException ex) {
        if (ex instanceof DurableInfrastructureException die) {
            return die;
        }
        return new DurableInfrastructureException(prefix + ": " + ex.getClass().getSimpleName(), ex);
    }

    public static List<String> decodeStringList(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(decodeString(item));
            }
            return out;
        }
        return List.of(decodeString(raw));
    }

    public static String decodeString(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof byte[] bytes) {
            return SafeEncoder.encode(bytes);
        }
        return raw.toString();
    }

    public static long decodeLong(Object raw) {
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof Number num) {
            return num.longValue();
        }
        String s = decodeString(raw);
        return (s == null || s.isEmpty()) ? 0L : Long.parseLong(s);
    }

    private static JedisPoolConfig buildPoolConfig(RedisClientConfig config) {
        JedisPoolConfig pool = new JedisPoolConfig();
        pool.setMaxTotal(config.maxPoolSize());
        pool.setMaxIdle(config.maxIdle());
        pool.setMinIdle(0);
        pool.setBlockWhenExhausted(true);
        pool.setMaxWait(config.poolWaitTimeout());
        pool.setTestOnBorrow(false);
        pool.setTestWhileIdle(true);
        pool.setJmxEnabled(false);
        return pool;
    }

    private static GenericObjectPoolConfig<Connection> buildConnectionPoolConfig(RedisClientConfig config) {
        GenericObjectPoolConfig<Connection> pool = new GenericObjectPoolConfig<>();
        pool.setMaxTotal(config.maxPoolSize());
        pool.setMaxIdle(config.maxIdle());
        pool.setMinIdle(0);
        pool.setBlockWhenExhausted(true);
        pool.setMaxWait(config.poolWaitTimeout());
        pool.setTestOnBorrow(false);
        pool.setTestWhileIdle(true);
        pool.setJmxEnabled(false);
        return pool;
    }

    private static DefaultJedisClientConfig buildClientConfig(RedisClientConfig config, boolean clusterMode) {
        String user = config.username();
        String password = config.password();
        int db = clusterMode ? 0 : config.database();

        if (config.uri() != null) {
            String rawUserInfo = config.uri().getUserInfo();
            if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
                int colon = rawUserInfo.indexOf(':');
                if (colon >= 0) {
                    if (user == null) {
                        String u = rawUserInfo.substring(0, colon);
                        if (!u.isEmpty()) {
                            user = u;
                        }
                    }
                    if (password == null) {
                        String p = rawUserInfo.substring(colon + 1);
                        if (!p.isEmpty()) {
                            password = p;
                        }
                    }
                } else if (password == null) {
                    password = rawUserInfo;
                }
            }
            if (!clusterMode && db == 0 && config.uri().getRawPath() != null && config.uri().getRawPath().length() > 1) {
                String seg = config.uri().getRawPath().substring(1);
                try {
                    db = Math.max(0, Integer.parseInt(seg));
                } catch (NumberFormatException ignored) {
                    // Ignore non-numeric path
                }
            }
        }

        DefaultJedisClientConfig.Builder builder = DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(toTimeoutMillis(config.connectTimeout()))
                .socketTimeoutMillis(toTimeoutMillis(config.socketTimeout()))
                .blockingSocketTimeoutMillis(0)
                .database(db)
                .ssl(config.ssl());
        if (user != null) {
            builder.user(user);
        }
        if (password != null) {
            builder.password(password);
        }
        if (config.clientName() != null) {
            builder.clientName(config.clientName());
        }
        return builder.build();
    }

    private static DefaultJedisClientConfig buildSentinelClientConfig(RedisClientConfig config) {
        DefaultJedisClientConfig.Builder builder = DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(toTimeoutMillis(config.connectTimeout()))
                .socketTimeoutMillis(toTimeoutMillis(config.socketTimeout()))
                .blockingSocketTimeoutMillis(0)
                .ssl(config.ssl());
        if (config.sentinelUsername() != null) {
            builder.user(config.sentinelUsername());
        }
        if (config.sentinelPassword() != null) {
            builder.password(config.sentinelPassword());
        }
        if (config.clientName() != null) {
            builder.clientName(config.clientName());
        }
        return builder.build();
    }

    private static int toTimeoutMillis(Duration d) {
        long ms = d.toMillis();
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, ms));
    }

    public static HostAndPort parseUriHostAndPort(URI uri) {
        Objects.requireNonNull(uri, "uri");
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Redis URI missing host: " + RedisClientConfig.redactUri(uri));
        }
        int port = uri.getPort() > 0 ? uri.getPort() : 6379;
        return new HostAndPort(host, port);
    }

    public static Set<HostAndPort> parseHostAndPorts(List<String> nodes, int defaultPort) {
        Set<HostAndPort> out = new LinkedHashSet<>();
        for (String node : nodes) {
            out.add(parseHostAndPort(node, defaultPort));
        }
        return out;
    }

    public static HostAndPort parseHostAndPort(String node, int defaultPort) {
        if (node == null || node.isBlank()) {
            throw new IllegalArgumentException("Redis node must not be blank");
        }
        String trimmed = node.trim();
        if (trimmed.startsWith("redis://") || trimmed.startsWith("rediss://")) {
            return parseUriHostAndPort(URI.create(trimmed));
        }
        int at = trimmed.lastIndexOf('@');
        if (at >= 0) {
            trimmed = trimmed.substring(at + 1);
        }
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException("Invalid IPv6 Redis node: " + RedisClientConfig.redactNode(node));
            }
            String host = trimmed.substring(1, close);
            int port = defaultPort;
            if (close + 1 < trimmed.length() && trimmed.charAt(close + 1) == ':') {
                port = Integer.parseInt(trimmed.substring(close + 2));
            }
            return new HostAndPort(host, port);
        }
        int colon = trimmed.lastIndexOf(':');
        if (colon > 0) {
            String host = trimmed.substring(0, colon);
            int port = Integer.parseInt(trimmed.substring(colon + 1));
            return new HostAndPort(host, port);
        }
        return new HostAndPort(trimmed, defaultPort);
    }

    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
    }
}
