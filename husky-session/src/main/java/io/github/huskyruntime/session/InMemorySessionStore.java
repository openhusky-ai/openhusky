package io.github.huskyruntime.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory tree {@link SessionStore}.
 */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, SessionTree> sessions = new ConcurrentHashMap<>();

    @Override
    public SessionEntry append(String sessionId, SessionEntry entry) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entry, "entry");
        SessionTree tree = sessions.computeIfAbsent(sessionId, ignored -> new SessionTree());
        synchronized (tree) {
            tree.entries.put(entry.id(), entry);
            tree.leafId = entry.id();
        }
        return entry;
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        SessionTree tree = sessions.get(sessionId);
        if (tree == null) {
            return Optional.empty();
        }
        synchronized (tree) {
            return Optional.ofNullable(tree.leafId);
        }
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        SessionTree tree = sessions.get(sessionId);
        if (tree == null) {
            return List.of();
        }
        synchronized (tree) {
            String cursor = leafEntryId != null ? leafEntryId : tree.leafId;
            if (cursor == null) {
                return List.of();
            }
            List<SessionEntry> reversed = new ArrayList<>();
            while (cursor != null) {
                SessionEntry current = tree.entries.get(cursor);
                if (current == null) {
                    break;
                }
                reversed.add(current);
                cursor = current.parentId();
            }
            Collections.reverse(reversed);
            return List.copyOf(reversed);
        }
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
        String newSessionId = targetSessionId != null && !targetSessionId.isBlank()
                ? targetSessionId
                : UUID.randomUUID().toString();
        List<SessionEntry> branch = getBranch(sourceSessionId, fromEntryId);
        SessionTree target = sessions.computeIfAbsent(newSessionId, ignored -> new SessionTree());
        synchronized (target) {
            for (SessionEntry entry : branch) {
                target.entries.put(entry.id(), entry);
                target.leafId = entry.id();
            }
        }
        return newSessionId;
    }

    private static final class SessionTree {
        final Map<String, SessionEntry> entries = new LinkedHashMap<>();
        String leafId;
    }
}
