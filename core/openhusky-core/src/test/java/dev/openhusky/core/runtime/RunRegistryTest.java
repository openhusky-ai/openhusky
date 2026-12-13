package dev.openhusky.core.runtime;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RunRegistryTest {

    @Test
    void leaseReleaseFailureStillClosesOnlyOwnedExecutors() {
        var failure = new IllegalStateException("release failed");
        var leases = new SessionLeaseManager() {
            @Override public Optional<SessionLease> tryAcquire(String id, String owner, String op, Duration ttl) {
                return fail("Unexpected lease acquisition");
            }
            @Override public boolean isLeased(String id) { return false; }
            @Override public void releaseAllForOwner(String owner) { throw failure; }
        };
        var borrowed = HuskyExecutors.newVirtualOrCachedExecutor();
        var owned = AgentRuntime.builder().leaseManager(leases).build();
        var external = AgentRuntime.builder().leaseManager(leases).toolExecutor(borrowed).build();
        try {
            assertSame(failure, assertThrows(IllegalStateException.class, owned::close));
            assertSame(failure, assertThrows(IllegalStateException.class, external::close));
            assertTrue(owned.toolExecutor().isShutdown());
            assertFalse(borrowed.isShutdown());
        } finally {
            HuskyExecutors.close(borrowed);
            HuskyExecutors.close(owned.toolExecutor());
        }
    }

    @Test
    void admissionClosesBeforeAbortAndOnlyOwnedLeasesAreReleased() throws Exception {
        var leases = new InMemorySessionLeaseManager();
        var registry = new RunRegistry("local", leases);
        var executor = HuskyExecutors.newVirtualOrCachedExecutor();
        var abortStarted = new CountDownLatch(1);
        try (var local = leases.tryAcquire("s", "local", "prompt", Duration.ofMinutes(1)).orElseThrow();
             var remote = leases.tryAcquire("other", "remote", "prompt", Duration.ofMinutes(1)).orElseThrow();
             var controller = AbortSignal.create();
             var listener = controller.signal().onAbort(abortStarted::countDown)) {
            var run = registry.register(controller);
            assertFalse(run.drainRequested());
            var shutdown = executor.submit(() -> registry.shutdownGracefully(Duration.ZERO));
            assertTrue(abortStarted.await(5, TimeUnit.SECONDS));
            assertTrue(registry.isShuttingDown());
            assertTrue(run.drainRequested());
            assertThrows(RuntimeShuttingDownException.class, () -> registry.register(controller));
            registry.unregister(run);
            assertFalse(shutdown.get(5, TimeUnit.SECONDS));
            assertFalse(local.isValid());
            assertTrue(remote.isValid());
        } finally {
            HuskyExecutors.close(executor);
        }
    }

    @Test
    void closeAbortsOnlyActiveRunsAndLeavesBorrowedExecutorOpen() {
        var borrowed = HuskyExecutors.newVirtualOrCachedExecutor();
        var runtime = AgentRuntime.builder().toolExecutor(borrowed).build();
        try (var finished = AbortSignal.create(); var active = AbortSignal.create()) {
            var registry = runtime.runRegistry();
            registry.unregister(registry.register(finished));
            var run = registry.register(active);
            runtime.close();
            assertTrue(runtime.isShuttingDown());
            assertTrue(run.drainRequested());
            assertEquals("Runtime closed", active.signal().reason());
            assertFalse(finished.signal().isAborted());
            assertFalse(borrowed.isShutdown());
            registry.unregister(run);
        } finally {
            HuskyExecutors.close(borrowed);
        }
    }
}
