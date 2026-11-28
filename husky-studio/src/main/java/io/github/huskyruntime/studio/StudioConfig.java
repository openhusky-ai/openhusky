package io.github.huskyruntime.studio;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 3080;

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
        dbPath = (dbPath != null ? dbPath : workspaceDir.resolve(".husky/studio.db")).toAbsolutePath().normalize();
        skillsDirs = skillsDirs == null ? List.of() : skillsDirs.stream()
                .filter(Objects::nonNull)
                .map(p -> p.toAbsolutePath().normalize())
                .toList();
        mcpConfigPath = mcpConfigPath != null ? mcpConfigPath.toAbsolutePath().normalize() : null;
        webDir = webDir != null ? webDir.toAbsolutePath().normalize() : null;
        configMode = configMode == null ? StudioConfigMode.EDITABLE : configMode;
        settingsPath = (settingsPath != null
                ? settingsPath
                : workspaceDir.resolve(".husky/studio-settings.json")).toAbsolutePath().normalize();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static StudioConfig fromArgsAndEnv(String[] args, Map<String, String> env) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        Builder builder = builder();

        String envHost = nonBlank(safeEnv.get("HUSKY_STUDIO_HOST"));
        if (envHost != null) {
            builder.host(envHost);
        }
        String envPort = nonBlank(safeEnv.get("HUSKY_STUDIO_PORT"));
        if (envPort != null) {
            builder.port(parsePort(envPort));
        }
        String envWorkspace = nonBlank(safeEnv.get("HUSKY_STUDIO_WORKSPACE"));
        if (envWorkspace != null) {
            builder.workspaceDir(Path.of(envWorkspace));
        }
        String envDb = nonBlank(safeEnv.get("HUSKY_STUDIO_DB"));
        if (envDb != null) {
            builder.dbPath(Path.of(envDb));
        }
        String envSkills = nonBlank(safeEnv.get("HUSKY_STUDIO_SKILLS_DIR"));
        if (envSkills != null) {
            for (String part : envSkills.split(",")) {
                String trimmed = nonBlank(part);
                if (trimmed != null) {
                    builder.addSkillsDir(Path.of(trimmed));
                }
            }
        }
        String envMcp = nonBlank(safeEnv.get("HUSKY_STUDIO_MCP_CONFIG"));
        if (envMcp != null) {
            builder.mcpConfigPath(Path.of(envMcp));
        }
        String envWeb = nonBlank(safeEnv.get("HUSKY_STUDIO_WEB_DIR"));
        if (envWeb != null) {
            builder.webDir(Path.of(envWeb));
        }
        String envOsSandbox = nonBlank(safeEnv.get("HUSKY_STUDIO_OS_SANDBOX"));
        if (envOsSandbox != null) {
            builder.osSandbox(Boolean.parseBoolean(envOsSandbox));
        }
        String envConfigMode = nonBlank(safeEnv.get("HUSKY_STUDIO_CONFIG_MODE"));
        if (envConfigMode != null) {
            builder.configMode(StudioConfigMode.fromString(envConfigMode));
        }
        String envSettingsFile = nonBlank(safeEnv.get("HUSKY_STUDIO_SETTINGS_FILE"));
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
                    effectiveWorkspace = Files.createTempDirectory("husky-studio-workspace-");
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
