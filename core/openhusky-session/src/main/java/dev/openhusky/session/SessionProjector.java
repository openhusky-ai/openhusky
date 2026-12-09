package dev.openhusky.session;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic single-pass projector over an ordered session branch.
 * Computes model-visible {@link Message}s (starting from the latest {@link SessionEntry.CompactionEntry}),
 * folded shared state ({@link SessionEntry.StatePatchEntry}), latest title ({@link SessionEntry.SessionInfoEntry}),
 * and active model ({@link SessionEntry.ModelChangeEntry}).
 */
public final class SessionProjector {

    private SessionProjector() {}

    public static List<Message> deriveMessages(List<SessionEntry> branch) {
        return project(branch).messages();
    }

    public static SessionProjection project(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return SessionProjection.EMPTY;
        }

        int lastCompactionIdx = -1;
        for (int i = branch.size() - 1; i >= 0; i--) {
            if (branch.get(i) instanceof SessionEntry.CompactionEntry) {
                lastCompactionIdx = i;
                break;
            }
        }

        BranchSnapshot folded = foldNonMessageEntries(branch, lastCompactionIdx, branch.size());

        List<Message> messages = new ArrayList<>();
        int startIdx = 0;

        if (lastCompactionIdx >= 0) {
            SessionEntry.CompactionEntry compaction = (SessionEntry.CompactionEntry) branch.get(lastCompactionIdx);
            messages.add(Message.UserMessage.of(
                    "<compacted_history>\n" + compaction.summary() + "\n</compacted_history>",
                    Map.of("compactionEntryId", compaction.id())
            ));

            int firstKeptIdx = findEntryIndex(branch, compaction.firstKeptEntryId(), lastCompactionIdx);
            if (firstKeptIdx >= 0) {
                for (int i = firstKeptIdx; i < lastCompactionIdx; i++) {
                    appendModelVisibleMessage(messages, branch.get(i));
                }
            }
            startIdx = lastCompactionIdx + 1;
        }

        for (int i = startIdx; i < branch.size(); i++) {
            appendModelVisibleMessage(messages, branch.get(i));
        }

