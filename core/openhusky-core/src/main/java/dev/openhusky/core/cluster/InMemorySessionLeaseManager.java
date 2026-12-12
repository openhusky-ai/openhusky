package dev.openhusky.core.cluster;

import dev.openhusky.session.SessionStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Virtual-thread-safe, zero-dependency in-memory {@link SessionLeaseManager} with
 * monotonic per-session fencing tokens (optionally synchronized with {@link SessionStore})
 * and TTL expiration support.
 */
public final class InMemorySessionLeaseManager implements SessionLeaseManager {

    private final Clock clock;
    private final SessionStore sessionStore;
    private final ConcurrentHashMap<String, ReentrantLock> sessionLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> fencingTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, InMemoryLease> activeLeases = new ConcurrentHashMap<>();

    public InMemorySessionLeaseManager() {
        this(Clock.systemUTC(), null);
    }

    public InMemorySessionLeaseManager(Clock clock) {
        this(clock, null);
    }

    public InMemorySessionLeaseManager(SessionStore sessionStore) {
        this(Clock.systemUTC(), sessionStore);
    }

    public InMemorySessionLeaseManager(Clock clock, SessionStore sessionStore) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sessionStore = sessionStore;
    }

    private ReentrantLock lockFor(String sessionId) {
        return sessionLocks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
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
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            InMemoryLease current = activeLeases.get(sessionId);
            if (current != null && !current.released && current.expiresAt.isAfter(now)) {
                return Optional.empty();
            }
            long prev = fencingTokens.getOrDefault(sessionId, 0L);
            long token = sessionStore != null
                    ? sessionStore.advanceFencingEpoch(sessionId, prev)
                    : (prev + 1L);
            fencingTokens.put(sessionId, token);
            InMemoryLease next = new InMemoryLease(this, sessionId, ownerId, operation, token, now.plus(ttl));
            activeLeases.put(sessionId, next);
            return Optional.of(next);
        } finally {
            lock.unlock();
        }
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
            ReentrantLock lock = lockFor(sid);
            lock.lock();
            try {
                InMemoryLease current = activeLeases.get(sid);
                if (current != null && ownerId.equals(current.ownerId)) {
                    current.released = true;
                    activeLeases.remove(sid);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private boolean renewLease(InMemoryLease lease, Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }
        Instant now = clock.instant();
        ReentrantLock lock = lockFor(lease.sessionId);
        lock.lock();
        try {
            InMemoryLease current = activeLeases.get(lease.sessionId);
            if (current == lease && !lease.released && lease.expiresAt.isAfter(now)) {
                lease.expiresAt = now.plus(ttl);
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private boolean isLeaseValid(InMemoryLease lease) {
        InMemoryLease current = activeLeases.get(lease.sessionId);
        return current == lease && !lease.released && lease.expiresAt.isAfter(clock.instant());
    }

    private void releaseLease(InMemoryLease lease) {
        ReentrantLock lock = lockFor(lease.sessionId);
        lock.lock();
        try {
            InMemoryLease current = activeLeases.get(lease.sessionId);
            if (current == lease) {
                lease.released = true;
                activeLeases.remove(lease.sessionId);
            }
            lease.released = true;
        } finally {
            lock.unlock();
        }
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
