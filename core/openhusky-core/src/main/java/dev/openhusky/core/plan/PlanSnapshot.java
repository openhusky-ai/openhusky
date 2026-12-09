package dev.openhusky.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Typed immutable projection of a structured plan stored under {@code StatePatchEntry(namespace = "plan")}.
 */
public record PlanSnapshot(
        String goal,
        List<PlanStep> steps,
        int revision,
        Instant updatedAt
) {
    public PlanSnapshot {
        goal = (goal == null || goal.isBlank()) ? null : goal.trim();
        steps = steps == null ? List.of() : List.copyOf(steps);
        revision = Math.max(0, revision);
    }

    /**
     * Parses a typed {@link PlanSnapshot} from {@code ToolContext.state("plan")} or {@code projectedState().get("plan")}.
     */
    public static Optional<PlanSnapshot> fromState(Map<String, Object> planNamespaceState) {
        if (planNamespaceState == null || planNamespaceState.isEmpty()) {
            return Optional.empty();
        }
        Object rawSteps = planNamespaceState.get("steps");
        if (!(rawSteps instanceof List<?> stepList)) {
            return Optional.empty();
        }
        List<PlanStep> parsedSteps = new ArrayList<>(stepList.size());
        for (Object item : stepList) {
            if (!(item instanceof Map<?, ?> stepMap)) {
                return Optional.empty();
            }
            String id = asTrimmedString(stepMap.get("id"));
            String title = asTrimmedString(stepMap.get("title"));
            Optional<PlanStepStatus> status = PlanStepStatus.fromWireValue(asTrimmedString(stepMap.get("status")));
            if (id == null || title == null || status.isEmpty()) {
                return Optional.empty();
            }
            String note = asTrimmedString(stepMap.get("note"));
            parsedSteps.add(new PlanStep(id, title, status.get(), note));
        }

        String goal = asTrimmedString(planNamespaceState.get("goal"));
        int revision = planNamespaceState.get("revision") instanceof Number n ? Math.max(0, n.intValue()) : 0;
        Instant updatedAt = parseInstant(planNamespaceState.get("updatedAt"));
        return Optional.of(new PlanSnapshot(goal, parsedSteps, revision, updatedAt));
    }

    /**
     * Convenience parsing directly from a full session state map ({@code projectedState()} or {@code ToolContext.state()}).
     */
    public static Optional<PlanSnapshot> fromSessionState(Map<String, Map<String, Object>> fullState) {
        return fromSessionState(fullState, PlanToolkit.STATE_NAMESPACE);
    }

    /**
     * Convenience parsing from a full session state map using a custom state namespace.
     */
    public static Optional<PlanSnapshot> fromSessionState(Map<String, Map<String, Object>> fullState,
                                                          String namespace) {
        if (fullState == null || fullState.isEmpty() || namespace == null || namespace.isBlank()) {
            return Optional.empty();
        }
        return fromState(fullState.get(namespace));
    }

    public int countByStatus(PlanStepStatus status) {
        if (status == null || steps.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (PlanStep step : steps) {
            if (step.status() == status) {
                count++;
            }
        }
        return count;
    }

    public boolean isAllTerminal() {
        if (steps.isEmpty()) {
            return false;
        }
        for (PlanStep step : steps) {
            if (!step.status().isTerminal()) {
                return false;
            }
        }
        return true;
    }

    private static String asTrimmedString(Object raw) {
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    private static Instant parseInstant(Object raw) {
        if (raw instanceof Instant instant) {
            return instant;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Instant.parse(s.trim());
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }
}
