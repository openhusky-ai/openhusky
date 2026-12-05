package dev.openhusky.core.cluster;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Virtual-thread-safe, zero-dependency in-memory {@link SessionLeaseManager} with
 * monotonic per-session fencing tokens and TTL expiration support.
 */
public final class InMemorySessionLeaseManager implements SessionLeaseManager {

    private final Clock clock;
    private final ConcurrentHashMap<String, AtomicLong> fencingTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, InMemoryLease> activeLeases = new ConcurrentHashMap<>();

    public InMemorySessionLeaseManager() {
        this(Clock.systemUTC());
    }

    public InMemorySessionLeaseManager(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public Optional<SessionLease> tryAcquire(String sessionId, String ownerId, String operation, Duration ttl) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }

        Instant now = clock.instant();
        AtomicReference<InMemoryLease> acquired = new AtomicReference<>();
        activeLeases.compute(sessionId, (sid, current) -> {
            if (current != null && !current.released && current.expiresAt.isAfter(now)) {
                return current;
            }
            long token = fencingTokens.computeIfAbsent(sid, ignored -> new AtomicLong(0L)).incrementAndGet();
            InMemoryLease next = new InMemoryLease(this, sid, ownerId, operation, token, now.plus(ttl));
            acquired.set(next);
            return next;
        });
        return Optional.ofNullable(acquired.get());
    }

    @Override
    public boolean isLeased(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        InMemoryLease current = activeLeases.get(sessionId);
        return current != null && !current.released && current.expiresAt.isAfter(clock.instant());
    }

    @Override
    public void releaseAllForOwner(String ownerId) {
        if (ownerId == null) {
            return;
        }
        for (String sid : activeLeases.keySet()) {
            activeLeases.computeIfPresent(sid, (key, current) -> {
                if (ownerId.equals(current.ownerId)) {
                    current.released = true;
                    return null;
                }
                return current;
            });
        }
    }

    private boolean renewLease(InMemoryLease lease, Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }
        Instant now = clock.instant();
        boolean[] renewed = {false};
        activeLeases.compute(lease.sessionId, (sid, current) -> {
            if (current == lease && !lease.released && lease.expiresAt.isAfter(now)) {
                lease.expiresAt = now.plus(ttl);
                renewed[0] = true;
            }
            return current;
        });
        return renewed[0];
    }

    private boolean isLeaseValid(InMemoryLease lease) {
        InMemoryLease current = activeLeases.get(lease.sessionId);
        return current == lease && !lease.released && lease.expiresAt.isAfter(clock.instant());
    }

    private void releaseLease(InMemoryLease lease) {
        activeLeases.computeIfPresent(lease.sessionId, (sid, current) -> {
            if (current == lease) {
                lease.released = true;
                return null;
            }
            return current;
        });
        lease.released = true;
    }

    private static final class InMemoryLease implements SessionLease {
        private final InMemorySessionLeaseManager manager;
        private final String sessionId;
        private final String ownerId;
        private final String operation;
        private final long fencingToken;
        private volatile Instant expiresAt;
        private volatile boolean released;

        private InMemoryLease(InMemorySessionLeaseManager manager,
                              String sessionId,
                              String ownerId,
                              String operation,
                              long fencingToken,
                              Instant expiresAt) {
            this.manager = manager;
            this.sessionId = sessionId;
            this.ownerId = ownerId;
            this.operation = operation;
            this.fencingToken = fencingToken;
            this.expiresAt = expiresAt;
        }

        @Override
        public String sessionId() {
            return sessionId;
        }

        @Override
        public String ownerId() {
            return ownerId;
        }

        @Override
        public String operation() {
            return operation;
        }

        @Override
        public long fencingToken() {
            return fencingToken;
        }

        @Override
        public Instant expiresAt() {
            return expiresAt;
        }

        @Override
        public boolean renew(Duration ttl) {
            return manager.renewLease(this, ttl);
        }

        @Override
        public boolean isValid() {
            return manager.isLeaseValid(this);
        }

        @Override
        public void close() {
            manager.releaseLease(this);
        }
    }
}
