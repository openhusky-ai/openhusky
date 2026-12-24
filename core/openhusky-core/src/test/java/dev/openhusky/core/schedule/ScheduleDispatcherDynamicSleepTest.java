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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ScheduleDispatcherDynamicSleepTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-sched-model", 32_000, 1_024);

    private static final class CountingScheduleStore implements ScheduleStore {
        private final InMemoryScheduleStore delegate = new InMemoryScheduleStore();
        final AtomicInteger claimDueCalls = new AtomicInteger();

        @Override public ScheduleRecord create(ScheduleRecord record, ScheduleQuotas quotas) {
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
        @Override public List<ScheduleRecord> claimDue(Instant nowOverride, String ownerInstanceId, Duration claimLease, int limit) {
            claimDueCalls.incrementAndGet();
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
        @Override public Optional<Instant> nextDueAt() { return delegate.nextDueAt(); }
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

    @Test
    void sleepsAtMaxPollIntervalWhenEmptyOrFarFutureAndWakesImmediatelyOnLocalInsert() throws Exception {
        CountingScheduleStore store = new CountingScheduleStore();
        CountDownLatch firedLatch = new CountDownLatch(1);

        try (AgentRuntime rt = newRuntime();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(store)
                     .clock(Clock.systemUTC())
                     .pollInterval(Duration.ofMillis(20))
                     .maxPollInterval(Duration.ofMillis(350))
                     .minInterval(Duration.ofSeconds(1))
                     .outcomeListener((rec, outcome) -> firedLatch.countDown())
                     .autoStart(true)
                     .build()) {

            Principal p = Principal.of("u1");
            rt.sessionStore().create(SessionHeader.builder("s-dyn")
                    .tenantId(p.tenantId())
                    .principalId(p.id())
                    .build());

            // Empty store sleeps at maxPollInterval (350ms) -> over 500ms should poll <= 3 times
            Thread.sleep(60);
            int baseCount = store.claimDueCalls.get();
            Thread.sleep(500);
            int emptyPolls = store.claimDueCalls.get() - baseCount;
            assertTrue(emptyPolls <= 3, "Empty store sleeping at 350ms should poll <= 3 times in 500ms, got " + emptyPolls);

            // Far-future schedule (10s ahead) still sleeps at maxPollInterval (350ms)
            dispatcher.scheduleOnceDelay("s-dyn", p, Duration.ofSeconds(10), "far",
                    TimerCondition.none(), ScheduleDeliveryMode.QUIET, null, Map.of());
            Thread.sleep(50);
            int farBase = store.claimDueCalls.get();
            Thread.sleep(450);
            int farPolls = store.claimDueCalls.get() - farBase;
            assertTrue(farPolls <= 3, "Far-future schedule should sleep clamped to maxPollInterval (350ms), got " + farPolls);

            // Insert a near-due schedule (60ms) -> signalPoller() wakes loop immediately, firing well before 350ms!
            long startNanos = System.nanoTime();
            dispatcher.scheduleOnceDelay("s-dyn", p, Duration.ofMillis(60), "near",
                    TimerCondition.none(), ScheduleDeliveryMode.QUIET, null, Map.of());
            assertTrue(firedLatch.await(300, TimeUnit.MILLISECONDS),
                    "Near-due local schedule must wake dynamic sleep immediately without waiting for maxPollInterval");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 300, "Expected firing before 300ms, took " + elapsedMs + "ms");
        }
    }

    @Test
    void shortPollIntervalCompatibilityAndValidation() {
        try (AgentRuntime rt = newRuntime()) {
            try (ScheduleDispatcher shortCompat = ScheduleDispatcher.builder(rt)
                    .pollInterval(Duration.ofMillis(15))
                    .autoStart(false)
                    .build()) {
                assertEquals(Duration.ofMillis(15), shortCompat.maxPollInterval());
            }

            try (ScheduleDispatcher defaults = ScheduleDispatcher.builder(rt)
                    .autoStart(false)
                    .build()) {
                assertEquals(ScheduleDispatcher.DEFAULT_MAX_POLL_INTERVAL, defaults.maxPollInterval());
            }

            assertThrows(IllegalArgumentException.class, () -> ScheduleDispatcher.builder(rt)
                    .pollInterval(Duration.ofMillis(300))
                    .maxPollInterval(Duration.ofMillis(100))
                    .build());
        }
    }
}
