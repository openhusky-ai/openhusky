package dev.openhusky.core.cluster;

import java.time.Duration;
import java.util.Optional;

/**
 * Cluster-wide single-writer lease SPI for OpenHusky sessions.
 *
 * <p>Implementations range from single-JVM {@link InMemorySessionLeaseManager} to
 * JDBC/Redis distributed lease managers in outer-ring modules.</p>
 */
public interface SessionLeaseManager {

    /**
     * Attempts to acquire an exclusive, time-bounded lease for {@code sessionId}.
     * Returns {@link Optional#empty()} if another owner holds an unexpired lease.
     */
    Optional<SessionLease> tryAcquire(String sessionId, String ownerId, String operation, Duration ttl);

    /**
     * Inspects whether an unexpired lease currently exists (informational; never a lock).
     */
    boolean isLeased(String sessionId);

    /**
     * Releases all leases owned by {@code ownerId} during graceful shutdown.
     */
    default void releaseAllForOwner(String ownerId) {}
}
