package io.github.huskyruntime.skills;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Loads skills from immediate child directories ({@code <root>/<skill-name>/SKILL.md})
 * with strict {@code toRealPath()} symlink-escape and path-traversal protection.
 */
public final class DirectorySkillSource implements SkillSource {

    private final Path rootDirectory;
    private final Map<String, Path> loadedDirectories = new ConcurrentHashMap<>();

    private DirectorySkillSource(Path rootDirectory) {
        this.rootDirectory = Objects.requireNonNull(rootDirectory, "rootDirectory");
    }

    public static DirectorySkillSource of(Path rootDirectory) {
        return new DirectorySkillSource(rootDirectory);
    }

    public Path rootDirectory() {
        return rootDirectory;
    }

    @Override
    public String sourceDescription() {
        return "directory:" + rootDirectory;
    }

    /**
     * Returns the resolved directory for a skill loaded by this source, for callers explicitly
     * opting into local workspace mounting.
     */
    public Optional<Path> skillDirectory(String skillName) {
        if (skillName == null || skillName.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loadedDirectories.get(skillName));
    }

    @Override
    public LoadResult load(boolean strict) {
        loadedDirectories.clear();
        if (!Files.exists(rootDirectory)) {
            if (strict) {
                throw new SkillException("Skill directory does not exist: " + rootDirectory);
            }
            return new LoadResult(List.of(), List.of());
        }
        if (!Files.isDirectory(rootDirectory)) {
            SkillException ex = new SkillException("Skill root path is not a directory: " + rootDirectory);
            if (strict) {
                throw ex;
            }
            return new LoadResult(List.of(), List.of(new SkillLoadError(sourceDescription(), ex.getMessage(), ex)));
        }

        List<Path> children;
        try (Stream<Path> stream = Files.list(rootDirectory)) {
            children = stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            SkillException ex = new SkillException("Failed to list skill directory: " + rootDirectory, e);
            if (strict) {
                throw ex;
            }
            return new LoadResult(List.of(), List.of(new SkillLoadError(sourceDescription(), ex.getMessage(), ex)));
        }

        List<LoadedSkill> skills = new ArrayList<>();
        List<SkillLoadError> errors = new ArrayList<>();

        for (Path child : children) {
            String dirName = child.getFileName().toString();
            if (dirName.startsWith(".") || !Files.isDirectory(child)) {
                continue;
            }
            Path skillMd = child.resolve(SkillPaths.SKILL_FILE);
            if (!Files.isRegularFile(skillMd)) {
                continue;
            }
            try {
                LoadedSkill loaded = loadSingleSkillDir(child, dirName, skillMd);
                loadedDirectories.put(loaded.definition().metadata().name(), child.toRealPath());
                skills.add(loaded);
            } catch (Exception ex) {
                SkillException wrapped = ex instanceof SkillException se
                        ? se
                        : new SkillException("Failed to load skill from " + child + ": " + ex.getMessage(), ex);
                if (strict) {
                    throw wrapped;
                }
                errors.add(new SkillLoadError(child.toString(), wrapped.getMessage(), wrapped));
            }
        }

        return new LoadResult(skills, errors);
    }

    private LoadedSkill loadSingleSkillDir(Path skillDir, String dirName, Path skillMd) throws IOException {
        Path realRoot = skillDir.toRealPath();
        Path realSkillMd = skillMd.toRealPath();
        if (!realSkillMd.startsWith(realRoot) || !Files.isRegularFile(realSkillMd)) {
            throw new SkillException("SKILL.md escapes skill directory: " + skillMd);
        }

        String rawContent = Files.readString(realSkillMd, StandardCharsets.UTF_8);
        FrontmatterParser.ParsedSkill parsed = FrontmatterParser.parse(rawContent, "directory:" + realRoot);
        if (!dirName.equals(parsed.metadata().name())) {
            throw new SkillException("Skill directory name '" + dirName
                    + "' does not match frontmatter name '" + parsed.metadata().name() + "'");
        }

        List<SkillResource> resources = enumerateResources(skillDir, realRoot);
        SkillDefinition definition = new SkillDefinition(parsed.metadata(), parsed.body(), resources);
        return new DirectoryLoadedSkill(definition, skillDir, realRoot);
    }

    private static List<SkillResource> enumerateResources(Path skillDir, Path realRoot) throws IOException {
        List<SkillResource> resources = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(skillDir)) {
            List<Path> candidates = walk.toList();
            for (Path candidate : candidates) {
                if (candidate.equals(skillDir)) {
                    continue;
                }
                if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path relPath = skillDir.relativize(candidate);
                String relStr = toForwardSlash(relPath);
                if (SkillPaths.SKILL_FILE.equals(relStr)) {
                    continue;
                }
                Path realTarget;
                try {
                    realTarget = candidate.toRealPath();
                } catch (IOException brokenLink) {
                    continue;
                }
                if (!realTarget.startsWith(realRoot) || !Files.isRegularFile(realTarget)) {
                    continue;
                }
                long size = Files.size(realTarget);
                resources.add(new SkillResource(relStr, size));
            }
        }
        resources.sort(Comparator.comparing(SkillResource::relativePath));
        return resources;
    }

    private static String toForwardSlash(Path relative) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < relative.getNameCount(); i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(relative.getName(i));
        }
        return sb.toString();
    }

    private static byte[] readValidatedFile(Path skillDir, Path realRoot, String skillName, String normalizedRel, int maxBytes) {
        Path candidate = skillDir.resolve(normalizedRel);
        if (!Files.exists(candidate)) {
            throw new SkillException("Resource not found in skill '" + skillName + "': " + normalizedRel);
        }
        final Path realTarget;
        try {
            realTarget = candidate.toRealPath();
        } catch (IOException e) {
            throw new SkillException("Failed to resolve resource '" + normalizedRel + "' in skill '" + skillName + "'", e);
        }
        if (!realTarget.startsWith(realRoot) || !Files.isRegularFile(realTarget)) {
            throw new SkillException("Resource path escapes skill directory or is not a regular file: " + normalizedRel);
        }
        try {
            if (maxBytes > 0) {
                long fileSize = Files.size(realTarget);
                if (fileSize > maxBytes) {
                    throw new SkillException("Resource '" + normalizedRel + "' in skill '" + skillName
                            + "' exceeds maxResourceBytes (" + fileSize + " > " + maxBytes + ")");
                }
            }
            return Files.readAllBytes(realTarget);
        } catch (IOException e) {
            throw new SkillException("Failed to read resource '" + normalizedRel + "' in skill '" + skillName + "'", e);
        }
    }

    private record DirectoryLoadedSkill(
            SkillDefinition definition,
            Path skillDir,
            Path realRoot
    ) implements LoadedSkill {

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath) {
            return readValidatedFile(skillDir, realRoot, definition.metadata().name(), normalizedRelativePath, -1);
        }

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath, int maxBytes) {
            return readValidatedFile(skillDir, realRoot, definition.metadata().name(), normalizedRelativePath, maxBytes);
        }

        @Override
        public Map<String, byte[]> exportFiles() {
            Map<String, byte[]> files = new LinkedHashMap<>();
            files.put(SkillPaths.SKILL_FILE, readValidatedFile(skillDir, realRoot, definition.metadata().name(), SkillPaths.SKILL_FILE, -1));
            for (SkillResource res : definition.resources()) {
                files.put(res.relativePath(), readResourceBytes(res.relativePath()));
            }
            return Collections.unmodifiableMap(files);
        }

        @Override
        public Optional<Path> directory() {
            return Optional.of(realRoot);
        }
    }
}
