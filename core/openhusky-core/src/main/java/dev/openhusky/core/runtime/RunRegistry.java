package dev.openhusky.core.runtime;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.SessionLeaseManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class RunRegistry {

    private final String instanceId;
    private final SessionLeaseManager leaseManager;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final Set<ActiveRunHandle> activeRuns = ConcurrentHashMap.newKeySet();

    RunRegistry(String instanceId, SessionLeaseManager leaseManager) {
        this.instanceId = instanceId;
        this.leaseManager = leaseManager;
    }

    boolean shutdownGracefully(Duration gracePeriod) {
        shuttingDown.set(true);
        List<ActiveRunHandle> snapshot = new ArrayList<>(activeRuns);
        for (ActiveRunHandle handle : snapshot) {
            handle.stopAtNextStepBoundary.set(true);
        }
        Duration effectiveGrace = (gracePeriod == null || gracePeriod.isNegative()) ? Duration.ZERO : gracePeriod;
        long deadlineNanos = System.nanoTime() + effectiveGrace.toNanos();
        boolean allDrained = true;
        for (ActiveRunHandle handle : snapshot) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                if (handle.finishedLatch.getCount() > 0L) {
                    allDrained = false;
                }
                continue;
            }
            try {
                if (!handle.finishedLatch.await(remaining, TimeUnit.NANOSECONDS)) {
                    allDrained = false;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                allDrained = false;
                break;
            }
        }
        if (!allDrained) {
            for (ActiveRunHandle handle : activeRuns) {
                handle.abortController.abort("Runtime shutting down");
            }
            long abortDrainDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            for (ActiveRunHandle handle : snapshot) {
                long remaining = abortDrainDeadline - System.nanoTime();
                if (remaining > 0L) {
                    try {
                        handle.finishedLatch.await(remaining, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        leaseManager.releaseAllForOwner(instanceId);
        return allDrained;
    }

    boolean isShuttingDown() {
        return shuttingDown.get();
    }

    ActiveRunHandle register(AbortSignal.Controller controller) {
        if (shuttingDown.get()) {
            throw new RuntimeShuttingDownException("AgentRuntime '" + instanceId + "' is shutting down");
        }
        ActiveRunHandle handle = new ActiveRunHandle(controller);
        activeRuns.add(handle);
        if (shuttingDown.get()) {
            unregister(handle);
            throw new RuntimeShuttingDownException("AgentRuntime '" + instanceId + "' is shutting down");
        }
        return handle;
    }

    void unregister(ActiveRunHandle handle) {
        if (handle != null) {
            activeRuns.remove(handle);
            handle.finishedLatch.countDown();
        }
    }

    void close() {
        shuttingDown.set(true);
        for (ActiveRunHandle handle : activeRuns) {
            handle.stopAtNextStepBoundary.set(true);
            handle.abortController.abort("Runtime closed");
        }
        leaseManager.releaseAllForOwner(instanceId);
    }

    final class ActiveRunHandle {
        private final AbortSignal.Controller abortController;
        private final AtomicBoolean stopAtNextStepBoundary = new AtomicBoolean(false);
        private final CountDownLatch finishedLatch = new CountDownLatch(1);

        private ActiveRunHandle(AbortSignal.Controller abortController) {
            this.abortController = abortController;
        }

        boolean drainRequested() {
            return stopAtNextStepBoundary.get() || isShuttingDown();
        }
    }
}
