package dev.openhusky.core.runtime;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Package-private collaborator managing {@link SessionLease} acquisition, renewal heartbeats,
 * cross-pod nudge subscriptions, linked {@link AbortSignal} registration/teardown ordering, and
 * {@link AgentEvent} fan-out broadcasting.
 */
final class SessionLeaseRunner {

    private static final Logger LOG = LoggerFactory.getLogger(SessionLeaseRunner.class);

    static final int MAX_CONCURRENT_RENEWS = 32;
    private static final long MAX_SAFETY_MARGIN_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long INITIAL_BACKOFF_CAP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long MIN_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final long MAX_BACKOFF_CAP_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final Semaphore RENEW_CONCURRENCY = new Semaphore(MAX_CONCURRENT_RENEWS);
    private static final ExecutorService RENEW_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-lease-renew-");
    private static final ExecutorService NUDGE_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-nudge-");

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final List<Consumer<AgentEvent>> subscribers;
    private final AtomicReference<AbortSignal.Controller> activeAbort;

    SessionLeaseRunner(AgentRuntime runtime,
                       String sessionId,
                       Principal principal,
                       List<Consumer<AgentEvent>> subscribers,
                       AtomicReference<AbortSignal.Controller> activeAbort) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.subscribers = subscribers;
        this.activeAbort = activeAbort;
    }

    @FunctionalInterface
    interface LeasedLoopInvocation<R> {
        R run(AbortSignal.Controller controller,
              AtomicReference<String> activeRunId,
              AtomicBoolean nudgedSinceLastFollowUpPoll,
              BooleanSupplier drainRequested,
              long fencingToken,
              Consumer<AgentEvent> broadcast);
    }

    void ensureRuntimeAcceptingWork() {
        if (runtime.isShuttingDown()) {
            throw new RuntimeShuttingDownException(
                    "AgentRuntime '" + runtime.instanceId() + "' is shutting down and not accepting new operations");
        }
    }

    Optional<SessionLease> tryAcquireLease(String operation) {
        return runtime.leaseManager().tryAcquire(sessionId, runtime.instanceId(), operation, runtime.leaseTtl());
    }

    SessionLease acquireLeaseOrThrow(String operation) {
        return tryAcquireLease(operation)
                .orElseThrow(() -> new SessionBusyException(
                        sessionId,
                        operation,
                        "Session '" + sessionId + "' already has an active operation; cannot start '"
                                + operation + "' concurrently"));
    }

    <R> R executeUnderLease(SessionLease lease,
                            AbortSignal parentSignal,
                            EffectiveRunConfig runConfig,
                            Consumer<AgentEvent> perRunListener,
                            LeasedLoopInvocation<R> invocation) {
        return executeUnderLease(lease, parentSignal, runConfig, perRunListener, new AtomicBoolean(false), invocation);
    }

    static int availableRenewPermits() {
        return RENEW_CONCURRENCY.availablePermits();
    }

    private static void wakePermitWaiter(AtomicReference<Thread> permitWaiterThread,
                                         ReentrantLock permitWaiterLock) {
        permitWaiterLock.lock();
        try {
            Thread waiter = permitWaiterThread.getAndSet(null);
            if (waiter != null) {
                waiter.interrupt();
            }
        } finally {
            permitWaiterLock.unlock();
        }
    }

    static final class LeaseHeartbeat implements AutoCloseable {
        private final AtomicBoolean stopped;
        private final CountDownLatch stopLatch;
        private final AtomicBoolean renewInFlight;
        private final AtomicReference<Thread> permitWaiterThread;
        private final ReentrantLock permitWaiterLock;
        private final AutoCloseable abortStopHook;
        private final ScheduledFuture<?> future;

        LeaseHeartbeat(AtomicBoolean stopped,
                       CountDownLatch stopLatch,
                       AtomicBoolean renewInFlight,
                       AtomicReference<Thread> permitWaiterThread,
                       ReentrantLock permitWaiterLock,
                       AutoCloseable abortStopHook,
                       ScheduledFuture<?> future) {
            this.stopped = stopped;
            this.stopLatch = stopLatch;
            this.renewInFlight = renewInFlight;
            this.permitWaiterThread = permitWaiterThread;
            this.permitWaiterLock = permitWaiterLock;
            this.abortStopHook = abortStopHook;
            this.future = future;
        }

        boolean isCancelled() {
            return future.isCancelled();
        }

        boolean isRenewInFlight() {
            return renewInFlight.get();
        }

        Thread permitWaiterThread() {
            return permitWaiterThread.get();
        }

        @Override
        public void close() {
            stopped.set(true);
            stopLatch.countDown();
            wakePermitWaiter(permitWaiterThread, permitWaiterLock);
            future.cancel(false);
            if (abortStopHook != null) {
                try {
                    abortStopHook.close();
                } catch (Exception ignored) {
                    // Best-effort cleanup
                }
            }
        }
    }

    <R> R executeUnderLease(SessionLease lease,
                            AbortSignal parentSignal,
                            EffectiveRunConfig runConfig,
                            Consumer<AgentEvent> perRunListener,
                            AtomicBoolean nudgedSinceLastFollowUpPoll,
                            LeasedLoopInvocation<R> invocation) {
        AbortSignal.Controller controller = null;
        AgentRuntime.ActiveRunHandle runHandle = null;
        LeaseHeartbeat heartbeat = null;
        AutoCloseable nudgeSubscription = null;
        AtomicBoolean runEnded = new AtomicBoolean(false);
        try {
            controller = AbortSignal.createLinked(parentSignal);
            runHandle = runtime.registerActiveRun(sessionId, controller);
            activeAbort.set(controller);

            final AbortSignal.Controller activeCtrl = controller;
            AtomicReference<String> activeRunId = new AtomicReference<>();
            heartbeat = startLeaseHeartbeat(lease, activeCtrl);

            AtomicBoolean nudgeInFlight = new AtomicBoolean(false);
            AtomicBoolean nudgePending = new AtomicBoolean(false);
            nudgeSubscription = runtime.controlPlane().subscribeNudge(sessionId, () -> {
                nudgedSinceLastFollowUpPoll.set(true);
                if (runEnded.get() || activeCtrl.signal().isAborted()) {
                    return;
                }
                nudgePending.set(true);
                dispatchCoalescedNudge(activeCtrl, activeRunId, runEnded, nudgeInFlight, nudgePending);
            });

            Consumer<AgentEvent> broadcast = createRunBroadcaster(runConfig, perRunListener);

            final AgentRuntime.ActiveRunHandle handleRef = runHandle;
            BooleanSupplier drainRequested = () -> handleRef.stopAtNextStepBoundary.get() || runtime.isShuttingDown();
            return invocation.run(activeCtrl, activeRunId, nudgedSinceLastFollowUpPoll, drainRequested,
                    lease.fencingToken(), broadcast);
        } finally {
            runEnded.set(true);
            if (heartbeat != null) {
                heartbeat.close();
            }
            if (controller != null) {
                activeAbort.compareAndSet(controller, null);
            }
            try {
                lease.close();
            } finally {
                if (nudgeSubscription != null) {
                    try {
                        nudgeSubscription.close();
                    } catch (Exception ignored) {
                        // Best-effort unsubscribe
                    }
                }
                if (controller != null) {
                    controller.close();
                }
                runtime.unregisterActiveRun(runHandle);
            }
        }
    }

    private void dispatchCoalescedNudge(AbortSignal.Controller activeCtrl,
                                        AtomicReference<String> activeRunId,
                                        AtomicBoolean runEnded,
                                        AtomicBoolean nudgeInFlight,
                                        AtomicBoolean nudgePending) {
        if (!nudgeInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            NUDGE_EXECUTOR.execute(() -> drainNudgePolls(
                    activeCtrl, activeRunId, runEnded, nudgeInFlight, nudgePending));
        } catch (Throwable t) {
            nudgeInFlight.set(false);
            LOG.warn("Failed to dispatch control plane nudge poll for session '{}': {}", sessionId, t.getMessage(), t);
        }
    }

    private void drainNudgePolls(AbortSignal.Controller activeCtrl,
                                 AtomicReference<String> activeRunId,
                                 AtomicBoolean runEnded,
                                 AtomicBoolean nudgeInFlight,
                                 AtomicBoolean nudgePending) {
        try {
            while (nudgePending.getAndSet(false)) {
                if (runEnded.get() || activeCtrl.signal().isAborted()) {
                    return;
                }
                String runId = activeRunId.get();
                try {
                    runtime.controlPlane().pollAbort(sessionId, runId).ifPresent(cmd ->
                            activeCtrl.abort(cmd.reason() != null ? cmd.reason() : "Aborted"));
                } catch (RuntimeException ex) {
                    LOG.warn("Control plane pollAbort failed for session '{}': {}", sessionId, ex.getMessage(), ex);
                }
            }
        } finally {
            nudgeInFlight.set(false);
            if (nudgePending.get() && !runEnded.get() && !activeCtrl.signal().isAborted()) {
                dispatchCoalescedNudge(activeCtrl, activeRunId, runEnded, nudgeInFlight, nudgePending);
            }
        }
    }

    LeaseHeartbeat startLeaseHeartbeat(SessionLease lease, AbortSignal.Controller controller) {
        long periodMs = Math.max(20L, runtime.leaseTtl().toMillis() / 3L);
        return startLeaseHeartbeat(lease, controller, periodMs);
    }

    LeaseHeartbeat startLeaseHeartbeat(SessionLease lease, AbortSignal.Controller controller, long periodMs) {
        AtomicBoolean stopped = new AtomicBoolean(false);
        CountDownLatch stopLatch = new CountDownLatch(1);
        AtomicReference<Thread> permitWaiterThread = new AtomicReference<>();
        ReentrantLock permitWaiterLock = new ReentrantLock();
        AutoCloseable abortStopHook = controller.signal().onAbort(() -> {
            stopLatch.countDown();
            wakePermitWaiter(permitWaiterThread, permitWaiterLock);
        });
        try {
            Duration ttl = runtime.leaseTtl();
            long ttlNanos = Math.max(1L, ttl.toNanos());
            long safetyMarginNanos = computeSafetyMarginNanos(ttlNanos);
            long initialRemainingNanos = ttlNanos;
            Instant expiresAt = lease.expiresAt();
            if (expiresAt != null) {
                long wallRemainingNanos = Duration.between(Instant.now(), expiresAt).toNanos();
                if (wallRemainingNanos > 0L && wallRemainingNanos < ttlNanos) {
                    initialRemainingNanos = wallRemainingNanos;
                }
            }
            AtomicLong lastConfirmedExpiryNanos = new AtomicLong(System.nanoTime() + initialRemainingNanos);

            long effectivePeriodMs = Math.max(20L, periodMs);
            AtomicBoolean renewInFlight = new AtomicBoolean(false);
            AtomicReference<ScheduledFuture<?>> selfRef = new AtomicReference<>();
            ScheduledFuture<?> future = AgentRuntime.scheduleHeartbeat(() -> {
                if (stopped.get() || controller.signal().isAborted()) {
                    return;
                }
                if (!renewInFlight.compareAndSet(false, true)) {
                    return;
                }
                try {
                    RENEW_EXECUTOR.execute(() -> {
                        try {
                            performRenewWithBoundedRetry(
                                    lease, ttl, ttlNanos, safetyMarginNanos,
                                    lastConfirmedExpiryNanos, controller, stopped, stopLatch,
                                    permitWaiterThread, permitWaiterLock, selfRef);
                        } finally {
                            renewInFlight.set(false);
                        }
                    });
                } catch (Throwable t) {
                    renewInFlight.set(false);
                    LOG.warn("Failed to dispatch lease renewal for session '{}': {}", sessionId, t.getMessage(), t);
                }
            }, effectivePeriodMs);
            selfRef.set(future);
            return new LeaseHeartbeat(
                    stopped, stopLatch, renewInFlight, permitWaiterThread, permitWaiterLock, abortStopHook, future);
        } catch (Throwable t) {
            stopped.set(true);
            stopLatch.countDown();
            wakePermitWaiter(permitWaiterThread, permitWaiterLock);
            try {
                abortStopHook.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
            throw t;
        }
    }

    static long computeSafetyMarginNanos(long ttlNanos) {
        return Math.min(MAX_SAFETY_MARGIN_NANOS, Math.max(1L, ttlNanos / 6L));
    }

    private void performRenewWithBoundedRetry(SessionLease lease,
                                              Duration ttl,
                                              long ttlNanos,
                                              long safetyMarginNanos,
                                              AtomicLong lastConfirmedExpiryNanos,
                                              AbortSignal.Controller controller,
                                              AtomicBoolean stopped,
                                              CountDownLatch stopLatch,
                                              AtomicReference<Thread> permitWaiterThread,
                                              ReentrantLock permitWaiterLock,
                                              AtomicReference<ScheduledFuture<?>> selfRef) {
        long backoffNanos = Math.min(INITIAL_BACKOFF_CAP_NANOS, Math.max(MIN_BACKOFF_NANOS, ttlNanos / 12L));
        long maxBackoffNanos = Math.min(MAX_BACKOFF_CAP_NANOS, Math.max(backoffNanos, ttlNanos / 4L));

        while (true) {
            if (isHeartbeatStopped(stopped, controller, selfRef)) {
                return;
            }
            long abortDeadlineNanos = lastConfirmedExpiryNanos.get() - safetyMarginNanos;
            long remainingNanos = abortDeadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                abortLeaseLost(lease, controller, selfRef, stopLatch, null,
                        "Lease renewal budget exhausted before safety margin");
                return;
            }

            boolean permitAcquired = false;
            InterruptedException unexpectedInterrupt = null;
            permitWaiterThread.set(Thread.currentThread());
            try {
                if (isHeartbeatStopped(stopped, controller, selfRef)) {
                    return;
                }
                permitAcquired = RENEW_CONCURRENCY.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException ie) {
                if (isHeartbeatStopped(stopped, controller, selfRef)) {
                    return;
                }
                unexpectedInterrupt = ie;
            } finally {
                permitWaiterLock.lock();
                try {
                    permitWaiterThread.set(null);
                    if (isHeartbeatStopped(stopped, controller, selfRef)) {
                        Thread.interrupted();
                    }
                } finally {
                    permitWaiterLock.unlock();
                }
            }
            if (unexpectedInterrupt != null) {
                if (isHeartbeatStopped(stopped, controller, selfRef)) {
                    return;
                }
                Thread.currentThread().interrupt();
                abortLeaseLost(lease, controller, selfRef, stopLatch, unexpectedInterrupt,
                        "Interrupted while waiting for lease renewal concurrency permit");
                return;
            }
            if (!permitAcquired) {
                if (!isHeartbeatStopped(stopped, controller, selfRef)) {
                    abortLeaseLost(lease, controller, selfRef, stopLatch, null,
                            "Lease renewal concurrency wait exceeded remaining TTL safety margin");
                }
                return;
            }

            if (isHeartbeatStopped(stopped, controller, selfRef)) {
                RENEW_CONCURRENCY.release();
                return;
            }

            long attemptStartNanos = System.nanoTime();
            try {
                boolean renewed = lease.renew(ttl);
                if (renewed) {
                    lastConfirmedExpiryNanos.set(attemptStartNanos + ttlNanos);
                    return;
                }
                // FENCING INVARIANT: renew() == false means explicit lease loss / takeover. NEVER retry.
                abortLeaseLost(lease, controller, selfRef, stopLatch, null,
                        "Session lease lost (renew returned false)");
                return;
            } catch (RuntimeException ex) {
                if (isHeartbeatStopped(stopped, controller, selfRef)) {
                    return;
                }
                long budgetLeftNanos = abortDeadlineNanos - System.nanoTime();
                if (budgetLeftNanos <= 0L) {
                    abortLeaseLost(lease, controller, selfRef, stopLatch, ex,
                            "Transient lease renewal failure exceeded TTL safety margin");
                    return;
                }
                long sleepNanos = Math.min(backoffNanos, budgetLeftNanos);
                LOG.debug("Transient lease renewal error for session '{}' (remainingSafeMs={}): {}; retrying in {}ms",
                        sessionId, TimeUnit.NANOSECONDS.toMillis(budgetLeftNanos), ex.getMessage(),
                        TimeUnit.NANOSECONDS.toMillis(sleepNanos));
                // Release semaphore permit before sleeping in backoff so other sessions are not starved.
                RENEW_CONCURRENCY.release();
                permitAcquired = false;

                if (awaitBackoff(stopLatch, sleepNanos) || isHeartbeatStopped(stopped, controller, selfRef)) {
                    return;
                }
                if ((abortDeadlineNanos - System.nanoTime()) <= 0L) {
                    abortLeaseLost(lease, controller, selfRef, stopLatch, ex,
                            "Transient lease renewal retries exhausted before TTL expiry");
                    return;
                }
                backoffNanos = Math.min(maxBackoffNanos, backoffNanos * 2L);
            } finally {
                if (permitAcquired) {
                    RENEW_CONCURRENCY.release();
                }
            }
        }
    }

    private boolean isHeartbeatStopped(AtomicBoolean stopped,
                                       AbortSignal.Controller controller,
                                       AtomicReference<ScheduledFuture<?>> selfRef) {
        if (stopped.get() || controller.signal().isAborted()) {
            return true;
        }
        ScheduledFuture<?> f = selfRef.get();
        return f != null && f.isCancelled();
    }

    private static boolean awaitBackoff(CountDownLatch stopLatch, long sleepNanos) {
        try {
            return stopLatch.await(sleepNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    private void abortLeaseLost(SessionLease lease,
                                AbortSignal.Controller controller,
                                AtomicReference<ScheduledFuture<?>> selfRef,
                                CountDownLatch stopLatch,
                                Throwable cause,
                                String detail) {
        if (cause != null) {
            LOG.warn("{} for session '{}' (owner='{}', token={}): {}; aborting active run",
                    detail, sessionId, lease.ownerId(), lease.fencingToken(), cause.getMessage(), cause);
        } else {
            LOG.warn("{} for session '{}' (owner='{}', token={}); aborting active run",
                    detail, sessionId, lease.ownerId(), lease.fencingToken());
        }
        controller.abort("Session lease lost");
        stopLatch.countDown();
        ScheduledFuture<?> f = selfRef.get();
        if (f != null) {
            f.cancel(false);
        }
    }

    Consumer<AgentEvent> createRunBroadcaster(EffectiveRunConfig runConfig, Consumer<AgentEvent> perRunListener) {
        return event -> {
            if (perRunListener != null) {
                notifyListener(perRunListener, event);
            }
            for (Consumer<AgentEvent> subscriber : subscribers) {
                notifyListener(subscriber, event);
            }
            List<BiConsumer<EventContext, AgentEvent>> runtimeListeners = runtime.eventListeners();
            if (!runtimeListeners.isEmpty()) {
                EventContext runEventContext = new EventContext(
                        sessionId, principal, runConfig.modelBindingSupplier().get().model());
                for (int i = 0, n = runtimeListeners.size(); i < n; i++) {
                    notifyRuntimeListener(runtimeListeners.get(i), runEventContext, event);
                }
            }
        };
    }

    void broadcastToSubscribers(EventContext context, AgentEvent event) {
        for (Consumer<AgentEvent> subscriber : subscribers) {
            notifyListener(subscriber, event);
        }
        List<BiConsumer<EventContext, AgentEvent>> runtimeListeners = runtime.eventListeners();
        if (!runtimeListeners.isEmpty()) {
            for (int i = 0, n = runtimeListeners.size(); i < n; i++) {
                notifyRuntimeListener(runtimeListeners.get(i), context, event);
            }
        }
    }

    private void notifyListener(Consumer<AgentEvent> listener, AgentEvent event) {
        try {
            listener.accept(event);
        } catch (RuntimeException ex) {
            LOG.warn("Event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), sessionId, ex.getMessage(), ex);
        }
    }

    private void notifyRuntimeListener(BiConsumer<EventContext, AgentEvent> listener,
                                       EventContext context,
                                       AgentEvent event) {
        try {
            listener.accept(context, event);
        } catch (RuntimeException ex) {
            LOG.warn("Runtime event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), sessionId, ex.getMessage(), ex);
        }
    }
}
