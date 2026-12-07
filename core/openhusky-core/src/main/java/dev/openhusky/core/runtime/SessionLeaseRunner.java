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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

    <R> R executeUnderLease(SessionLease lease,
                            AbortSignal parentSignal,
                            EffectiveRunConfig runConfig,
                            Consumer<AgentEvent> perRunListener,
                            AtomicBoolean nudgedSinceLastFollowUpPoll,
                            LeasedLoopInvocation<R> invocation) {
        AbortSignal.Controller controller = null;
        AgentRuntime.ActiveRunHandle runHandle = null;
        ScheduledFuture<?> heartbeat = null;
        AutoCloseable nudgeSubscription = null;
        try {
            controller = AbortSignal.createLinked(parentSignal);
            runHandle = runtime.registerActiveRun(sessionId, controller);
            activeAbort.set(controller);

            final AbortSignal.Controller activeCtrl = controller;
            AtomicReference<String> activeRunId = new AtomicReference<>();
            heartbeat = startLeaseHeartbeat(lease, activeCtrl);

            nudgeSubscription = runtime.controlPlane().subscribeNudge(sessionId, () -> {
                nudgedSinceLastFollowUpPoll.set(true);
                String runId = activeRunId.get();
                runtime.controlPlane().pollAbort(sessionId, runId).ifPresent(cmd ->
                        activeCtrl.abort(cmd.reason() != null ? cmd.reason() : "Aborted"));
            });

            Consumer<AgentEvent> broadcast = createRunBroadcaster(runConfig, perRunListener);

            final AgentRuntime.ActiveRunHandle handleRef = runHandle;
            BooleanSupplier drainRequested = () -> handleRef.stopAtNextStepBoundary.get() || runtime.isShuttingDown();
            return invocation.run(activeCtrl, activeRunId, nudgedSinceLastFollowUpPoll, drainRequested,
                    lease.fencingToken(), broadcast);
        } finally {
            if (heartbeat != null) {
                heartbeat.cancel(false);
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

    ScheduledFuture<?> startLeaseHeartbeat(SessionLease lease, AbortSignal.Controller controller) {
        Duration ttl = runtime.leaseTtl();
        long periodMs = Math.max(20L, ttl.toMillis() / 3L);
        AtomicBoolean renewInFlight = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> selfRef = new AtomicReference<>();
        ScheduledFuture<?> future = AgentRuntime.scheduleHeartbeat(() -> {
            if (!renewInFlight.compareAndSet(false, true)) {
                return;
            }
            HuskyExecutors.startThread("openhusky-lease-renew", () -> {
                try {
                    boolean renewed = lease.renew(ttl);
                    if (!renewed) {
                        LOG.warn("Session lease lost for session '{}' (owner='{}', token={}); aborting active run",
                                sessionId, lease.ownerId(), lease.fencingToken());
                        controller.abort("Session lease lost");
                        ScheduledFuture<?> f = selfRef.get();
                        if (f != null) {
                            f.cancel(false);
                        }
                    }
                } catch (RuntimeException ex) {
                    LOG.warn("Session lease renewal failed for session '{}': {}", sessionId, ex.getMessage(), ex);
                    controller.abort("Session lease lost");
                    ScheduledFuture<?> f = selfRef.get();
                    if (f != null) {
                        f.cancel(false);
                    }
                } finally {
                    renewInFlight.set(false);
                }
            });
        }, periodMs);
        selfRef.set(future);
        return future;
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
