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
    public SessionProjection {
        messages = messages == null ? List.of() : List.copyOf(messages);
        if (state == null || state.isEmpty()) {
            state = Map.of();
        } else {
            Map<String, Map<String, Object>> copy = new LinkedHashMap<>(state.size());
            for (Map.Entry<String, Map<String, Object>> entry : state.entrySet()) {
                Map<String, Object> ns = entry.getValue();
                copy.put(entry.getKey(), ns == null || ns.isEmpty()
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(ns)));
            }
            state = Collections.unmodifiableMap(copy);
        }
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
     * Backward-compatible 4-argument constructor without approval grants or pending approval checkpoint.
     */
    public SessionProjection(
            List<Message> messages,
            Map<String, Map<String, Object>> state,
            String title,
            SessionEntry.ModelChangeEntry activeModel
    ) {
        this(messages, state, title, activeModel, Map.of(), null);
    }

    /**
     * Returns the currently active suspended approval checkpoint on the branch, if any.
     */
    public Optional<SessionEntry.PendingApprovalEntry> activePendingApproval() {
        return Optional.ofNullable(pendingApproval);
    }
}
