package dev.openhusky.core.durable;

import java.util.Objects;

/**
 * Atomic outcome of {@link ToolExecutionJournal#reconcile}, returning the updated turn, updated
 * journal row, immutable audit log entry, and whether all blocking unknown effects for the batch
 * are now cleared and the turn transitioned back to {@link TurnStatus#QUEUED} (RFC-028 §6.2).
 */
public record ReconciliationOutcome(
        TurnRecord turn,
        JournalEntry journalEntry,
        ReconciliationAuditEntry auditEntry,
        boolean turnResumed
) {
    public ReconciliationOutcome {
        turn = Objects.requireNonNull(turn, "turn");
        journalEntry = Objects.requireNonNull(journalEntry, "journalEntry");
        auditEntry = Objects.requireNonNull(auditEntry, "auditEntry");
    }
}
