package dev.openhusky.session;

import dev.openhusky.ai.model.Message;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Single-pass projection of an ordered session branch produced by {@link SessionProjector#project(List)}.
 */
public record SessionProjection(
        List<Message> messages,
        Map<String, Map<String, Object>> state,
        String title,
        SessionEntry.ModelChangeEntry activeModel,
        Map<String, Set<String>> approvedToolsByPolicy,
        SessionEntry.PendingApprovalEntry pendingApproval
) {
    public static final SessionProjection EMPTY =
            new SessionProjection(List.of(), Map.of(), null, null, Map.of(), null);

    public SessionProjection {
        messages = messages == null ? List.of() : List.copyOf(messages);
        state = StateSnapshotFreezer.freezeState(state);
        if (approvedToolsByPolicy == null || approvedToolsByPolicy.isEmpty()) {
            approvedToolsByPolicy = Map.of();
        } else {
            Map<String, Set<String>> copy = new LinkedHashMap<>(approvedToolsByPolicy.size());
            for (Map.Entry<String, Set<String>> entry : approvedToolsByPolicy.entrySet()) {
                Set<String> tools = entry.getValue();
                if (entry.getKey() != null && tools != null && !tools.isEmpty()) {
                    copy.put(entry.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(tools)));
                }
            }
            approvedToolsByPolicy = copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
        }
    }

    /**
     * Returns the currently active suspended approval checkpoint on the branch, if any.
     */
    public Optional<SessionEntry.PendingApprovalEntry> activePendingApproval() {
        return Optional.ofNullable(pendingApproval);
    }
}
