package dev.openhusky.core.memory;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Bounded, virtual-thread-safe in-memory {@link MemoryStore} backed by {@link MemoryQueryScorer}.
 */
public final class InMemoryMemoryStore implements MemoryStore {

    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    private static final Comparator<MemoryRecord> RECENT_ORDER =
            Comparator.comparing(MemoryRecord::updatedAt).reversed()
                    .thenComparing(MemoryRecord::id);

    private final int maxEntries;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, MemoryRecord> byId = new HashMap<>();
    private final Map<ScopeKey, String> idByScopeKey = new HashMap<>();

    private InMemoryMemoryStore(Builder builder) {
        this.maxEntries = builder.maxEntries;
        this.clock = builder.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static InMemoryMemoryStore create() {
        return builder().build();
    }

    @Override
    public MemoryRecord upsert(MemoryScope scope, MemoryPutRequest request) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(request, "request");

        lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(now);

            ScopeKey scopeKey = new ScopeKey(scope, request.key());
            String existingId = idByScopeKey.get(scopeKey);
            if (existingId != null) {
                MemoryRecord existing = byId.get(existingId);
                if (existing != null) {
                    MemoryRecord updated = new MemoryRecord(
                            existing.id(),
                            scope,
                            request.key(),
                            request.content(),
                            request.tags(),
                            request.metadata(),
                            existing.createdAt(),
                            now,
                            request.expiresAt()
                    );
                    byId.put(existing.id(), updated);
                    return updated;
                }
                idByScopeKey.remove(scopeKey);
            }

            if (byId.size() >= maxEntries) {
                evictOldestLocked();
            }

            String id = MemoryStore.generateMemoryId();
            MemoryRecord created = new MemoryRecord(
                    id,
                    scope,
                    request.key(),
                    request.content(),
                    request.tags(),
                    request.metadata(),
                    now,
                    now,
                    request.expiresAt()
            );
            byId.put(id, created);
            idByScopeKey.put(scopeKey, id);
            return created;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<MemoryRecord> get(MemoryScope scope, String id) {
        Objects.requireNonNull(scope, "scope");
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Instant now = clock.instant();
            MemoryRecord record = byId.get(id);
            if (record == null) {
                return Optional.empty();
            }
            if (record.isExpired(now)) {
                removeRecordLocked(record);
                return Optional.empty();
            }
            if (!record.scope().equals(scope)) {
                return Optional.empty();
            }
            return Optional.of(record);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<MemoryRecord> getByKey(MemoryScope scope, String key) {
        Objects.requireNonNull(scope, "scope");
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Instant now = clock.instant();
            String id = idByScopeKey.get(new ScopeKey(scope, key.trim()));
            if (id == null) {
                return Optional.empty();
            }
            MemoryRecord record = byId.get(id);
            if (record == null) {
                idByScopeKey.remove(new ScopeKey(scope, key.trim()));
                return Optional.empty();
            }
            if (record.isExpired(now)) {
                removeRecordLocked(record);
                return Optional.empty();
            }
            return Optional.of(record);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<MemoryRecord> search(MemoryScope scope, MemoryQuery query) {
        Objects.requireNonNull(scope, "scope");
        MemoryQuery effectiveQuery = query != null ? query : MemoryQuery.of(null);
        Instant effectiveNow = effectiveQuery.now() != null ? effectiveQuery.now() : clock.instant();

        List<MemoryRecord> candidates;
        lock.lock();
        try {
            purgeExpiredLocked(effectiveNow);
            candidates = new ArrayList<>();
            for (MemoryRecord record : byId.values()) {
                if (record.scope().equals(scope)) {
                    candidates.add(record);
                }
            }
        } finally {
            lock.unlock();
        }
        return MemoryQueryScorer.rank(candidates, effectiveQuery, effectiveNow);
    }

    @Override
    public List<MemoryRecord> list(MemoryScope scope, int limit) {
        Objects.requireNonNull(scope, "scope");
        int effectiveLimit = limit <= 0 ? MemoryQuery.DEFAULT_LIMIT : Math.min(limit, MemoryQuery.MAX_LIMIT);
        lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(now);
            List<MemoryRecord> matched = new ArrayList<>();
            for (MemoryRecord record : byId.values()) {
                if (record.scope().equals(scope)) {
                    matched.add(record);
                }
            }
            matched.sort(RECENT_ORDER);
            if (matched.size() > effectiveLimit) {
                return List.copyOf(matched.subList(0, effectiveLimit));
            }
            return List.copyOf(matched);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean delete(MemoryScope scope, String idOrKey) {
        Objects.requireNonNull(scope, "scope");
        if (idOrKey == null || idOrKey.isBlank()) {
            return false;
        }
        String trimmed = idOrKey.trim();
        lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(now);
            MemoryRecord byIdRecord = byId.get(trimmed);
            if (byIdRecord != null && byIdRecord.scope().equals(scope)) {
                removeRecordLocked(byIdRecord);
                return true;
            }
            String id = idByScopeKey.get(new ScopeKey(scope, trimmed));
            if (id != null) {
                MemoryRecord byKeyRecord = byId.get(id);
                if (byKeyRecord != null) {
                    removeRecordLocked(byKeyRecord);
                    return true;
                }
                idByScopeKey.remove(new ScopeKey(scope, trimmed));
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteByScope(MemoryScope scope) {
        Objects.requireNonNull(scope, "scope");
        lock.lock();
        try {
            int deleted = 0;
            Iterator<Map.Entry<String, MemoryRecord>> it = byId.entrySet().iterator();
            while (it.hasNext()) {
                MemoryRecord record = it.next().getValue();
                if (record.scope().equals(scope)) {
                    it.remove();
                    idByScopeKey.remove(new ScopeKey(record.scope(), record.key()));
                    deleted++;
                }
            }
            return deleted;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteByPrincipal(String tenantId, String principalId) {
        if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()) {
            return 0;
        }
        String t = tenantId.trim();
        String p = principalId.trim();
        lock.lock();
        try {
            int deleted = 0;
            Iterator<Map.Entry<String, MemoryRecord>> it = byId.entrySet().iterator();
            while (it.hasNext()) {
                MemoryRecord record = it.next().getValue();
                if (record.scope().tenantId().equals(t) && record.scope().principalId().equals(p)) {
                    it.remove();
                    idByScopeKey.remove(new ScopeKey(record.scope(), record.key()));
                    deleted++;
                }
            }
            return deleted;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteExpired(Instant now) {
        Instant effectiveNow = now != null ? now : clock.instant();
        lock.lock();
        try {
            return purgeExpiredLocked(effectiveNow);
        } finally {
            lock.unlock();
        }
    }

    private int purgeExpiredLocked(Instant now) {
        int removed = 0;
        Iterator<Map.Entry<String, MemoryRecord>> it = byId.entrySet().iterator();
        while (it.hasNext()) {
            MemoryRecord record = it.next().getValue();
            if (record.isExpired(now)) {
                it.remove();
                idByScopeKey.remove(new ScopeKey(record.scope(), record.key()));
                removed++;
            }
        }
        return removed;
    }

    private void evictOldestLocked() {
        MemoryRecord oldest = null;
        for (MemoryRecord candidate : byId.values()) {
            if (oldest == null
                    || candidate.updatedAt().isBefore(oldest.updatedAt())
                    || (candidate.updatedAt().equals(oldest.updatedAt()) && candidate.id().compareTo(oldest.id()) < 0)) {
                oldest = candidate;
            }
        }
        if (oldest != null) {
            removeRecordLocked(oldest);
        }
    }

    private void removeRecordLocked(MemoryRecord record) {
        byId.remove(record.id());
        idByScopeKey.remove(new ScopeKey(record.scope(), record.key()));
    }

    private record ScopeKey(MemoryScope scope, String key) {}

    public static final class Builder {
        private int maxEntries = DEFAULT_MAX_ENTRIES;
        private Clock clock = Clock.systemUTC();

        private Builder() {}

        public Builder maxEntries(int maxEntries) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries must be > 0: " + maxEntries);
            }
            this.maxEntries = maxEntries;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public InMemoryMemoryStore build() {
            return new InMemoryMemoryStore(this);
        }
    }
}
