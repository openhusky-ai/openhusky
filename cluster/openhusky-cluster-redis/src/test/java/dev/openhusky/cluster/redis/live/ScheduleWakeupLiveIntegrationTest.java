package dev.openhusky.cluster.redis.live;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.JdbcClusterSchema;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.cluster.redis.RedisClientConfig;
import dev.openhusky.cluster.redis.RedisConnectionProvider;
import dev.openhusky.cluster.redis.RedisKeySchema;
import dev.openhusky.cluster.redis.RedisOverlayMetrics;
import dev.openhusky.cluster.redis.RedisPubSubHub;
import dev.openhusky.cluster.redis.RedisScheduleWakeupChannel;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.SqlDialect;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 PostgreSQL / MySQL / Redis 定时任务调度唤醒联调测试（RFC-031 §3.3.1, §6）。
 *
 * <p>默认离线测试排除 {@code @Tag("live")}；仅在显式提供对应环境变量时运行。
 * 通过 {@link DriverManager} 连接真实数据库，调用方需在测试 classpath 中提供 PG / MySQL 驱动 JAR。</p>
 *
 * <p>环境变量：</p>
 * <ul>
 *   <li>PostgreSQL: {@code OPENHUSKY_TEST_PG_JDBC_URL}、{@code OPENHUSKY_TEST_PG_USER}、{@code OPENHUSKY_TEST_PG_PASSWORD}</li>
 *   <li>MySQL: {@code OPENHUSKY_TEST_MYSQL_JDBC_URL}、{@code OPENHUSKY_TEST_MYSQL_USER}、{@code OPENHUSKY_TEST_MYSQL_PASSWORD}</li>
 *   <li>Redis: {@code REDIS_URL}</li>
 * </ul>
 */
@Tag("live")
@Timeout(60)
class ScheduleWakeupLiveIntegrationTest {

    private static final ModelSpec MODEL = ModelSpec.custom("live-sched-model", 32_000, 1_024);

