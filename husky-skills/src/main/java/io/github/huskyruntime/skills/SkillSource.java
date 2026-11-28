package io.github.huskyruntime.skills;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sealed source abstraction for loading {@code agentskills.io} skills from directories,
 * in-memory configs/databases, or classpath JAR resources.
 */
public sealed interface SkillSource permits DirectorySkillSource, InMemorySkillSource, ClasspathSkillSource {

    String sourceDescription();

    /**
     * Internal load entry point used by {@link SkillRegistry}.
     */
    LoadResult load(boolean strict);

    record LoadResult(List<LoadedSkill> skills, List<SkillLoadError> errors) {
        public LoadResult {
            skills = skills == null ? List.of() : List.copyOf(skills);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    interface LoadedSkill {
        SkillDefinition definition();

        byte[] readResourceBytes(String normalizedRelativePath);

        default byte[] readResourceBytes(String normalizedRelativePath, int maxBytes) {
            byte[] data = readResourceBytes(normalizedRelativePath);
            if (maxBytes > 0 && data.length > maxBytes) {
                throw new SkillException("Resource '" + normalizedRelativePath + "' in skill '"
                        + definition().metadata().name() + "' exceeds maxResourceBytes ("
                        + data.length + " > " + maxBytes + ")");
            }
            return data;
        }

        Map<String, byte[]> exportFiles();

        default Optional<Path> directory() {
            return Optional.empty();
        }
    }
}
