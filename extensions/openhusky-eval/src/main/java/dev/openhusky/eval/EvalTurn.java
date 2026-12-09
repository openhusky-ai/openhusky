package dev.openhusky.eval;

import java.util.List;
import java.util.Map;

/**
 * One conversational turn in a declarative {@link EvalSetCase}.
 */
public record EvalTurn(
        String userPrompt,
        Map<String, Map<String, Object>> stateSeed,
        Map<String, Object> metadata
) {
    public EvalTurn {
        stateSeed = TrajectoryCassette.unmodifiableNestedMap(stateSeed);
        metadata = TrajectoryCassette.unmodifiableMap(metadata);
    }

    public static EvalTurn of(String userPrompt) {
        return new EvalTurn(userPrompt, Map.of(), Map.of());
    }

    public static EvalTurn of(String userPrompt, Map<String, Map<String, Object>> stateSeed) {
        return new EvalTurn(userPrompt, stateSeed, Map.of());
    }
}
