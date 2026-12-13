package dev.openhusky.core.durable;

import dev.openhusky.core.cluster.SessionLease;

import java.util.Objects;

/**
 * Atomic result of {@link TurnStore#claimNextRunnable}: pairs the claimed {@link TurnRecord}
 * with the exclusive {@link SessionLease} acquired in the same transaction (RFC-028 §3.3, §4.1).
 */
public record ClaimedTurn(
        TurnRecord turn,
        SessionLease lease
) implements AutoCloseable {
    public ClaimedTurn {
        turn = Objects.requireNonNull(turn, "turn");
        lease = Objects.requireNonNull(lease, "lease");
    }

    public DurableOwnership ownership() {
        return new DurableOwnership(lease.ownerId(), turn.executionGeneration(), lease.fencingToken(),
                turn.executionIncarnation());
    }

    @Override
    public void close() {
        lease.close();
    }
}
