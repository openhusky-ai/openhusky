package dev.openhusky.eval;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Pure-Java grader SPI evaluating a recorded {@link TrajectoryCassette}.
 */
@FunctionalInterface
public interface TrajectoryGrader {

    GradeResult grade(TrajectoryCassette cassette);

    /**
     * Adapts a deterministic assertion lambda (such as {@link TrajectoryAssertions} checks)
     * into a {@link TrajectoryGrader}.
     */
    static TrajectoryGrader fromAssertion(Consumer<TrajectoryCassette> assertion) {
        Objects.requireNonNull(assertion, "assertion");
        return cassette -> {
            try {
                assertion.accept(cassette);
                return GradeResult.pass();
            } catch (AssertionError err) {
                return GradeResult.fail(err.getMessage() != null ? err.getMessage() : err.toString());
            }
        };
    }

    default TrajectoryGrader and(TrajectoryGrader other) {
        Objects.requireNonNull(other, "other");
        return cassette -> {
            GradeResult first = this.grade(cassette);
            if (!first.passed()) {
                return first;
            }
            GradeResult second = other.grade(cassette);
            if (!second.passed()) {
                return second;
            }
            double avgScore = (first.score() + second.score()) / 2.0;
            String combinedReason = first.reason().isEmpty()
                    ? second.reason()
                    : (second.reason().isEmpty() ? first.reason() : first.reason() + "; " + second.reason());
            return GradeResult.of(true, avgScore, combinedReason);
        };
    }
}
