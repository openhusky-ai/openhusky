package dev.openhusky.core.cluster;

import dev.openhusky.session.SessionStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
            if (current != null) {
                current.revoke();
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
                    current.revoke();
                    activeLeases.remove(sid);
                    advanceEpochLocked(sid);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Registers a nonblocking in-memory fence for forced release or expiry takeover of this lease.
     * Normal durable state transitions retain the writer until the attempt observer closes its spans.
     */
    public void onForcedRelease(String sessionId, long token, Runnable fence) {
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            InMemoryLease current = activeLeases.get(sessionId);
            if (current == null || current.fencingToken != token) {
                fence.run();
                return;
            }
            if (current.fences == null) {
                current.fences = new ArrayList<>();
            }
            current.fences.add(fence);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the current monotonic fencing token for {@code sessionId}, or {@code 0} if never leased.
     */
    public long currentFencingToken(String sessionId) {
        if (sessionId == null) {
            return 0L;
        }
        return fencingTokens.getOrDefault(sessionId, 0L);
    }

    /**
     * Renews an active lease identified by {@code (sessionId, ownerId, fencingToken)}.
     */
    public boolean renewForOwner(String sessionId, String ownerId, long fencingToken, Duration ttl) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }
        Instant now = clock.instant();
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            InMemoryLease current = activeLeases.get(sessionId);
            if (current != null
                    && !current.released
                    && ownerId.equals(current.ownerId)
                    && current.fencingToken == fencingToken
                    && current.expiresAt.isAfter(now)) {
                current.expiresAt = now.plus(ttl);
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically releases any matching lease and advances the fencing epoch by {@code +1} (RFC-028 §4.1).
     * When {@code requireExpired} is {@code true}, returns {@code -1L} if an active lease has not yet expired
     * (evaluated against {@code nowOverride != null ? nowOverride : clock.instant()}).
     */
    public long advanceFencingEpoch(
            String sessionId,
            String expectedOwnerId,
            long expectedFencingToken,
            boolean requireExpired,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Instant now = nowOverride != null ? nowOverride : clock.instant();
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            InMemoryLease current = activeLeases.get(sessionId);
            long currentToken = fencingTokens.getOrDefault(sessionId, 0L);
            if (expectedFencingToken > 0L && currentToken != expectedFencingToken) {
                return -1L;
            }
            if (expectedOwnerId != null && (current == null || !expectedOwnerId.equals(current.ownerId))) {
                return -1L;
            }
            if (requireExpired && current != null && !current.released && current.expiresAt.isAfter(now)) {
                return -1L;
            }
            if (current != null) {
                if (requireExpired) {
                    current.revoke();
                } else {
                    current.released = true;
                }
                activeLeases.remove(sessionId);
            }
            return advanceEpochLocked(sessionId);
        } finally {
            lock.unlock();
        }
    }

    private long advanceEpochLocked(String sessionId) {
        long prev = fencingTokens.getOrDefault(sessionId, 0L);
        long next = sessionStore != null
                ? sessionStore.advanceFencingEpoch(sessionId, prev)
                : (prev + 1L);
        fencingTokens.put(sessionId, next);
        return next;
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
            if (current == lease && !lease.released) {
                lease.revoke();
                activeLeases.remove(lease.sessionId);
                advanceEpochLocked(lease.sessionId);
            } else {
                lease.released = true;
            }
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
        private ArrayList<Runnable> fences;

        private void revoke() {
            released = true;
            if (fences != null) {
                fences.forEach(Runnable::run);
                fences = null;
            }
        }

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
