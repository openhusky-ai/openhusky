package dev.openhusky.cluster.redis.jdbc;

import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.cluster.redis.RedisClientConfig;
import dev.openhusky.cluster.redis.RedisClusterOverlay;
import dev.openhusky.cluster.redis.RedisConnectionProvider;

import java.util.Objects;

/**
 * Isolated JDBC adapter entry point returning a {@link RedisClusterOverlay.Builder} backed by
 * {@link JdbcCluster#durableInfrastructure()} (RFC-031 §1.1, §2.1, §4.1).
 *
 * <p>Lives strictly in {@code dev.openhusky.cluster.redis.jdbc} so {@code openhusky-cluster-jdbc}
 * remains an optional dependency of {@code openhusky-cluster-redis}.</p>
 */
public final class JdbcRedisOverlay {

    private JdbcRedisOverlay() {}

    public static RedisClusterOverlay.Builder wrap(JdbcCluster jdbc, RedisClientConfig config) {
        Objects.requireNonNull(jdbc, "jdbc");
        Objects.requireNonNull(config, "config");
        return RedisClusterOverlay.builder(jdbc.durableInfrastructure(), config);
    }

    public static RedisClusterOverlay.Builder wrap(JdbcCluster jdbc, RedisConnectionProvider provider) {
        Objects.requireNonNull(jdbc, "jdbc");
        Objects.requireNonNull(provider, "provider");
        return RedisClusterOverlay.builder(jdbc.durableInfrastructure(), provider);
    }

    /**
     * 构造复用 {@link JdbcCluster} 数据源、方言、表前缀并接入 {@link RedisClusterOverlay#scheduleWakeupChannel()}
     * 的 {@link JdbcScheduleStore}，供纯 Java 写入端与调度端共用（RFC-031 §3.3.1）。
     */
    public static JdbcScheduleStore scheduleStore(JdbcCluster jdbc, RedisClusterOverlay overlay) {
        Objects.requireNonNull(jdbc, "jdbc");
        Objects.requireNonNull(overlay, "overlay");
        return jdbc.newScheduleStore(overlay.scheduleNotifyEnabled() ? overlay.scheduleWakeupChannel() : null);
    }
}
