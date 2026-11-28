package io.github.huskyruntime.skills;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Complete parsed skill definition containing frontmatter metadata, Markdown instructions body,
 * and sorted resource descriptors (excluding {@code SKILL.md}).
 */
public record SkillDefinition(
        SkillMetadata metadata,
        String body,
        List<SkillResource> resources
) {
    public SkillDefinition {
        metadata = Objects.requireNonNull(metadata, "metadata");
        body = body == null ? "" : body;
        if (resources == null || resources.isEmpty()) {
            resources = List.of();
        } else {
            resources = resources.stream()
                    .sorted(Comparator.comparing(SkillResource::relativePath))
                    .toList();
        }
    }
}
