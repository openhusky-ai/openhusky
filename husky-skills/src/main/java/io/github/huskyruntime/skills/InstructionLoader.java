package io.github.huskyruntime.skills;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Hierarchical {@code AGENTS.md} instruction loader walking outer-to-inner from {@code rootDir}
 * down to {@code workingDir}, with optional global instruction files, {@code toRealPath()}
 * deduplication, and per-file / total byte budgets.
 */
public final class InstructionLoader {

    public static final int DEFAULT_MAX_FILE_BYTES = 32 * 1024;
    public static final int DEFAULT_MAX_TOTAL_BYTES = 64 * 1024;

    private final Path rootDir;
    private final Path workingDir;
    private final List<String> filenames;
    private final List<Path> globalFiles;
    private final int maxFileBytes;
    private final int maxTotalBytes;

    private InstructionLoader(Builder builder) {
        this.rootDir = builder.rootDir;
        this.workingDir = builder.workingDir;
        this.filenames = List.copyOf(builder.filenames);
        this.globalFiles = List.copyOf(builder.globalFiles);
        this.maxFileBytes = builder.maxFileBytes;
        this.maxTotalBytes = builder.maxTotalBytes;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static LoadedInstructions load(Path rootDir, Path workingDir) {
        return builder().rootDir(rootDir).workingDir(workingDir).build().load();
    }

    public record InstructionFile(Path path, String content, boolean truncated) {
        public InstructionFile {
            path = Objects.requireNonNull(path, "path");
            content = content == null ? "" : content;
        }
    }

    public record LoadedInstructions(List<InstructionFile> files, String combinedText) {
        public LoadedInstructions {
            files = files == null ? List.of() : List.copyOf(files);
            combinedText = combinedText == null ? "" : combinedText;
        }

        public boolean isEmpty() {
            return files.isEmpty();
        }
    }

    public LoadedInstructions load() {
        List<Path> candidates = new ArrayList<>();

        for (Path globalFile : globalFiles) {
            if (globalFile != null && Files.isRegularFile(globalFile)) {
                candidates.add(globalFile);
            }
        }

        for (Path dir : resolveOrderedDirectories()) {
            for (String filename : filenames) {
                Path candidate = dir.resolve(filename);
                if (Files.isRegularFile(candidate)) {
                    candidates.add(candidate);
                }
            }
        }

        Set<Path> seenRealPaths = new HashSet<>();
        List<InstructionFile> loadedFiles = new ArrayList<>();
        StringBuilder combined = new StringBuilder();
        int remainingTotal = maxTotalBytes;

        for (Path candidate : candidates) {
            if (remainingTotal <= 0) {
                break;
            }
            Path realPath;
            try {
                realPath = candidate.toRealPath();
            } catch (IOException e) {
                continue;
            }
            if (!seenRealPaths.add(realPath)) {
                continue;
            }
            if (!Files.isRegularFile(realPath)) {
                continue;
            }

            byte[] rawBytes;
            try {
                rawBytes = Files.readAllBytes(realPath);
            } catch (IOException e) {
                continue;
            }

            int allowedBytes = Math.min(maxFileBytes, remainingTotal);
            boolean truncated = rawBytes.length > allowedBytes;
            String text;
            if (!truncated) {
                text = new String(rawBytes, StandardCharsets.UTF_8);
                remainingTotal -= rawBytes.length;
            } else {
                int cut = utf8SafePrefixLength(rawBytes, allowedBytes);
                String prefix = new String(rawBytes, 0, cut, StandardCharsets.UTF_8);
                text = prefix + "\n... [truncated: exceeded instruction budget (" + rawBytes.length
                        + " bytes > " + allowedBytes + " bytes limit)]";
                remainingTotal -= cut;
            }

            loadedFiles.add(new InstructionFile(realPath, text, truncated));
            if (!combined.isEmpty()) {
                combined.append("\n\n");
            }
            combined.append("<!-- instructions: ").append(realPath).append(" -->\n").append(text);
        }

        return new LoadedInstructions(loadedFiles, combined.toString());
    }

    private List<Path> resolveOrderedDirectories() {
        Path normRoot = normalizeDir(rootDir);
        Path normWork = normalizeDir(workingDir);

        if (normRoot == null && normWork == null) {
            return List.of();
        }
        if (normRoot == null) {
            return Files.isDirectory(normWork) ? List.of(normWork) : List.of();
        }
        if (normWork == null) {
            return Files.isDirectory(normRoot) ? List.of(normRoot) : List.of();
        }
        if (!normWork.startsWith(normRoot)) {
            return Files.isDirectory(normWork) ? List.of(normWork) : List.of();
        }

        List<Path> dirs = new ArrayList<>();
        if (Files.isDirectory(normRoot)) {
            dirs.add(normRoot);
        }
        Path relative = normRoot.relativize(normWork);
        Path current = normRoot;
        if (!(relative.getNameCount() == 1 && relative.getName(0).toString().isEmpty())) {
            for (int i = 0; i < relative.getNameCount(); i++) {
                current = current.resolve(relative.getName(i));
                if (Files.isDirectory(current)) {
                    dirs.add(current);
                }
            }
        }
        return dirs;
    }

    private static Path normalizeDir(Path dir) {
        if (dir == null) {
            return null;
        }
        if (Files.exists(dir)) {
            try {
                return dir.toRealPath();
            } catch (IOException ignored) {
                // Fall through to normalized absolute path.
            }
        }
        return dir.toAbsolutePath().normalize();
    }

    private static int utf8SafePrefixLength(byte[] bytes, int maxBytes) {
        int cut = Math.min(maxBytes, bytes.length);
        if (cut == bytes.length || cut <= 0) {
            return Math.max(0, cut);
        }
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--;
        }
        return cut;
    }

