package dev.openhusky.eval;

import java.util.Objects;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Declarative evaluation case executed {@code k} times by {@link EvalRunner}.
 */
public record EvalCase(
        String id,
        String description,
        IntFunction<TrajectoryCassette> trialRunner,
        TrajectoryGrader grader
) {
    public EvalCase {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("EvalCase id must not be blank");
        }
        id = id.trim();
        description = description == null ? "" : description;
        trialRunner = Objects.requireNonNull(trialRunner, "trialRunner");
        grader = Objects.requireNonNull(grader, "grader");
    }

    public static EvalCase of(String id, Supplier<TrajectoryCassette> trialRunner, TrajectoryGrader grader) {
        Objects.requireNonNull(trialRunner, "trialRunner");
        return new EvalCase(id, "", trialIndex -> trialRunner.get(), grader);
    }

    public static EvalCase of(String id, IntFunction<TrajectoryCassette> trialRunner, TrajectoryGrader grader) {
        return new EvalCase(id, "", trialRunner, grader);
    }
}