    @Test
    void pgListenNotifyWakesSleepingSchedulerFromWriterOnlyNodeAndPreventsDoubleClaim() throws Exception {
        String url = env("OPENHUSKY_TEST_PG_JDBC_URL");
        Assumptions.assumeTrue(url != null, "OPENHUSKY_TEST_PG_JDBC_URL not set");
        DataSource rawDs = driverDataSource(url, env("OPENHUSKY_TEST_PG_USER"), env("OPENHUSKY_TEST_PG_PASSWORD"));
        String prefix = uniqueTablePrefix("pg");
        String channel = "oh_live_sched_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        AtomicInteger claimSqlCalls = new AtomicInteger();
        DataSource countingDs = countClaimQueries(rawDs, claimSqlCalls);

        try (JdbcCluster writerCluster = JdbcCluster.builder(rawDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .tablePrefix(prefix)
                .schemaAutoInit(false)
                .pgNotifyChannel(channel)
                .build();
             JdbcCluster sched1Cluster = JdbcCluster.builder(countingDs)
                     .dialect(JdbcDialect.POSTGRESQL)
                     .tablePrefix(prefix)
                     .pgNotifyChannel(channel)
                     .build();
             JdbcCluster sched2Cluster = JdbcCluster.builder(rawDs)
                     .dialect(JdbcDialect.POSTGRESQL)
                     .tablePrefix(prefix)
                     .pgNotifyChannel(channel)
                     .build()) {
            JdbcClusterSchema.initScheduleTable(rawDs, JdbcDialect.POSTGRESQL, prefix);
            verifyWriterToDualSchedulerWakeup(
                    writerCluster.scheduleStore(),
                    sched1Cluster.scheduleStore(),
                    sched2Cluster.scheduleStore(),
                    claimSqlCalls,
                    true,
                    Duration.ofSeconds(60));
        } finally {
            dropScheduleTables(rawDs, prefix);
        }
    }

    @Test
    void pgWithRedisWakesSleepingSchedulerAndRecoversAfterReconnect() throws Exception {
        String pgUrl = env("OPENHUSKY_TEST_PG_JDBC_URL");
        String redisUrl = env("REDIS_URL");
        Assumptions.assumeTrue(pgUrl != null && redisUrl != null,
                "OPENHUSKY_TEST_PG_JDBC_URL and REDIS_URL required");
        DataSource rawDs = driverDataSource(pgUrl, env("OPENHUSKY_TEST_PG_USER"), env("OPENHUSKY_TEST_PG_PASSWORD"));
        verifyDbWithRedis(rawDs, JdbcDialect.POSTGRESQL, "pg_redis", redisUrl);
    }

    @Test
    void mysqlWithRedisWakesSleepingSchedulerAndPreventsDoubleClaim() throws Exception {
        String mysqlUrl = env("OPENHUSKY_TEST_MYSQL_JDBC_URL");
        String redisUrl = env("REDIS_URL");
        Assumptions.assumeTrue(mysqlUrl != null && redisUrl != null,
                "OPENHUSKY_TEST_MYSQL_JDBC_URL and REDIS_URL required");
        DataSource rawDs = driverDataSource(mysqlUrl, env("OPENHUSKY_TEST_MYSQL_USER"), env("OPENHUSKY_TEST_MYSQL_PASSWORD"));
        verifyDbWithRedis(rawDs, JdbcDialect.MYSQL, "mysql_redis", redisUrl);
    }

    @Test
    void mysqlPureJdbcUsesBoundedWaitWithoutEmptyClaims() throws Exception {
        String mysqlUrl = env("OPENHUSKY_TEST_MYSQL_JDBC_URL");
        Assumptions.assumeTrue(mysqlUrl != null, "OPENHUSKY_TEST_MYSQL_JDBC_URL not set");
        DataSource rawDs = driverDataSource(mysqlUrl, env("OPENHUSKY_TEST_MYSQL_USER"), env("OPENHUSKY_TEST_MYSQL_PASSWORD"));
        String prefix = uniqueTablePrefix("mysql_pure");
        AtomicInteger claimSqlCalls = new AtomicInteger();
        DataSource countingDs = countClaimQueries(rawDs, claimSqlCalls);

        try {
            JdbcClusterSchema.initScheduleTable(rawDs, JdbcDialect.MYSQL, prefix);
            JdbcScheduleStore writer = JdbcScheduleStore.builder(rawDs)
                    .dialect(JdbcDialect.MYSQL)
                    .tablePrefix(prefix)
                    .build();
            JdbcScheduleStore reader = JdbcScheduleStore.builder(countingDs)
                    .dialect(JdbcDialect.MYSQL)
                    .tablePrefix(prefix)
                    .build();

            CountDownLatch fired = new CountDownLatch(1);
            try (AgentRuntime rt = newRuntime();
                 ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                         .scheduleStore(reader)
                         .pollInterval(Duration.ofMillis(100))
                         .maxPollInterval(Duration.ofSeconds(2))
                         .outcomeListener((r, o) -> fired.countDown())
                         .autoStart(true)
                         .build()) {
                Principal p = Principal.of("live-user", "t1");
                rt.sessionStore().create(SessionHeader.builder("s-mysql-pure")
                        .tenantId(p.tenantId()).principalId(p.id()).build());

                Thread.sleep(600);
                assertEquals(0, claimSqlCalls.get(), "Empty MySQL table must not execute claimDue");
                assertEquals(Duration.ofSeconds(2), dispatcher.effectiveMaxPollInterval());

                writer.create(newRecord("due-mysql", "s-mysql-pure", Instant.now().plusMillis(100)),
                        ScheduleQuotas.defaults());
                assertTrue(fired.await(5, TimeUnit.SECONDS),
                        "Pure JDBC MySQL must fire due schedule within bounded maxPollInterval");
            }
        } finally {
            dropScheduleTables(rawDs, prefix);
        }
    }

    @Test
    void disabledNotifyFallsBackToNormalMaxPollInterval() throws Exception {
        String pgUrl = env("OPENHUSKY_TEST_PG_JDBC_URL");
        Assumptions.assumeTrue(pgUrl != null, "OPENHUSKY_TEST_PG_JDBC_URL not set");
        DataSource rawDs = driverDataSource(pgUrl, env("OPENHUSKY_TEST_PG_USER"), env("OPENHUSKY_TEST_PG_PASSWORD"));
        String prefix = uniqueTablePrefix("pg_off");
        String channel = "oh_live_off_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

        JdbcClusterSchema.initScheduleTable(rawDs, JdbcDialect.POSTGRESQL, prefix);
        try (JdbcCluster cluster = JdbcCluster.builder(rawDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .tablePrefix(prefix)
                .schemaAutoInit(false)
                .pgNotifyChannel(channel)
                .build();
             AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(cluster.scheduleStore())
                     .scheduleNotifyEnabled(false)
                     .pollInterval(Duration.ofMillis(100))
                     .maxPollInterval(Duration.ofSeconds(5))
                     .autoStart(true)
                     .build()) {
            Thread.sleep(150);
            assertFalse(dispatcher.scheduleNotifyEnabled());
            assertEquals(Duration.ofSeconds(5), dispatcher.effectiveMaxPollInterval());
        } finally {
            dropScheduleTables(rawDs, prefix);
        }
    }

    private void verifyDbWithRedis(DataSource rawDs, SqlDialect dialect, String label, String redisUrl)
            throws Exception {
        String prefix = uniqueTablePrefix(label);
        String redisPrefix = "live-sched-" + label + "-" + UUID.randomUUID().toString().substring(0, 8) + ":";
        RedisClientConfig cfg = RedisClientConfig.uri(redisUrl);
        AtomicInteger claimSqlCalls = new AtomicInteger();
        DataSource countingDs = countClaimQueries(rawDs, claimSqlCalls);

        try (RedisConnectionProvider provider = RedisConnectionProvider.create(cfg);
             RedisPubSubHub hub1 = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             RedisPubSubHub hub2 = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             RedisScheduleWakeupChannel writerCh = new RedisScheduleWakeupChannel(
                     provider, hub1, new RedisKeySchema(redisPrefix), new RedisOverlayMetrics());
             RedisScheduleWakeupChannel sched1Ch = new RedisScheduleWakeupChannel(
                     provider, hub1, new RedisKeySchema(redisPrefix), new RedisOverlayMetrics());
             RedisScheduleWakeupChannel sched2Ch = new RedisScheduleWakeupChannel(
                     provider, hub2, new RedisKeySchema(redisPrefix), new RedisOverlayMetrics())) {
            JdbcClusterSchema.initScheduleTable(rawDs, dialect, prefix);

            JdbcScheduleStore writerStore = JdbcScheduleStore.builder(rawDs)
                    .dialect(dialect).tablePrefix(prefix).wakeupChannel(writerCh).build();
            JdbcScheduleStore sched1Store = JdbcScheduleStore.builder(countingDs)
                    .dialect(dialect).tablePrefix(prefix).wakeupChannel(sched1Ch).build();
            JdbcScheduleStore sched2Store = JdbcScheduleStore.builder(rawDs)
                    .dialect(dialect).tablePrefix(prefix).wakeupChannel(sched2Ch).build();

            verifyWriterToDualSchedulerWakeup(
                    writerStore, sched1Store, sched2Store, claimSqlCalls, true, Duration.ofSeconds(60));

            // 模拟 Redis 订阅断线并验证长等待被打断后恢复健康
            try (AgentRuntime rt = newRuntime();
                 ScheduleDispatcher d = ScheduleDispatcher.builder(rt)
                         .scheduleStore(sched1Store)
                         .pollInterval(Duration.ofMillis(100))
                         .maxPollInterval(Duration.ofSeconds(5))
                         .notifiedMaxPollInterval(Duration.ofSeconds(60))
                         .autoStart(true)
                         .build()) {
                assertTrue(waitUntil(() -> Duration.ofSeconds(60).equals(d.effectiveMaxPollInterval()), 5000));
                hub1.forceDisconnectForTest();
                assertTrue(waitUntil(() -> Duration.ofSeconds(5).equals(d.effectiveMaxPollInterval()), 3000));
                assertTrue(waitUntil(() -> Duration.ofSeconds(60).equals(d.effectiveMaxPollInterval()), 6000));
            }
        } finally {
            dropScheduleTables(rawDs, prefix);
        }
    }

    private void verifyWriterToDualSchedulerWakeup(
            JdbcScheduleStore writerStore,
            JdbcScheduleStore sched1Store,
            JdbcScheduleStore sched2Store,
            AtomicInteger claimSqlCalls,
            boolean expectNotifiedCap,
            Duration expectedHealthyCap
    ) throws Exception {
        AtomicInteger totalFires = new AtomicInteger();
        CountDownLatch fired = new CountDownLatch(1);
        try (AgentRuntime rt1 = newRuntime();
             AgentRuntime rt2 = newRuntime();
             ScheduleDispatcher d1 = ScheduleDispatcher.builder(rt1)
                     .scheduleStore(sched1Store)
                     .pollInterval(Duration.ofMillis(100))
                     .maxPollInterval(Duration.ofSeconds(5))
                     .notifiedMaxPollInterval(expectedHealthyCap)
                     .outcomeListener((r, o) -> {
                         totalFires.incrementAndGet();
                         fired.countDown();
                     })
                     .autoStart(true)
                     .build();
             ScheduleDispatcher d2 = ScheduleDispatcher.builder(rt2)
                     .scheduleStore(sched2Store)
                     .pollInterval(Duration.ofMillis(100))
                     .maxPollInterval(Duration.ofSeconds(5))
                     .notifiedMaxPollInterval(expectedHealthyCap)
                     .outcomeListener((r, o) -> {
                         totalFires.incrementAndGet();
                         fired.countDown();
                     })
                     .autoStart(true)
                     .build()) {
            Principal p = Principal.of("live-user", "t1");
            rt1.sessionStore().create(SessionHeader.builder("s-live")
                    .tenantId(p.tenantId()).principalId(p.id()).build());
            rt2.sessionStore().create(SessionHeader.builder("s-live")
                    .tenantId(p.tenantId()).principalId(p.id()).build());

            if (expectNotifiedCap) {
                assertTrue(waitUntil(() -> expectedHealthyCap.equals(d1.effectiveMaxPollInterval())
                        && expectedHealthyCap.equals(d2.effectiveMaxPollInterval()), 5000));
            }

            // 远期任务期间不得空抢
            writerStore.create(newRecord("far-live", "s-live", Instant.now().plusSeconds(3600)),
                    ScheduleQuotas.defaults());
            Thread.sleep(400);
            assertEquals(0, claimSqlCalls.get(), "Far-future task must not invoke claimDue");

            // 写入端无调度线程，插入近期任务后应早于普通 5s 复查唤醒
            long startNanos = System.nanoTime();
            writerStore.create(newRecord("near-live", "s-live", Instant.now().plusMillis(80)),
                    ScheduleQuotas.defaults());
            assertTrue(fired.await(3, TimeUnit.SECONDS),
                    "Writer-only notification must wake sleeping scheduler before 5s fallback");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 3000, "Expected early wakeup << 5s, got " + elapsedMs + "ms");

            // 双调度器竞争下仅一方成功领取执行
            Thread.sleep(300);
            assertEquals(1, totalFires.get(), "Dual schedulers must claim and fire near-live exactly once");
            assertTrue(waitUntil(() -> writerStore.get("near-live").orElseThrow().status()
                    == ScheduleStatus.COMPLETED, 2000));
            assertEquals(1, writerStore.get("near-live").orElseThrow().fireCount());
        }
    }

    private static ScheduleRecord newRecord(String id, String sessionId, Instant nextRunAt) {
        return new ScheduleRecord(
                id, sessionId, "t1", "live-user",
                ScheduleKind.ONCE_DELAY, null, null, "UTC", "live ping",
                ScheduleDeliveryMode.QUIET, OverlapPolicy.INJECT_AT_STEP,
                false, false, TimerCondition.TYPE_NONE, null,
                ScheduleStatus.ACTIVE, nextRunAt, null, 0, 1,
                nextRunAt.plus(Duration.ofHours(1)), 0L, 0, 5,
                null, null, null, null, Map.of(),
                nextRunAt.minusSeconds(10), nextRunAt.minusSeconds(10));
    }

    private static AgentRuntime newRuntime() {
        return AgentRuntime.builder()
                .provider((req, sig, listener) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .build();
    }

    private static DataSource countClaimQueries(DataSource rawDs, AtomicInteger counter) {
        return (DataSource) Proxy.newProxyInstance(
                ScheduleWakeupLiveIntegrationTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (p, m, args) -> {
                    Object res;
                    try {
                        res = m.invoke(rawDs, args);
                    } catch (java.lang.reflect.InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                    if ("getConnection".equals(m.getName()) && res instanceof Connection conn) {
                        return Proxy.newProxyInstance(
                                ScheduleWakeupLiveIntegrationTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, cargs) -> {
                                    if ("prepareStatement".equals(cm.getName()) && cargs != null && cargs.length > 0
                                            && String.valueOf(cargs[0]).contains("claim_expires_at IS NULL OR claim_expires_at <=")) {
                                        counter.incrementAndGet();
                                    }
                                    try {
                                        return cm.invoke(conn, cargs);
                                    } catch (java.lang.reflect.InvocationTargetException ex) {
                                        throw ex.getCause();
                                    }
                                });
                    }
                    return res;
                });
    }

    private static DataSource driverDataSource(String url, String user, String password) {
        return new DataSource() {
            @Override public Connection getConnection() throws SQLException {
                return user != null
                        ? DriverManager.getConnection(url, user, password != null ? password : "")
                        : DriverManager.getConnection(url);
            }
            @Override public Connection getConnection(String u, String p) throws SQLException {
                return DriverManager.getConnection(url, u, p);
            }
            @Override public PrintWriter getLogWriter() { return null; }
            @Override public void setLogWriter(PrintWriter out) {}
            @Override public void setLoginTimeout(int seconds) {}
            @Override public int getLoginTimeout() { return 0; }
            @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                throw new SQLFeatureNotSupportedException();
            }
            @Override public <T> T unwrap(Class<T> iface) throws SQLException {
                throw new SQLException("Not a wrapper");
            }
            @Override public boolean isWrapperFor(Class<?> iface) { return false; }
        };
    }

    private static void dropScheduleTables(DataSource ds, String prefix) throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            for (String table : new String[]{"schedules", "schedule_quota_locks", "session_wakeup_counters"}) {
                st.execute("DROP TABLE IF EXISTS " + prefix + table);
            }
        }
    }

    private static String uniqueTablePrefix(String label) {
        return "oh_" + label + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "_";
    }

    private static String env(String name) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return true;
            }
            Thread.sleep(25);
        }
        return cond.getAsBoolean();
    }
}
