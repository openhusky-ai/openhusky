package io.github.huskyruntime.skills;

/**
 * Unchecked exception thrown for invalid skill definitions, unsafe resource paths,
 * binary resource reads, or strict-mode skill loading failures.
 */
public class SkillException extends RuntimeException {

    public SkillException(String message) {
        super(message);
    }

    public SkillException(String message, Throwable cause) {
        super(message, cause);
    }
}
