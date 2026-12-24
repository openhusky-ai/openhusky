package dev.openhusky.core.schedule;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ScheduleDispatcherWakeupTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-sched-wakeup", 32_000, 1_024);

    private static final class FakeScheduleWakeupChannel implements ScheduleWakeupChannel {
        final AtomicBoolean healthy = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicInteger activeChangeSubs = new AtomicInteger();
        final AtomicInteger activeHealthSubs = new AtomicInteger();
        final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<Runnable> healthListeners = new CopyOnWriteArrayList<>();

        @Override
        public void publishScheduleChanged() {
            for (Runnable listener : changeListeners) {
                listener.run();
            }
        }

        @Override
        public AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
            changeListeners.add(onChanged);
            activeChangeSubs.incrementAndGet();
            return () -> {
                if (changeListeners.remove(onChanged)) {
                    activeChangeSubs.decrementAndGet();
                }
            };
        }

        @Override
        public boolean isHealthy() {
            return healthy.get();
        }

        @Override
        public AutoCloseable onHealthChange(Runnable onHealthChange) {
            healthListeners.add(onHealthChange);
            activeHealthSubs.incrementAndGet();
            return () -> {
                if (healthListeners.remove(onHealthChange)) {
                    activeHealthSubs.decrementAndGet();
                }
            };
        }

        void setHealthy(boolean value) {
            boolean prev = healthy.getAndSet(value);
            if (prev != value) {
                for (Runnable listener : healthListeners) {
                    listener.run();
                }
            }
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }

    private static final class SpyScheduleStore implements ScheduleStore {
        private final InMemoryScheduleStore delegate;
        final AtomicInteger claimDueCalls = new AtomicInteger();
        final AtomicInteger windowCalls = new AtomicInteger();
        final AtomicInteger nextDueCalls = new AtomicInteger();
        final AtomicBoolean failNextWindow = new AtomicBoolean(false);
        final AtomicBoolean returnEmptyClaim = new AtomicBoolean(false);
        final AtomicBoolean legacyNoWindow = new AtomicBoolean(false);
        final AtomicReference<Runnable> afterWindowQuery = new AtomicReference<>();
        private final ScheduleWakeupChannel channel;

        SpyScheduleStore(Clock clock, ScheduleWakeupChannel channel) {
            this.delegate = new InMemoryScheduleStore(clock);
            this.channel = channel;
        }

        @Override
        public Optional<ScheduleWakeupChannel> wakeupChannel() {
            return Optional.ofNullable(channel);
        }

        @Override
        public Optional<ClaimWindow> nextClaimableWindow() {
            windowCalls.incrementAndGet();
            if (failNextWindow.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated window failure");
            }
            if (legacyNoWindow.get()) {
                return Optional.empty();
            }
            Optional<ClaimWindow> result = delegate.nextClaimableWindow();
            Runnable hook = afterWindowQuery.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return result;
        }

        @Override
        public ScheduleRecord create(ScheduleRecord record, ScheduleQuotas quotas) {
            return delegate.create(record, quotas);
        }

        @Override public Optional<ScheduleRecord> get(String scheduleId) { return delegate.get(scheduleId); }
        @Override public List<ScheduleRecord> listBySession(String sessionId, boolean activeOnly) {
            return delegate.listBySession(sessionId, activeOnly);
        }
        @Override public int countActiveBySession(String sessionId) { return delegate.countActiveBySession(sessionId); }
        @Override public int countActiveByTenant(String tenantId) { return delegate.countActiveByTenant(tenantId); }
        @Override public boolean cancel(String scheduleId, String sessionId, Instant now) {
            return delegate.cancel(scheduleId, sessionId, now);
        }
        @Override public int cancelAllBySession(String sessionId, Instant now) {
            return delegate.cancelAllBySession(sessionId, now);
        }
        @Override public int cancelAbortableBySession(String sessionId, Instant now) {
            return delegate.cancelAbortableBySession(sessionId, now);
        }
        @Override public int cancelMatchingCondition(String sessionId, String completedTaskId, Instant now) {
            return delegate.cancelMatchingCondition(sessionId, completedTaskId, now);
        }

        @Override
        public List<ScheduleRecord> claimDue(Instant nowOverride, String ownerInstanceId, Duration claimLease, int limit) {
            claimDueCalls.incrementAndGet();
            if (returnEmptyClaim.get()) {
                return List.of();
            }
            return delegate.claimDue(nowOverride, ownerInstanceId, claimLease, limit);
        }

        @Override public boolean completeFire(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus,
                                              Instant lastRunAt, Instant nextRunAt, int newFireCount, Instant updatedAt) {
            return delegate.completeFire(scheduleId, ownerInstanceId, nextStatus, lastRunAt, nextRunAt, newFireCount, updatedAt);
        }
        @Override public boolean recordFailure(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus,
                                               int consecutiveFailures, Instant nextRunAt, String lastError, Instant updatedAt) {
            return delegate.recordFailure(scheduleId, ownerInstanceId, nextStatus, consecutiveFailures, nextRunAt, lastError, updatedAt);
        }
        @Override public boolean unclaim(String scheduleId, String ownerInstanceId, Instant updatedAt) {
            return delegate.unclaim(scheduleId, ownerInstanceId, updatedAt);
        }
        @Override public Optional<Instant> nextDueAt() {
            nextDueCalls.incrementAndGet();
            return delegate.nextDueAt();
        }
        @Override public int getAutonomousWakeupCount(String sessionId) { return delegate.getAutonomousWakeupCount(sessionId); }
        @Override public boolean tryIncrementAutonomousWakeup(String sessionId, int maxAllowed, Instant now) {
            return delegate.tryIncrementAutonomousWakeup(sessionId, maxAllowed, now);
        }
        @Override public Optional<Instant> reservedDurableWakeup(ScheduleRecord claimed) {
            return delegate.reservedDurableWakeup(claimed);
        }
        @Override public Optional<Instant> reserveDurableWakeup(ScheduleRecord claimed, int maxAllowed, Instant now) {
            return delegate.reserveDurableWakeup(claimed, maxAllowed, now);
        }
        @Override public void decrementAutonomousWakeup(String sessionId, Instant now) {
            delegate.decrementAutonomousWakeup(sessionId, now);
        }
        @Override public void resetAutonomousWakeupCount(String sessionId, Instant now) {
            delegate.resetAutonomousWakeupCount(sessionId, now);
        }
    }

    private static AgentRuntime newRuntime() {
        return AgentRuntime.builder()
                .provider((req, sig, listener) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .build();
    }

    private static ScheduleRecord dueRecord(String id, String sessionId, Principal p, Instant nextRunAt) {
        return new ScheduleRecord(
                id, sessionId, p.tenantId(), p.id(),
                ScheduleKind.ONCE_DELAY, null, null, "UTC", "ping",
                ScheduleDeliveryMode.QUIET, OverlapPolicy.INJECT_AT_STEP,
                false, false, TimerCondition.TYPE_NONE, null,
                ScheduleStatus.ACTIVE, nextRunAt, null, 0, 1,
                nextRunAt.plus(Duration.ofHours(1)), 0L, 0, 5,
                null, null, null, null, Map.of(), nextRunAt.minusSeconds(10), nextRunAt.minusSeconds(10));
    }

    @Test
    void emptyFarFutureAndAlreadyClaimedDoNotInvokeClaimDue() throws Exception {
        Clock clock = Clock.systemUTC();
        FakeScheduleWakeupChannel channel = new FakeScheduleWakeupChannel();
        channel.setHealthy(true);
        SpyScheduleStore store = new SpyScheduleStore(clock, channel);

        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(store)
                     .clock(clock)
                     .pollInterval(Duration.ofMillis(20))
                     .maxPollInterval(Duration.ofMillis(100))
                     .notifiedMaxPollInterval(Duration.ofSeconds(3))
                     .autoStart(true)
                     .build()) {
            assertTrue(dispatcher.scheduleNotifyEnabled());
            assertSame(channel, dispatcher.wakeupChannel());

            Principal p = Principal.of("u1");
            rt.sessionStore().create(SessionHeader.builder("s1").tenantId(p.tenantId()).principalId(p.id()).build());

            // 1. Empty table -> 0 claimDue calls
            Thread.sleep(250);
            assertEquals(0, store.claimDueCalls.get(), "Empty table must not invoke claimDue");
            assertEquals(Duration.ofSeconds(3), dispatcher.effectiveMaxPollInterval());

            // 2. Far-future schedule -> 0 claimDue calls
            Instant now = clock.instant();
            store.create(dueRecord("far-1", "s1", p, now.plusSeconds(30)), ScheduleQuotas.defaults());
            channel.publishScheduleChanged();
            Thread.sleep(200);
            assertEquals(0, store.claimDueCalls.get(), "Far-future schedule must not invoke claimDue");

            // 3. Past-due schedule that is ALREADY claimed by another node with future claim_expires_at
            ScheduleRecord alreadyClaimed = new ScheduleRecord(
                    "claimed-1", "s1", p.tenantId(), p.id(),
                    ScheduleKind.ONCE_DELAY, null, null, "UTC", "ping",
                    ScheduleDeliveryMode.QUIET, OverlapPolicy.INJECT_AT_STEP,
                    false, false, TimerCondition.TYPE_NONE, null,
                    ScheduleStatus.ACTIVE, now.minusSeconds(5), null, 0, 1,
                    now.plus(Duration.ofHours(1)), 0L, 0, 5,
                    null, "other-pod", now.plusSeconds(20), null, Map.of(),
                    now.minusSeconds(10), now.minusSeconds(10));
            store.create(alreadyClaimed, ScheduleQuotas.defaults());
            channel.publishScheduleChanged();
            Thread.sleep(200);
            assertEquals(0, store.claimDueCalls.get(),
                    "Already-claimed schedule with live lease must not trigger empty claimDue");
        }
        assertEquals(0, channel.activeChangeSubs.get());
        assertEquals(0, channel.activeHealthSubs.get());
        assertFalse(channel.closed.get(), "Dispatcher must never close host-owned channel");
    }

    @Test
    void disconnectInterruptsLongWaitAndReconnectRechecks() throws Exception {
        Clock clock = Clock.systemUTC();
        FakeScheduleWakeupChannel channel = new FakeScheduleWakeupChannel();
        channel.setHealthy(true);
        SpyScheduleStore store = new SpyScheduleStore(clock, channel);

        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(store)
                     .clock(clock)
                     .pollInterval(Duration.ofMillis(20))
                     .maxPollInterval(Duration.ofMillis(100))
                     .notifiedMaxPollInterval(Duration.ofSeconds(10))
                     .autoStart(true)
                     .build()) {
            Thread.sleep(80);
            assertEquals(Duration.ofSeconds(10), dispatcher.effectiveMaxPollInterval());
            int beforeDrop = store.windowCalls.get();

            // Simulate disconnect while sleeping on the 10s healthy cap
            channel.setHealthy(false);
            Thread.sleep(80);
            assertEquals(Duration.ofMillis(100), dispatcher.effectiveMaxPollInterval());
            assertTrue(store.windowCalls.get() > beforeDrop,
                    "Disconnect must interrupt long wait and re-read plan");

            // Degraded mode now re-reads at ~100ms
            int degradedStart = store.windowCalls.get();
            Thread.sleep(360);
            int degradedReads = store.windowCalls.get() - degradedStart;
            assertTrue(degradedReads >= 2,
                    "Degraded mode must fall back to maxPollInterval (100ms), got " + degradedReads);

            // Reconnect triggers immediate catch-up and restores extended cap
            int beforeReconnect = store.windowCalls.get();
            channel.setHealthy(true);
            Thread.sleep(100);
            assertTrue(store.windowCalls.get() > beforeReconnect,
                    "Reconnect must trigger immediate catch-up re-read");
            assertEquals(Duration.ofSeconds(10), dispatcher.effectiveMaxPollInterval());
        }
    }

    @Test
    void notificationBetweenWindowReadAndWaitIsNeverLost() throws Exception {
        Clock clock = Clock.systemUTC();
        FakeScheduleWakeupChannel channel = new FakeScheduleWakeupChannel();
        channel.setHealthy(true);
        SpyScheduleStore store = new SpyScheduleStore(clock, channel);
        CountDownLatch fired = new CountDownLatch(1);

        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(store)
                     .clock(clock)
                     .pollInterval(Duration.ofMillis(20))
                     .maxPollInterval(Duration.ofSeconds(5))
                     .notifiedMaxPollInterval(Duration.ofSeconds(10))
                     .outcomeListener((r, o) -> fired.countDown())
                     .autoStart(false)
                     .build()) {
            Principal p = Principal.of("u1");
            rt.sessionStore().create(SessionHeader.builder("s-race").tenantId(p.tenantId()).principalId(p.id()).build());

            // Inject a due task + notification right AFTER the first window query returns empty
            store.afterWindowQuery.set(() -> {
                store.create(dueRecord("race-1", "s-race", p, clock.instant().minusMillis(10)),
                        ScheduleQuotas.defaults());
                channel.publishScheduleChanged();
            });

            dispatcher.start();
            assertTrue(fired.await(500, TimeUnit.MILLISECONDS),
                    "Notification received between window read and await must not be lost");
        }
    }

    @Test
    void failedSubscriptionNeverExtendsTheWaitEvenIfTheSharedTransportIsHealthy() throws Exception {
        ScheduleWakeupChannel broken = new ScheduleWakeupChannel() {
            @Override public boolean isHealthy() { return true; }
            @Override public AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
                throw new IllegalStateException("subscription refused");
            }
        };
        SpyScheduleStore store = new SpyScheduleStore(Clock.systemUTC(), broken);
        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt).scheduleStore(store)
                     .pollInterval(Duration.ofMillis(20)).maxPollInterval(Duration.ofMillis(80))
                     .autoStart(true).build()) {
            Thread.sleep(360);
            assertEquals(dispatcher.maxPollInterval(), dispatcher.effectiveMaxPollInterval());
            assertTrue(store.windowCalls.get() >= 2);
        }
    }

    @Test
    void legacyStoreCanClaimOnItsOwnClockWhenTheHostClockLags() throws Exception {
        Clock ahead = Clock.offset(Clock.systemUTC(), Duration.ofHours(1));
        SpyScheduleStore store = new SpyScheduleStore(ahead, null);
        store.legacyNoWindow.set(true);
        store.create(dueRecord("skew", "s", Principal.of("u"), ahead.instant().minusSeconds(1)));
        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt).scheduleStore(store)
                     .pollInterval(Duration.ofMillis(20)).maxPollInterval(Duration.ofMillis(80))
                     .autoStart(true).build()) {
            Thread.sleep(400);
            assertTrue(store.claimDueCalls.get() >= 1);
        }
    }

    @Test
    void legacyStoreWithoutClaimableWindowStaysBoundedAtMaxPollInterval() throws Exception {
        Clock clock = Clock.systemUTC();
        FakeScheduleWakeupChannel channel = new FakeScheduleWakeupChannel();
        channel.setHealthy(true);
        SpyScheduleStore store = new SpyScheduleStore(clock, channel);
        store.legacyNoWindow.set(true);

        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(store)
                     .clock(clock)
                     .pollInterval(Duration.ofMillis(20))
                     .maxPollInterval(Duration.ofMillis(100))
                     .notifiedMaxPollInterval(Duration.ofSeconds(10))
                     .autoStart(true)
                     .build()) {
            Thread.sleep(360);
            assertEquals(Duration.ofMillis(100), dispatcher.effectiveMaxPollInterval(),
                    "Legacy store without nextClaimableWindow must not extend sleep to notifiedMaxPollInterval");
            assertTrue(store.nextDueCalls.get() >= 2,
                    "Legacy store must continue bounded checks at maxPollInterval");
        }
    }

    @Test
    void explicitDisableIgnoresChannelAndValidatesNotifiedMaxPollInterval() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-24T00:00:00Z"), ZoneOffset.UTC);
        FakeScheduleWakeupChannel channel = new FakeScheduleWakeupChannel();
        channel.setHealthy(true);
        SpyScheduleStore store = new SpyScheduleStore(clock, channel);

        try (AgentRuntime rt = newRuntime()) {
            try (ScheduleDispatcher disabled = ScheduleDispatcher.builder(rt)
                    .scheduleStore(store)
                    .scheduleNotifyEnabled(false)
                    .scheduleWakeupChannel(channel)
                    .maxPollInterval(Duration.ofSeconds(5))
                    .notifiedMaxPollInterval(Duration.ofSeconds(2))
                    .autoStart(true)
                    .build()) {
                assertFalse(disabled.scheduleNotifyEnabled());
                assertSame(ScheduleWakeupChannel.noop(), disabled.wakeupChannel());
                assertEquals(Duration.ofSeconds(5), disabled.effectiveMaxPollInterval());
                assertEquals(0, channel.activeChangeSubs.get());
            }

            try (ScheduleDispatcher defaultNotified = ScheduleDispatcher.builder(rt)
                    .maxPollInterval(Duration.ofSeconds(90))
                    .autoStart(false)
                    .build()) {
                assertEquals(Duration.ofSeconds(90), defaultNotified.notifiedMaxPollInterval());
            }

            try (ScheduleDispatcher default60s = ScheduleDispatcher.builder(rt)
                    .autoStart(false)
                    .build()) {
                assertEquals(Duration.ofSeconds(60), default60s.notifiedMaxPollInterval());
            }

            assertThrows(IllegalArgumentException.class, () -> ScheduleDispatcher.builder(rt)
                    .scheduleNotifyEnabled(true)
                    .maxPollInterval(Duration.ofSeconds(10))
                    .notifiedMaxPollInterval(Duration.ofSeconds(5))
                    .build());

            assertThrows(IllegalArgumentException.class, () -> ScheduleDispatcher.builder(rt)
                    .notifiedMaxPollInterval(Duration.ZERO)
                    .build());
        }
    }

    @Test
    void queryFailureAndEmptyClaimBackOffWithoutBusyLoop() throws Exception {
        Clock clock = Clock.systemUTC();
        FakeScheduleWakeupChannel channel = new FakeScheduleWakeupChannel();
        channel.setHealthy(true);
        SpyScheduleStore store = new SpyScheduleStore(clock, channel);
        store.returnEmptyClaim.set(true);

        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(store)
                     .clock(clock)
                     .pollInterval(Duration.ofMillis(80))
                     .maxPollInterval(Duration.ofSeconds(2))
                     .notifiedMaxPollInterval(Duration.ofSeconds(5))
                     .autoStart(true)
                     .build()) {
            Principal p = Principal.of("u1");
            store.create(dueRecord("due-contend", "s1", p, clock.instant().minusSeconds(1)),
                    ScheduleQuotas.defaults());
            channel.publishScheduleChanged();
            Thread.sleep(320);
            int claims = store.claimDueCalls.get();
            assertTrue(claims >= 1 && claims <= 6,
                    "Empty claim contention must back off at pollInterval (80ms) without busy spin, got " + claims);

            store.failNextWindow.set(true);
            int windowsBefore = store.windowCalls.get();
            channel.publishScheduleChanged();
            Thread.sleep(150);
            assertTrue(store.windowCalls.get() >= windowsBefore + 1);
        }
    }
}
