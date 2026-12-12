package dev.openhusky.core.runtime;

import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.session.SessionStore;

import java.lang.ref.WeakReference;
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
        Objects.requireNonNull(store, "store");
        REGISTRY_LOCK.lock();
        try {
            DefaultCluster cluster = DEFAULT_CLUSTER_BY_STORE.computeIfAbsent(store, ignored -> new DefaultCluster());
            InMemorySessionLeaseManager existing = cluster.leaseManagerRef.get();
            if (existing != null) {
                return existing;
            }
            InMemorySessionLeaseManager created = new InMemorySessionLeaseManager(store);
            cluster.leaseManagerRef = new WeakReference<>(created);
            return created;
        } finally {
            REGISTRY_LOCK.unlock();
        }
    }

    static RunControlPlane defaultControlPlane(SessionStore store) {
        Objects.requireNonNull(store, "store");
        REGISTRY_LOCK.lock();
        try {
            return DEFAULT_CLUSTER_BY_STORE.computeIfAbsent(store, ignored -> new DefaultCluster()).controlPlane;
        } finally {
            REGISTRY_LOCK.unlock();
        }
    }

    private static final class DefaultCluster {
        // WeakReference prevents DefaultCluster -> InMemorySessionLeaseManager -> SessionStore
        // from pinning WeakHashMap keys forever once all AgentRuntime/SessionLease handles are GC'd.
        WeakReference<InMemorySessionLeaseManager> leaseManagerRef = new WeakReference<>(null);
        final InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
    }
}
