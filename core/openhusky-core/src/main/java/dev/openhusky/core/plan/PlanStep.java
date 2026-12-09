package dev.openhusky.core.plan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable step entry in a {@link PlanSnapshot}.
 */
public record PlanStep(
        String id,
        String title,
        PlanStepStatus status,
        String note
) {
    public PlanStep {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("PlanStep id must not be blank");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("PlanStep title must not be blank");
        }
        id = id.trim();
        title = title.trim();
        status = Objects.requireNonNull(status, "status");
        note = (note == null || note.isBlank()) ? null : note.trim();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>(4);
        map.put("id", id);
        map.put("title", title);
        map.put("status", status.wireValue());
        if (note != null) {
            map.put("note", note);
        }
        return Collections.unmodifiableMap(map);
    }
}