        return new SessionProjection(
                messages,
                folded.state(),
                folded.title(),
                folded.activeModel(),
                folded.approvedToolsByPolicy(),
                folded.pendingApproval(),
                folded.activeProfile()
        );
    }

    /**
     * Computes the exact folded {@link BranchSnapshot} strictly before {@code firstKeptEntryId}
     * (or across the entire {@code branchOrWindow} if {@code firstKeptEntryId} is null, blank, or not found).
     *
     * <p>Inductively seeds from any prior self-contained {@link SessionEntry.CompactionEntry} within
     * the range so repeated compactions stay O(window).</p>
     */
    public static BranchSnapshot computeBaseSnapshot(List<SessionEntry> branchOrWindow, String firstKeptEntryId) {
        if (branchOrWindow == null || branchOrWindow.isEmpty()) {
            return BranchSnapshot.EMPTY;
        }
        int cutIdx = findEntryIndex(branchOrWindow, firstKeptEntryId, branchOrWindow.size());
        int limitExclusive = cutIdx >= 0 ? cutIdx : branchOrWindow.size();

        int priorSnapshotCompIdx = -1;
        for (int i = limitExclusive - 1; i >= 0; i--) {
            if (branchOrWindow.get(i) instanceof SessionEntry.CompactionEntry) {
                priorSnapshotCompIdx = i;
                break;
            }
        }
        if (priorSnapshotCompIdx < 0) {
            // If branchOrWindow is already an active window anchored at a compaction
            // whose firstKeptEntryId sits at or before limitExclusive, seed from that compaction's baseSnapshot.
            for (int i = limitExclusive; i < branchOrWindow.size(); i++) {
                SessionEntry entry = branchOrWindow.get(i);
                if (entry instanceof SessionEntry.CompactionEntry ce) {
                    int fkIdx = findEntryIndex(branchOrWindow, ce.firstKeptEntryId(), i);
                    if (fkIdx >= 0 && fkIdx <= limitExclusive) {
                        priorSnapshotCompIdx = i;
                        break;
                    }
                    if (i == limitExclusive && fkIdx < 0) {
                        // Cut point is this full compaction itself on an already-sliced window.
                        return ce.baseSnapshot();
                    }
                }
            }
        }
        if (limitExclusive == 0 && priorSnapshotCompIdx < 0) {
            return BranchSnapshot.EMPTY;
        }
        return foldNonMessageEntries(branchOrWindow, priorSnapshotCompIdx, limitExclusive);
    }

    /**
     * Resolves the entry ID where the self-contained active window starts for {@code branch},
     * or {@code null} when the active window starts at the root (no self-contained compaction anchor).
     */
    public static String resolveWindowStartEntryId(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return null;
        }
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.CompactionEntry ce) {
                int firstKeptIdx = findEntryIndex(branch, ce.firstKeptEntryId(), i);
                return firstKeptIdx >= 0 ? ce.firstKeptEntryId() : ce.id();
            }
        }
        return null;
    }

    /**
     * Slices {@code branch} to its self-contained active window starting from the latest
     * self-contained compaction anchor (or returns {@code branch} intact if none exists).
     */
    public static List<SessionEntry> sliceActiveWindow(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return List.of();
        }
        String startId = resolveWindowStartEntryId(branch);
        if (startId == null) {
            return List.copyOf(branch);
        }
        for (int i = 0; i < branch.size(); i++) {
            if (startId.equals(branch.get(i).id())) {
                return List.copyOf(branch.subList(i, branch.size()));
            }
        }
        return List.copyOf(branch);
    }

    private static BranchSnapshot foldNonMessageEntries(
            List<SessionEntry> entries,
            int seedCompactionIdx,
            int limitExclusive
    ) {
        Map<String, Map<String, Object>> state = new LinkedHashMap<>();
        String title = null;
        SessionEntry.ModelChangeEntry activeModel = null;
        Map<String, Set<String>> approvedToolsByPolicy = new LinkedHashMap<>();
        SessionEntry.PendingApprovalEntry activePending = null;
        SessionEntry.ProfileChangeEntry activeProfile = null;

        int foldStart = 0;
        if (seedCompactionIdx >= 0) {
            SessionEntry.CompactionEntry compaction = (SessionEntry.CompactionEntry) entries.get(seedCompactionIdx);
            BranchSnapshot seed = compaction.baseSnapshot();
            for (Map.Entry<String, Map<String, Object>> nsEntry : seed.state().entrySet()) {
                state.put(nsEntry.getKey(), new LinkedHashMap<>(nsEntry.getValue()));
            }
            title = seed.title();
            activeModel = seed.activeModel();
            for (Map.Entry<String, Set<String>> grantEntry : seed.approvedToolsByPolicy().entrySet()) {
                approvedToolsByPolicy.put(grantEntry.getKey(), new LinkedHashSet<>(grantEntry.getValue()));
            }
            activePending = seed.pendingApproval();
            activeProfile = seed.activeProfile();
            int firstKeptIdx = findEntryIndex(entries, compaction.firstKeptEntryId(), seedCompactionIdx);
            foldStart = firstKeptIdx >= 0 ? firstKeptIdx : seedCompactionIdx + 1;
        }

        for (int i = foldStart; i < limitExclusive; i++) {
            SessionEntry entry = entries.get(i);
            if (entry instanceof SessionEntry.CompactionEntry) {
                // Compaction boundary itself does not mutate non-message state.
            } else if (entry instanceof SessionEntry.StatePatchEntry sp) {
                applyStatePatch(state, sp);
            } else if (entry instanceof SessionEntry.SessionInfoEntry si) {
                if (si.title() != null) {
                    title = si.title();
                }
            } else if (entry instanceof SessionEntry.ModelChangeEntry mc) {
                activeModel = mc;
            } else if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
                activeProfile = pc;
            } else if (entry instanceof SessionEntry.ApprovalGrantEntry ag) {
                if (ag.cleared()) {
                    if (ag.policyFingerprint().isEmpty()) {
                        approvedToolsByPolicy.clear();
                    } else {
                        approvedToolsByPolicy.remove(ag.policyFingerprint());
                    }
                } else if (ag.toolName() != null && !ag.toolName().isBlank()) {
                    approvedToolsByPolicy
                            .computeIfAbsent(ag.policyFingerprint(), ignored -> new LinkedHashSet<>())
                            .add(ag.toolName());
                }
            } else if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
                if (SessionEntry.PendingApprovalEntry.STATUS_PENDING.equals(pa.status())) {
                    activePending = pa;
                } else if (activePending != null && activePending.approvalId().equals(pa.approvalId())) {
                    activePending = null;
                }
            } else if (entry instanceof SessionEntry.MessageEntry || entry instanceof SessionEntry.CustomEntry) {
                // Handled in message projection.
            } else {
                throw new IllegalStateException("Unhandled SessionEntry: " + entry);
            }
        }

        return new BranchSnapshot(state, title, activeModel, approvedToolsByPolicy, activePending, activeProfile);
    }

    /**
     * Extracts plain searchable text from any {@link SessionEntry} for text-query matching and FTS indexing.
     */
    public static String searchableText(SessionEntry entry) {
        if (entry == null) {
            return "";
        }
        if (entry instanceof SessionEntry.MessageEntry me) {
            return extractMessageText(me.message());
        } else if (entry instanceof SessionEntry.CompactionEntry ce) {
            return ce.summary();
        } else if (entry instanceof SessionEntry.StatePatchEntry sp) {
            StringBuilder sb = new StringBuilder(sp.namespace());
            for (Map.Entry<String, Object> kv : sp.patch().entrySet()) {
                sb.append(' ').append(kv.getKey());
                if (kv.getValue() != null) {
                    sb.append(' ').append(kv.getValue());
                }
            }
            return sb.toString();
        } else if (entry instanceof SessionEntry.ModelChangeEntry mc) {
            StringBuilder sb = new StringBuilder();
            if (mc.providerId() != null) {
                sb.append(mc.providerId()).append(' ');
            }
            sb.append(mc.modelId());
            if (mc.reasoningEffort() != null) {
                sb.append(' ').append(mc.reasoningEffort());
            }
            return sb.toString();
        } else if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
            StringBuilder sb = new StringBuilder();
            appendToken(sb, pc.profileId());
            appendToken(sb, pc.previousProfileId());
            appendToken(sb, pc.reason());
            return sb.toString();
        } else if (entry instanceof SessionEntry.SessionInfoEntry si) {
            return si.title() != null ? si.title() : "";
        } else if (entry instanceof SessionEntry.CustomEntry ce) {
            StringBuilder sb = new StringBuilder(ce.type());
            if (!ce.payload().isEmpty()) {
                sb.append(' ').append(SessionJsonCodec.writeValueAsString(ce.payload()));
            }
            return sb.toString();
        } else if (entry instanceof SessionEntry.ApprovalGrantEntry ag) {
            return ag.toolName() != null ? ag.toolName() : "";
        } else if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
            StringBuilder sb = new StringBuilder();
            appendToken(sb, pa.pendingToolName());
            appendToken(sb, pa.status());
            appendToken(sb, pa.reason());
            return sb.toString();
        } else {
            throw new IllegalStateException("Unhandled SessionEntry: " + entry);
        }
    }

    private static void applyStatePatch(Map<String, Map<String, Object>> state, SessionEntry.StatePatchEntry sp) {
        Map<String, Object> nsMap = state.computeIfAbsent(sp.namespace(), ignored -> new LinkedHashMap<>());
        for (Map.Entry<String, Object> kv : sp.patch().entrySet()) {
            if (kv.getValue() == null) {
                nsMap.remove(kv.getKey());
            } else {
                nsMap.put(kv.getKey(), StateSnapshotFreezer.deepFreeze(kv.getValue()));
            }
        }
    }

    private static void appendModelVisibleMessage(List<Message> messages, SessionEntry entry) {
        if (entry instanceof SessionEntry.MessageEntry me) {
            messages.add(me.message());
        } else if (entry instanceof SessionEntry.CustomEntry ce) {
            if (ce.modelVisible()) {
                messages.add(projectCustomEntry(ce));
            }
        }
    }

    private static Message projectCustomEntry(SessionEntry.CustomEntry ce) {
        String body;
        if (ce.payload().isEmpty()) {
            body = "";
        } else if (ce.payload().size() == 1 && ce.payload().get("summary") instanceof String s) {
            body = s;
        } else if (ce.payload().size() == 1 && ce.payload().get("text") instanceof String s) {
            body = s;
        } else {
            body = SessionJsonCodec.writeValueAsString(ce.payload());
        }
        String formatted = body.isEmpty()
                ? "<" + ce.type() + "/>"
                : "<" + ce.type() + ">\n" + body + "\n</" + ce.type() + ">";
        return Message.UserMessage.of(
                formatted,
                Map.of("customEntryId", ce.id(), "customEntryType", ce.type())
        );
    }

    private static String extractMessageText(Message message) {
        if (message == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block instanceof ContentBlock.TextBlock tb) {
                appendToken(sb, tb.text());
            } else if (block instanceof ContentBlock.ThinkingBlock th) {
                appendToken(sb, th.thinking());
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                appendToken(sb, tc.name());
                appendToken(sb, tc.argumentsJson());
            } else if (block instanceof ContentBlock.ToolResultBlock tr) {
                appendToken(sb, tr.toolName());
                appendToken(sb, tr.plainText());
            } else if (block instanceof ContentBlock.ImageBlock) {
                // Images have no searchable text.
            } else if (block instanceof ContentBlock.DocumentBlock doc) {
                appendToken(sb, doc.filename());
            } else {
                throw new IllegalStateException("Unhandled ContentBlock: " + block);
            }
        }
        return sb.toString();
    }

    private static void appendToken(StringBuilder sb, String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append(' ');
        }
        sb.append(token);
    }

    private static int findEntryIndex(List<SessionEntry> branch, String entryId, int limitExclusive) {
        if (entryId == null || entryId.isBlank()) {
            return -1;
        }
        for (int i = 0; i < limitExclusive; i++) {
            if (entryId.equals(branch.get(i).id())) {
                return i;
            }
        }
        return -1;
    }
}
