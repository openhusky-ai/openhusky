package io.github.huskyruntime.core.runtime;

import io.github.huskyruntime.session.SessionStore;

import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cross-handle per-{@code (SessionStore, sessionId)} execution mutex.
 *
 * <p>Guarantees that {@code prompt}, {@code compactNow}, and {@code rewindTo} cannot run
 * concurrently on the same session even when multiple {@link AgentSession} handles are opened
 * against the same {@link SessionStore} (e.g. stateless HTTP workers or parallel subagent resumes).</p>
 */
final class SessionExecutionCoordinator {

    private static final ReentrantLock REGISTRY_LOCK = new ReentrantLock();
    private static final WeakHashMap<SessionStore, ConcurrentHashMap<String, String>> ACTIVE_BY_STORE =
            new WeakHashMap<>();

    private SessionExecutionCoordinator() {}

    static Lease acquire(SessionStore store, String sessionId, String operation) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(operation, "operation");

        ConcurrentHashMap<String, String> activeSessions = mapFor(store);
        String existing = activeSessions.putIfAbsent(sessionId, operation);
        if (existing != null) {
            throw new IllegalStateException(
                    "Session '" + sessionId + "' already has an active '" + existing
                            + "' operation; cannot start '" + operation + "' concurrently");
        }
        return new Lease(activeSessions, sessionId, operation);
    }

    static boolean isActive(SessionStore store, String sessionId) {
        if (store == null || sessionId == null) {
            return false;
        }
        REGISTRY_LOCK.lock();
        try {
            ConcurrentHashMap<String, String> activeSessions = ACTIVE_BY_STORE.get(store);
            return activeSessions != null && activeSessions.containsKey(sessionId);
        } finally {
            REGISTRY_LOCK.unlock();
        }
    }

    private static ConcurrentHashMap<String, String> mapFor(SessionStore store) {
        REGISTRY_LOCK.lock();
        try {
            return ACTIVE_BY_STORE.computeIfAbsent(store, ignored -> new ConcurrentHashMap<>());
        } finally {
            REGISTRY_LOCK.unlock();
        }
    }

    static final class Lease implements AutoCloseable {
        private final ConcurrentHashMap<String, String> activeSessions;
        private final String sessionId;
        private final String operation;
        private volatile boolean released;

        private Lease(ConcurrentHashMap<String, String> activeSessions, String sessionId, String operation) {
            this.activeSessions = activeSessions;
            this.sessionId = sessionId;
            this.operation = operation;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                activeSessions.remove(sessionId, operation);
            }
        }
    }
}
