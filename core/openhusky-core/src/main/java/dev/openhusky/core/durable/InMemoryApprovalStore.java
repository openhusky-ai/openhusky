package dev.openhusky.core.durable;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-JDK, virtual-thread-safe ({@link ReentrantLock}) in-memory {@link ApprovalStore}.
 */
public final class InMemoryApprovalStore implements ApprovalStore {

    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, DurableApprovalRecord> approvals = new HashMap<>();

    public InMemoryApprovalStore() {
        this(Clock.systemUTC());
    }

    public InMemoryApprovalStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public DurableApprovalRecord recordDecision(DurableApprovalRecord decision) {
        Objects.requireNonNull(decision, "decision");
        lock.lock();
        try {
            DurableApprovalRecord existing = approvals.get(decision.approvalId());
            if (existing != null) {
                if (existing.matchesDecision(decision)) {
                    return existing;
                }
                throw new DurableSessionConflictException(
                        decision.sessionId(),
                        "Approval '" + decision.approvalId() + "' already resolved as " + existing.decisionKind());
            }
            approvals.put(decision.approvalId(), decision);
            return decision;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean tryRecordIfAbsent(DurableApprovalRecord decision) {
        Objects.requireNonNull(decision, "decision");
        lock.lock();
        try {
            if (approvals.containsKey(decision.approvalId())) {
                return false;
            }
            approvals.put(decision.approvalId(), decision);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markCancelledIfNotDecided(
            String sessionId,
            String approvalId,
            String turnId,
            String actorPrincipalId,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        Instant now = nowOverride != null ? nowOverride : clock.instant();
        lock.lock();
        try {
            DurableApprovalRecord existing = approvals.get(approvalId);
            if (existing != null) {
                return existing.sessionId().equals(sessionId)
                        && existing.decisionKind() == ApprovalDecisionKind.CANCELLED;
            }
            DurableApprovalRecord cancelled = DurableApprovalRecord.cancelled(
                    approvalId, sessionId, turnId, "Cancelled", actorPrincipalId, now);
            approvals.put(approvalId, cancelled);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<DurableApprovalRecord> getDecision(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(approvals.get(approvalId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<DurableApprovalRecord> getDecision(String sessionId, String approvalId) {
        if (sessionId == null || sessionId.isBlank() || approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            DurableApprovalRecord record = approvals.get(approvalId);
            if (record != null && sessionId.equals(record.sessionId())) {
                return Optional.of(record);
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<DurableApprovalRecord> listByTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return List.of();
        }
        lock.lock();
        try {
            List<DurableApprovalRecord> matches = new ArrayList<>();
            for (DurableApprovalRecord record : approvals.values()) {
                if (turnId.equals(record.turnId())) {
                    matches.add(record);
                }
            }
            return List.copyOf(matches);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markApplied(String approvalId, String appliedEntryId) {
        if (approvalId == null || approvalId.isBlank() || appliedEntryId == null || appliedEntryId.isBlank()) {
            return false;
        }
        lock.lock();
        try {
            DurableApprovalRecord existing = approvals.get(approvalId);
            if (existing == null) {
                return false;
            }
            if (existing.appliedEntryId() != null) {
                return existing.appliedEntryId().equals(appliedEntryId);
            }
            DurableApprovalRecord updated = new DurableApprovalRecord(
                    existing.approvalId(),
                    existing.sessionId(),
                    existing.turnId(),
                    existing.decisionKind(),
                    existing.reason(),
                    existing.modifiedArgumentsJson(),
                    existing.grantScope(),
                    existing.actorPrincipalId(),
                    existing.policyFingerprint(),
                    appliedEntryId,
                    existing.decidedAt()
            );
            approvals.put(approvalId, updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteByTurnIds(Collection<String> turnIds) {
        if (turnIds == null || turnIds.isEmpty()) {
            return 0;
        }
        Set<String> targets = new HashSet<>(turnIds);
        lock.lock();
        try {
            int removed = 0;
            var it = approvals.entrySet().iterator();
            while (it.hasNext()) {
                DurableApprovalRecord record = it.next().getValue();
                if (record.turnId() != null && targets.contains(record.turnId())) {
                    it.remove();
                    removed++;
                }
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }
}
