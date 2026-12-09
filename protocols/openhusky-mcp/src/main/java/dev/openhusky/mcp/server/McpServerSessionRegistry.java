package dev.openhusky.mcp.server;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Package-private {@link ReentrantLock}-guarded bounded LRU + idle-TTL session registry for
 * opt-in stateful {@link McpServer} mode, binding each session to {@code tenantScopeKey} to
 * prevent cross-tenant {@code Mcp-Session-Id} hijacking.
 */
final class McpServerSessionRegistry {

    enum LookupStatus {
        FOUND,
        NOT_FOUND,
        FORBIDDEN
    }

    enum TerminateStatus {
        TERMINATED,
        NOT_FOUND,
        FORBIDDEN
    }

    record SessionRecord(
            String sessionId,
            String tenantScopeKey,
            String protocolVersion,
            long lastAccessNanos,
            boolean initialized
    ) {}

    record LookupResult(LookupStatus status, SessionRecord record) {}

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private final int maxSessions;
    private final long idleTtlNanos;
    private final SecureRandom random = new SecureRandom();
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, SessionRecord> sessions = new LinkedHashMap<>(16, 0.75f, true);

    McpServerSessionRegistry(int maxSessions, Duration idleTtl) {
        this.maxSessions = Math.max(1, maxSessions);
        Duration effectiveTtl = (idleTtl == null || idleTtl.isZero() || idleTtl.isNegative())
                ? Duration.ofMinutes(30)
                : idleTtl;
        this.idleTtlNanos = effectiveTtl.toNanos();
    }

    SessionRecord create(String tenantScopeKey, String protocolVersion) {
        String scope = tenantScopeKey == null ? "" : tenantScopeKey;
        long now = System.nanoTime();
        lock.lock();
        try {
            pruneExpiredLocked(now);
            while (sessions.size() >= maxSessions) {
                Iterator<String> eldestIt = sessions.keySet().iterator();
                if (!eldestIt.hasNext()) {
                    break;
                }
                eldestIt.next();
                eldestIt.remove();
            }
            String id = generateSessionId();
            SessionRecord record = new SessionRecord(id, scope, protocolVersion, now, false);
            sessions.put(id, record);
            return record;
        } finally {
            lock.unlock();
        }
    }

    LookupResult lookupAndTouch(String sessionId, String callerTenantScopeKey) {
        if (sessionId == null || sessionId.isBlank()) {
            return new LookupResult(LookupStatus.NOT_FOUND, null);
        }
        String scope = callerTenantScopeKey == null ? "" : callerTenantScopeKey;
        long now = System.nanoTime();
        lock.lock();
        try {
            SessionRecord existing = sessions.get(sessionId);
            if (existing == null) {
                return new LookupResult(LookupStatus.NOT_FOUND, null);
            }
            if (isExpired(existing, now)) {
                sessions.remove(sessionId);
                return new LookupResult(LookupStatus.NOT_FOUND, null);
            }
            if (!Objects.equals(existing.tenantScopeKey(), scope)) {
                return new LookupResult(LookupStatus.FORBIDDEN, null);
            }
            SessionRecord touched = new SessionRecord(
                    existing.sessionId(),
                    existing.tenantScopeKey(),
                    existing.protocolVersion(),
                    now,
                    existing.initialized()
            );
            sessions.put(sessionId, touched);
            return new LookupResult(LookupStatus.FOUND, touched);
        } finally {
            lock.unlock();
        }
    }

    void markInitialized(String sessionId, String callerTenantScopeKey) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String scope = callerTenantScopeKey == null ? "" : callerTenantScopeKey;
        long now = System.nanoTime();
        lock.lock();
        try {
            SessionRecord existing = sessions.get(sessionId);
            if (existing == null || isExpired(existing, now)) {
                if (existing != null) {
                    sessions.remove(sessionId);
                }
                return;
            }
            if (!Objects.equals(existing.tenantScopeKey(), scope)) {
                return;
            }
            sessions.put(sessionId, new SessionRecord(
                    existing.sessionId(),
                    existing.tenantScopeKey(),
                    existing.protocolVersion(),
                    now,
                    true
            ));
        } finally {
            lock.unlock();
        }
    }

    TerminateStatus terminate(String sessionId, String callerTenantScopeKey) {
        if (sessionId == null || sessionId.isBlank()) {
            return TerminateStatus.NOT_FOUND;
        }
        String scope = callerTenantScopeKey == null ? "" : callerTenantScopeKey;
        long now = System.nanoTime();
        lock.lock();
        try {
            SessionRecord existing = sessions.get(sessionId);
            if (existing == null) {
                return TerminateStatus.NOT_FOUND;
            }
            if (isExpired(existing, now)) {
                sessions.remove(sessionId);
                return TerminateStatus.NOT_FOUND;
            }
            if (!Objects.equals(existing.tenantScopeKey(), scope)) {
                return TerminateStatus.FORBIDDEN;
            }
            sessions.remove(sessionId);
            return TerminateStatus.TERMINATED;
        } finally {
            lock.unlock();
        }
    }

    int size() {
        long now = System.nanoTime();
        lock.lock();
        try {
            pruneExpiredLocked(now);
            return sessions.size();
        } finally {
            lock.unlock();
        }
    }

    private void pruneExpiredLocked(long nowNanos) {
        Iterator<Map.Entry<String, SessionRecord>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            if (isExpired(it.next().getValue(), nowNanos)) {
                it.remove();
            }
        }
    }

    private boolean isExpired(SessionRecord record, long nowNanos) {
        return nowNanos - record.lastAccessNanos() >= idleTtlNanos;
    }

    private String generateSessionId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        char[] hex = new char[32];
        for (int i = 0; i < 16; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = HEX_DIGITS[v >>> 4];
            hex[i * 2 + 1] = HEX_DIGITS[v & 0x0F];
        }
        return new String(hex);
    }
}
