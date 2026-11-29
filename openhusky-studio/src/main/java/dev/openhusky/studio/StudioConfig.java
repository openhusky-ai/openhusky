package dev.openhusky.studio;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable runtime configuration for {@link StudioServer} and {@link StudioMain}.
 */
public record StudioConfig(
        String host,
        int port,
        Path workspaceDir,
        Path dbPath,
        List<Path> skillsDirs,
        Path mcpConfigPath,
        Path webDir,
        boolean osSandbox,
        StudioConfigMode configMode,
        Path settingsPath
) {
    private static final Logger log = LoggerFactory.getLogger(StudioConfig.class);

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 3080;
    public static final String DATA_DIR_NAME = ".openhusky";
    private static final String LEGACY_DATA_DIR_NAME = "." + "husky";

    public StudioConfig(
            String host,
            int port,
            Path workspaceDir,
            Path dbPath,
            List<Path> skillsDirs,
            Path mcpConfigPath,
            Path webDir,
            boolean osSandbox
    ) {
        this(host, port, workspaceDir, dbPath, skillsDirs, mcpConfigPath, webDir, osSandbox,
                StudioConfigMode.EDITABLE, null);
    }

    public StudioConfig {
        host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535, got: " + port);
        }
        workspaceDir = Objects.requireNonNull(workspaceDir, "workspaceDir").toAbsolutePath().normalize();
        dbPath = (dbPath != null ? dbPath : workspaceDir.resolve(DATA_DIR_NAME + "/studio.db")).toAbsolutePath().normalize();
        skillsDirs = skillsDirs == null ? List.of() : skillsDirs.stream()
                .filter(Objects::nonNull)
                .map(p -> p.toAbsolutePath().normalize())
                .toList();
        mcpConfigPath = mcpConfigPath != null ? mcpConfigPath.toAbsolutePath().normalize() : null;
        webDir = webDir != null ? webDir.toAbsolutePath().normalize() : null;
        configMode = configMode == null ? StudioConfigMode.EDITABLE : configMode;
        settingsPath = (settingsPath != null
                ? settingsPath
                : workspaceDir.resolve(DATA_DIR_NAME + "/studio-settings.json")).toAbsolutePath().normalize();
    }

    /**
     * One-time automatic migration from legacy {@code .husky/} data directory to {@code .openhusky/}.
     * Safe and idempotent: runs only when {@code .openhusky/} does not yet exist and the legacy
     * directory exists. Falls back to recursive copy on cross-device moves, preserving the legacy
     * directory untouched as backup.
     */
    public static boolean migrateLegacyDataDirIfNeeded(Path workspaceDir) {
        if (workspaceDir == null) {
            return false;
        }
        Path normalized = workspaceDir.toAbsolutePath().normalize();
        Path newDir = normalized.resolve(DATA_DIR_NAME);
        Path legacyDir = normalized.resolve(LEGACY_DATA_DIR_NAME);
        if (Files.exists(newDir) || !Files.isDirectory(legacyDir)) {
            return false;
        }
        try {
            Files.move(legacyDir, newDir);
            log.info("Migrated legacy data directory {} -> {}", legacyDir, newDir);
            return true;
        } catch (IOException moveEx) {
            log.warn("Atomic move {} -> {} failed ({}); falling back to recursive copy",
                    legacyDir, newDir, moveEx.getMessage());
            try {
                copyDirectoryRecursively(legacyDir, newDir);
                log.info("Copied legacy data directory {} -> {} (legacy directory preserved as backup)",
                        legacyDir, newDir);
                return true;
            } catch (IOException copyEx) {
                log.error("Failed to migrate legacy data directory {} -> {}: {}",
                        legacyDir, newDir, copyEx.getMessage(), copyEx);
                return false;
            }
        }
    }

    private static void copyDirectoryRecursively(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, target.resolve(source.relativize(file)), StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static Builder builder() {
        return new Builder();
    }

    public static StudioConfig fromArgsAndEnv(String[] args, Map<String, String> env) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        Builder builder = builder();

        String envHost = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_HOST");
        if (envHost != null) {
            builder.host(envHost);
        }
        String envPort = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_PORT");
        if (envPort != null) {
            builder.port(parsePort(envPort));
        }
        String envWorkspace = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_WORKSPACE");
        if (envWorkspace != null) {
            builder.workspaceDir(Path.of(envWorkspace));
        }
        String envDb = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_DB");
        if (envDb != null) {
            builder.dbPath(Path.of(envDb));
        }
        String envSkills = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_SKILLS_DIR");
        if (envSkills != null) {
            for (String part : envSkills.split(",")) {
                String trimmed = nonBlank(part);
                if (trimmed != null) {
                    builder.addSkillsDir(Path.of(trimmed));
                }
            }
        }
        String envMcp = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_MCP_CONFIG");
        if (envMcp != null) {
            builder.mcpConfigPath(Path.of(envMcp));
        }
        String envWeb = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_WEB_DIR");
        if (envWeb != null) {
            builder.webDir(Path.of(envWeb));
        }
        String envOsSandbox = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_OS_SANDBOX");
        if (envOsSandbox != null) {
            builder.osSandbox(Boolean.parseBoolean(envOsSandbox));
        }
        String envConfigMode = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_CONFIG_MODE");
        if (envConfigMode != null) {
            builder.configMode(StudioConfigMode.fromString(envConfigMode));
        }
        String envSettingsFile = resolveEnv(safeEnv, "OPENHUSKY_STUDIO_SETTINGS_FILE");
        if (envSettingsFile != null) {
            builder.settingsPath(Path.of(envSettingsFile));
        }

        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg == null || arg.isBlank()) {
                    continue;
                }
                String flag = arg;
                String inlineValue = null;
                int eq = arg.indexOf('=');
                if (eq > 0 && arg.startsWith("--")) {
                    flag = arg.substring(0, eq);
                    inlineValue = arg.substring(eq + 1);
                }
                switch (flag) {
                    case "--host" -> builder.host(nextValue(flag, inlineValue, args, ++i));
                    case "--port" -> builder.port(parsePort(nextValue(flag, inlineValue, args, ++i)));
                    case "--workspace" -> builder.workspaceDir(Path.of(nextValue(flag, inlineValue, args, ++i)));
                    case "--db" -> builder.dbPath(Path.of(nextValue(flag, inlineValue, args, ++i)));
                    case "--skills-dir" -> builder.addSkillsDir(Path.of(nextValue(flag, inlineValue, args, ++i)));
                    case "--mcp-config" -> builder.mcpConfigPath(Path.of(nextValue(flag, inlineValue, args, ++i)));
                    case "--web-dir" -> builder.webDir(Path.of(nextValue(flag, inlineValue, args, ++i)));
                    case "--os-sandbox" -> {
                        if (inlineValue != null) {
                            builder.osSandbox(Boolean.parseBoolean(inlineValue));
                        } else {
                            builder.osSandbox(true);
                        }
                    }
                    case "--config-mode" ->
                            builder.configMode(StudioConfigMode.fromString(nextValue(flag, inlineValue, args, ++i)));
                    case "--readonly-config" -> {
                        boolean ro = inlineValue == null || Boolean.parseBoolean(inlineValue);
                        builder.configMode(ro ? StudioConfigMode.READONLY : StudioConfigMode.EDITABLE);
                    }
                    case "--settings-file" -> builder.settingsPath(Path.of(nextValue(flag, inlineValue, args, ++i)));
                    default -> throw new IllegalArgumentException("Unknown CLI option: " + arg);
                }
                if (inlineValue != null && !"--os-sandbox".equals(flag) && !"--readonly-config".equals(flag)) {
                    i--;
                }
            }
        }
        return builder.build();
    }

    private static String nextValue(String flag, String inlineValue, String[] args, int valueIndex) {
        if (inlineValue != null) {
            return inlineValue;
        }
        if (valueIndex >= args.length || args[valueIndex] == null) {
            throw new IllegalArgumentException("Missing value for CLI flag: " + flag);
        }
        return args[valueIndex];
    }

    private static int parsePort(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port: " + raw, e);
        }
    }

    private static String resolveEnv(Map<String, String> env, String openHuskyName) {
        String primary = nonBlank(env.get(openHuskyName));
        if (primary != null) {
            return primary;
        }
        if (openHuskyName.startsWith("OPENHUSKY_")) {
            String legacyName = openHuskyName.substring("OPEN".length());
            String legacy = nonBlank(env.get(legacyName));
            if (legacy != null) {
                log.warn("Environment variable {} is deprecated; please migrate to {}", legacyName, openHuskyName);
                return legacy;
            }
        }
        return null;
    }

    private static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    public static final class Builder {
        private String host = DEFAULT_HOST;
        private int port = DEFAULT_PORT;
        private Path workspaceDir;
        private Path dbPath;
        private final List<Path> skillsDirs = new ArrayList<>();
        private Path mcpConfigPath;
        private Path webDir;
        private boolean osSandbox = false;
        private StudioConfigMode configMode = StudioConfigMode.EDITABLE;
        private Path settingsPath;

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder workspaceDir(Path workspaceDir) {
            this.workspaceDir = workspaceDir;
            return this;
        }

        public Builder dbPath(Path dbPath) {
            this.dbPath = dbPath;
            return this;
        }

        public Builder skillsDir(Path skillsDir) {
            this.skillsDirs.clear();
            if (skillsDir != null) {
                this.skillsDirs.add(skillsDir);
            }
            return this;
        }

        public Builder addSkillsDir(Path skillsDir) {
            if (skillsDir != null) {
                this.skillsDirs.add(skillsDir);
            }
            return this;
        }

        public Builder mcpConfigPath(Path mcpConfigPath) {
            this.mcpConfigPath = mcpConfigPath;
            return this;
        }

        public Builder webDir(Path webDir) {
            this.webDir = webDir;
            return this;
        }

        public Builder osSandbox(boolean osSandbox) {
            this.osSandbox = osSandbox;
            return this;
        }

        public Builder configMode(StudioConfigMode configMode) {
            this.configMode = configMode == null ? StudioConfigMode.EDITABLE : configMode;
            return this;
        }

        public Builder settingsPath(Path settingsPath) {
            this.settingsPath = settingsPath;
            return this;
        }

        public StudioConfig build() {
            Path effectiveWorkspace = workspaceDir;
            if (effectiveWorkspace == null) {
                try {
                    effectiveWorkspace = Files.createTempDirectory("openhusky-studio-workspace-");
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to create temporary workspace directory", e);
                }
            } else {
                try {
                    Files.createDirectories(effectiveWorkspace);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to create workspace directory: " + effectiveWorkspace, e);
                }
            }
            return new StudioConfig(
                    host,
                    port,
                    effectiveWorkspace,
                    dbPath,
                    skillsDirs,
                    mcpConfigPath,
                    webDir,
                    osSandbox,
                    configMode,
                    settingsPath
            );
        }
    }
}
