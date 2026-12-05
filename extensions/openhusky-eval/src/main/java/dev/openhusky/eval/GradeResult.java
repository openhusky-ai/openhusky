package dev.openhusky.eval;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Verdict returned by a {@link TrajectoryGrader}.
 */
public record GradeResult(
        boolean passed,
        double score,
        String reason,
        Map<String, Object> details
) {
    public GradeResult {
        reason = reason == null ? "" : reason;
        details = (details == null || details.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    public static GradeResult pass() {
        return new GradeResult(true, 1.0, "", Map.of());
    }

    public static GradeResult pass(String reason) {
        return new GradeResult(true, 1.0, reason, Map.of());
    }

    public static GradeResult fail(String reason) {
        return new GradeResult(false, 0.0, reason, Map.of());
    }

    public static GradeResult of(boolean passed, double score, String reason) {
        return new GradeResult(passed, score, reason, Map.of());
    }
}
