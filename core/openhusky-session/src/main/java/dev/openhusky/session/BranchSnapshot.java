package dev.openhusky.session;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable snapshot of all folded non-message state along a session branch:
 * shared namespaced state, display title, active model binding, session-scoped approval grants,
 * and active suspended approval checkpoint.
 *
 * <p>Persisted inside {@link SessionEntry.CompactionEntry#baseSnapshot()} so active-window
 * projection is O(window) rather than O(full history), and maintained incrementally on the
 * session head row for O(1) {@link SessionStore#loadHead(String)} lookups.</p>
 */
public record BranchSnapshot(
        Map<String, Map<String, Object>> state,
        String title,
        SessionEntry.ModelChangeEntry activeModel,
        Map<String, Set<String>> approvedToolsByPolicy,
        SessionEntry.PendingApprovalEntry pendingApproval,
        SessionEntry.ProfileChangeEntry activeProfile
) {

    public static final BranchSnapshot EMPTY = new BranchSnapshot(Map.of(), null, null, Map.of(), null, null);

    /**
     * Backward-compatible 5-arg constructor delegating {@code null} {@code activeProfile}.
     */
    public BranchSnapshot(
            Map<String, Map<String, Object>> state,
            String title,
            SessionEntry.ModelChangeEntry activeModel,
            Map<String, Set<String>> approvedToolsByPolicy,
            SessionEntry.PendingApprovalEntry pendingApproval
    ) {
        this(state, title, activeModel, approvedToolsByPolicy, pendingApproval, null);
    }

    public BranchSnapshot {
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

    public static BranchSnapshot fromProjection(SessionProjection projection) {
        if (projection == null) {
            return EMPTY;
        }
        return new BranchSnapshot(
                projection.state(),
                projection.title(),
                projection.activeModel(),
                projection.approvedToolsByPolicy(),
                projection.pendingApproval(),
                projection.activeProfile()
        );
    }

    public Optional<SessionEntry.PendingApprovalEntry> activePendingApproval() {
        return Optional.ofNullable(pendingApproval);
    }

    /**
     * Convenience accessor returning the active profile ID, or {@code null} if none/root.
     */
    public String activeProfileId() {
        return activeProfile != null ? activeProfile.profileId() : null;
    }

    /**
     * Pure deterministic single-entry transition.
     * Returns {@code this} without allocation for message, compaction, and custom entries.
     */
    public BranchSnapshot apply(SessionEntry entry) {
        if (entry == null
                || entry instanceof SessionEntry.MessageEntry
                || entry instanceof SessionEntry.CompactionEntry
                || entry instanceof SessionEntry.CustomEntry) {
            return this;
        }
        if (entry instanceof SessionEntry.StatePatchEntry sp) {
            Map<String, Object> existingNs = state.get(sp.namespace());
            Map<String, Object> nextNs = existingNs == null || existingNs.isEmpty()
                    ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(existingNs);
            for (Map.Entry<String, Object> kv : sp.patch().entrySet()) {
                if (kv.getValue() == null) {
                    nextNs.remove(kv.getKey());
                } else {
                    nextNs.put(kv.getKey(), StateSnapshotFreezer.deepFreeze(kv.getValue()));
                }
            }
            Map<String, Map<String, Object>> nextState = new LinkedHashMap<>(state);
            nextState.put(sp.namespace(), StateSnapshotFreezer.freezeNamespace(nextNs));
            return new BranchSnapshot(nextState, title, activeModel, approvedToolsByPolicy, pendingApproval, activeProfile);
        }
        if (entry instanceof SessionEntry.SessionInfoEntry si) {
            if (si.title() == null) {
                return this;
            }
            return new BranchSnapshot(state, si.title(), activeModel, approvedToolsByPolicy, pendingApproval, activeProfile);
        }
        if (entry instanceof SessionEntry.ModelChangeEntry mc) {
            return new BranchSnapshot(state, title, mc, approvedToolsByPolicy, pendingApproval, activeProfile);
        }
        if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
            return new BranchSnapshot(state, title, activeModel, approvedToolsByPolicy, pendingApproval, pc);
        }
        if (entry instanceof SessionEntry.ApprovalGrantEntry ag) {
            if (ag.cleared()) {
                if (ag.policyFingerprint().isEmpty()) {
                    if (approvedToolsByPolicy.isEmpty()) {
                        return this;
                    }
                    return new BranchSnapshot(state, title, activeModel, Map.of(), pendingApproval, activeProfile);
                }
                if (!approvedToolsByPolicy.containsKey(ag.policyFingerprint())) {
                    return this;
                }
                Map<String, Set<String>> nextGrants = new LinkedHashMap<>(approvedToolsByPolicy);
                nextGrants.remove(ag.policyFingerprint());
                return new BranchSnapshot(state, title, activeModel, nextGrants, pendingApproval, activeProfile);
            }
            if (ag.toolName() != null && !ag.toolName().isBlank()) {
                Map<String, Set<String>> nextGrants = new LinkedHashMap<>(approvedToolsByPolicy);
                Set<String> existing = nextGrants.get(ag.policyFingerprint());
                Set<String> updated = existing == null || existing.isEmpty()
                        ? new LinkedHashSet<>()
                        : new LinkedHashSet<>(existing);
                updated.add(ag.toolName());
                nextGrants.put(ag.policyFingerprint(), Collections.unmodifiableSet(updated));
                return new BranchSnapshot(state, title, activeModel, nextGrants, pendingApproval, activeProfile);
            }
            return this;
        }
        if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
            if (SessionEntry.PendingApprovalEntry.STATUS_PENDING.equals(pa.status())) {
                return new BranchSnapshot(state, title, activeModel, approvedToolsByPolicy, pa, activeProfile);
            }
            if (pendingApproval != null && pendingApproval.approvalId().equals(pa.approvalId())) {
                return new BranchSnapshot(state, title, activeModel, approvedToolsByPolicy, null, activeProfile);
            }
            return this;
        }
        throw new IllegalStateException("Unhandled SessionEntry: " + entry);
    }

    /**
     * Returns {@code true} if applying {@code entry} may mutate a {@link BranchSnapshot}.
     */
    public static boolean isSnapshotMutating(SessionEntry entry) {
        return entry instanceof SessionEntry.StatePatchEntry
                || entry instanceof SessionEntry.SessionInfoEntry
                || entry instanceof SessionEntry.ModelChangeEntry
                || entry instanceof SessionEntry.ProfileChangeEntry
                || entry instanceof SessionEntry.ApprovalGrantEntry
                || entry instanceof SessionEntry.PendingApprovalEntry;
    }
}
