package dev.openhusky.core.durable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Backend-agnostic unified HITL approval decision persistence SPI (RFC-028 §3.3, §6.3).
 *
 * <p>Used by both inline and durable execution paths, storing explicit
 * {@link ApprovalDecisionKind} ({@code APPROVED}, {@code REJECTED}, or {@code CANCELLED}),
 * modified arguments, actor identity, and policy fingerprint atomically.</p>
 */
public interface ApprovalStore {

    /**
     * Atomically persists {@code decision} for {@code decision.approvalId()}.
     *
     * <p>Idempotent when an identical decision already exists for the same {@code approvalId}.
     * Throws {@link DurableSessionConflictException} if a conflicting decision (including
     * {@link ApprovalDecisionKind#CANCELLED}) already exists.</p>
     */
    DurableApprovalRecord recordDecision(DurableApprovalRecord decision);

    /**
     * Atomically inserts {@code decision} ONLY if no row exists yet for {@code decision.approvalId()}.
     *
     * @return {@code true} if newly inserted, {@code false} if any decision/cancellation already exists
     */
    boolean tryRecordIfAbsent(DurableApprovalRecord decision);

    /**
     * Atomically records {@link ApprovalDecisionKind#CANCELLED} for {@code approvalId} if not already
     * decided. Returns {@code true} if newly cancelled or already cancelled; {@code false} if already
     * {@link ApprovalDecisionKind#APPROVED} or {@link ApprovalDecisionKind#REJECTED}.
     */
    boolean markCancelledIfNotDecided(
            String sessionId,
            String approvalId,
            String turnId,
            String actorPrincipalId,
            Instant nowOverride
    );

    Optional<DurableApprovalRecord> getDecision(String approvalId);

    Optional<DurableApprovalRecord> getDecision(String sessionId, String approvalId);

    List<DurableApprovalRecord> listByTurn(String turnId);

    /**
     * Records the session entry ID where this approval decision was applied (idempotent).
     */
    boolean markApplied(String approvalId, String appliedEntryId);

    int deleteByTurnIds(Collection<String> turnIds);
}
