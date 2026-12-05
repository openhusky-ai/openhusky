package dev.openhusky.core.cluster;

import java.time.Duration;
import java.time.Instant;

/**
 * Exclusive, time-bounded execution lease for a single {@code sessionId}, carrying a
 * strictly monotonic {@link #fencingToken()} for split-brain-safe fenced writes.
 */
public interface SessionLease extends AutoCloseable {

    String sessionId();

    String ownerId();

    String operation();

    /**
     * Strictly monotonic fencing token per {@code sessionId} ({@code >= 1}).
     */
    long fencingToken();

    Instant expiresAt();

    /**
     * Renews this lease for {@code ttl} from now. Returns {@code false} if the lease
     * has already expired, been released, or been taken over by another owner.
     */
    boolean renew(Duration ttl);

    boolean isValid();

    @Override
    void close();
}
