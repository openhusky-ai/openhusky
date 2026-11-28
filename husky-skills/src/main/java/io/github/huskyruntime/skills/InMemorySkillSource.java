package io.github.huskyruntime.skills;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * In-memory {@link SkillSource} for unit tests and enterprise apps loading dynamic SOP skills
 * from databases, configuration centers, or APIs without touching disk.
 */
public final class InMemorySkillSource implements SkillSource {

    private final List<Entry> entries;

    private InMemorySkillSource(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static InMemorySkillSource of(String rawSkillMd) {
        return builder().addSkill(rawSkillMd).build();
    }

    public static InMemorySkillSource of(String rawSkillMd, Map<String, String> textResources) {
        return builder().addSkill(rawSkillMd, textResources).build();
    }

    @Override
    public String sourceDescription() {
        return "in-memory";
    }

    @Override
    public LoadResult load(boolean strict) {
        List<LoadedSkill> skills = new ArrayList<>();
        List<SkillLoadError> errors = new ArrayList<>();

        for (Entry entry : entries) {
            try {
                skills.add(entry.materialize());
            } catch (Exception ex) {
                SkillException wrapped = ex instanceof SkillException se
                        ? se
                        : new SkillException("Failed to load in-memory skill: " + ex.getMessage(), ex);
                if (strict) {
                    throw wrapped;
                }
                errors.add(new SkillLoadError(sourceDescription(), wrapped.getMessage(), wrapped));
            }
        }
        return new LoadResult(skills, errors);
    }

    private sealed interface Entry permits RawEntry, PrebuiltEntry {
        LoadedSkill materialize();
    }

    private record RawEntry(String rawSkillMd, Map<String, byte[]> resources) implements Entry {
        @Override
        public LoadedSkill materialize() {
            FrontmatterParser.ParsedSkill parsed = FrontmatterParser.parse(rawSkillMd, "in-memory");
            byte[] skillMdBytes = rawSkillMd.getBytes(StandardCharsets.UTF_8);
            return toLoadedSkill(parsed.metadata(), parsed.body(), skillMdBytes, resources);
        }
    }

    private record PrebuiltEntry(SkillMetadata metadata, String body, Map<String, byte[]> resources) implements Entry {
        @Override
        public LoadedSkill materialize() {
            SkillMetadata effectiveMeta = "unknown".equals(metadata.sourceDescription())
                    ? new SkillMetadata(
                            metadata.name(),
                            metadata.description(),
                            metadata.license(),
                            metadata.compatibility(),
                            metadata.allowedTools(),
                            metadata.metadata(),
                            "in-memory")
                    : metadata;
            byte[] skillMdBytes = renderSkillMd(effectiveMeta, body).getBytes(StandardCharsets.UTF_8);
            return toLoadedSkill(effectiveMeta, body, skillMdBytes, resources);
        }
    }

    private static LoadedSkill toLoadedSkill(SkillMetadata metadata,
                                             String body,
                                             byte[] skillMdBytes,
                                             Map<String, byte[]> resources) {
        List<SkillResource> descriptors = resources.entrySet().stream()
                .map(e -> new SkillResource(e.getKey(), e.getValue().length))
                .toList();
        SkillDefinition definition = new SkillDefinition(metadata, body, descriptors);
        return new InMemoryLoadedSkill(definition, skillMdBytes, resources);
    }

    private static String renderSkillMd(SkillMetadata meta, String body) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("name: ").append(meta.name()).append('\n');
        sb.append("description: \"").append(escapeDoubleQuoted(meta.description())).append("\"\n");
        if (meta.license() != null) {
            sb.append("license: \"").append(escapeDoubleQuoted(meta.license())).append("\"\n");
        }
        if (meta.compatibility() != null) {
            sb.append("compatibility: \"").append(escapeDoubleQuoted(meta.compatibility())).append("\"\n");
        }
        if (!meta.allowedTools().isEmpty()) {
            sb.append("allowed-tools: ").append(String.join(" ", meta.allowedTools())).append('\n');
        }
        if (!meta.metadata().isEmpty()) {
            sb.append("metadata:\n");
            meta.metadata().forEach((k, v) ->
                    sb.append("  ").append(k).append(": \"").append(escapeDoubleQuoted(v)).append("\"\n"));
        }
        sb.append("---\n\n");
        if (body != null && !body.isEmpty()) {
            sb.append(body);
        }
        return sb.toString();
    }

    private static String escapeDoubleQuoted(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private record InMemoryLoadedSkill(
            SkillDefinition definition,
            byte[] skillMdBytes,
            Map<String, byte[]> resources
    ) implements LoadedSkill {

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath) {
            byte[] data = resources.get(normalizedRelativePath);
            if (data == null) {
                throw new SkillException("Resource not found in skill '"
                        + definition.metadata().name() + "': " + normalizedRelativePath);
            }
            return data.clone();
        }

        @Override
        public Map<String, byte[]> exportFiles() {
            Map<String, byte[]> files = new LinkedHashMap<>();
            files.put(SkillPaths.SKILL_FILE, skillMdBytes.clone());
            resources.forEach((k, v) -> files.put(k, v.clone()));
            return Collections.unmodifiableMap(files);
        }
    }

    public static final class Builder {
        private final List<Entry> entries = new ArrayList<>();

        public Builder addSkill(String rawSkillMd) {
            return addSkill(rawSkillMd, Map.of());
        }

        public Builder addSkill(String rawSkillMd, Map<String, String> textResources) {
            Objects.requireNonNull(rawSkillMd, "rawSkillMd");
            entries.add(new RawEntry(rawSkillMd, normalizeTextResources(textResources)));
            return this;
        }

        public Builder addSkillBytes(String rawSkillMd, Map<String, byte[]> binaryResources) {
            Objects.requireNonNull(rawSkillMd, "rawSkillMd");
            entries.add(new RawEntry(rawSkillMd, normalizeBinaryResources(binaryResources)));
            return this;
        }

        public Builder addSkill(SkillMetadata metadata, String body) {
            return addSkill(metadata, body, Map.of());
        }

        public Builder addSkill(SkillMetadata metadata, String body, Map<String, byte[]> resources) {
            Objects.requireNonNull(metadata, "metadata");
            entries.add(new PrebuiltEntry(metadata, body == null ? "" : body, normalizeBinaryResources(resources)));
            return this;
        }

        public Builder addSkillText(SkillMetadata metadata, String body, Map<String, String> textResources) {
            Objects.requireNonNull(metadata, "metadata");
            entries.add(new PrebuiltEntry(metadata, body == null ? "" : body, normalizeTextResources(textResources)));
            return this;
        }

        public InMemorySkillSource build() {
            return new InMemorySkillSource(entries);
        }

        private static Map<String, byte[]> normalizeTextResources(Map<String, String> raw) {
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            Map<String, byte[]> normalized = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : raw.entrySet()) {
                String path = SkillPaths.validateResourceMapKey(e.getKey());
                String content = Objects.requireNonNull(e.getValue(), "Resource value for '" + path + "' must not be null");
                normalized.put(path, content.getBytes(StandardCharsets.UTF_8));
            }
            return Map.copyOf(normalized);
        }

        private static Map<String, byte[]> normalizeBinaryResources(Map<String, byte[]> raw) {
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            Map<String, byte[]> normalized = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : raw.entrySet()) {
                String path = SkillPaths.validateResourceMapKey(e.getKey());
                byte[] bytes = Objects.requireNonNull(e.getValue(), "Resource bytes for '" + path + "' must not be null");
                normalized.put(path, bytes.clone());
            }
            return Map.copyOf(normalized);
        }
    }
}
