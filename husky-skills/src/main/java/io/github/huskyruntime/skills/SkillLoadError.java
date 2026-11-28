package io.github.huskyruntime.skills;

/**
 * Non-fatal error recorded when loading a skill in lenient mode.
 */
public record SkillLoadError(
        String source,
        String message,
        Throwable cause
) {
    public SkillLoadError {
        source = source == null ? "" : source;
        message = message == null ? "" : message;
    }
}
