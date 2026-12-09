package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class SessionLeaseRunnerTest {

    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    private static AgentRuntime createRuntime(Duration leaseTtl, RunControlPlane controlPlane) {
        LlmClient client = LlmClient.of((req, sig, onEvent) ->
                new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id()));
        return AgentRuntime.builder()
                .llmClient(client)
                .model(TEST_MODEL)
                .leaseTtl(leaseTtl)
                .controlPlane(controlPlane)
                .build();
    }

    private static SessionLease stubLease(String sessionId,
                                          Instant initialExpiresAt,
                                          Function<Duration, Boolean> renewFn) {
        return new SessionLease() {
            private volatile Instant expiresAt = initialExpiresAt;

            @Override public String sessionId() { return sessionId; }
            @Override public String ownerId() { return "pod-test"; }
            @Override public String operation() { return "prompt"; }
            @Override public long fencingToken() { return 7L; }
            @Override public Instant expiresAt() { return expiresAt; }
            @Override public boolean isValid() { return true; }
            @Override public void close() {}

            @Override
            public boolean renew(Duration ttl) {
                boolean ok = renewFn.apply(ttl);
                if (ok) {
                    expiresAt = Instant.now().plus(ttl);
                }
                return ok;
            }
        };
    }

    @Test
    void transientRenewExceptionRecoversWhenRetrySucceedsWithinTtlBudget() throws Exception {
        Duration ttl = Duration.ofMillis(450);
        try (AgentRuntime runtime = createRuntime(ttl, new InMemoryRunControlPlane())) {
            SessionLeaseRunner runner = new SessionLeaseRunner(
                    runtime, "sess-transient", Principal.anonymous(),
                    new CopyOnWriteArrayList<>(), new AtomicReference<>());

            AtomicInteger attempts = new AtomicInteger();
            CountDownLatch recovered = new CountDownLatch(1);
            CountDownLatch subsequentTickSucceeded = new CountDownLatch(1);

            SessionLease lease = stubLease("sess-transient", Instant.now().plus(ttl), d -> {
                int n = attempts.incrementAndGet();
                if (n <= 2) {
                    throw new RuntimeException("transient DB blip #" + n);
                }
                if (n == 3) {
                    recovered.countDown();
                } else if (n >= 4) {
                    subsequentTickSucceeded.countDown();
                }
                return true;
            });

            try (AbortSignal.Controller controller = AbortSignal.create();
                 SessionLeaseRunner.LeaseHeartbeat hb = runner.startLeaseHeartbeat(lease, controller)) {
                assertTrue(recovered.await(2, TimeUnit.SECONDS), "Should retry and recover on attempt 3");
                assertTrue(subsequentTickSucceeded.await(2, TimeUnit.SECONDS), "Subsequent heartbeat ticks should keep succeeding");
                assertFalse(controller.signal().isAborted(), "Recovered transient error must NOT abort the run");
            }
        }
    }

    @Test
    void persistentRenewExceptionAbortsBeforeTtlExpiryRespectingSafetyMargin() throws Exception {
        Duration ttl = Duration.ofMillis(360);
        long ttlNanos = ttl.toNanos();
        long safetyMarginNanos = SessionLeaseRunner.computeSafetyMarginNanos(ttlNanos);
        try (AgentRuntime runtime = createRuntime(ttl, new InMemoryRunControlPlane())) {
            SessionLeaseRunner runner = new SessionLeaseRunner(
                    runtime, "sess-persistent-err", Principal.anonymous(),
                    new CopyOnWriteArrayList<>(), new AtomicReference<>());

            AtomicInteger attempts = new AtomicInteger();
            CountDownLatch abortedLatch = new CountDownLatch(1);
            AtomicReference<Long> abortElapsedNanos = new AtomicReference<>();

            long startNanos = System.nanoTime();
            SessionLease lease = stubLease("sess-persistent-err", Instant.now().plus(ttl), d -> {
                attempts.incrementAndGet();
                throw new RuntimeException("database unreachable");
            });

            try (AbortSignal.Controller controller = AbortSignal.create()) {
                controller.signal().onAbort(() -> {
                    abortElapsedNanos.set(System.nanoTime() - startNanos);
                    abortedLatch.countDown();
                });

                try (SessionLeaseRunner.LeaseHeartbeat hb = runner.startLeaseHeartbeat(lease, controller)) {
                    assertTrue(abortedLatch.await(2, TimeUnit.SECONDS), "Persistent renew error must trigger abort");
                    assertTrue(attempts.get() >= 2, "Should have retried at least once before aborting, attempts=" + attempts.get());
                    assertEquals("Session lease lost", controller.signal().reason());
                    // Must abort before full TTL expiry (allowing a small scheduling tolerance of 40ms)
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(abortElapsedNanos.get());
                    long ttlMs = ttl.toMillis();
                    assertTrue(elapsedMs < ttlMs + 40L,
                            "Expected abort before TTL expiry (" + ttlMs + "ms, safetyMargin="
                                    + TimeUnit.NANOSECONDS.toMillis(safetyMarginNanos) + "ms), actual=" + elapsedMs + "ms");
                    assertTrue(hb.isCancelled(), "Heartbeat future must be cancelled after abort");
                }
            }
        }
    }

    @Test
    void renewReturningFalseAbortsImmediatelyWithZeroRetries() throws Exception {
        Duration ttl = Duration.ofMillis(600);
        try (AgentRuntime runtime = createRuntime(ttl, new InMemoryRunControlPlane())) {
            SessionLeaseRunner runner = new SessionLeaseRunner(
                    runtime, "sess-stolen", Principal.anonymous(),
                    new CopyOnWriteArrayList<>(), new AtomicReference<>());

            AtomicInteger attempts = new AtomicInteger();
            CountDownLatch abortedLatch = new CountDownLatch(1);

            SessionLease lease = stubLease("sess-stolen", Instant.now().plus(ttl), d -> {
                attempts.incrementAndGet();
                return false;
            });

            try (AbortSignal.Controller controller = AbortSignal.create()) {
                controller.signal().onAbort(abortedLatch::countDown);

                try (SessionLeaseRunner.LeaseHeartbeat hb = runner.startLeaseHeartbeat(lease, controller)) {
                    assertTrue(abortedLatch.await(2, TimeUnit.SECONDS), "renew()==false must abort immediately");
                    // Wait briefly to confirm no retries occur
                    Thread.sleep(100);
                    assertEquals(1, attempts.get(), "CRITICAL FENCING INVARIANT: renew()==false must NEVER retry");
                    assertEquals("Session lease lost", controller.signal().reason());
                    assertTrue(hb.isCancelled(), "Heartbeat future must be cancelled immediately");
                }
            }
        }
    }

    @Test
    void nudgeRunsOffCallerThreadAndCoalescesBursts() throws Exception {
        AtomicReference<Runnable> registeredNudge = new AtomicReference<>();
        AtomicInteger pollCount = new AtomicInteger();
        AtomicInteger concurrentPolls = new AtomicInteger();
        AtomicInteger maxConcurrentPolls = new AtomicInteger();
        List<String> pollThreadNames = new CopyOnWriteArrayList<>();

        CountDownLatch firstPollEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstPoll = new CountDownLatch(1);
        CountDownLatch secondPollCompleted = new CountDownLatch(1);
        AtomicBoolean returnAbortOnSecondPoll = new AtomicBoolean(false);

        InMemoryRunControlPlane delegate = new InMemoryRunControlPlane();
        RunControlPlane customControlPlane = new RunControlPlane() {
            @Override public void publish(Command command) { delegate.publish(command); }
            @Override public List<Command.Steer> drainSteer(String sessionId) { return delegate.drainSteer(sessionId); }
            @Override public Optional<Command.FollowUp> pollFollowUp(String sessionId) { return delegate.pollFollowUp(sessionId); }
            @Override public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
                return delegate.tryClaimApproval(sessionId, approvalId, ownerId);
            }

            @Override
            public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
                registeredNudge.set(onNudge);
                return () -> registeredNudge.set(null);
            }

            @Override
            public Optional<Command.Abort> pollAbort(String sessionId, String runId) {
                pollThreadNames.add(Thread.currentThread().getName());
                int active = concurrentPolls.incrementAndGet();
                maxConcurrentPolls.accumulateAndGet(active, Math::max);
                try {
                    int call = pollCount.incrementAndGet();
                    if (call == 1) {
                        firstPollEntered.countDown();
                        try {
                            releaseFirstPoll.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        return Optional.empty();
                    }
                    if (call == 2) {
                        try {
                            if (returnAbortOnSecondPoll.get()) {
                                return Optional.of(new Command.Abort("cmd-1", sessionId, runId, "remote-abort", "u1", Instant.now()));
                            }
                            return Optional.empty();
                        } finally {
                            secondPollCompleted.countDown();
                        }
                    }
                    return Optional.empty();
                } finally {
                    concurrentPolls.decrementAndGet();
                }
            }
        };

        try (AgentRuntime runtime = createRuntime(Duration.ofSeconds(10), customControlPlane)) {
            SessionLeaseRunner runner = new SessionLeaseRunner(
                    runtime, "sess-nudge", Principal.anonymous(),
                    new CopyOnWriteArrayList<>(), new AtomicReference<>());
            SessionLease lease = stubLease("sess-nudge", Instant.now().plusSeconds(10), d -> true);

            EffectiveRunConfig runConfig = EffectiveRunConfig.resolve(
                    runtime, RunOptions.empty(),
                    () -> new AgentSession.ModelBinding(TEST_MODEL, runtime.llmClient(), runtime.reasoningEffort()),
                    () -> new AgentSession.PolicyState(0L, runtime.permissionPolicy(), false));

            String callerThreadName = Thread.currentThread().getName();
            AtomicBoolean abortedObserved = new AtomicBoolean(false);

            runner.executeUnderLease(lease, AbortSignal.none(), runConfig, null,
                    (ctrl, activeRunId, nudgedFlag, drainRequested, fencingToken, broadcast) -> {
                        activeRunId.set("run-123");
                        Runnable nudge = registeredNudge.get();
                        assertNotNull(nudge, "subscribeNudge should have registered callback");

                        // Trigger first nudge and wait until pollAbort #1 is blocked in-flight
                        nudge.run();
                        try {
                            assertTrue(firstPollEntered.await(2, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new RuntimeException(e);
                        }

                        // Fire a burst of 100 nudges on the caller thread while poll #1 is blocked!
                        // Must return immediately without blocking on poll #1.
                        long burstStart = System.nanoTime();
                        returnAbortOnSecondPoll.set(true);
                        for (int i = 0; i < 100; i++) {
                            nudge.run();
                        }
                        long burstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - burstStart);
                        assertTrue(burstMs < 500, "100 nudges must not block caller thread, took " + burstMs + "ms");
                        assertTrue(nudgedFlag.get(), "nudgedSinceLastFollowUpPoll should be set immediately");

                        // Release poll #1 -> coalesced follow-up poll #2 executes once and delivers abort
                        releaseFirstPoll.countDown();
                        try {
                            assertTrue(secondPollCompleted.await(2, TimeUnit.SECONDS));
                            // Wait briefly for abort signal propagation
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                            while (!ctrl.signal().isAborted() && System.nanoTime() < deadline) {
                                Thread.sleep(5);
                            }
                        } catch (InterruptedException e) {
                            throw new RuntimeException(e);
                        }
                        abortedObserved.set(ctrl.signal().isAborted());
                        assertEquals("remote-abort", ctrl.signal().reason());
                        return null;
                    });

            assertTrue(abortedObserved.get(), "Abort from coalesced nudge poll must propagate");
            assertEquals(1, maxConcurrentPolls.get(), "At most 1 pollAbort may run concurrently per session");
            assertEquals(2, pollCount.get(), "100 concurrent nudges must coalesce into 1 in-flight + 1 follow-up poll");
            assertFalse(pollThreadNames.isEmpty());
            for (String tn : pollThreadNames) {
                assertNotEquals(callerThreadName, tn, "pollAbort must NOT execute on caller's nudge thread");
                assertTrue(tn.startsWith("openhusky-nudge-"), "Expected HuskyExecutors nudge thread, got: " + tn);
            }
        }
    }
}
