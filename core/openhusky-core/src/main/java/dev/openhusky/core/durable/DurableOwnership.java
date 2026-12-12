package dev.openhusky.core.durable;

/**
 * Authoritative ownership tuple validated on every running-turn and tool-journal write (RFC-028 §4.1).
 */
public record DurableOwnership(
        String ownerInstanceId,
        long executionGeneration,
        long leaseFencingToken
) {
    public DurableOwnership {
        if (ownerInstanceId == null || ownerInstanceId.isBlank()) {
            throw new IllegalArgumentException("ownerInstanceId must not be blank");
        }
        ownerInstanceId = ownerInstanceId.trim();
        if (executionGeneration <= 0L) {
            throw new IllegalArgumentException("executionGeneration must be positive: " + executionGeneration);
        }
        if (leaseFencingToken <= 0L) {
            throw new IllegalArgumentException("leaseFencingToken must be positive: " + leaseFencingToken);
        }
    }
}