    public static final class Builder {
        private Path rootDir;
        private Path workingDir;
        private List<String> filenames = List.of("AGENTS.md");
        private final List<Path> globalFiles = new ArrayList<>();
        private int maxFileBytes = DEFAULT_MAX_FILE_BYTES;
        private int maxTotalBytes = DEFAULT_MAX_TOTAL_BYTES;

        public Builder rootDir(Path rootDir) {
            this.rootDir = rootDir;
            return this;
        }

        public Builder workingDir(Path workingDir) {
            this.workingDir = workingDir;
            return this;
        }

        public Builder filenames(List<String> filenames) {
            if (filenames == null || filenames.isEmpty()) {
                throw new IllegalArgumentException("filenames must not be empty");
            }
            this.filenames = filenames.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (this.filenames.isEmpty()) {
                throw new IllegalArgumentException("filenames must not be empty");
            }
            return this;
        }

        public Builder filenames(String... filenames) {
            return filenames(filenames == null ? List.of() : List.of(filenames));
        }

        public Builder globalFiles(List<Path> globalFiles) {
            this.globalFiles.clear();
            if (globalFiles != null) {
                globalFiles.stream().filter(Objects::nonNull).forEach(this.globalFiles::add);
            }
            return this;
        }

        public Builder addGlobalFile(Path globalFile) {
            if (globalFile != null) {
                this.globalFiles.add(globalFile);
            }
            return this;
        }

        public Builder maxFileBytes(int maxFileBytes) {
            if (maxFileBytes <= 0) {
                throw new IllegalArgumentException("maxFileBytes must be > 0");
            }
            this.maxFileBytes = maxFileBytes;
            return this;
        }

        public Builder maxTotalBytes(int maxTotalBytes) {
            if (maxTotalBytes <= 0) {
                throw new IllegalArgumentException("maxTotalBytes must be > 0");
            }
            this.maxTotalBytes = maxTotalBytes;
            return this;
        }

        public InstructionLoader build() {
            return new InstructionLoader(this);
        }
    }
}
