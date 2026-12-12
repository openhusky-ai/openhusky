package dev.openhusky.core.durable;

import dev.openhusky.core.policy.ApprovalDecision;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Unified persisted HITL approval decision record mapped 1:1 to {@code openhusky_approvals}
 * (shared by both inline and durable paths, RFC-028 §6.3).
 */
public record DurableApprovalRecord(
        String approvalId,
        String sessionId,
        String turnId,
        ApprovalDecisionKind decisionKind,
        String reason,
        String modifiedArgumentsJson,
        String grantScope,
        String actorPrincipalId,
        String policyFingerprint,
        String appliedEntryId,
        Instant decidedAt
) {
    public static final String GRANT_ONCE = "ONCE";
    public static final String GRANT_SESSION = "SESSION";

    public DurableApprovalRecord {
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId must not be blank");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        approvalId = approvalId.trim();
        sessionId = sessionId.trim();
        turnId = (turnId == null || turnId.isBlank()) ? null : turnId.trim();
        decisionKind = Objects.requireNonNull(decisionKind, "decisionKind");
        modifiedArgumentsJson = (modifiedArgumentsJson == null || modifiedArgumentsJson.isBlank())
                ? null : modifiedArgumentsJson;
        grantScope = (grantScope == null || grantScope.isBlank()) ? GRANT_ONCE : grantScope.trim();
        actorPrincipalId = (actorPrincipalId == null || actorPrincipalId.isBlank())
                ? "unknown" : actorPrincipalId.trim();
        if (actorPrincipalId.length() > 128) {
            actorPrincipalId = actorPrincipalId.substring(0, 128);
        }
        policyFingerprint = (policyFingerprint == null || policyFingerprint.isBlank()) ? null : policyFingerprint.trim();
        appliedEntryId = (appliedEntryId == null || appliedEntryId.isBlank()) ? null : appliedEntryId.trim();
        decidedAt = decidedAt == null ? Instant.now() : decidedAt;
    }

    public static DurableApprovalRecord fromDecision(
            String approvalId,
            String sessionId,
            String turnId,
            ApprovalDecision decision,
            String actorPrincipalId,
            String policyFingerprint,
            Instant decidedAt
    ) {
        Objects.requireNonNull(decision, "decision");
        ApprovalDecisionKind kind = decision.isApproved()
                ? ApprovalDecisionKind.APPROVED
                : ApprovalDecisionKind.REJECTED;
        String scope = decision.kind() == ApprovalDecision.Kind.APPROVE_SESSION
                ? GRANT_SESSION
                : GRANT_ONCE;
        return new DurableApprovalRecord(
                approvalId,
                sessionId,
                turnId,
                kind,
                decision.reason(),
                decision.modifiedArgumentsJson(),
                scope,
                actorPrincipalId,
                policyFingerprint,
                null,
                decidedAt
        );
    }

    public static DurableApprovalRecord cancelled(
            String approvalId,
            String sessionId,
            String turnId,
            String reason,
            String actorPrincipalId,
            Instant decidedAt
    ) {
        return new DurableApprovalRecord(
                approvalId,
                sessionId,
                turnId,
                ApprovalDecisionKind.CANCELLED,
                reason,
                null,
                GRANT_ONCE,
                actorPrincipalId,
                null,
                null,
                decidedAt
        );
    }

    /**
     * Reconstructs the {@link ApprovalDecision} when {@link #decisionKind()} is
     * {@link ApprovalDecisionKind#APPROVED} or {@link ApprovalDecisionKind#REJECTED},
     * or {@link Optional#empty()} when {@link ApprovalDecisionKind#CANCELLED}.
     */
    public Optional<ApprovalDecision> toApprovalDecision() {
        if (decisionKind == ApprovalDecisionKind.CANCELLED) {
            return Optional.empty();
        }
        if (decisionKind == ApprovalDecisionKind.REJECTED) {
            return Optional.of(ApprovalDecision.reject(reason));
        }
        if (GRANT_SESSION.equalsIgnoreCase(grantScope)) {
            return Optional.of(ApprovalDecision.approveForSession());
        }
        if (modifiedArgumentsJson != null) {
            return Optional.of(ApprovalDecision.approveOnceWithModifiedArgs(modifiedArgumentsJson));
        }
        return Optional.of(ApprovalDecision.approveOnce());
    }

    /**
     * Returns {@code true} if {@code other} represents the exact same semantic decision for idempotency checks.
     */
    public boolean matchesDecision(DurableApprovalRecord other) {
        if (other == null) {
            return false;
        }
        return Objects.equals(sessionId, other.sessionId)
                && decisionKind == other.decisionKind
                && Objects.equals(grantScope, other.grantScope)
                && Objects.equals(modifiedArgumentsJson, other.modifiedArgumentsJson)
                && Objects.equals(reason, other.reason);
    }
}
