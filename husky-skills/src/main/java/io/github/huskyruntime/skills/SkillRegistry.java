package io.github.huskyruntime.skills;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe registry of {@code agentskills.io} skills supporting Last-Wins source precedence,
 * lock-free snapshot reads, {@link #reload()}, strict vs. lenient loading, and safe lazy resource access.
 */
public final class SkillRegistry {

    public static final int DEFAULT_MAX_RESOURCE_BYTES = 65_536;

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

    private final List<SkillSource> sources;
    private final boolean strict;
    private final int maxResourceBytes;
    private final ReentrantLock reloadLock = new ReentrantLock();
    private final AtomicReference<Snapshot> snapshotRef = new AtomicReference<>(Snapshot.EMPTY);

    private SkillRegistry(Builder builder) {
        this.sources = List.copyOf(builder.sources);
        this.strict = builder.strict;
        this.maxResourceBytes = builder.maxResourceBytes;
        reload();
    }

    public static Builder builder() {
        return new Builder();
    }

    public int maxResourceBytes() {
        return maxResourceBytes;
    }

    public List<SkillMetadata> listMetadata() {
        return snapshotRef.get().sortedMetadata();
    }

    public Optional<SkillMetadata> findMetadata(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        SkillSource.LoadedSkill loaded = snapshotRef.get().skillsByName().get(name);
        return loaded == null ? Optional.empty() : Optional.of(loaded.definition().metadata());
    }

    public Optional<SkillDefinition> loadDefinition(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        SkillSource.LoadedSkill loaded = snapshotRef.get().skillsByName().get(name);
        return loaded == null ? Optional.empty() : Optional.of(loaded.definition());
    }

    public Optional<Path> skillDirectory(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        SkillSource.LoadedSkill loaded = snapshotRef.get().skillsByName().get(name);
        return loaded == null ? Optional.empty() : loaded.directory();
    }

    public byte[] readResourceBytes(String skillName, String relativePath) {
        SkillSource.LoadedSkill loaded = requireLoadedSkill(skillName);
        String normalized = SkillPaths.validateResourceMapKey(relativePath);
        for (SkillResource res : loaded.definition().resources()) {
            if (res.relativePath().equals(normalized) && res.sizeBytes() > maxResourceBytes) {
                throw new SkillException("Resource '" + normalized + "' in skill '" + skillName
                        + "' exceeds maxResourceBytes (" + res.sizeBytes() + " > " + maxResourceBytes + ")");
            }
        }
        byte[] bytes = loaded.readResourceBytes(normalized, maxResourceBytes);
        if (bytes.length > maxResourceBytes) {
            throw new SkillException("Resource '" + normalized + "' in skill '" + skillName
                    + "' exceeds maxResourceBytes (" + bytes.length + " > " + maxResourceBytes + ")");
        }
        return bytes;
    }

    public String readResourceText(String skillName, String relativePath) {
        byte[] bytes = readResourceBytes(skillName, relativePath);
        for (byte b : bytes) {
            if (b == 0) {
                throw new SkillException("Resource '" + relativePath + "' in skill '" + skillName
                        + "' appears to be binary (contains null bytes)");
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new SkillException("Resource '" + relativePath + "' in skill '" + skillName
                    + "' is not valid UTF-8 text", e);
        }
    }

    public Map<String, byte[]> exportFiles(String skillName) {
        return requireLoadedSkill(skillName).exportFiles();
    }

    public Map<String, Map<String, byte[]>> exportAllFiles() {
        Map<String, SkillSource.LoadedSkill> skills = snapshotRef.get().skillsByName();
        Map<String, Map<String, byte[]>> exported = new LinkedHashMap<>();
        for (Map.Entry<String, SkillSource.LoadedSkill> entry : skills.entrySet()) {
            exported.put(entry.getKey(), entry.getValue().exportFiles());
        }
        return Collections.unmodifiableMap(exported);
    }

    public List<SkillLoadError> loadErrors() {
        return snapshotRef.get().errors();
    }

    public void reload() {
        reloadLock.lock();
        try {
            Map<String, SkillSource.LoadedSkill> merged = new TreeMap<>();
            List<SkillLoadError> errors = new ArrayList<>();

            for (SkillSource source : sources) {
                SkillSource.LoadResult result = source.load(strict);
                for (SkillLoadError err : result.errors()) {
                    log.warn("Failed to load skill from '{}': {}", err.source(), err.message());
                    errors.add(err);
                }
                for (SkillSource.LoadedSkill skill : result.skills()) {
                    String name = skill.definition().metadata().name();
                    merged.put(name, skill); // Last-Wins precedence
                }
            }

            List<SkillMetadata> metadataList = merged.values().stream()
                    .map(s -> s.definition().metadata())
                    .sorted(Comparator.comparing(SkillMetadata::name))
                    .toList();

            snapshotRef.set(new Snapshot(
                    Collections.unmodifiableMap(new LinkedHashMap<>(merged)),
                    metadataList,
                    List.copyOf(errors)
            ));
        } finally {
            reloadLock.unlock();
        }
    }

    private SkillSource.LoadedSkill requireLoadedSkill(String skillName) {
        if (skillName == null || skillName.isBlank()) {
            throw new SkillException("Skill name must not be blank");
        }
        SkillSource.LoadedSkill loaded = snapshotRef.get().skillsByName().get(skillName);
        if (loaded == null) {
            throw new SkillException("Unknown skill: '" + skillName + "'");
        }
        return loaded;
    }

    private record Snapshot(
            Map<String, SkillSource.LoadedSkill> skillsByName,
            List<SkillMetadata> sortedMetadata,
            List<SkillLoadError> errors
    ) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), List.of(), List.of());
    }

    public static final class Builder {
        private final List<SkillSource> sources = new ArrayList<>();
        private boolean strict = false;
        private int maxResourceBytes = DEFAULT_MAX_RESOURCE_BYTES;

        public Builder addSource(SkillSource source) {
            this.sources.add(Objects.requireNonNull(source, "source"));
            return this;
        }

        public Builder addDirectory(Path directory) {
            return addSource(DirectorySkillSource.of(directory));
        }

        public Builder addInMemory(InMemorySkillSource source) {
            return addSource(source);
        }

        public Builder addSkill(String rawSkillMd) {
            return addSource(InMemorySkillSource.of(rawSkillMd));
        }

        public Builder addSkill(String rawSkillMd, Map<String, String> textResources) {
            return addSource(InMemorySkillSource.of(rawSkillMd, textResources));
        }

        public Builder addClasspath(String resourcePrefix) {
            return addSource(ClasspathSkillSource.of(resourcePrefix));
        }

        public Builder addClasspath(ClassLoader classLoader, String resourcePrefix) {
            return addSource(ClasspathSkillSource.of(classLoader, resourcePrefix));
        }

        public Builder strict(boolean strict) {
            this.strict = strict;
            return this;
        }

        public Builder maxResourceBytes(int maxResourceBytes) {
            if (maxResourceBytes <= 0) {
                throw new IllegalArgumentException("maxResourceBytes must be > 0");
            }
            this.maxResourceBytes = maxResourceBytes;
            return this;
        }

        public SkillRegistry build() {
            return new SkillRegistry(this);
        }
    }
}
