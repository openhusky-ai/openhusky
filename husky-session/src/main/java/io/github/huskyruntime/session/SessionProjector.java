package io.github.huskyruntime.session;

import io.github.huskyruntime.ai.model.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Projects an ordered session branch into model-visible {@link Message}s.
 * Starts from the latest {@link SessionEntry.CompactionEntry} (if any) so compaction is non-destructive.
 */
public final class SessionProjector {

    private SessionProjector() {}

    public static List<Message> deriveMessages(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return List.of();
        }

        int lastCompactionIdx = -1;
        for (int i = branch.size() - 1; i >= 0; i--) {
            if (branch.get(i) instanceof SessionEntry.CompactionEntry) {
                lastCompactionIdx = i;
                break;
            }
        }

        List<Message> messages = new ArrayList<>();
        int startIdx = 0;

        if (lastCompactionIdx >= 0) {
            SessionEntry.CompactionEntry compaction = (SessionEntry.CompactionEntry) branch.get(lastCompactionIdx);
            messages.add(Message.UserMessage.of(
                    "<compacted_history>\n" + compaction.summary() + "\n</compacted_history>",
                    Map.of("compactionEntryId", compaction.id())
            ));

            // Keep entries from firstKeptEntryId (if found before compaction) plus everything after compaction.
            int firstKeptIdx = findEntryIndex(branch, compaction.firstKeptEntryId(), lastCompactionIdx);
            if (firstKeptIdx >= 0) {
                for (int i = firstKeptIdx; i < lastCompactionIdx; i++) {
                    if (branch.get(i) instanceof SessionEntry.MessageEntry me) {
                        messages.add(me.message());
                    }
                }
            }
            startIdx = lastCompactionIdx + 1;
        }

        for (int i = startIdx; i < branch.size(); i++) {
            if (branch.get(i) instanceof SessionEntry.MessageEntry me) {
                messages.add(me.message());
            }
        }
        return List.copyOf(messages);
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
