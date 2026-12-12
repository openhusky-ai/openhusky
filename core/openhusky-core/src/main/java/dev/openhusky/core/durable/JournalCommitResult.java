package dev.openhusky.core.durable;

import dev.openhusky.session.SessionEntry;

import java.util.List;
import java.util.Objects;

/**
 * Atomic outcome of {@link ToolExecutionJournal#recordFinishedAtomic} returning every persisted
 * journal row and {@link SessionEntry} committed in the transaction for post-commit projection sync
 * (RFC-028 §6.2).
 */
public record JournalCommitResult(
        JournalEntry journalEntry,
        SessionEntry.StatePatchEntry committedStatePatch,
        SessionEntry.ProfileChangeEntry committedProfileChange,
        List<JournalEntry> skippedEntries
) {
    public JournalCommitResult {
        journalEntry = Objects.requireNonNull(journalEntry, "journalEntry");
        skippedEntries = skippedEntries == null ? List.of() : List.copyOf(skippedEntries);
    }
}
