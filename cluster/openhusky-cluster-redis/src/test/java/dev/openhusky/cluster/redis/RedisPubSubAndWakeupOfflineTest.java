package dev.openhusky.cluster.redis;

import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPool;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisPubSubAndWakeupOfflineTest {

    @Test
    void pubSubHubWaitsForAckReconnectsAndRunsCatchUpBeforeHealthy() throws Exception {
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisConnectionProvider provider = RedisConnectionProvider.create(
                     RedisClientConfig.uri(server.uri()));
             RedisPubSubHub hub = new RedisPubSubHub(provider, new RedisOverlayMetrics(),
                     Duration.ofMillis(400), 16)) {

            CountDownLatch catchUpStarted = new CountDownLatch(1);
            CompletableFuture<Void> releaseCatchUp = new CompletableFuture<>();
            CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();

            Runnable catchUp = () -> {
                catchUpStarted.countDown();
                releaseCatchUp.join();
            };
            try (var sub1 = hub.subscribe("test:ch", messages::add, catchUp);
                 var sub2 = hub.subscribe("test:ch", m -> {}, () -> {})) {
                try {
                    assertTrue(sub1.initiallyAcked());
                    assertTrue(sub2.initiallyAcked());
                    assertEquals(1, server.subscribeCount.get(), "Channels must be ref-counted");
                    assertTrue(catchUpStarted.await(2, TimeUnit.SECONDS));
                    assertFalse(hub.isHealthy(), "The hub must stay degraded while catch-up is blocked");
                } finally {
                    releaseCatchUp.complete(null);
                }
                assertTrue(waitUntil(hub::isHealthy, 2000));

                server.pushMessage("test:ch", "hello");
                assertTrue(waitUntil(() -> messages.contains("hello"), 2000));

                // Simulate disconnect -> hub must reconnect and re-subscribe
                server.dropAllSubscribers();
                assertTrue(waitUntil(() -> server.subscribeCount.get() >= 2 && hub.isHealthy(), 4000));
                server.pushMessage("test:ch", "reconnected");
                assertTrue(waitUntil(() -> messages.contains("reconnected"), 2000));
            }
            assertTrue(waitUntil(() -> server.unsubscribeCount.get() >= 1, 2000));
        }
    }

    @Test
    void turnWakeupCoalescesWorkBurstsAndRoutesTerminalPerTurn() throws Exception {
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisConnectionProvider provider = RedisConnectionProvider.create(
                     RedisClientConfig.uri(server.uri()));
             RedisPubSubHub hub = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             RedisTurnWakeupChannel wakeup = new RedisTurnWakeupChannel(
                     provider, hub, RedisKeySchema.defaults(), new RedisOverlayMetrics(), Duration.ofMillis(30))) {

            AtomicInteger workSignals = new AtomicInteger();
            AtomicInteger termSignals = new AtomicInteger();
            try (var w = wakeup.subscribeWorkAvailable(workSignals::incrementAndGet);
                 var t = wakeup.subscribeTurnTerminal("turn-1", termSignals::incrementAndGet)) {
                int before = server.publishCount.get();
                for (int i = 0; i < 20; i++) {
                    wakeup.publishWorkAvailable();
                }
                wakeup.publishTurnTerminal("turn-1");
                wakeup.publishTurnTerminal("turn-1");
                Thread.sleep(100);
                int totalPublishes = server.publishCount.get() - before;
                // 20 work bursts coalesced into 1 + 2 terminal publishes = 3
                assertTrue(totalPublishes <= 4, "Expected coalesced work publishes, got " + totalPublishes);
                assertTrue(workSignals.get() >= 1);
                assertTrue(termSignals.get() >= 2);
            }
        }
    }

    @Test
    void acceleratedControlPlaneForwardsOverloadsHandlesFailuresAndStopsPollingOnUnsubscribe() throws Exception {
        RecordingControlPlane delegate = new RecordingControlPlane();
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             RedisConnectionProvider provider = RedisConnectionProvider.create(
                     RedisClientConfig.uri(server.uri()));
             RedisPubSubHub hub = new RedisPubSubHub(provider, new RedisOverlayMetrics());
             RedisAcceleratedRunControlPlane cp = new RedisAcceleratedRunControlPlane(
                     delegate, provider, hub, RedisKeySchema.defaults(), new RedisOverlayMetrics(),
                     Duration.ofMillis(120), Duration.ofMillis(80), false)) {

            // Duplicate commandId does not emit Redis nudge
            var cmd = new RunControlPlane.Command.Abort("c1", "s1", "r1", "stop", "alice", Instant.now(), "inc-1");
            assertTrue(cp.publishIdempotent(cmd));
            assertEquals(1, server.publishCount.get());
            delegate.nextPublishResult = false;
            assertFalse(cp.publishIdempotent(cmd));
            assertEquals(1, server.publishCount.get());

            // DB failure does not emit Redis nudge
            delegate.failPublish = true;
            try {
                cp.publish(new RunControlPlane.Command.Abort("c2", "s1", "r1", "stop", "alice", Instant.now(), "inc-1"));
            } catch (IllegalStateException expected) {
                // expected
            }
            assertEquals(1, server.publishCount.get());
            delegate.failPublish = false;

            // Incarnation overloads forward verbatim
            cp.pollAbort("s1", "r1", "inc-1");
            cp.claimSteerInFlight("s1", "t1", "inc-1", 2L);
            cp.claimInjectInFlight("s1", "t1", "inc-1", 2L);
            cp.cancelTargetedForTurn("s1", "t1", "inc-1");
            cp.releaseInFlightForStaleGeneration("s1", "t1", "inc-1", 3L, List.of());
            assertEquals(5, delegate.incarnationCalls.get());

            // Healthy fallback still fires, and stops immediately after unsubscribe!
            AtomicInteger nudges = new AtomicInteger();
            try (var sub = cp.subscribeNudge("s1", nudges::incrementAndGet)) {
                assertTrue(waitUntil(() -> nudges.get() >= 2, 1500));
            }
            assertEquals(0, cp.activeSubscriptionCount());
            assertEquals(0, delegate.subscribeNudgeCalls.get(), "Must NOT start underlying JDBC poller");
            int afterClose = nudges.get();
            Thread.sleep(250);
            assertEquals(afterClose, nudges.get(), "No polling after unsubscribe");
        }
    }

    @Test
    void borrowedPoolIsNeverClosedWhenOverlayCloses() throws Exception {
        try (LoopbackResp2Server server = new LoopbackResp2Server();
             JedisPool borrowed = new JedisPool("127.0.0.1", server.port())) {
            RedisConnectionProvider provider = RedisConnectionProvider.fromBorrowedPool(
                    borrowed, RedisClientConfig.uri(server.uri()));
            try (RedisClusterOverlay overlay = RedisClusterOverlay.builder(
                    RuntimeInfrastructure.inMemory(), provider).build()) {
                assertFalse(overlay.isClosed());
            }
            assertFalse(borrowed.isClosed(), "Borrowed JedisPool must remain open");
            try (var connection = borrowed.getResource()) {
                assertEquals("PONG", connection.ping());
            }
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

    private static final class RecordingControlPlane implements RunControlPlane {
        volatile boolean nextPublishResult = true;
        volatile boolean failPublish;
        final AtomicInteger incarnationCalls = new AtomicInteger();
        final AtomicInteger subscribeNudgeCalls = new AtomicInteger();

        @Override public void publish(Command command) { publishIdempotent(command); }
        @Override public boolean publishIdempotent(Command command) {
            if (failPublish) {
                throw new IllegalStateException("db down");
            }
            return nextPublishResult;
        }
        @Override public List<Command.Steer> drainSteer(String sessionId) { return List.of(); }
        @Override public Optional<Command.FollowUp> pollFollowUp(String sessionId) { return Optional.empty(); }
        @Override public Optional<Command.Abort> pollAbort(String sessionId, String runId) { return Optional.empty(); }
        @Override public Optional<Command.Abort> pollAbort(String sessionId, String runId, String inc) {
            incarnationCalls.incrementAndGet();
            return Optional.empty();
        }
        @Override public List<Command.Steer> claimSteerInFlight(String s, String t, String inc, long g) {
            incarnationCalls.incrementAndGet();
            return List.of();
        }
        @Override public List<Command.Inject> claimInjectInFlight(String s, String t, String inc, long g) {
            incarnationCalls.incrementAndGet();
            return List.of();
        }
        @Override public int cancelTargetedForTurn(String s, String t, String inc) {
            incarnationCalls.incrementAndGet();
            return 0;
        }
        @Override public int releaseInFlightForStaleGeneration(String s, String t, String inc, long g, Collection<String> c) {
            incarnationCalls.incrementAndGet();
            return 0;
        }
        @Override public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) { return true; }
        @Override public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
            subscribeNudgeCalls.incrementAndGet();
            return () -> {};
        }
    }
}
