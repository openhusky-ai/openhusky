package io.github.huskyruntime.skills;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable metadata parsed from a {@code SKILL.md} YAML frontmatter header per {@code agentskills.io}.
 *
 * <p>{@code allowedTools} is purely advisory/observability metadata and never bypasses
 * {@code husky-core}'s {@code PermissionPolicy}.</p>
 */
public record SkillMetadata(
        String name,
        String description,
        String license,
        String compatibility,
        List<String> allowedTools,
        Map<String, String> metadata,
        String sourceDescription
) {
    public SkillMetadata {
        FrontmatterParser.validateName(name);
        FrontmatterParser.validateDescription(description);
        FrontmatterParser.validateCompatibility(compatibility);
        license = (license == null || license.isBlank()) ? null : license;
        compatibility = (compatibility == null || compatibility.isBlank()) ? null : compatibility;
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        sourceDescription = (sourceDescription == null || sourceDescription.isBlank())
                ? "unknown"
                : sourceDescription;
    }
}
