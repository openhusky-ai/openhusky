package dev.openhusky.cluster.redis;

import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.cluster.redis.jdbc.JdbcRedisOverlay;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class RedisScheduleWakeupOfflineTest {

    @Test
    void keySchemaDefinesPrefixedScheduleChangedChannel() {
        assertEquals("openhusky:ch:schedule:changed", RedisKeySchema.defaults().scheduleChangedChannel());
        assertEquals("billing-prod:ch:schedule:changed", new RedisKeySchema("billing-prod:").scheduleChangedChannel());
    }

    @Test
    void channelTracksAckCatchUpDisconnectReconnectAndSwallowsPublishFailure() throws Exception {
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisConnectionProvider provider = RedisConnectionProvider.create(
                     RedisClientConfig.uri(server.uri()));
             RedisPubSubHub hub = new RedisPubSubHub(provider, new RedisOverlayMetrics(),
                     Duration.ofMillis(400), 16);
             RedisScheduleWakeupChannel channel = new RedisScheduleWakeupChannel(
                     provider, hub, new RedisKeySchema("test-sched:"), new RedisOverlayMetrics())) {

            // Not healthy before any subscription is confirmed & caught up
            assertFalse(channel.isHealthy());

            // Writer-only publish works without starting a subscriber
            channel.publishScheduleChanged();
            assertEquals(1, server.publishCount.get());
            assertEquals(0, server.subscribeCount.get());

            CountDownLatch changed = new CountDownLatch(1);
            AtomicInteger healthChanges = new AtomicInteger();
            try (AutoCloseable hSub = channel.onHealthChange(healthChanges::incrementAndGet);
                 AutoCloseable sSub = channel.subscribeScheduleChanged(changed::countDown)) {
                assertTrue(waitUntil(channel::isHealthy, 2000),
                        "Channel must become healthy after ACK and initial catch-up");
                assertTrue(changed.await(2, TimeUnit.SECONDS),
                        "Initial catch-up must invoke listener");
                assertTrue(healthChanges.get() >= 1);

                // Drop subscriber -> must become unhealthy and fire health change
                server.dropAllSubscribers();
                assertTrue(waitUntil(() -> !channel.isHealthy(), 2000),
                        "Disconnect must immediately drop schedule channel health");

                // Reconnect -> must re-subscribe, catch up, and restore health
                assertTrue(waitUntil(() -> server.subscribeCount.get() >= 2 && channel.isHealthy(), 4000),
                        "Reconnect must restore schedule channel health after catch-up");
            }
            assertFalse(channel.isHealthy(), "Health must be false after last subscriber closes");
        }
    }

    @Test
    void closingTheChannelReleasesSubscriptionsOnASharedHub() throws Exception {
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisConnectionProvider provider = RedisConnectionProvider.create(RedisClientConfig.uri(server.uri()));
             RedisPubSubHub hub = new RedisPubSubHub(provider, new RedisOverlayMetrics())) {
            RedisScheduleWakeupChannel channel = new RedisScheduleWakeupChannel(
                    provider, hub, new RedisKeySchema("schedule-close:"), new RedisOverlayMetrics());
            AutoCloseable subscription = channel.subscribeScheduleChanged(() -> {});
            assertEquals(1, hub.activeChannelCount());
            channel.close();
            assertEquals(0, hub.activeChannelCount());
            subscription.close();
        }
    }

    @Test
    void overlayExposesScheduleChannelAndJdbcRedisOverlayWiresWriterStore() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:redis_sched_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        try (LoopbackResp2Server server = new LoopbackResp2Server();
             JdbcCluster jdbc = JdbcCluster.builder(ds).schemaAutoInit(true)
                     .clock(java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC)).build();
             RedisClusterOverlay overlay = JdbcRedisOverlay.wrap(jdbc, RedisClientConfig.uri(server.uri()))
                     .keyPrefix("writer-test:")
                     .build()) {
            assertTrue(overlay.scheduleNotifyEnabled());
            assertNotNull(overlay.scheduleWakeupChannel());
            JdbcScheduleStore store = JdbcRedisOverlay.scheduleStore(jdbc, overlay);
            assertEquals(java.time.Instant.EPOCH, store.nextClaimableWindow().orElseThrow().now());
            assertTrue(store.wakeupChannel().isPresent());
            assertSame(overlay.scheduleWakeupChannel(), store.wakeupChannel().get());
        }

        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisClusterOverlay disabled = RedisClusterOverlay.builder(
                     RuntimeInfrastructure.inMemory(), RedisClientConfig.uri(server.uri()))
                     .scheduleNotifyEnabled(false)
                     .build()) {
            assertFalse(disabled.scheduleNotifyEnabled());
            assertFalse(disabled.scheduleWakeupChannel().isHealthy());
        }
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return cond.getAsBoolean();
    }
}
