package dev.openhusky.core.plan;

import java.util.Locale;
import java.util.Optional;

/**
 * Lifecycle status of an individual {@link PlanStep} managed by {@link PlanToolkit}.
 */
public enum PlanStepStatus {
    PENDING("pending"),
    IN_PROGRESS("in_progress"),
    COMPLETED("completed"),
    BLOCKED("blocked"),
    SKIPPED("skipped");

    private final String wireValue;

    PlanStepStatus(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == SKIPPED;
    }

    public static Optional<PlanStepStatus> fromWireValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (PlanStepStatus status : values()) {
            if (status.wireValue.equals(normalized)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}
