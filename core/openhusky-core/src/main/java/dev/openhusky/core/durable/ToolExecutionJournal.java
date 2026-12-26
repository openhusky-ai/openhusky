package dev.openhusky.core.durable;

import dev.openhusky.session.SessionEntry;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Backend-agnostic write-ahead tool execution journal SPI (RFC-028 §3.3, §6.1, §6.2).
 */
public interface ToolExecutionJournal {

    /**
     * Persists the write-ahead {@link JournalEntryStatus#DISPATCHED} record strictly fenced by
     * {@code ownership} before invoking an external/mutating tool.
     */
    JournalEntry recordDispatched(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            int stepIndex,
            String toolName,
            String approvalId,
            String effectiveArgumentsJson,
            String effectiveArgsDigest,
            ToolRecoveryPolicy recoveryPolicySnapshot,
            Instant nowOverride
    );

    /**
     * Atomically commits in a single fenced transaction (RFC-028 §6.2):
     * <ol>
     *   <li>The finalized journal row ({@link JournalEntryStatus#COMPLETED} or
     *       {@link JournalEntryStatus#FAILED}) with full multimodal {@link JournalResultPayload};</li>
     *   <li>When {@code resultPayload.hasStateDelta()}, a {@link SessionEntry.StatePatchEntry}
     *       carrying {@code turnId} and {@code invocationId} provenance;</li>
     *   <li>When {@code handoffSpec != null}, a {@link SessionEntry.ProfileChangeEntry} plus
     *       {@link JournalEntryStatus#SKIPPED} journal rows for remaining calls in the batch.</li>
     * </ol>
     *
     * <p>Works both for tools that previously wrote {@code DISPATCHED} and for trusted
     * {@code readOnly && AUTO_RETRY} tools that skipped pre-execution dispatch writes.</p>
     */
    JournalCommitResult recordFinishedAtomic(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            int stepIndex,
            String toolName,
            String approvalId,
            String effectiveArgumentsJson,
            String effectiveArgsDigest,
            ToolRecoveryPolicy recoveryPolicySnapshot,
            JournalEntryStatus terminalStatus,
            JournalResultPayload resultPayload,
            HandoffCommitSpec handoffSpec,
            Instant nowOverride
    );

    /**
     * Atomically compares-and-swaps {@link JournalEntryStatus#RETRY_APPROVED} to
     * {@link JournalEntryStatus#DISPATCHED} bound to {@code ownership}, verifying that
     * {@code toolName} and {@code effectiveArgsDigest} match the original invocation (RFC-028 §6.2).
     */
    boolean casRetryApprovedToDispatched(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            String expectedToolName,
            String expectedEffectiveArgsDigest,
            Instant nowOverride
    );

    /**
     * Under the ownership lock, inserts a missing UNKNOWN row or marks DISPATCHED / RETRY_APPROVED
     * unknown. Returns false only if a finalized row supersedes the timeout.
     */
    boolean recordOrMarkUnknown(DurableOwnership ownership, UnknownEffectInfo effect, Instant nowOverride);

    /**
     * Transitions a {@code DISPATCHED} or {@code RETRY_APPROVED} row to
     * {@link JournalEntryStatus#UNKNOWN} under active ownership (e.g., on tool timeout/interrupt or
     * cleanup superseding an approved retry).
     */
    boolean markUnknown(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            Instant nowOverride
    );

    /**
     * Idempotently flushes any {@link JournalEntryStatus#RECONCILED} rows for
     * {@code (turnId, assistantMessageEntryId)} whose {@code state_patch_applied == FALSE} and
     * whose payload carries a non-empty {@code stateDelta}, committing each {@code StatePatchEntry}
     * and marking {@code state_patch_applied = TRUE} atomically under {@code ownership}.
     */
    List<SessionEntry.StatePatchEntry> flushPendingReconciledStatePatches(
            String sessionId,
            DurableOwnership ownership,
            String turnId,
            String assistantMessageEntryId,
            Instant nowOverride
    );

    /**
     * Privileged operator reconciliation (RFC-028 §6.2): under queue -> turn -> journal locks
     * (never touching {@code SessionStore} while unleased), appends an immutable row to
     * {@code openhusky_turn_reconciliation_audit}, updates the target journal entry, and transitions
     * the turn from {@link TurnStatus#SUSPENDED_UNKNOWN_EFFECT} back to {@link TurnStatus#QUEUED}
     * ({@link ContinuationPhase#EXECUTE_TOOLS_PENDING}) ONLY once all blocking {@code DISPATCHED}/{@code UNKNOWN}
     * rows in the batch are resolved (or immediately to {@link ContinuationPhase#CANCEL_CLEANUP_PENDING}
     * for {@link ReconciliationResolutionType#CANCEL_TURN}).
     */
    ReconciliationOutcome reconcile(
            String turnId,
            ToolInvocationId invocationId,
            ReconciliationResolution resolution,
            String operatorPrincipalId,
            Instant nowOverride
    );

    /** Verify the authorized incarnation under the turn lock before processing the journal entry. */
    ReconciliationOutcome reconcile(
            String turnId,
            String expectedIncarnation,
            ToolInvocationId invocationId,
            ReconciliationResolution resolution,
            String operatorPrincipalId,
            Instant nowOverride
    );

    Optional<JournalEntry> get(ToolInvocationId invocationId);

    List<JournalEntry> listByAssistantEntry(String turnId, String assistantMessageEntryId);

    List<JournalEntry> listByTurn(String turnId);

    List<ReconciliationAuditEntry> listAuditByTurn(String turnId);

    int deleteByTurnIds(Collection<String> turnIds);

    // =========================================================================
    // RFC-033 Optional Interaction Completion Capabilities (Default Unsupported)
    // =========================================================================

    /**
     * Returns {@code true} if this journal supports atomic completion of cross-generation
     * {@link JournalEntryStatus#WAITING} rows (RFC-033 §4.3).
     */
    default boolean supportsInteractions() {
        return false;
    }

    /**
     * Atomically transitions a {@link JournalEntryStatus#WAITING} row to {@code COMPLETED} or
     * {@code FAILED} under the NEW holder's active {@code ownership} (without requiring the old
     * parking lease/generation), verifying {@code turnId}, {@code incarnation},
     * {@code invocationId}, and a resolved non-UNCERTAIN interaction row.
     */
    default JournalCommitResult completeWaitingAtomic(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            JournalEntryStatus terminalStatus,
            JournalResultPayload resultPayload,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("ToolExecutionJournal does not support RFC-033 interactions");
    }

    /**
     * Atomically transitions a {@link JournalEntryStatus#WAITING} row to
     * {@link JournalEntryStatus#UNKNOWN} under active {@code ownership} ONLY when the linked
     * interaction row is {@link InteractionState#UNCERTAIN} (RFC-033 §4.3).
     */
    default boolean markWaitingUnknown(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("ToolExecutionJournal does not support RFC-033 interactions");
    }
}
