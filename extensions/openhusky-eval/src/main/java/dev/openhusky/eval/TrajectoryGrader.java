package dev.openhusky.eval;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /**
     * Fast-fail sequential composition: evaluates {@code this} first; if it fails, returns immediately
     * without invoking {@code other} (avoiding LLM Judge token spend on deterministically failed trajectories).
     * When both pass, preserves merged {@code details} (namespaces stage details cleanly under {@code stages}).
     */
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
            return combinePassedResults(List.of(first, second));
        };
    }

    /**
     * Composes multiple graders in left-to-right fast-fail order.
     * Short-circuits on the first failing grader and returns its exact {@link GradeResult}
     * (preserving its failure reason, score, and details).
     * When all pass, returns {@code passed=true}, average score across all stages, combined non-blank reasons,
     * and structured per-stage breakdown in {@code details["stages"]}.
     * An empty array returns {@link GradeResult#pass()}.
     */
    static TrajectoryGrader all(TrajectoryGrader... graders) {
        Objects.requireNonNull(graders, "graders");
        return all(Arrays.asList(graders));
    }

    /**
     * Composes multiple graders in left-to-right fast-fail order.
     * Short-circuits on the first failing grader and returns its exact {@link GradeResult}.
     * An empty list returns {@link GradeResult#pass()}.
     */
    static TrajectoryGrader all(List<TrajectoryGrader> graders) {
        Objects.requireNonNull(graders, "graders");
        List<TrajectoryGrader> copy = new ArrayList<>(graders.size());
        for (TrajectoryGrader g : graders) {
            copy.add(Objects.requireNonNull(g, "grader must not be null"));
        }
        if (copy.isEmpty()) {
            return cassette -> GradeResult.pass();
        }
        if (copy.size() == 1) {
            return copy.get(0);
        }
        List<TrajectoryGrader> immutable = List.copyOf(copy);
        return cassette -> {
            List<GradeResult> passedResults = new ArrayList<>(immutable.size());
            for (TrajectoryGrader grader : immutable) {
                GradeResult result = grader.grade(cassette);
                if (!result.passed()) {
                    return result;
                }
                passedResults.add(result);
            }
            return combinePassedResults(passedResults);
        };
    }

    private static GradeResult combinePassedResults(List<GradeResult> results) {
        double scoreSum = 0.0;
        StringBuilder reasonBuilder = new StringBuilder();
        List<Map<String, Object>> stages = new ArrayList<>();
        Map<String, Object> mergedDetails = new LinkedHashMap<>();

        for (GradeResult result : results) {
            scoreSum += result.score();
            if (result.reason() != null && !result.reason().isEmpty()) {
                if (reasonBuilder.length() > 0) {
                    reasonBuilder.append("; ");
                }
                reasonBuilder.append(result.reason());
            }

            Map<String, Object> details = result.details();
            Object nestedStages = details.get("stages");
            if (nestedStages instanceof List<?> existing && !existing.isEmpty()) {
                for (Object item : existing) {
                    if (item instanceof Map<?, ?> rawMap) {
                        Map<String, Object> stageCopy = new LinkedHashMap<>();
                        rawMap.forEach((k, v) -> {
                            if (k != null) {
                                stageCopy.put(String.valueOf(k), v);
                            }
                        });
                        stageCopy.put("index", stages.size() + 1);
                        stages.add(Collections.unmodifiableMap(stageCopy));
                    }
                }
            } else {
                Map<String, Object> stage = new LinkedHashMap<>();
                stage.put("index", stages.size() + 1);
                stage.put("passed", result.passed());
                stage.put("score", result.score());
                stage.put("reason", result.reason());
                stage.put("details", details);
                stages.add(Collections.unmodifiableMap(stage));
            }

            for (Map.Entry<String, Object> entry : details.entrySet()) {
                String key = entry.getKey();
                if ("stages".equals(key)) {
                    continue;
                }
                Object value = entry.getValue();
                if (isAdditiveMetricKey(key) && value instanceof Number n) {
                    Object prev = mergedDetails.get(key);
                    if (prev instanceof Number prevNum) {
                        mergedDetails.put(key, prevNum.longValue() + n.longValue());
                    } else {
                        mergedDetails.put(key, n);
                    }
                } else {
                    mergedDetails.putIfAbsent(key, value);
                }
            }
        }

        if (!stages.isEmpty()) {
            mergedDetails.put("stages", List.copyOf(stages));
        }
        double avgScore = scoreSum / results.size();
        return new GradeResult(true, avgScore, reasonBuilder.toString(), mergedDetails);
    }

    private static boolean isAdditiveMetricKey(String key) {
        return "judgeInputTokens".equals(key)
                || "judgeOutputTokens".equals(key)
                || "judgeTotalTokens".equals(key)
                || "judgeLatencyMs".equals(key);
    }
}
