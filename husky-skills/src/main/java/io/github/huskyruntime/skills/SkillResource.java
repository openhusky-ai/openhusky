package io.github.huskyruntime.skills;

import java.util.Objects;

/**
 * Immutable descriptor of a bundled resource file inside a skill (e.g. {@code references/refund-matrix.md}).
 */
public record SkillResource(
        String relativePath,
        long sizeBytes
) {
    public SkillResource {
        relativePath = SkillPaths.validateAndNormalizeRelativePath(Objects.requireNonNull(relativePath, "relativePath"));
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("sizeBytes must be >= 0");
        }
    }
}
