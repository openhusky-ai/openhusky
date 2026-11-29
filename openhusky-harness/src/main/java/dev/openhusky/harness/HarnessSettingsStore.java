package dev.openhusky.harness;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.openhusky.ai.transport.ProviderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;

/**
 * Virtual-thread-safe persistent settings store ({@code studio-settings.json}) written atomically
 * with best-effort POSIX {@code 0600} file permissions.
 */
public final class HarnessSettingsStore {

    private static final Logger log = LoggerFactory.getLogger(HarnessSettingsStore.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final Set<PosixFilePermission> OWNER_READ_WRITE = PosixFilePermissions.fromString("rw-------");

    public static final int DEFAULT_MAX_STEPS_PER_TURN = 128;
    public static final int MIN_MAX_STEPS_PER_TURN = 1;
    public static final int MAX_MAX_STEPS_PER_TURN = 500;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelEntry(
            String id,
            String modelId,
            String displayName,
            int contextWindow,
            int maxOutputTokens,
            boolean vision,
            boolean reasoning,
            boolean toolCalling,
            boolean promptCaching,
            boolean enabled
    ) {
        public ModelEntry {
            id = nonBlank(id);
            modelId = nonBlank(modelId) != null ? nonBlank(modelId) : id;
            displayName = nonBlank(displayName) != null ? nonBlank(displayName) : id;
            contextWindow = contextWindow > 0 ? contextWindow : 128_000;
            maxOutputTokens = maxOutputTokens > 0 ? maxOutputTokens : 16_384;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProviderEntry(
            String id,
            String name,
            String protocol,
            String baseUrl,
            String apiKey,
            Map<String, String> defaultHeaders,
            boolean enabled,
            List<ModelEntry> models
    ) {
        public ProviderEntry {
            id = nonBlank(id);
            name = nonBlank(name) != null ? nonBlank(name) : id;
            protocol = nonBlank(protocol) != null ? nonBlank(protocol) : "OPENAI_CHAT_COMPLETIONS";
            baseUrl = trimTrailingSlashes(nonBlank(baseUrl));
            apiKey = nonBlank(apiKey);
            defaultHeaders = copyNonNullMap(defaultHeaders);
            models = models == null ? List.of() : List.copyOf(models);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WebSearchSettings(
            Boolean enabled,
            String deepseekApiKey,
            String deepseekBaseUrl
    ) {
        public WebSearchSettings {
            deepseekApiKey = nonBlank(deepseekApiKey);
            deepseekBaseUrl = trimTrailingSlashes(nonBlank(deepseekBaseUrl));
        }

        public static WebSearchSettings empty() {
            return new WebSearchSettings(null, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record McpOAuthEntry(
            String clientId,
            String clientSecret,
            List<String> scopes,
            String authorizationServerUrl
    ) {
        public McpOAuthEntry {
            clientId = nonBlank(clientId);
            clientSecret = nonBlank(clientSecret);
            scopes = scopes == null ? List.of() : scopes.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            authorizationServerUrl = trimTrailingSlashes(nonBlank(authorizationServerUrl));
        }

        public static McpOAuthEntry empty() {
            return new McpOAuthEntry(null, null, List.of(), null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record McpServerEntry(
            String name,
            String transport,
            boolean enabled,
            Integer timeoutSeconds,
            Boolean trustReadOnlyHint,
            String url,
            Map<String, String> headers,
            boolean oauthEnabled,
            McpOAuthEntry oauth,
            String command,
            List<String> args,
            Map<String, String> env,
            String workingDirectory
    ) {
        public McpServerEntry {
            name = nonBlank(name);
            transport = nonBlank(transport) != null ? nonBlank(transport) : "streamable-http";
            timeoutSeconds = (timeoutSeconds != null && timeoutSeconds > 0) ? timeoutSeconds : 30;
            trustReadOnlyHint = trustReadOnlyHint != null ? trustReadOnlyHint : Boolean.FALSE;
            url = nonBlank(url);
            headers = copyNonNullMap(headers);
            oauth = oauth == null ? McpOAuthEntry.empty() : oauth;
            command = nonBlank(command);
            args = args == null ? List.of() : args.stream()
                    .filter(Objects::nonNull)
                    .toList();
            env = copyNonNullMap(env);
            workingDirectory = nonBlank(workingDirectory);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HarnessSettings(
            List<ProviderEntry> providers,
            WebSearchSettings webSearch,
            List<McpServerEntry> mcpServers,
            Integer maxStepsPerTurn,
            List<String> disabledEnvProviders
    ) {
        public HarnessSettings {
            providers = providers == null ? List.of() : List.copyOf(providers);
            webSearch = webSearch == null ? WebSearchSettings.empty() : webSearch;
            mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
            maxStepsPerTurn = normalizeMaxStepsPerTurn(maxStepsPerTurn);
            disabledEnvProviders = normalizeStringList(disabledEnvProviders);
        }

        public HarnessSettings(
                List<ProviderEntry> providers,
                WebSearchSettings webSearch,
                List<McpServerEntry> mcpServers
        ) {
            this(providers, webSearch, mcpServers, DEFAULT_MAX_STEPS_PER_TURN, List.of());
        }

        public static HarnessSettings empty() {
            return new HarnessSettings(
                    List.of(),
                    WebSearchSettings.empty(),
                    List.of(),
                    DEFAULT_MAX_STEPS_PER_TURN,
                    List.of()
            );
        }
    }

    public static int normalizeMaxStepsPerTurn(Integer value) {
        if (value == null) {
            return DEFAULT_MAX_STEPS_PER_TURN;
        }
        return Math.max(MIN_MAX_STEPS_PER_TURN, Math.min(MAX_MAX_STEPS_PER_TURN, value));
    }

    private static List<String> normalizeStringList(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String item : raw) {
            String trimmed = nonBlank(item);
            if (trimmed != null) {
                dedup.add(trimmed);
            }
        }
        return dedup.isEmpty() ? List.of() : List.copyOf(new ArrayList<>(dedup));
    }

    private final Path settingsPath;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile HarnessSettings cached;

    public HarnessSettingsStore(Path settingsPath) {
        this.settingsPath = Objects.requireNonNull(settingsPath, "settingsPath").toAbsolutePath().normalize();
    }

    public Path settingsPath() {
        return settingsPath;
    }

    public HarnessSettings load() {
        HarnessSettings current = cached;
        if (current != null) {
            return current;
        }
        lock.lock();
        try {
            if (cached != null) {
                return cached;
            }
            HarnessSettings loaded = readFromDisk();
            cached = loaded;
            return loaded;
        } finally {
            lock.unlock();
        }
    }

    public HarnessSettings save(HarnessSettings settings) {
        Objects.requireNonNull(settings, "settings");
        lock.lock();
        try {
            writeAtomicRestricted(settingsPath, settings);
            cached = settings;
            return settings;
        } finally {
            lock.unlock();
        }
    }

    public HarnessSettings update(UnaryOperator<HarnessSettings> updater) {
        Objects.requireNonNull(updater, "updater");
        lock.lock();
        try {
            HarnessSettings current = cached != null ? cached : readFromDisk();
            HarnessSettings next = Objects.requireNonNull(updater.apply(current), "updated settings");
            writeAtomicRestricted(settingsPath, next);
            cached = next;
            return next;
        } finally {
            lock.unlock();
        }
    }

    public static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        String trimmed = secret.trim();
        if (trimmed.length() <= 6) {
            return "****";
        }
        int prefixLen = Math.min(3, Math.max(0, trimmed.length() - 4));
        return trimmed.substring(0, prefixLen) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    static void writeAtomicRestricted(Path target, Object value) {
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path dir = parent != null ? parent : Path.of(".");
            Path tmp = Files.createTempFile(dir, "." + target.getFileName() + "-", ".tmp");
            try {
                applyOwnerOnlyPermissions(tmp);
                String json = MAPPER.writeValueAsString(value);
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                applyOwnerOnlyPermissions(tmp);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                applyOwnerOnlyPermissions(target);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to persist " + target.getFileName(), e);
        }
    }

    static void applyOwnerOnlyPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, OWNER_READ_WRITE);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Best-effort on non-POSIX filesystems
        }
    }

    private HarnessSettings readFromDisk() {
        if (!Files.isRegularFile(settingsPath)) {
            return HarnessSettings.empty();
        }
        try {
            String raw = Files.readString(settingsPath, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return HarnessSettings.empty();
            }
            HarnessSettings parsed = MAPPER.readValue(raw, HarnessSettings.class);
            return parsed != null ? parsed : HarnessSettings.empty();
        } catch (Exception e) {
            log.warn("Failed to parse harness settings from {}: {}", settingsPath, e.getMessage());
            return HarnessSettings.empty();
        }
    }

    private static Map<String, String> copyNonNullMap(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                out.put(e.getKey().trim(), e.getValue());
            }
        }
        return Map.copyOf(out);
    }

    private static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String trimTrailingSlashes(String s) {
        if (s == null) {
            return null;
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }
}
