package dev.openhusky.core.runtime;

import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.session.SessionStore;

import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-{@link SessionStore} default single-JVM cluster registry supplying shared
 * {@link InMemorySessionLeaseManager} and {@link InMemoryRunControlPlane} instances
 * when callers do not explicitly configure distributed SPIs on {@link AgentRuntime.Builder}.
 */
final class SessionExecutionCoordinator {

    private static final ReentrantLock REGISTRY_LOCK = new ReentrantLock();
    private static final WeakHashMap<SessionStore, DefaultCluster> DEFAULT_CLUSTER_BY_STORE =
            new WeakHashMap<>();

    private SessionExecutionCoordinator() {}

    static SessionLeaseManager defaultLeaseManager(SessionStore store) {
        return clusterFor(store).leaseManager;
    }

    static RunControlPlane defaultControlPlane(SessionStore store) {
        return clusterFor(store).controlPlane;
    }

    private static DefaultCluster clusterFor(SessionStore store) {
        Objects.requireNonNull(store, "store");
        REGISTRY_LOCK.lock();
        try {
            return DEFAULT_CLUSTER_BY_STORE.computeIfAbsent(store, ignored -> new DefaultCluster());
        } finally {
            REGISTRY_LOCK.unlock();
        }
    }

    private static final class DefaultCluster {
        final InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager();
        final InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
    }
}
