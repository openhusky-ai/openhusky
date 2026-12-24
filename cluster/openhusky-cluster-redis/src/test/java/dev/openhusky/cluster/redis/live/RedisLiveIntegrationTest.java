package dev.openhusky.cluster.redis.live;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.DurableStreamAccess;
import dev.openhusky.agui.DurableStreamAccess.AttachOutcome;
import dev.openhusky.agui.DurableStreamAccess.ClaimOutcome;
import dev.openhusky.agui.DurableStreamAccess.ReplayStatus;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.EventStreamLog.OpenSpansSnapshot;
import dev.openhusky.agui.EventStreamLog.StreamIdentity;
import dev.openhusky.agui.StaleStreamWriteException;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.redis.RedisClientConfig;
import dev.openhusky.cluster.redis.RedisClusterOverlay;
import dev.openhusky.cluster.redis.RedisConnectionProvider;
import dev.openhusky.cluster.redis.RedisKeySchema;
import dev.openhusky.cluster.redis.RedisOverlayMetrics;
import dev.openhusky.cluster.redis.RedisPubSubHub;
import dev.openhusky.cluster.redis.RedisTenantQuotaPolicy;
import dev.openhusky.cluster.redis.RedisTurnWakeupChannel;
import dev.openhusky.cluster.redis.agui.RedisEventStreamLog;
import dev.openhusky.cluster.redis.jdbc.JdbcRedisOverlay;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy.StepRateLimitBehavior;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy.TenantLimits;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real Redis 7+ integration tests covering Standalone, Sentinel, and 3-master Cluster topologies
 * (RFC-031 §6). Strictly {@code @Tag("live")} and guarded by environment variables.
 */
