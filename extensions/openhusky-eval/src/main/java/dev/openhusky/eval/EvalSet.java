package dev.openhusky.eval;

import java.util.List;
import java.util.Map;

/**
 * Version-controllable declarative JSON evaluation suite ({@code openhusky-evalset-v1}).
 */
public record EvalSet(
        String schemaVersion,
        String name,
        String description,
        int defaultTrials,
        List<String> tags,
        Map<String, Object> metadata,
        List<EvalSetCase> cases
) {
    public static final String CURRENT_SCHEMA_VERSION = "openhusky-evalset-v1";

    public EvalSet {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank())
                ? CURRENT_SCHEMA_VERSION
                : schemaVersion.trim();
        name = name != null ? name.trim() : null;
        description = description == null ? "" : description;
        defaultTrials = defaultTrials <= 0 ? 1 : defaultTrials;
        tags = tags == null ? List.of() : List.copyOf(tags);
        metadata = TrajectoryCassette.unmodifiableMap(metadata);
        cases = cases == null ? List.of() : List.copyOf(cases);
    }
}
