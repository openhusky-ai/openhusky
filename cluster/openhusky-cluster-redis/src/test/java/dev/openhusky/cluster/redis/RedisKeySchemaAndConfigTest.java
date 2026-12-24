package dev.openhusky.cluster.redis;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.cluster.redis.agui.RedisEventStreamLog;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPool;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisKeySchemaAndConfigTest {

    @Test
    void keySchemaEnforcesPrefixBucketEncodingAndSameSlotCoLocation() {
        assertThrows(IllegalArgumentException.class, () -> new RedisKeySchema("bad{prefix}:"));
        assertThrows(IllegalArgumentException.class, () -> new RedisKeySchema("bad}prefix:"));
        assertThrows(IllegalArgumentException.class, () -> RedisKeySchema.encodeId("", "runId"));
        assertThrows(IllegalArgumentException.class, () -> RedisKeySchema.encodeId(null, "runId"));

        assertEquals("default", RedisKeySchema.normalizeTenantId(null));
        assertEquals("default", RedisKeySchema.normalizeTenantId("   "));
        assertEquals("acme", RedisKeySchema.normalizeTenantId("  acme  "));

        RedisKeySchema schema = new RedisKeySchema("billing-prod:");
        String runId = "turn/中文:123";
        int bucket = RedisKeySchema.streamBucket(runId);
        assertTrue(bucket >= 0 && bucket < 256);

        String meta = schema.streamMetaKey(runId);
        String events = schema.streamEventsKey(runId);
        String idx = schema.streamActiveIndexKeyForRun(runId);
        int streamSlot = RedisKeySchema.clusterSlot(meta);
        assertEquals(streamSlot, RedisKeySchema.clusterSlot(events));
        assertEquals(streamSlot, RedisKeySchema.clusterSlot(idx));
        assertTrue(meta.startsWith("billing-prod:stream:{b" + bucket + "}:"));
        assertTrue(events.endsWith(":events"));
        assertEquals("billing-prod:stream:{b" + bucket + "}:active_index", idx);
        assertEquals(runId, RedisKeySchema.decodeId(RedisKeySchema.encodeId(runId, "runId")));

        String tenant = "acme/west";
        String main = schema.quotaMainKey(tenant);
        String sub = schema.quotaSubKey(tenant);
        String rpm = schema.quotaRpmKey(tenant);
        String tpm = schema.quotaTpmKey(tenant);
        String cost = schema.quotaCostKey(tenant, LocalDate.of(2026, 12, 24));
        String seen = schema.quotaUsageSeenKey(tenant);
        int quotaSlot = RedisKeySchema.clusterSlot(main);
        assertEquals(quotaSlot, RedisKeySchema.clusterSlot(sub));
        assertEquals(quotaSlot, RedisKeySchema.clusterSlot(rpm));
        assertEquals(quotaSlot, RedisKeySchema.clusterSlot(tpm));
        assertEquals(quotaSlot, RedisKeySchema.clusterSlot(cost));
        assertEquals(quotaSlot, RedisKeySchema.clusterSlot(seen));
        assertEquals("billing-prod:quota:ready", schema.quotaReadyKey());

        assertThrows(IllegalArgumentException.class,
                () -> RedisConnectionProvider.verifySameSlot(List.of(meta, main)));
    }

    @Test
    void clientConfigRedactsCredentialsAndValidatesTopologies() {
        RedisClientConfig cfg = RedisClientConfig.builder()
                .mode(RedisClientConfig.Mode.STANDALONE)
                .uri("rediss://app-user:super-secret@redis.internal:6380/2")
                .sentinelPassword("sentinel-secret")
                .build();
        assertTrue(cfg.ssl());
        String s = cfg.toString();
        assertFalse(s.contains("super-secret"));
        assertFalse(s.contains("app-user"));
        assertFalse(s.contains("sentinel-secret"));
        assertTrue(s.contains("***@redis.internal:6380"));

        assertThrows(IllegalArgumentException.class,
                () -> RedisClientConfig.builder().mode(RedisClientConfig.Mode.SENTINEL)
                        .nodes(List.of("127.0.0.1:26379")).build());
        assertThrows(IllegalArgumentException.class,
                () -> RedisClientConfig.builder().mode(RedisClientConfig.Mode.CLUSTER).build());
        assertThrows(IllegalArgumentException.class,
                () -> RedisClientConfig.builder().mode(RedisClientConfig.Mode.STANDALONE)
                        .uri("http://localhost:6379").build());

        RedisClientConfig sentinelCfg = RedisClientConfig.builder()
                .mode(RedisClientConfig.Mode.SENTINEL)
                .sentinelMaster("mymaster")
                .nodes(List.of("127.0.0.1:26379"))
                .build();
        assertThrows(IllegalArgumentException.class,
                () -> RedisConnectionProvider.fromBorrowedPool(new JedisPool(), sentinelCfg));
    }

    @Test
    void writeScriptDoesNotReplayOnAmbiguousDropAndReloadsOnNoScript() throws Exception {
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisConnectionProvider provider = RedisConnectionProvider.create(
                     RedisClientConfig.builder().uri(server.uri()).socketTimeout(Duration.ofSeconds(1)).build())) {

            // 1. Ambiguous drop after server received write EVALSHA -> MUST NOT replay!
            server.dropOnNextEvalSha = true;
            assertThrows(RedisAmbiguousWriteException.class,
                    () -> provider.evalWrite("return 'ok'", List.of("k"), List.of()));
            assertEquals(1, server.evalShaCount.get());

            // 2. NOSCRIPT -> SCRIPT LOAD then single EVALSHA retry
            server.evalShaCount.set(0);
            server.scriptLoadCount.set(0);
            server.returnNoScriptOnce = true;
            server.evalHandler = (req, s) -> List.of("OK", "42");
            List<String> out = RedisConnectionProvider.decodeStringList(
                    provider.evalWrite("return {'OK', '42'}", List.of("k"), List.of()));
            assertEquals(List.of("OK", "42"), out);
            assertEquals(1, server.scriptLoadCount.get());
            assertEquals(2, server.evalShaCount.get());

            // 3. RedisEventStreamLog refuses legacy claimWriterGeneration without incarnation
            RedisOverlayMetrics metrics = new RedisOverlayMetrics();
            RedisPubSubHub hub = new RedisPubSubHub(provider, metrics);
            try (RedisEventStreamLog log = RedisEventStreamLog.builder(provider, hub)
                    .metrics(metrics).autoStartReaper(false).build()) {
                server.dropOnNextEvalSha = true;
                assertThrows(RedisAmbiguousWriteException.class,
                        () -> log.initializeIfAbsent("r1", "s1", "inc-1", 1, 1));
                assertEquals(1L, metrics.streamAmbiguousWrites());
                assertThrows(IllegalStateException.class,
                        () -> log.claimWriterGeneration("r1", "s1", 1L));
                // MISSING claimExistingWriter must NOT throw stale or implicitly create!
                server.evalHandler = (req, s) -> List.of("MISSING");
                var res = log.claimExistingWriter("r1", "s1", "inc-1", 1L, null);
                assertEquals(dev.openhusky.agui.DurableStreamAccess.ClaimOutcome.MISSING, res.outcome());
            } finally {
                hub.close();
            }

            // 4. Overlay durableInfrastructure() rejects RuntimeInfrastructure base
            try (RedisClusterOverlay overlay = RedisClusterOverlay.builder(
                    RuntimeInfrastructure.inMemory(), provider).build()) {
                assertThrows(IllegalStateException.class, overlay::durableInfrastructure);
                assertFalse(provider.isClosed());
            }
        }
    }
}