@Tag("live")
class RedisLiveIntegrationTest {
    @Test
    void resubscribesAfterLastListenerLeavesAndSurvivesIdleSocketTimeout() throws Exception {
        Assumptions.assumeTrue(env("REDIS_URL") != null);
        var config = RedisClientConfig.builder().uri(env("REDIS_URL")).socketTimeout(Duration.ofMillis(350)).build();
        var metrics = new RedisOverlayMetrics();
        try (var provider = RedisConnectionProvider.create(config);
             var hub = new RedisPubSubHub(provider, metrics, Duration.ofSeconds(1), 16)) {
            String channel = uniquePrefix("idle");
            try (var first = hub.subscribe(channel, msg -> {}, null)) {
                assertTrue(first.initiallyAcked());
            }
            Thread.sleep(500);
            var received = new CountDownLatch(1);
            try (var second = hub.subscribe(channel, msg -> received.countDown(), null)) {
                assertTrue(second.initiallyAcked());
                long reconnects = metrics.pubSubReconnects();
                Thread.sleep(850);
                assertEquals(reconnects, metrics.pubSubReconnects());
                provider.publish(channel, "test");
                assertTrue(received.await(1, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void recoveredFailOpenLeaseMustCheckFirstStepBudget() {
        Assumptions.assumeTrue(env("REDIS_URL") != null);
        var keys = new RedisKeySchema(uniquePrefix("readmit"));
        try (var provider = RedisConnectionProvider.create(RedisClientConfig.uri(env("REDIS_URL")));
             var policy = RedisTenantQuotaPolicy.builder(provider).keySchema(keys)
                     .failureMode(RedisTenantQuotaPolicy.FailureMode.FAIL_OPEN)
                     .defaultLimits(TenantLimits.builder().tokensPerMinute(10).build()).build()) {
            var lease = policy.acquireRun(req("s", "r", Principal.of("u", "t"), false));
            provider.setString(keys.quotaReadyKey(), "1");
            var step = new QuotaPolicy.StepQuotaRequest(0, 1, null, 11, 0, null, 0);
            assertTrue(policy.checkBeforeStep(lease, step) instanceof QuotaPolicy.StepQuotaDecision.Deny);
            policy.releaseRun(lease, null);
        }
    }

    @Test
    void purgeCannotMatchAnotherIncarnationWithWildcard() {
        Assumptions.assumeTrue(env("REDIS_URL") != null);
        try (var provider = RedisConnectionProvider.create(RedisClientConfig.uri(env("REDIS_URL")));
             var hub = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             var log = RedisEventStreamLog.builder(provider, hub).autoStartReaper(false).build()) {
            String id = uniquePrefix("purge");
            log.initializeIfAbsent(id, "s", "new", 1, 1);
            log.purgeIncarnation(id, "*");
            assertEquals(AttachOutcome.ATTACHED, log.attachExisting(id, "s", "new"));
            log.purgeIncarnation(id, "new");
            assertEquals(AttachOutcome.MISSING, log.attachExisting(id, "s", "new"));
        }
    }

    @Test
    void detectsSkippedAttemptAndMissingMiddleFrame() {
        Assumptions.assumeTrue(env("REDIS_URL") != null);
        try (var provider = RedisConnectionProvider.create(RedisClientConfig.uri(env("REDIS_URL")));
             var hub = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             var log = RedisEventStreamLog.builder(provider, hub).autoStartReaper(false).build()) {
            String id = uniquePrefix("gap");
            var identity = new StreamIdentity("s", "inc");
            log.initializeIfAbsent(id, "s", "inc", 0, 0);
            log.claimExistingWriter(id, "s", "inc", 2, 2L);
            log.confirmFlushed(id, "s", "inc", 2, 2);
            assertFalse(log.inspectReplay(id, identity, 0, 10).hasFlushProofFor(2));
            for (int i = 0; i < 3; i++) {
                log.appendFenced(id, 2, "inc", new AgUiEvent.RunStarted("s", id, 1L, Map.of()), OpenSpansSnapshot.EMPTY);
            }
            try (var j = provider.standalonePool().getResource()) {
                j.xdel(RedisKeySchema.defaults().streamEventsKey(id), new redis.clients.jedis.StreamEntryID("2-0"));
            }
            assertEquals(ReplayStatus.CORRUPTED, log.inspectReplay(id, identity, 0, 10).status());
        }
    }

    @Test
    void lateSubscriberGetsRetainedFramesAndTerminalAfterTrim() throws Exception {
        Assumptions.assumeTrue(env("REDIS_URL") != null);
        try (var provider = RedisConnectionProvider.create(RedisClientConfig.uri(env("REDIS_URL")));
             var hub = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             var log = RedisEventStreamLog.builder(provider, hub).maxEventsPerRun(2).autoStartReaper(false).build()) {
            String id = uniquePrefix("trim");
            var identity = new StreamIdentity("s", "inc");
            log.initializeIfAbsent(id, "s", "inc", 1, 1);
            for (int i = 0; i < 3; i++) {
                log.appendFenced(id, 1, "inc", new AgUiEvent.RunStarted("s", id, 1L, Map.of()), OpenSpansSnapshot.EMPTY);
            }
            var events = new CopyOnWriteArrayList<Long>();
            var terminal = new CountDownLatch(1);
            try (var sub = log.subscribe(id, identity, frame -> events.add(frame.sequenceId()));
                 var end = log.onTerminal(id, identity, terminal::countDown)) {
                log.markTerminalFenced(id, 1, "inc");
                assertTrue(terminal.await(2, TimeUnit.SECONDS));
                assertEquals(List.of(2L, 3L), events);
            }
        }
    }


    private static String env(String name) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static String uniquePrefix(String label) {
        return "it-" + label + "-" + UUID.randomUUID().toString().substring(0, 8) + ":";
    }

    @Test
    void standaloneFullLifecycleStreamsLuaQuotaControlAndCleanup() throws Exception {
        String redisUrl = env("REDIS_URL");
        Assumptions.assumeTrue(redisUrl != null, "REDIS_URL not set");

        String prefix = uniquePrefix("standalone");
        RedisClientConfig config = RedisClientConfig.builder()
                .uri(redisUrl)
                .connectTimeout(Duration.ofSeconds(3))
                .socketTimeout(Duration.ofSeconds(3))
                .build();

        JdbcDataSource ds = newH2();
        try (JdbcCluster jdbc = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             RedisClusterOverlay overlay = JdbcRedisOverlay.wrap(jdbc, config)
                     .keyPrefix(prefix)
                     .build();
             RedisEventStreamLog log = RedisEventStreamLog.builder(
                     overlay.connectionProvider(), overlay.pubSubHub())
                     .keySchema(overlay.keySchema())
                     .metrics(overlay.metrics())
                     .turnStore(jdbc.turnStore())
                     .leaseManager(jdbc.leaseManager())
                     .maxEventsPerRun(5)
                     .retentionTtl(Duration.ofSeconds(30))
                     .staleStreamAge(Duration.ofMillis(100))
                     .autoStartReaper(false)
                     .build()) {

            verifyEventStreamLuaSemantics(overlay.connectionProvider(), overlay.keySchema(), log, jdbc);
            verifyPubSubAndWakeup(overlay);
            verifyQuotaLuaSemantics(overlay.connectionProvider(), overlay.keySchema());
            verifyControlPlaneWithJdbc(overlay, jdbc);

            // Verify real TTL applied equally to meta and events after markTerminalFenced
            String runId = "ttl-run-" + UUID.randomUUID();
            String inc = "inc-ttl";
            log.initializeIfAbsent(runId, "s-ttl", inc, 1L, 1L);
            log.appendFenced(runId, 1L, inc, new AgUiEvent.RunStarted("s-ttl", runId, 1L, Map.of()), OpenSpansSnapshot.EMPTY);
            log.markTerminalFenced(runId, 1L, inc);
            try (Jedis j = overlay.connectionProvider().standalonePool().getResource()) {
                long metaTtl = j.pttl(overlay.keySchema().streamMetaKey(runId));
                long evTtl = j.pttl(overlay.keySchema().streamEventsKey(runId));
                assertTrue(metaTtl > 0 && metaTtl <= 30_000L, "meta TTL=" + metaTtl);
                assertTrue(evTtl > 0 && evTtl <= 30_000L, "events TTL=" + evTtl);
            }

            // Cleanup: verify borrowed pool is NOT closed on overlay close
            try (JedisPool borrowed = new JedisPool(config.uri());
                 RedisConnectionProvider bp = RedisConnectionProvider.fromBorrowedPool(borrowed, config)) {
                assertFalse(bp.ownsCommandClient());
                bp.close();
                assertFalse(borrowed.isClosed());
            }
        }
    }

    @Test
    void sentinelTopologyDiscoveryLuaAndPubSub() throws Exception {
        String master = env("REDIS_SENTINEL_MASTER");
        String nodesRaw = env("REDIS_SENTINEL_NODES");
        Assumptions.assumeTrue(master != null && nodesRaw != null,
                "REDIS_SENTINEL_MASTER / REDIS_SENTINEL_NODES not set");

        List<String> nodes = Arrays.stream(nodesRaw.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        String prefix = uniquePrefix("sentinel");
        RedisClientConfig config = RedisClientConfig.builder()
                .mode(RedisClientConfig.Mode.SENTINEL)
                .sentinelMaster(master)
                .nodes(nodes)
                .password(env("REDIS_PASSWORD"))
                .sentinelPassword(env("REDIS_SENTINEL_PASSWORD"))
                .build();

        JdbcDataSource ds = newH2();
        try (JdbcCluster jdbc = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             RedisClusterOverlay overlay = JdbcRedisOverlay.wrap(jdbc, config).keyPrefix(prefix).build();
             RedisEventStreamLog log = RedisEventStreamLog.builder(
                     overlay.connectionProvider(), overlay.pubSubHub())
                     .keySchema(overlay.keySchema())
                     .metrics(overlay.metrics())
                     .turnStore(jdbc.turnStore())
                     .leaseManager(jdbc.leaseManager())
                     .maxEventsPerRun(5)
                     .autoStartReaper(false)
                     .build()) {
            assertNotNull(overlay.connectionProvider().sentinelPool().getCurrentHostMaster());
            verifyEventStreamLuaSemantics(overlay.connectionProvider(), overlay.keySchema(), log, jdbc);
            verifyPubSubAndWakeup(overlay);
            verifyQuotaLuaSemantics(overlay.connectionProvider(), overlay.keySchema());
        }
    }

    @Test
    void clusterTopologySameSlotLuaPubSubAndQuotaAcrossMasters() throws Exception {
        String nodesRaw = env("REDIS_CLUSTER_NODES");
        Assumptions.assumeTrue(nodesRaw != null, "REDIS_CLUSTER_NODES not set");

        List<String> nodes = Arrays.stream(nodesRaw.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        String prefix = uniquePrefix("cluster");
        RedisClientConfig config = RedisClientConfig.builder()
                .mode(RedisClientConfig.Mode.CLUSTER)
                .nodes(nodes)
                .password(env("REDIS_PASSWORD"))
                .build();

        JdbcDataSource ds = newH2();
        try (JdbcCluster jdbc = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             RedisClusterOverlay overlay = JdbcRedisOverlay.wrap(jdbc, config).keyPrefix(prefix).build();
             RedisEventStreamLog log = RedisEventStreamLog.from(overlay)) {

            assertTrue(overlay.connectionProvider().clusterNodes().size() >= 3,
                    "Expected at least 3 cluster nodes");

            // Exercise 20 distinct runIds & tenants spanning multiple hash slots/masters with zero CROSSSLOT!
            for (int i = 0; i < 20; i++) {
                String rid = "cluster-run-" + i + "-" + UUID.randomUUID();
                String inc = "inc-" + i;
                var init = log.initializeIfAbsent(rid, "sess-" + i, inc, 1L, 1L);
                assertEquals(ClaimOutcome.CLAIMED, init.outcome());
                long seq = log.appendFenced(rid, 1L, inc,
                        new AgUiEvent.RunStarted("sess-" + i, rid, i, Map.of()), OpenSpansSnapshot.EMPTY);
                assertEquals(1L, seq);
                assertTrue(log.confirmFlushed(rid, "sess-" + i, inc, 1L, 1L));
                var insp = log.inspectReplay(rid, new StreamIdentity("sess-" + i, inc), 0L, 10);
                assertEquals(ReplayStatus.REPLAYABLE, insp.status());
                assertTrue(insp.hasFlushProofFor(1L));
                log.markTerminalFenced(rid, 1L, inc);
            }

            verifyPubSubAndWakeup(overlay);
            verifyQuotaLuaSemantics(overlay.connectionProvider(), overlay.keySchema());
        }
    }

    private void verifyEventStreamLuaSemantics(
            RedisConnectionProvider provider,
            RedisKeySchema schema,
            RedisEventStreamLog log,
            JdbcCluster jdbc
    ) {
        String runId = "lua-run-" + UUID.randomUUID();
        String sessionId = "sess-" + UUID.randomUUID();
        String inc = "inc-1";
        StreamIdentity id = new StreamIdentity(sessionId, inc);

        // 1. Missing stream: attach & claimExisting must NOT create!
        assertEquals(AttachOutcome.MISSING, log.attachExisting(runId, sessionId, inc));
        assertEquals(ClaimOutcome.MISSING,
                log.claimExistingWriter(runId, sessionId, inc, 1L, null).outcome());
        assertEquals(ReplayStatus.MISSING, log.inspectReplay(runId, id, 0L, 10).status());

        // 2. Unstarted submit init (writerGen=0, attemptGen=0) -> EMPTY
        assertEquals(ClaimOutcome.CLAIMED, log.initializeIfAbsent(runId, sessionId, inc, 0L, 0L).outcome());
        assertEquals(ReplayStatus.EMPTY, log.inspectReplay(runId, id, 0L, 10).status());

        // 3. Wrong identity -> CONFLICT
        assertEquals(AttachOutcome.CONFLICT, log.attachExisting(runId, "other-sess", inc));
        assertEquals(ReplayStatus.CONFLICT,
                log.inspectReplay(runId, new StreamIdentity(sessionId, "wrong-inc"), 0L, 10).status());

        // 4. Attempt 1 start upgrades writerGen=1, attemptGen=1
        assertEquals(ClaimOutcome.CLAIMED, log.initializeIfAbsent(runId, sessionId, inc, 1L, 1L).outcome());
        assertEquals(1L, log.appendFenced(runId, 1L, inc,
                new AgUiEvent.RunStarted(sessionId, runId, 100L, Map.of()), OpenSpansSnapshot.EMPTY));
        assertEquals(2L, log.appendFenced(runId, 1L, inc,
                new AgUiEvent.TextMessageStart("m1", "assistant", 101L, Map.of()),
                new OpenSpansSnapshot("m1", null, List.of(), null)));

        // 5. Partial write without confirmFlushed -> gen 2 takeover marks stream_incomplete sticky!
        var takeOver = log.claimExistingWriter(runId, sessionId, inc, 2L, 2L);
        assertEquals(ClaimOutcome.CLAIMED, takeOver.outcome());
        assertTrue(takeOver.claim().openSpans().streamIncomplete(),
                "Unconfirmed previous attempt must mark streamIncomplete");

        // Stale writer gen 1 rejected
        assertThrows(StaleStreamWriteException.class, () -> log.appendFenced(
                runId, 1L, inc, new AgUiEvent.TextMessageEnd("m1", 102L, Map.of()), OpenSpansSnapshot.EMPTY));

        // 6. Confirm flush for attempt 2
        assertTrue(log.confirmFlushed(runId, sessionId, inc, 2L, 2L));
        var insp = log.inspectReplay(runId, id, 0L, 10);
        assertEquals(ReplayStatus.REPLAYABLE, insp.status());
        assertTrue(insp.streamIncomplete(), "streamIncomplete must stay sticky");
        assertEquals(2, insp.events().size());

        // 7. Trim boundary check (maxEventsPerRun=5 on standalone test)
        String trimRun = "trim-run-" + UUID.randomUUID();
        log.initializeIfAbsent(trimRun, sessionId, "inc-t", 1L, 1L);
        for (int i = 0; i < 8; i++) {
            log.appendFenced(trimRun, 1L, "inc-t",
                    new AgUiEvent.Custom("ev", Map.of("i", i), i, Map.of()), OpenSpansSnapshot.EMPTY);
        }
        assertEquals(ReplayStatus.TRIMMED,
                log.inspectReplay(trimRun, new StreamIdentity(sessionId, "inc-t"), 1L, 10).status());
        var validTail = log.inspectReplay(trimRun, new StreamIdentity(sessionId, "inc-t"), 3L, 10);
        assertEquals(ReplayStatus.REPLAYABLE, validTail.status());
        assertEquals(5, validTail.events().size());

        // 8. Non-terminal durable stream MUST be protected by stale reaper!
        TurnRecord activeTurn = jdbc.turnStore().submit(
                Principal.of("alice", "acme"), SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.builder(sessionId, "wait approval").build(),
                TurnQuotas.unlimited(), null);
        log.initializeIfAbsent(activeTurn.turnId(), sessionId, activeTurn.executionIncarnation(), 1L, 1L);
        log.appendFenced(activeTurn.turnId(), 1L, activeTurn.executionIncarnation(),
                new AgUiEvent.RunStarted(sessionId, activeTurn.turnId(), 1L, Map.of()), OpenSpansSnapshot.EMPTY);
        String orphan = "orphan-" + UUID.randomUUID();
        log.initializeIfAbsent(orphan, sessionId, inc, 1, 1);
        long old = Instant.now().minus(Duration.ofHours(72)).toEpochMilli();
        for (String candidate : List.of(activeTurn.turnId(), orphan)) {
            provider.evalWrite("""
                    redis.call('HSET', KEYS[1], 'updated_at_ms', ARGV[1])
                    return redis.call('ZADD', KEYS[2], ARGV[1], ARGV[2])
                    """, List.of(schema.streamMetaKey(candidate),
                    schema.streamActiveIndexKey(RedisKeySchema.streamBucket(candidate))),
                    List.of(Long.toString(old), RedisKeySchema.encodeId(candidate, "runId")));
        }
        for (int i = 0; i < RedisKeySchema.STREAM_BUCKET_COUNT; i++) log.reapNextBucketSafely();
        assertEquals(AttachOutcome.MISSING, log.attachExisting(orphan, sessionId, inc));
        assertEquals(AttachOutcome.ATTACHED,
                log.attachExisting(activeTurn.turnId(), sessionId, activeTurn.executionIncarnation()));

        // 9. Purge matching incarnation cleans meta/events/index
        log.purgeIncarnation(trimRun, "inc-t");
        assertEquals(ReplayStatus.MISSING,
                log.inspectReplay(trimRun, new StreamIdentity(sessionId, "inc-t"), 0L, 10).status());
    }

    private void verifyPubSubAndWakeup(RedisClusterOverlay overlay) throws Exception {
        CountDownLatch workLatch = new CountDownLatch(1);
        CountDownLatch termLatch = new CountDownLatch(1);
        String turnId = "wk-" + UUID.randomUUID();
        try (var w = overlay.turnWakeupChannel().subscribeWorkAvailable(workLatch::countDown);
             var t = overlay.turnWakeupChannel().subscribeTurnTerminal(turnId, termLatch::countDown)) {
            overlay.turnWakeupChannel().publishWorkAvailable();
            overlay.turnWakeupChannel().publishTurnTerminal(turnId);
            assertTrue(workLatch.await(3, TimeUnit.SECONDS), "work wakeup must arrive");
            assertTrue(termLatch.await(3, TimeUnit.SECONDS), "terminal wakeup must arrive");
        }
    }

    private void verifyControlPlaneWithJdbc(RedisClusterOverlay overlay, JdbcCluster jdbc) throws Exception {
        String sessionId = "ctrl-" + UUID.randomUUID();
        CountDownLatch nudgeLatch = new CountDownLatch(1);
        try (var sub = overlay.controlPlane().subscribeNudge(sessionId, nudgeLatch::countDown)) {
            var cmd = new RunControlPlane.Command.Abort(
                    UUID.randomUUID().toString(), sessionId, "r1", "stop", "alice", Instant.now(), "inc-c");
            assertTrue(overlay.controlPlane().publishIdempotent(cmd));
            assertFalse(overlay.controlPlane().publishIdempotent(cmd));
            assertTrue(nudgeLatch.await(3, TimeUnit.SECONDS));
            assertTrue(overlay.controlPlane().pollAbort(sessionId, "r1", "inc-c").isPresent());
        }
    }

    private void verifyQuotaLuaSemantics(RedisConnectionProvider provider, RedisKeySchema schema) throws Exception {
        String tenant = "tenant-" + UUID.randomUUID();
        Principal p = Principal.of("user-1", tenant);
        RedisOverlayMetrics metrics = new RedisOverlayMetrics();
        TenantLimits limits = TenantLimits.builder()
                .maxConcurrentRuns(1)
                .maxConcurrentSubagentRuns(1)
                .requestsPerMinute(10)
                .tokensPerMinute(100)
                .maxDailyCostUsd(1.00)
                .build();

        // 1. Missing Pquota:ready marker -> FAIL_CLOSED denies with retryAfter=1s
        try (RedisTenantQuotaPolicy closedPolicy = RedisTenantQuotaPolicy.builder(provider)
                .keySchema(schema).metrics(metrics).defaultLimits(limits)
                .failureMode(RedisTenantQuotaPolicy.FailureMode.FAIL_CLOSED).build()) {
            QuotaExceededException ex = assertThrows(QuotaExceededException.class,
                    () -> closedPolicy.acquireRun(req("s1", "r1", p, false)));
            assertEquals("QUOTA_BACKEND_UNAVAILABLE", ex.quotaType());
            assertEquals(Duration.ofSeconds(1), ex.retryAfter());
        }

        // 2. Missing marker under FAIL_OPEN allows with metric
        try (RedisTenantQuotaPolicy openPolicy = RedisTenantQuotaPolicy.builder(provider)
                .keySchema(schema).metrics(metrics).defaultLimits(limits)
                .failureMode(RedisTenantQuotaPolicy.FailureMode.FAIL_OPEN).build()) {
            QuotaPolicy.QuotaLease failOpenLease = openPolicy.acquireRun(req("s1", "r-fo", p, false));
            assertNotNull(failOpenLease);
            assertTrue(metrics.quotaFailOpenAllowed() >= 1);
            openPolicy.releaseRun(failOpenLease, null);
        }

        // 3. Provision readiness marker as operator ("1")
        provider.setString(schema.quotaReadyKey(), "1");

        try (RedisTenantQuotaPolicy policy = RedisTenantQuotaPolicy.builder(provider)
                .keySchema(schema).metrics(metrics).defaultLimits(limits)
                .leaseTtl(Duration.ofMillis(900))
                .stepRateLimitBehavior(StepRateLimitBehavior.DENY)
                .failureMode(RedisTenantQuotaPolicy.FailureMode.FAIL_OPEN) // even FAIL_OPEN must NOT override LOST/EXCEEDED!
                .build()) {

            // Concurrency limit 1
            QuotaPolicy.QuotaLease l1 = policy.acquireRun(req("s1", "r1", p, false));
            QuotaExceededException busy = assertThrows(QuotaExceededException.class,
                    () -> policy.acquireRun(req("s2", "r2", p, false)));
            assertEquals("CONCURRENCY", busy.quotaType());

            // Subagent allowed independently when countSubagentsTowardConcurrency=false
            QuotaPolicy.QuotaLease sub = policy.acquireRun(req("s1", "sub-1", p, true));
            policy.releaseRun(sub, null);

            // 模拟工具阻塞超过租约时长，只有独立调度器能够续租。
            Thread.sleep(1550);
            try (var other = RedisTenantQuotaPolicy.builder(provider).keySchema(schema)
                    .defaultLimits(limits).build()) {
                var occupied = assertThrows(QuotaExceededException.class,
                        () -> other.acquireRun(req("s2", "r2", p, false)));
                assertEquals("CONCURRENCY", occupied.quotaType());
            }
            assertTrue(policy.checkBeforeStep(l1, new QuotaPolicy.StepQuotaRequest(0, 1, null, 10, 0, null, 0))
                    instanceof QuotaPolicy.StepQuotaDecision.Allow);

            // Single request exceeding TPM on empty window -> Deny with Duration.ZERO
            var tooBig = policy.checkBeforeStep(l1, new QuotaPolicy.StepQuotaRequest(0, 2, null, 500, 0, null, 0));
            assertTrue(tooBig instanceof QuotaPolicy.StepQuotaDecision.Deny d
                    && "TPM".equals(d.quotaType()) && Duration.ZERO.equals(d.retryAfter()));

            // Deduplicated micro-USD & TPM usage accounting across retries & fixed date
            LocalDate fixedDate = LocalDate.of(2026, 12, 24);
            String callId = l1.leaseId() + ":call:1";
            assertTrue(policy.recordStepUsageWithId(tenant, callId, fixedDate, 50, 250_000L));
            assertFalse(policy.recordStepUsageWithId(tenant, callId, fixedDate, 50, 250_000L),
                    "Duplicate callId must be deduplicated");
            assertEquals("250000", provider.getString(schema.quotaCostKey(tenant, fixedDate)));

            // Simulate expired/missing lease on Redis -> MUST NOT resurrect, checkBeforeStep returns QUOTA_LEASE_LOST even on FAIL_OPEN!
            provider.del(schema.quotaMainKey(tenant));
            policy.renewNow();
            var lost = policy.checkBeforeStep(l1, new QuotaPolicy.StepQuotaRequest(0, 1, null, 1, 0, null, 0));
            assertTrue(lost instanceof QuotaPolicy.StepQuotaDecision.Deny d
                    && "QUOTA_LEASE_LOST".equals(d.quotaType())
                    && Duration.ofSeconds(1).equals(d.retryAfter()));

            // Late release from old lease MUST NOT release a new lease for same turnId!
            QuotaPolicy.QuotaLease l2 = policy.acquireRun(req("s1", "r1", p, false));
            policy.releaseRun(l1, null);
            assertTrue(policy.checkBeforeStep(l2, new QuotaPolicy.StepQuotaRequest(0, 1, null, 1, 0, null, 0))
                    instanceof QuotaPolicy.StepQuotaDecision.Allow);

            // TPM saturated -> acquireRun must reject with TPM!
            assertTrue(policy.recordStepUsageWithId(tenant, l2.leaseId() + ":call:2", fixedDate, 60, 0L));
            policy.releaseRun(l2, null);
            QuotaExceededException tpmBusy = assertThrows(QuotaExceededException.class,
                    () -> policy.acquireRun(req("s1", "r3", p, false)));
            assertEquals("TPM", tpmBusy.quotaType());
        }
    }

    private static QuotaPolicy.RunQuotaRequest req(String s, String r, Principal p, boolean sub) {
        return new QuotaPolicy.RunQuotaRequest(s, r, p, null, sub, null, null, "USER_PROMPT", Map.of());
    }

    private static JdbcDataSource newH2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:redis_live_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }
}
