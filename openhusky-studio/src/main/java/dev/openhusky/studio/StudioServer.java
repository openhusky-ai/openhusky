package dev.openhusky.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.mcp.McpServerConfig;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import dev.openhusky.skills.SkillDefinition;
import dev.openhusky.skills.SkillException;
import dev.openhusky.skills.SkillLoadError;
import dev.openhusky.skills.SkillMetadata;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure JDK 21 HTTP + Virtual-Thread workbench daemon serving:
 * <ul>
 *   <li>{@code /ag-ui/*} via {@link AgUiJdkHttpHandler}</li>
 *   <li>{@code /api/*} REST endpoints for sessions, models, permissions, workspace, skills, settings, and MCP OAuth 2.1</li>
 *   <li>{@code /*} static React SPA assets from {@code --web-dir} or {@code classpath:/static/}</li>
 * </ul>
 */
public final class StudioServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StudioServer.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final int MAX_FILE_PREVIEW_BYTES = 64 * 1024;
    private static final String READONLY_ERROR = "Configuration is locked in read-only demo mode";

    private final StudioConfig config;
    private final StudioModelRegistry modelRegistry;
    private final SqliteSessionStore sessionStore;
    private final AgUiApprovalBroker approvalBroker;
    private final StudioSettingsStore settingsStore;
    private final StudioMcpOAuthManager oauthManager;
    private final DeepSeekWebTools envDefaultWebTools;
    private final StudioProfiles profiles;
    private final StudioSessionManager sessionManager;
    private final AgUiRunner agUiRunner;
    private final HttpServer httpServer;
    private final ExecutorService executor;

    private StudioServer(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            SqliteSessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            StudioSettingsStore settingsStore,
            StudioMcpOAuthManager oauthManager,
            DeepSeekWebTools envDefaultWebTools,
            StudioProfiles profiles,
            StudioSessionManager sessionManager,
            AgUiRunner agUiRunner,
            HttpServer httpServer,
            ExecutorService executor
    ) {
        this.config = config;
        this.modelRegistry = modelRegistry;
        this.sessionStore = sessionStore;
        this.approvalBroker = approvalBroker;
        this.settingsStore = settingsStore;
        this.oauthManager = oauthManager;
        this.envDefaultWebTools = envDefaultWebTools;
        this.profiles = profiles;
        this.sessionManager = sessionManager;
        this.agUiRunner = agUiRunner;
        this.httpServer = httpServer;
        this.executor = executor;
    }

    public static StudioServer start(StudioConfig config) throws IOException {
        return start(config, StudioModelRegistry.fromEnvironment(), DeepSeekWebTools.fromEnvironment());
    }

    public static StudioServer start(StudioConfig config, StudioModelRegistry modelRegistry) throws IOException {
        return start(config, modelRegistry, DeepSeekWebTools.fromEnvironment());
    }

    public static StudioServer start(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            DeepSeekWebTools deepSeekWebTools
    ) throws IOException {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(modelRegistry, "modelRegistry");
        StudioConfig.migrateLegacyDataDirIfNeeded(config.workspaceDir());
        DeepSeekWebTools envWeb = deepSeekWebTools != null ? deepSeekWebTools : DeepSeekWebTools.fromEnvironment();

        StudioSettingsStore settingsStore = new StudioSettingsStore(config.settingsPath());
        StudioSettingsStore.StudioSettings initialSettings = settingsStore.load();
        StudioMcpOAuthManager oauthManager = new StudioMcpOAuthManager(
                config.settingsPath().resolveSibling("studio-oauth-tokens.json"));

        modelRegistry.applyCustomProviders(initialSettings.providers(), initialSettings.disabledEnvProviders());

        DeepSeekWebTools effectiveWeb = resolveEffectiveWebTools(envWeb, initialSettings.webSearch());
        SqliteSessionStore sessionStore = SqliteSessionStore.open(config.dbPath());
        AgUiApprovalBroker approvalBroker = new AgUiApprovalBroker(Duration.ofMinutes(10));
        StudioProfiles profiles = StudioProfiles.create(
                config,
                modelRegistry,
                sessionStore,
                approvalBroker,
                effectiveWeb,
                initialSettings.maxStepsPerTurn()
        );
        StudioSessionManager sessionManager = new StudioSessionManager(sessionStore, profiles, modelRegistry);

        if (!initialSettings.mcpServers().isEmpty() || !profiles.fileMcpConfigs().isEmpty()) {
            reloadRuntimeConfig(profiles, sessionManager, oauthManager, effectiveWeb, initialSettings);
        }

        StudioProfiles.ProfileDescriptor defaultProfile = profiles.require(StudioProfiles.CODING_OPS);
        AgUiRunner runner = AgUiRunner.builder(defaultProfile.runtime())
                .approvalBroker(approvalBroker)
                .sessionResolver(sessionManager::resolveForAgUiRun)
                .build();
        sessionManager.attachRunner(runner);

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 0);
        httpServer.setExecutor(executor);
        httpServer.createContext("/ag-ui", AgUiJdkHttpHandler.builder(runner).corsAllowOrigin("*").build());

        StudioServer studio = new StudioServer(
                config,
                modelRegistry,
                sessionStore,
                approvalBroker,
                settingsStore,
                oauthManager,
                envWeb,
                profiles,
                sessionManager,
                runner,
                httpServer,
                executor
        );
        httpServer.createContext("/api", studio.new ApiHandler());
        httpServer.createContext("/", studio.new StaticHandler());
        httpServer.start();

        log.info("OpenHusky Studio listening on http://{}:{} (workspace={}, defaultModel={}, configMode={})",
                config.host(), studio.port(), config.workspaceDir(), modelRegistry.defaultModelId(),
                config.configMode().id());
        return studio;
    }

    public int port() {
        return httpServer.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://" + config.host() + ":" + port();
    }

    public StudioConfig config() {
        return config;
    }

    public StudioSessionManager sessionManager() {
        return sessionManager;
    }

    public AgUiRunner agUiRunner() {
        return agUiRunner;
    }

    public AgUiApprovalBroker approvalBroker() {
        return approvalBroker;
    }

    @Override
    public void close() {
        try {
            httpServer.stop(0);
        } finally {
            try {
                profiles.close();
            } finally {
                try {
                    sessionStore.close();
                } finally {
                    executor.close();
                }
            }
        }
    }

    private static DeepSeekWebTools resolveEffectiveWebTools(
            DeepSeekWebTools envDefault,
            StudioSettingsStore.WebSearchSettings ui
    ) {
        if (ui == null) {
            return envDefault;
        }
        String key = ui.deepseekApiKey() != null ? ui.deepseekApiKey() : envDefault.rawApiKey();
        String base = ui.deepseekBaseUrl() != null ? ui.deepseekBaseUrl() : envDefault.baseUrl();
        boolean enabled = ui.enabled() != null ? ui.enabled() : (key != null);
        return DeepSeekWebTools.of(key, base, enabled);
    }

    private static void reloadRuntimeConfig(
            StudioProfiles profiles,
            StudioSessionManager sessionManager,
            StudioMcpOAuthManager oauthManager,
            DeepSeekWebTools effectiveWeb,
            StudioSettingsStore.StudioSettings settings
    ) {
        List<McpServerConfig> uiConfigs = new ArrayList<>();
        Map<String, StudioSettingsStore.McpServerEntry> uiMeta = new LinkedHashMap<>();
        for (StudioSettingsStore.McpServerEntry entry : settings.mcpServers()) {
            if (entry == null || entry.name() == null) {
                continue;
            }
            uiMeta.put(entry.name(), entry);
            if (entry.enabled()) {
                try {
                    uiConfigs.add(StudioProfiles.toMcpServerConfig(entry));
                } catch (IllegalArgumentException e) {
                    log.warn("Skipping invalid UI MCP server '{}': {}", entry.name(), e.getMessage());
                }
            }
        }
        profiles.reloadDynamicConfig(
                effectiveWeb,
                uiConfigs,
                uiMeta,
                oauthManager,
                httpCfg -> oauthManager.authProviderFor(httpCfg.name()),
                settings.maxStepsPerTurn(),
                sessionManager::invalidateIdleHandles
        );
    }

    private void reloadAllFromSettings(StudioSettingsStore.StudioSettings settings) {
        modelRegistry.applyCustomProviders(settings.providers(), settings.disabledEnvProviders());
        DeepSeekWebTools effectiveWeb = resolveEffectiveWebTools(envDefaultWebTools, settings.webSearch());
        reloadRuntimeConfig(profiles, sessionManager, oauthManager, effectiveWeb, settings);
    }

    private final class ApiHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if ("OPTIONS".equals(method)) {
                applyCors(exchange.getResponseHeaders());
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String rel = path.startsWith("/api") ? path.substring("/api".length()) : path;
            if (rel.endsWith("/") && rel.length() > 1) {
                rel = rel.substring(0, rel.length() - 1);
            }
            Map<String, String> query = parseQueryParams(exchange.getRequestURI().getRawQuery());

            try {
                routeApi(exchange, method, rel, query);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("error", e.getMessage()));
            } catch (IllegalStateException e) {
                sendJson(exchange, 409, Map.of("error", e.getMessage()));
            } catch (SessionException e) {
                sendJson(exchange, 400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                log.warn("API error on {} {}: {}", method, path, e.getMessage(), e);
                sendJson(exchange, 500, Map.of("error", e.getMessage() != null ? e.getMessage() : "Internal server error"));
            }
        }

        private void routeApi(HttpExchange exchange, String method, String rel, Map<String, String> query)
                throws IOException {
            if ("/meta".equals(rel) && "GET".equals(method)) {
                handleGetMeta(exchange);
                return;
            }
            if ("/deepseek/balance".equals(rel) && "GET".equals(method)) {
                sendJson(exchange, 200, profiles.deepSeekWebTools().fetchBalance());
                return;
            }
            if ("/settings".equals(rel) && "GET".equals(method)) {
                handleGetSettings(exchange);
                return;
            }
            if (rel.startsWith("/settings/")) {
                handleSettingsSubroute(exchange, method, rel.substring("/settings/".length()));
                return;
            }
            if (rel.startsWith("/mcp/oauth/")) {
                handleMcpOAuthSubroute(exchange, method, rel.substring("/mcp/oauth/".length()), query);
                return;
            }
            if ("/sessions".equals(rel)) {
                if ("GET".equals(method)) {
                    String q = query.get("q");
                    int limit = parseIntOrDefault(query.get("limit"), 50);
                    sendJson(exchange, 200, Map.of("sessions", sessionManager.listSessions(q, limit)));
                    return;
                }
                if ("POST".equals(method)) {
                    handleCreateSession(exchange);
                    return;
                }
                sendMethodNotAllowed(exchange, "GET, POST, OPTIONS");
                return;
            }
            if (rel.startsWith("/sessions/")) {
                handleSessionSubroute(exchange, method, rel.substring("/sessions/".length()));
                return;
            }
            if ("/workspace/files".equals(rel) && "GET".equals(method)) {
                handleListWorkspaceFiles(exchange, query.get("path"));
                return;
            }
            if ("/workspace/file".equals(rel) && "GET".equals(method)) {
                handleReadWorkspaceFile(exchange, query.get("path"));
                return;
            }
            if ("/skills/reload".equals(rel) && "POST".equals(method)) {
                handleReloadSkills(exchange);
                return;
            }
            if (rel.startsWith("/skills/")) {
                handleGetSkill(exchange, method, rel.substring("/skills/".length()), query);
                return;
            }
            sendJson(exchange, 404, Map.of("error", "Not Found: /api" + rel));
        }

        private void handleGetMeta(HttpExchange exchange) throws IOException {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("name", "openhusky-studio");
            meta.put("version", "0.1.0-SNAPSHOT");
            meta.put("configMode", config.configMode().id());
            meta.put("workspaceDir", config.workspaceDir().toString());
            meta.put("osSandboxEnabled", config.osSandbox());
            meta.put("osSandboxCapability", profiles.osSandboxCapability().name());
            meta.put("webToolsEnabled", profiles.deepSeekWebTools().isConfigured());
            meta.put("maxStepsPerTurn", profiles.maxStepsPerTurn());
            meta.put("defaultProfileId", StudioProfiles.CODING_OPS);
            meta.put("defaultModelId", modelRegistry.defaultModelId());

            List<Map<String, Object>> modelDtos = new ArrayList<>();
            for (StudioModelRegistry.RegisteredModel rm : modelRegistry.list()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rm.spec().id());
                m.put("provider", rm.spec().provider());
                m.put("providerId", rm.spec().provider());
                m.put("protocol", rm.spec().protocol().name());
                m.put("displayName", rm.displayName());
                m.put("source", rm.source());
                m.put("contextWindow", rm.spec().contextWindow());
                m.put("maxOutputTokens", rm.spec().maxOutputTokens());
                m.put("live", rm.live());
                m.put("capabilities", rm.spec().capabilities());
                modelDtos.add(m);
            }
            meta.put("models", modelDtos);

            List<Map<String, Object>> profileDtos = new ArrayList<>();
            Map<String, Object> skillsByProfile = new LinkedHashMap<>();
            for (StudioProfiles.ProfileDescriptor pd : profiles.list()) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("id", pd.id());
                p.put("name", pd.name());
                p.put("description", pd.description());
                p.put("defaultPermissionMode", pd.defaultPermissionMode().id());
                p.put("tools", pd.runtime().tools().values().stream()
                        .map(t -> Map.of(
                                "name", t.spec().name(),
                                "description", t.spec().description(),
                                "readOnly", t.readOnly(),
                                "executionMode", t.executionMode().name()))
                        .toList());
                p.put("starterPrompts", pd.starterPrompts());
                profileDtos.add(p);
                skillsByProfile.put(pd.id(), encodeSkillsMetadata(pd.skillRegistry()));
            }
            meta.put("profiles", profileDtos);
            meta.put("skills", skillsByProfile);

            List<Map<String, Object>> modeDtos = new ArrayList<>();
            for (StudioPermissionMode mode : StudioPermissionMode.values()) {
                modeDtos.add(Map.of(
                        "id", mode.id(),
                        "label", mode.label(),
                        "description", mode.description()
                ));
            }
            meta.put("permissionModes", modeDtos);

            meta.put("mcpTools", profiles.mcpTools().stream()
                    .map(t -> Map.of(
                            "name", t.spec().name(),
                            "description", t.spec().description(),
                            "readOnly", t.readOnly()))
                    .toList());
            meta.put("mcpServers", encodeMcpServerStatuses());

            sendJson(exchange, 200, meta);
        }

        private void handleGetSettings(HttpExchange exchange) throws IOException {
            StudioSettingsStore.StudioSettings settings = settingsStore.load();
            sendJson(exchange, 200, buildSettingsPayload(settings));
        }

        private void handleSettingsSubroute(HttpExchange exchange, String method, String tail) throws IOException {
            if (!"GET".equals(method) && config.configMode() == StudioConfigMode.READONLY) {
                sendJson(exchange, 403, Map.of("error", READONLY_ERROR));
                return;
            }

            if ("agent".equals(tail)) {
                if (!"PUT".equals(method)) {
                    sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleUpdateAgentSettings(exchange, body);
                return;
            }

            if ("env-providers".equals(tail)) {
                if (!"PUT".equals(method)) {
                    sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleUpdateEnvProviders(exchange, body);
                return;
            }

            if (tail.startsWith("env-providers/")) {
                String sub = tail.substring("env-providers/".length());
                if (sub.endsWith("/toggle")) {
                    if (!"POST".equals(method)) {
                        sendMethodNotAllowed(exchange, "POST, OPTIONS");
                        return;
                    }
                    String id = urlDecode(sub.substring(0, sub.length() - "/toggle".length()));
                    JsonNode body = readOptionalJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    handleToggleEnvProvider(exchange, id, body);
                    return;
                }
                if ("DELETE".equals(method)) {
                    String id = urlDecode(sub);
                    handleSetEnvProviderEnabled(exchange, id, false);
                    return;
                }
                sendMethodNotAllowed(exchange, "POST, DELETE, OPTIONS");
                return;
            }

            if ("providers".equals(tail)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleCreateProvider(exchange, body);
                return;
            }

            if ("providers/test".equals(tail)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleTestProvider(exchange, body);
                return;
            }

            if (tail.startsWith("providers/")) {
                String id = urlDecode(tail.substring("providers/".length()));
                if ("PUT".equals(method)) {
                    JsonNode body = readRequiredJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    handleUpdateProvider(exchange, id, body);
                    return;
                }
                if ("DELETE".equals(method)) {
                    handleDeleteProvider(exchange, id);
                    return;
                }
                sendMethodNotAllowed(exchange, "PUT, DELETE, OPTIONS");
                return;
            }

            if ("web-search".equals(tail)) {
                if (!"PUT".equals(method)) {
                    sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleUpdateWebSearch(exchange, body);
                return;
            }

            if ("mcp".equals(tail)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleCreateMcpServer(exchange, body);
                return;
            }

            if ("mcp/import".equals(tail)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                JsonNode body = readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleImportMcpServers(exchange, body);
                return;
            }

            if ("mcp/export".equals(tail)) {
                if (!"GET".equals(method)) {
                    sendMethodNotAllowed(exchange, "GET, OPTIONS");
                    return;
                }
                handleExportMcpServers(exchange);
                return;
            }

            if (tail.startsWith("mcp/")) {
                String sub = tail.substring("mcp/".length());
                if (sub.endsWith("/reconnect")) {
                    if (!"POST".equals(method)) {
                        sendMethodNotAllowed(exchange, "POST, OPTIONS");
                        return;
                    }
                    String name = urlDecode(sub.substring(0, sub.length() - "/reconnect".length()));
                    handleReconnectMcpServer(exchange, name);
                    return;
                }
                String name = urlDecode(sub);
                if ("PUT".equals(method)) {
                    JsonNode body = readRequiredJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    handleUpdateMcpServer(exchange, name, body);
                    return;
                }
                if ("DELETE".equals(method)) {
                    handleDeleteMcpServer(exchange, name);
                    return;
                }
                sendMethodNotAllowed(exchange, "PUT, DELETE, OPTIONS");
                return;
            }

            sendJson(exchange, 404, Map.of("error", "Not Found: /api/settings/" + tail));
        }

        private void handleUpdateAgentSettings(HttpExchange exchange, JsonNode body) throws IOException {
            JsonNode maxStepsNode = body.get("maxStepsPerTurn");
            if (maxStepsNode == null || maxStepsNode.isNull() || !maxStepsNode.isIntegralNumber() || !maxStepsNode.canConvertToInt()) {
                throw new IllegalArgumentException(
                        "Field 'maxStepsPerTurn' must be an integer between "
                                + StudioSettingsStore.MIN_MAX_STEPS_PER_TURN
                                + " and "
                                + StudioSettingsStore.MAX_MAX_STEPS_PER_TURN);
            }
            int maxSteps = maxStepsNode.asInt();
            if (maxSteps < StudioSettingsStore.MIN_MAX_STEPS_PER_TURN
                    || maxSteps > StudioSettingsStore.MAX_MAX_STEPS_PER_TURN) {
                throw new IllegalArgumentException(
                        "Field 'maxStepsPerTurn' must be between "
                                + StudioSettingsStore.MIN_MAX_STEPS_PER_TURN
                                + " and "
                                + StudioSettingsStore.MAX_MAX_STEPS_PER_TURN);
            }
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur ->
                    new StudioSettingsStore.StudioSettings(
                            cur.providers(),
                            cur.webSearch(),
                            cur.mcpServers(),
                            maxSteps,
                            cur.disabledEnvProviders()
                    ));
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, buildSettingsPayload(updated));
        }

        private void handleUpdateEnvProviders(HttpExchange exchange, JsonNode body) throws IOException {
            if (body.has("disabledEnvProviders") && body.get("disabledEnvProviders").isArray()) {
                List<String> nextDisabled = readStringList(body.get("disabledEnvProviders"));
                StudioSettingsStore.StudioSettings updated = settingsStore.update(cur ->
                        new StudioSettingsStore.StudioSettings(
                                cur.providers(),
                                cur.webSearch(),
                                cur.mcpServers(),
                                cur.maxStepsPerTurn(),
                                nextDisabled
                        ));
                reloadAllFromSettings(updated);
                sendJson(exchange, 200, buildSettingsPayload(updated));
                return;
            }
            String id = nonBlank(textOrNull(body, "id"));
            if (id == null || !body.has("enabled") || !body.get("enabled").isBoolean()) {
                throw new IllegalArgumentException("Expected 'id' + boolean 'enabled', or 'disabledEnvProviders' array");
            }
            handleSetEnvProviderEnabled(exchange, id, body.get("enabled").asBoolean());
        }

        private void handleToggleEnvProvider(HttpExchange exchange, String id, JsonNode body) throws IOException {
            String targetId = requireKnownEnvProviderId(id);
            Boolean explicitEnabled = (body.has("enabled") && body.get("enabled").isBoolean())
                    ? body.get("enabled").asBoolean()
                    : null;
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                Set<String> disabled = new LinkedHashSet<>(cur.disabledEnvProviders());
                boolean currentlyDisabled = isEnvProviderKeyDisabled(targetId, disabled);
                boolean nextEnabled = explicitEnabled != null ? explicitEnabled : currentlyDisabled;
                updateDisabledSet(disabled, targetId, nextEnabled);
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(),
                        cur.webSearch(),
                        cur.mcpServers(),
                        cur.maxStepsPerTurn(),
                        List.copyOf(disabled)
                );
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, buildSettingsPayload(updated));
        }

        private void handleSetEnvProviderEnabled(HttpExchange exchange, String id, boolean enabled) throws IOException {
            String targetId = requireKnownEnvProviderId(id);
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                Set<String> disabled = new LinkedHashSet<>(cur.disabledEnvProviders());
                updateDisabledSet(disabled, targetId, enabled);
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(),
                        cur.webSearch(),
                        cur.mcpServers(),
                        cur.maxStepsPerTurn(),
                        List.copyOf(disabled)
                );
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, buildSettingsPayload(updated));
        }

        private String requireKnownEnvProviderId(String rawId) {
            String trimmed = nonBlank(rawId);
            if (trimmed == null) {
                throw new IllegalArgumentException("Environment provider id is required");
            }
            for (StudioModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
                String envId = StudioModelRegistry.envProviderIdFor(rm);
                if (trimmed.equals(envId) || trimmed.equals(rm.spec().provider()) || trimmed.equals(rm.source())) {
                    return envId;
                }
            }
            throw new IllegalArgumentException("Unknown environment provider: " + trimmed);
        }

        private void updateDisabledSet(Set<String> disabled, String envProviderId, boolean enabled) {
            String rawProvider = envProviderId.startsWith("env-") ? envProviderId.substring(4) : envProviderId;
            if (enabled) {
                disabled.remove(envProviderId);
                disabled.remove(rawProvider);
                for (StudioModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
                    if (envProviderId.equals(StudioModelRegistry.envProviderIdFor(rm))) {
                        disabled.remove(rm.source());
                    }
                }
            } else {
                disabled.add(envProviderId);
            }
        }

        private boolean isEnvProviderKeyDisabled(String envProviderId, Set<String> disabled) {
            for (StudioModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
                if (envProviderId.equals(StudioModelRegistry.envProviderIdFor(rm))) {
                    return StudioModelRegistry.isEnvModelDisabled(rm, disabled);
                }
            }
            return disabled.contains(envProviderId);
        }

        private void handleCreateProvider(HttpExchange exchange, JsonNode body) throws IOException {
            StudioSettingsStore.ProviderEntry parsed = parseProviderEntry(body, null, null);
            validateProviderEntry(parsed);
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                for (StudioSettingsStore.ProviderEntry existing : cur.providers()) {
                    if (parsed.id().equals(existing.id())) {
                        throw new IllegalStateException("Provider already exists: " + parsed.id());
                    }
                }
                List<StudioSettingsStore.ProviderEntry> next = new ArrayList<>(cur.providers());
                next.add(parsed);
                return new StudioSettingsStore.StudioSettings(
                        next, cur.webSearch(), cur.mcpServers(), cur.maxStepsPerTurn(), cur.disabledEnvProviders());
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 201, Map.of("provider", encodeProviderDto(parsed), "defaultModelId", modelRegistry.defaultModelId()));
        }

        private void handleUpdateProvider(HttpExchange exchange, String id, JsonNode body) throws IOException {
            StudioSettingsStore.StudioSettings current = settingsStore.load();
            StudioSettingsStore.ProviderEntry existing = current.providers().stream()
                    .filter(p -> id.equals(p.id()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Provider not found: " + id));
            StudioSettingsStore.ProviderEntry parsed = parseProviderEntry(body, id, existing);
            validateProviderEntry(parsed);
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                List<StudioSettingsStore.ProviderEntry> next = new ArrayList<>();
                boolean replaced = false;
                for (StudioSettingsStore.ProviderEntry p : cur.providers()) {
                    if (id.equals(p.id())) {
                        next.add(parsed);
                        replaced = true;
                    } else {
                        next.add(p);
                    }
                }
                if (!replaced) {
                    throw new IllegalArgumentException("Provider not found: " + id);
                }
                return new StudioSettingsStore.StudioSettings(
                        next, cur.webSearch(), cur.mcpServers(), cur.maxStepsPerTurn(), cur.disabledEnvProviders());
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, Map.of("provider", encodeProviderDto(parsed), "defaultModelId", modelRegistry.defaultModelId()));
        }

        private void handleDeleteProvider(HttpExchange exchange, String id) throws IOException {
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                List<StudioSettingsStore.ProviderEntry> next = cur.providers().stream()
                        .filter(p -> !id.equals(p.id()))
                        .toList();
                if (next.size() == cur.providers().size()) {
                    throw new IllegalArgumentException("Provider not found: " + id);
                }
                return new StudioSettingsStore.StudioSettings(
                        next, cur.webSearch(), cur.mcpServers(), cur.maxStepsPerTurn(), cur.disabledEnvProviders());
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, Map.of("deleted", true, "id", id, "defaultModelId", modelRegistry.defaultModelId()));
        }

        private void handleTestProvider(HttpExchange exchange, JsonNode body) throws IOException {
            String refId = nonBlank(textOrNull(body, "id"));
            StudioSettingsStore.ProviderEntry existing = null;
            if (refId != null) {
                existing = settingsStore.load().providers().stream()
                        .filter(p -> refId.equals(p.id()))
                        .findFirst()
                        .orElse(null);
            }
            StudioSettingsStore.ProviderEntry probeEntry = parseProviderEntry(body, refId != null ? refId : "probe", existing);
            StudioModelRegistry.ProviderTestResult result = modelRegistry.testAndDiscoverModels(probeEntry);
            sendJson(exchange, 200, result);
        }

        private void handleUpdateWebSearch(HttpExchange exchange, JsonNode body) throws IOException {
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                StudioSettingsStore.WebSearchSettings prev = cur.webSearch();
                Boolean enabled = body.has("enabled") && !body.get("enabled").isNull()
                        ? body.get("enabled").asBoolean()
                        : prev.enabled();
                boolean clearApiKey = body.path("clearApiKey").asBoolean(false);
                String rawKey = nonBlank(textOrNull(body, "deepseekApiKey"));
                String nextKey = clearApiKey ? null : (rawKey != null ? rawKey : prev.deepseekApiKey());
                String nextBaseUrl = body.has("deepseekBaseUrl")
                        ? nonBlank(textOrNull(body, "deepseekBaseUrl"))
                        : prev.deepseekBaseUrl();
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(),
                        new StudioSettingsStore.WebSearchSettings(enabled, nextKey, nextBaseUrl),
                        cur.mcpServers(),
                        cur.maxStepsPerTurn(),
                        cur.disabledEnvProviders()
                );
            });
            reloadAllFromSettings(updated);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("webSearch", encodeWebSearchDto(updated.webSearch()));
            resp.put("webToolsEnabled", profiles.deepSeekWebTools().isConfigured());
            sendJson(exchange, 200, resp);
        }

        private void handleCreateMcpServer(HttpExchange exchange, JsonNode body) throws IOException {
            StudioSettingsStore.McpServerEntry entry = parseMcpServerEntry(body, null, null);
            validateMcpServerEntry(entry);
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                for (StudioSettingsStore.McpServerEntry existing : cur.mcpServers()) {
                    if (entry.name().equals(existing.name())) {
                        throw new IllegalStateException("MCP server already exists: " + entry.name());
                    }
                }
                List<StudioSettingsStore.McpServerEntry> next = new ArrayList<>(cur.mcpServers());
                next.add(entry);
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(), cur.webSearch(), next, cur.maxStepsPerTurn(), cur.disabledEnvProviders());
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 201, Map.of(
                    "server", encodeMcpServerDto(entry, profiles.mcpServerStatus(entry.name()).orElse(null))));
        }

        private void handleUpdateMcpServer(HttpExchange exchange, String name, JsonNode body) throws IOException {
            StudioSettingsStore.StudioSettings current = settingsStore.load();
            StudioSettingsStore.McpServerEntry existing = current.mcpServers().stream()
                    .filter(s -> name.equals(s.name()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + name));
            StudioSettingsStore.McpServerEntry entry = parseMcpServerEntry(body, name, existing);
            validateMcpServerEntry(entry);
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                List<StudioSettingsStore.McpServerEntry> next = new ArrayList<>();
                boolean replaced = false;
                for (StudioSettingsStore.McpServerEntry s : cur.mcpServers()) {
                    if (name.equals(s.name())) {
                        next.add(entry);
                        replaced = true;
                    } else {
                        next.add(s);
                    }
                }
                if (!replaced) {
                    throw new IllegalArgumentException("MCP server not found: " + name);
                }
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(), cur.webSearch(), next, cur.maxStepsPerTurn(), cur.disabledEnvProviders());
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, Map.of(
                    "server", encodeMcpServerDto(entry, profiles.mcpServerStatus(name).orElse(null))));
        }

        private void handleDeleteMcpServer(HttpExchange exchange, String name) throws IOException {
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                List<StudioSettingsStore.McpServerEntry> next = cur.mcpServers().stream()
                        .filter(s -> !name.equals(s.name()))
                        .toList();
                if (next.size() == cur.mcpServers().size()) {
                    throw new IllegalArgumentException("MCP server not found: " + name);
                }
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(), cur.webSearch(), next, cur.maxStepsPerTurn(), cur.disabledEnvProviders());
            });
            oauthManager.disconnect(name);
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, Map.of("deleted", true, "name", name));
        }

        private void handleReconnectMcpServer(HttpExchange exchange, String name) throws IOException {
            StudioSettingsStore.StudioSettings current = settingsStore.load();
            reloadAllFromSettings(current);
            StudioProfiles.McpServerRuntimeStatus status = profiles.mcpServerStatus(name)
                    .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + name));
            sendJson(exchange, 200, Map.of("server", status));
        }

        private void handleImportMcpServers(HttpExchange exchange, JsonNode body) throws IOException {
            final JsonNode rootNode;
            if (body.has("json") && body.get("json").isTextual()) {
                try {
                    rootNode = MAPPER.readTree(body.get("json").asText());
                } catch (IOException e) {
                    throw new IllegalArgumentException("Invalid MCP JSON payload: " + e.getMessage());
                }
            } else {
                rootNode = body;
            }
            if (rootNode == null || !rootNode.isObject() || !rootNode.has("mcpServers") || !rootNode.get("mcpServers").isObject()) {
                throw new IllegalArgumentException("Expected JSON object containing 'mcpServers'");
            }
            // Validate via McpServerConfig.parseMcpJson
            String normalizedJson = MAPPER.writeValueAsString(rootNode);
            McpServerConfig.parseMcpJson(normalizedJson);

            List<StudioSettingsStore.McpServerEntry> importedEntries = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> fields = rootNode.get("mcpServers").fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String name = nonBlank(field.getKey());
                JsonNode cfg = field.getValue();
                if (name == null || cfg == null || !cfg.isObject()) {
                    continue;
                }
                boolean enabled = !cfg.path("disabled").asBoolean(false);
                boolean hasCommand = cfg.hasNonNull("command");
                String transport = hasCommand ? "stdio" : "streamable-http";
                Integer timeoutSec = cfg.hasNonNull("timeoutSeconds") ? cfg.get("timeoutSeconds").asInt(30)
                        : (cfg.hasNonNull("timeoutMs") ? Math.max(1, (int) (cfg.get("timeoutMs").asLong() / 1000L)) : 30);
                boolean trustRo = cfg.path("trustReadOnlyHint").asBoolean(false);
                String url = nonBlank(textOrNull(cfg, "url"));
                Map<String, String> headers = readStringMap(cfg.get("headers"));
                JsonNode oauthNode = cfg.get("oauth");
                boolean oauthEnabled = cfg.path("oauthEnabled").asBoolean(oauthNode != null && oauthNode.isObject());
                StudioSettingsStore.McpOAuthEntry oauthEntry = parseOAuthEntry(oauthNode, null, false);
                String command = nonBlank(textOrNull(cfg, "command"));
                List<String> args = readStringList(cfg.get("args"));
                Map<String, String> env = readStringMap(cfg.get("env"));
                String cwd = nonBlank(textOrNull(cfg, "cwd"));
                if (cwd == null) {
                    cwd = nonBlank(textOrNull(cfg, "workingDirectory"));
                }
                StudioSettingsStore.McpServerEntry entry = new StudioSettingsStore.McpServerEntry(
                        name, transport, enabled, timeoutSec, trustRo, url, headers,
                        oauthEnabled, oauthEntry, command, args, env, cwd);
                validateMcpServerEntry(entry);
                importedEntries.add(entry);
            }

            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
                Map<String, StudioSettingsStore.McpServerEntry> byName = new LinkedHashMap<>();
                for (StudioSettingsStore.McpServerEntry existing : cur.mcpServers()) {
                    byName.put(existing.name(), existing);
                }
                for (StudioSettingsStore.McpServerEntry imp : importedEntries) {
                    byName.put(imp.name(), imp);
                }
                return new StudioSettingsStore.StudioSettings(
                        cur.providers(),
                        cur.webSearch(),
                        List.copyOf(byName.values()),
                        cur.maxStepsPerTurn(),
                        cur.disabledEnvProviders());
            });
            reloadAllFromSettings(updated);
            sendJson(exchange, 200, Map.of(
                    "imported", importedEntries.size(),
                    "mcpServers", buildMergedMcpDtos(updated)
            ));
        }

        private void handleExportMcpServers(HttpExchange exchange) throws IOException {
            StudioSettingsStore.StudioSettings settings = settingsStore.load();
            ObjectNode root = MAPPER.createObjectNode();
            ObjectNode serversObj = root.putObject("mcpServers");
            for (StudioSettingsStore.McpServerEntry entry : settings.mcpServers()) {
                ObjectNode s = serversObj.putObject(entry.name());
                if (!entry.enabled()) {
                    s.put("disabled", true);
                }
                if ("stdio".equalsIgnoreCase(entry.transport())) {
                    s.put("command", entry.command());
                    if (!entry.args().isEmpty()) {
                        ArrayNode argsArr = s.putArray("args");
                        entry.args().forEach(argsArr::add);
                    }
                    if (!entry.env().isEmpty()) {
                        ObjectNode envObj = s.putObject("env");
                        maskMap(entry.env(), true).forEach(envObj::put);
                    }
                    if (entry.workingDirectory() != null) {
                        s.put("cwd", entry.workingDirectory());
                    }
                } else {
                    s.put("url", entry.url());
                    if (!entry.headers().isEmpty()) {
                        ObjectNode hObj = s.putObject("headers");
                        maskSensitiveHeaders(entry.headers()).forEach(hObj::put);
                    }
                    if (entry.oauthEnabled()) {
                        s.put("oauthEnabled", true);
                        ObjectNode oObj = s.putObject("oauth");
                        if (entry.oauth().clientId() != null) {
                            oObj.put("clientId", entry.oauth().clientId());
                        }
                        if (entry.oauth().clientSecret() != null) {
                            oObj.put("clientSecret", StudioSettingsStore.maskSecret(entry.oauth().clientSecret()));
                        }
                        if (!entry.oauth().scopes().isEmpty()) {
                            ArrayNode sc = oObj.putArray("scopes");
                            entry.oauth().scopes().forEach(sc::add);
                        }
                        if (entry.oauth().authorizationServerUrl() != null) {
                            oObj.put("authorizationServerUrl", entry.oauth().authorizationServerUrl());
                        }
                    }
                }
                if (entry.timeoutSeconds() != null) {
                    s.put("timeoutSeconds", entry.timeoutSeconds());
                }
                if (Boolean.TRUE.equals(entry.trustReadOnlyHint())) {
                    s.put("trustReadOnlyHint", true);
                }
            }
            sendJson(exchange, 200, root);
        }

        private void handleMcpOAuthSubroute(
                HttpExchange exchange,
                String method,
                String tail,
                Map<String, String> query
        ) throws IOException {
            if ("callback".equals(tail)) {
                if (!"GET".equals(method)) {
                    sendMethodNotAllowed(exchange, "GET, OPTIONS");
                    return;
                }
                if (config.configMode() == StudioConfigMode.READONLY) {
                    sendHtml(exchange, 403, buildOAuthCallbackHtml(null, false, READONLY_ERROR));
                    return;
                }
                StudioMcpOAuthManager.CallbackResult result = oauthManager.completeCallback(
                        query.get("state"),
                        query.get("code"),
                        query.get("error"),
                        query.get("error_description")
                );
                if (result.ok()) {
                    reloadAllFromSettings(settingsStore.load());
                }
                sendHtml(exchange, 200, buildOAuthCallbackHtml(result.serverName(), result.ok(), result.error()));
                return;
            }

            if (config.configMode() == StudioConfigMode.READONLY) {
                sendJson(exchange, 403, Map.of("error", READONLY_ERROR));
                return;
            }

            if (!"POST".equals(method)) {
                sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }

            if (tail.endsWith("/start")) {
                String name = urlDecode(tail.substring(0, tail.length() - "/start".length()));
                JsonNode body = readOptionalJsonBody(exchange);
                if (body == null) {
                    return;
                }
                StudioSettingsStore.McpServerEntry entry = findMcpEntryForOAuth(name);
                String callbackUrl = deriveOAuthCallbackUrl(exchange, body);
                String wwwHint = profiles.mcpServerStatus(name)
                        .map(StudioProfiles.McpServerRuntimeStatus::wwwAuthenticate)
                        .orElse(null);
                StudioMcpOAuthManager.StartResult start = oauthManager.startAuthorization(entry, callbackUrl, wwwHint);
                sendJson(exchange, 200, start);
                return;
            }

            if (tail.endsWith("/disconnect")) {
                String name = urlDecode(tail.substring(0, tail.length() - "/disconnect".length()));
                oauthManager.disconnect(name);
                reloadAllFromSettings(settingsStore.load());
                sendJson(exchange, 200, Map.of("disconnected", true, "name", name));
                return;
            }

            sendJson(exchange, 404, Map.of("error", "Not Found: /api/mcp/oauth/" + tail));
        }

        private StudioSettingsStore.McpServerEntry findMcpEntryForOAuth(String name) {
            for (StudioSettingsStore.McpServerEntry entry : settingsStore.load().mcpServers()) {
                if (name.equals(entry.name())) {
                    return entry;
                }
            }
            for (McpServerConfig cfg : profiles.fileMcpConfigs()) {
                if (name.equals(cfg.name()) && cfg instanceof McpServerConfig.StreamableHttp http) {
                    return new StudioSettingsStore.McpServerEntry(
                            http.name(),
                            "streamable-http",
                            true,
                            http.timeout() != null ? (int) Math.max(1L, http.timeout().toSeconds()) : 30,
                            http.trustReadOnlyHint(),
                            http.url(),
                            http.headers(),
                            true,
                            new StudioSettingsStore.McpOAuthEntry(
                                    http.oauth().clientId(),
                                    http.oauth().clientSecret(),
                                    http.oauth().scopes(),
                                    http.oauth().authorizationServerUrl()
                            ),
                            null,
                            List.of(),
                            Map.of(),
                            null
                    );
                }
            }
            throw new IllegalArgumentException("MCP server not found: " + name);
        }

        private String deriveOAuthCallbackUrl(HttpExchange exchange, JsonNode body) {
            String bodyOrigin = nonBlank(textOrNull(body, "origin"));
            if (bodyOrigin != null && (bodyOrigin.startsWith("http://") || bodyOrigin.startsWith("https://"))) {
                return trimTrailingSlashes(bodyOrigin) + "/api/mcp/oauth/callback";
            }
            String proto = nonBlank(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
            if (proto == null || (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto))) {
                proto = "http";
            } else {
                proto = proto.toLowerCase(Locale.ROOT);
            }
            String host = nonBlank(exchange.getRequestHeaders().getFirst("X-Forwarded-Host"));
            if (host == null) {
                host = nonBlank(exchange.getRequestHeaders().getFirst("Host"));
            }
            if (host == null) {
                host = config.host() + ":" + port();
            }
            return proto + "://" + host + "/api/mcp/oauth/callback";
        }

        private Map<String, Object> buildSettingsPayload(StudioSettingsStore.StudioSettings settings) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("configMode", config.configMode().id());
            payload.put("maxStepsPerTurn", settings.maxStepsPerTurn());

            Map<String, Object> providersObj = new LinkedHashMap<>();
            providersObj.put("env", encodeEnvProviders(settings));
            providersObj.put("ui", settings.providers().stream().map(this::encodeProviderDto).toList());
            payload.put("providers", providersObj);

            payload.put("webSearch", encodeWebSearchDto(settings.webSearch()));
            payload.put("mcpServers", buildMergedMcpDtos(settings));
            return payload;
        }

        private List<Map<String, Object>> encodeEnvProviders(StudioSettingsStore.StudioSettings settings) {
            Set<String> disabled = Set.copyOf(settings.disabledEnvProviders());
            Map<String, List<StudioModelRegistry.RegisteredModel>> grouped = new LinkedHashMap<>();
            for (StudioModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
                grouped.computeIfAbsent(StudioModelRegistry.envProviderIdFor(rm), ignored -> new ArrayList<>()).add(rm);
            }
            List<Map<String, Object>> list = new ArrayList<>();
            for (Map.Entry<String, List<StudioModelRegistry.RegisteredModel>> e : grouped.entrySet()) {
                StudioModelRegistry.RegisteredModel first = e.getValue().getFirst();
                String providerKey = first.spec().provider();
                String displayName = switch (providerKey) {
                    case "litellm" -> "LiteLLM";
                    case "openai" -> "OpenAI";
                    case "anthropic" -> "Anthropic";
                    case "google" -> "Google Gemini";
                    default -> capitalize(providerKey);
                };
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", e.getKey());
                item.put("name", displayName);
                item.put("protocol", first.spec().protocol().name());
                item.put("source", first.source());
                item.put("readOnly", true);
                item.put("enabled", !StudioModelRegistry.isEnvModelDisabled(first, disabled));
                item.put("models", e.getValue().stream().map(m -> Map.of(
                        "id", m.spec().id(),
                        "displayName", m.displayName(),
                        "contextWindow", m.spec().contextWindow(),
                        "maxOutputTokens", m.spec().maxOutputTokens(),
                        "capabilities", m.spec().capabilities()
                )).toList());
                list.add(item);
            }
            return list;
        }

        private Map<String, Object> encodeProviderDto(StudioSettingsStore.ProviderEntry entry) {
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("id", entry.id());
            dto.put("name", entry.name());
            dto.put("protocol", entry.protocol());
            dto.put("baseUrl", entry.baseUrl());
            dto.put("hasApiKey", entry.apiKey() != null);
            dto.put("maskedApiKey", StudioSettingsStore.maskSecret(entry.apiKey()));
            dto.put("defaultHeaders", maskSensitiveHeaders(entry.defaultHeaders()));
            dto.put("enabled", entry.enabled());
            dto.put("models", entry.models());
            return dto;
        }

        private Map<String, Object> encodeWebSearchDto(StudioSettingsStore.WebSearchSettings ws) {
            DeepSeekWebTools effective = profiles.deepSeekWebTools();
            boolean hasUiKey = ws != null && ws.deepseekApiKey() != null;
            boolean hasEnvKey = envDefaultWebTools.hasApiKey();
            String maskedKey = hasUiKey
                    ? StudioSettingsStore.maskSecret(ws.deepseekApiKey())
                    : (hasEnvKey ? StudioSettingsStore.maskSecret(envDefaultWebTools.rawApiKey()) : null);
            String source = hasUiKey ? "ui" : (hasEnvKey ? "env" : "none");

            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("enabled", effective.isConfigured());
            dto.put("configuredEnabled", ws != null ? ws.enabled() : null);
            dto.put("hasApiKey", effective.hasApiKey());
            dto.put("maskedApiKey", maskedKey);
            dto.put("hasUiApiKey", hasUiKey);
            dto.put("hasEnvApiKey", hasEnvKey);
            dto.put("source", source);
            dto.put("deepseekBaseUrl", (ws != null && ws.deepseekBaseUrl() != null)
                    ? ws.deepseekBaseUrl()
                    : envDefaultWebTools.baseUrl());
            return dto;
        }

        private List<Map<String, Object>> buildMergedMcpDtos(StudioSettingsStore.StudioSettings settings) {
            Map<String, StudioSettingsStore.McpServerEntry> uiByName = new LinkedHashMap<>();
            for (StudioSettingsStore.McpServerEntry entry : settings.mcpServers()) {
                if (entry != null && entry.name() != null) {
                    uiByName.put(entry.name(), entry);
                }
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (StudioSettingsStore.McpServerEntry entry : uiByName.values()) {
                result.add(encodeMcpServerDto(entry, profiles.mcpServerStatus(entry.name()).orElse(null)));
            }
            for (McpServerConfig cfg : profiles.fileMcpConfigs()) {
                if (uiByName.containsKey(cfg.name())) {
                    continue;
                }
                result.add(encodeFileMcpServerDto(cfg, profiles.mcpServerStatus(cfg.name()).orElse(null)));
            }
            return result;
        }

        private Map<String, Object> encodeMcpServerDto(
                StudioSettingsStore.McpServerEntry entry,
                StudioProfiles.McpServerRuntimeStatus status
        ) {
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("name", entry.name());
            dto.put("transport", entry.transport());
            dto.put("enabled", entry.enabled());
            dto.put("timeoutSeconds", entry.timeoutSeconds());
            dto.put("trustReadOnlyHint", Boolean.TRUE.equals(entry.trustReadOnlyHint()));
            dto.put("url", entry.url());
            dto.put("headers", maskSensitiveHeaders(entry.headers()));
            dto.put("oauthEnabled", entry.oauthEnabled());

            StudioSettingsStore.McpOAuthEntry o = entry.oauth() != null
                    ? entry.oauth()
                    : StudioSettingsStore.McpOAuthEntry.empty();
            Map<String, Object> oauthDto = new LinkedHashMap<>();
            oauthDto.put("clientId", o.clientId());
            oauthDto.put("hasClientSecret", o.clientSecret() != null);
            oauthDto.put("maskedClientSecret", StudioSettingsStore.maskSecret(o.clientSecret()));
            oauthDto.put("scopes", o.scopes());
            oauthDto.put("authorizationServerUrl", o.authorizationServerUrl());
            dto.put("oauth", oauthDto);

            dto.put("command", entry.command());
            dto.put("args", entry.args());
            dto.put("env", maskMap(entry.env(), true));
            dto.put("workingDirectory", entry.workingDirectory());
            dto.put("source", "ui");
            dto.put("readOnly", false);

            attachStatusFields(dto, status);
            return dto;
        }

        private Map<String, Object> encodeFileMcpServerDto(
                McpServerConfig cfg,
                StudioProfiles.McpServerRuntimeStatus status
        ) {
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("name", cfg.name());
            dto.put("enabled", true);
            dto.put("timeoutSeconds", cfg.timeout() != null ? (int) Math.max(1L, cfg.timeout().toSeconds()) : 30);
            dto.put("trustReadOnlyHint", cfg.trustReadOnlyHint());
            dto.put("source", "file");
            dto.put("readOnly", true);

            if (cfg instanceof McpServerConfig.Stdio stdio) {
                dto.put("transport", "stdio");
                dto.put("command", stdio.command().getFirst());
                dto.put("args", stdio.command().size() > 1
                        ? stdio.command().subList(1, stdio.command().size())
                        : List.of());
                dto.put("env", maskMap(stdio.env(), true));
                dto.put("workingDirectory", stdio.workingDirectory() != null ? stdio.workingDirectory().toString() : null);
                dto.put("headers", Map.of());
                dto.put("oauthEnabled", false);
                dto.put("oauth", Map.of("scopes", List.of(), "hasClientSecret", false));
            } else if (cfg instanceof McpServerConfig.StreamableHttp http) {
                dto.put("transport", "streamable-http");
                dto.put("url", http.url());
                dto.put("headers", maskSensitiveHeaders(http.headers()));
                boolean hasOAuth = http.oauth().clientId() != null || http.oauth().authorizationServerUrl() != null;
                dto.put("oauthEnabled", hasOAuth);
                Map<String, Object> oauthDto = new LinkedHashMap<>();
                oauthDto.put("clientId", http.oauth().clientId());
                oauthDto.put("hasClientSecret", http.oauth().clientSecret() != null);
                oauthDto.put("maskedClientSecret", StudioSettingsStore.maskSecret(http.oauth().clientSecret()));
                oauthDto.put("scopes", http.oauth().scopes());
                oauthDto.put("authorizationServerUrl", http.oauth().authorizationServerUrl());
                dto.put("oauth", oauthDto);
                dto.put("args", List.of());
                dto.put("env", Map.of());
            }
            attachStatusFields(dto, status);
            return dto;
        }

        private void attachStatusFields(Map<String, Object> dto, StudioProfiles.McpServerRuntimeStatus status) {
            if (status != null) {
                dto.put("state", status.state());
                dto.put("tools", status.tools());
                dto.put("error", status.error());
                dto.put("oauthStatus", status.oauthStatus());
                dto.put("oauthExpiresAt", status.oauthExpiresAt());
                dto.put("oauthScope", status.oauthScope());
            } else {
                dto.put("state", Boolean.TRUE.equals(dto.get("enabled")) ? "ERROR" : "DISABLED");
                dto.put("tools", List.of());
                dto.put("error", null);
                dto.put("oauthStatus", Boolean.TRUE.equals(dto.get("oauthEnabled")) ? "needs_auth" : "none");
                dto.put("oauthExpiresAt", null);
                dto.put("oauthScope", null);
            }
        }

        private List<StudioProfiles.McpServerRuntimeStatus> encodeMcpServerStatuses() {
            return profiles.mcpServerStatuses();
        }

        private void handleCreateSession(HttpExchange exchange) throws IOException {
            JsonNode body = readOptionalJsonBody(exchange);
            if (body == null) {
                return;
            }
            String title = textOrNull(body, "title");
            String profileId = textOrNull(body, "profileId");
            String modelId = textOrNull(body, "modelId");
            String effort = textOrNull(body, "reasoningEffort");
            String permissionMode = textOrNull(body, "permissionMode");
            StudioSessionManager.SessionSummaryDto created =
                    sessionManager.createSession(title, profileId, modelId, effort, permissionMode);
            sendJson(exchange, 201, created);
        }

        private void handleSessionSubroute(HttpExchange exchange, String method, String tail) throws IOException {
            String[] parts = tail.split("/", 2);
            String sessionId = urlDecode(parts[0]);
            if (parts.length == 1) {
                if ("GET".equals(method)) {
                    Optional<StudioSessionManager.SessionDetailDto> detail = sessionManager.getSessionDetail(sessionId);
                    if (detail.isEmpty()) {
                        sendJson(exchange, 404, Map.of("error", "Session not found: " + sessionId));
                        return;
                    }
                    sendJson(exchange, 200, detail.get());
                    return;
                }
                if ("DELETE".equals(method)) {
                    boolean deleted = sessionManager.deleteSession(sessionId);
                    if (!deleted) {
                        sendJson(exchange, 404, Map.of("error", "Session not found: " + sessionId));
                        return;
                    }
                    sendJson(exchange, 200, Map.of("deleted", true, "id", sessionId));
                    return;
                }
                sendMethodNotAllowed(exchange, "GET, DELETE, OPTIONS");
                return;
            }

            if (!"POST".equals(method)) {
                sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            String action = parts[1];
            switch (action) {
                case "fork" -> {
                    JsonNode body = readOptionalJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    String fromEntryId = textOrNull(body, "fromEntryId");
                    String title = textOrNull(body, "title");
                    sendJson(exchange, 201, sessionManager.forkSession(sessionId, fromEntryId, title));
                }
                case "rewind" -> {
                    JsonNode body = readRequiredJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    String entryId = textOrNull(body, "entryId");
                    sendJson(exchange, 200, sessionManager.rewindSession(sessionId, entryId));
                }
                case "model" -> {
                    JsonNode body = readRequiredJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    String modelId = textOrNull(body, "modelId");
                    String effort = textOrNull(body, "reasoningEffort");
                    sendJson(exchange, 200, sessionManager.updateModel(sessionId, modelId, effort));
                }
                case "permission" -> {
                    JsonNode body = readRequiredJsonBody(exchange);
                    if (body == null) {
                        return;
                    }
                    String mode = textOrNull(body, "mode");
                    sendJson(exchange, 200, sessionManager.updatePermissionMode(sessionId, mode));
                }
                case "compact" -> sendJson(exchange, 200, sessionManager.compactSession(sessionId));
                default -> sendJson(exchange, 404, Map.of("error", "Unknown session action: " + action));
            }
        }

        private void handleListWorkspaceFiles(HttpExchange exchange, String rawPath) throws IOException {
            String dir = (rawPath == null || rawPath.isBlank()) ? "." : rawPath.trim();
            try {
                List<FileEntry> entries = profiles.codingSandbox().list(dir, true, 500);
                List<Map<String, Object>> files = new ArrayList<>();
                for (FileEntry entry : entries) {
                    String relPath = entry.relativePath();
                    if (StudioConfig.DATA_DIR_NAME.equals(relPath)
                            || relPath.startsWith(StudioConfig.DATA_DIR_NAME + "/")
                            || ("." + "husky").equals(relPath)
                            || relPath.startsWith("." + "husky/")) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("path", relPath);
                    item.put("directory", entry.directory());
                    item.put("sizeBytes", entry.sizeBytes());
                    item.put("lastModified", entry.lastModified() != null ? entry.lastModified().toString() : null);
                    files.add(item);
                }
                sendJson(exchange, 200, Map.of("root", dir, "files", files));
            } catch (SandboxException e) {
                sendJson(exchange, classifySandboxError(e), Map.of("error", e.getMessage()));
            }
        }

        private void handleReadWorkspaceFile(HttpExchange exchange, String rawPath) throws IOException {
            if (rawPath == null || rawPath.isBlank()) {
                sendJson(exchange, 400, Map.of("error", "Query parameter 'path' is required"));
                return;
            }
            String relPath = rawPath.trim();
            try (InputStream is = profiles.codingSandbox().openReadStream(relPath)) {
                byte[] buffer = is.readNBytes(MAX_FILE_PREVIEW_BYTES + 1);
                boolean truncated = buffer.length > MAX_FILE_PREVIEW_BYTES;
                int len = truncated ? MAX_FILE_PREVIEW_BYTES : buffer.length;
                for (int i = 0; i < len; i++) {
                    if (buffer[i] == 0) {
                        sendJson(exchange, 415, Map.of("error", "Binary file cannot be previewed: " + relPath));
                        return;
                    }
                }
                String text;
                try {
                    text = StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(buffer, 0, len))
                            .toString();
                } catch (CharacterCodingException e) {
                    sendJson(exchange, 415, Map.of("error", "File is not valid UTF-8 text: " + relPath));
                    return;
                }
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("path", relPath);
                resp.put("content", text);
                resp.put("bytes", len);
                resp.put("truncated", truncated);
                sendJson(exchange, 200, resp);
            } catch (SandboxException e) {
                sendJson(exchange, classifySandboxError(e), Map.of("error", e.getMessage()));
            }
        }

        private void handleGetSkill(HttpExchange exchange, String method, String tail, Map<String, String> query)
                throws IOException {
            if (!"GET".equals(method)) {
                sendMethodNotAllowed(exchange, "GET, OPTIONS");
                return;
            }
            String[] parts = tail.split("/", 3);
            if (parts.length < 2) {
                sendJson(exchange, 404, Map.of("error", "Expected /api/skills/{profileId}/{name}"));
                return;
            }
            String profileId = urlDecode(parts[0]);
            String skillName = urlDecode(parts[1]);
            StudioProfiles.ProfileDescriptor profile = profiles.find(profileId).orElse(null);
            if (profile == null) {
                sendJson(exchange, 404, Map.of("error", "Unknown profile: " + profileId));
                return;
            }
            Optional<SkillDefinition> defOpt = profile.skillRegistry().loadDefinition(skillName);
            if (defOpt.isEmpty()) {
                sendJson(exchange, 404, Map.of("error", "Unknown skill: " + skillName));
                return;
            }

            if (parts.length == 3 && "resource".equals(parts[2])) {
                String resPath = query.get("path");
                if (resPath == null || resPath.isBlank()) {
                    sendJson(exchange, 400, Map.of("error", "Query parameter 'path' is required"));
                    return;
                }
                try {
                    String content = profile.skillRegistry().readResourceText(skillName, resPath.trim());
                    sendJson(exchange, 200, Map.of("skillName", skillName, "path", resPath.trim(), "content", content));
                } catch (SkillException e) {
                    sendJson(exchange, 400, Map.of("error", e.getMessage()));
                }
                return;
            }

            SkillDefinition def = defOpt.get();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("profileId", profileId);
            payload.put("name", def.metadata().name());
            payload.put("description", def.metadata().description());
            payload.put("license", def.metadata().license());
            payload.put("compatibility", def.metadata().compatibility());
            payload.put("allowedTools", def.metadata().allowedTools());
            payload.put("metadata", def.metadata().metadata());
            payload.put("body", def.body());
            payload.put("resources", def.resources().stream()
                    .map(r -> Map.of("relativePath", r.relativePath(), "sizeBytes", r.sizeBytes()))
                    .toList());
            sendJson(exchange, 200, payload);
        }

        private void handleReloadSkills(HttpExchange exchange) throws IOException {
            profiles.reloadSkills();
            Map<String, Object> skillsByProfile = new LinkedHashMap<>();
            List<Map<String, Object>> errors = new ArrayList<>();
            for (StudioProfiles.ProfileDescriptor pd : profiles.list()) {
                skillsByProfile.put(pd.id(), encodeSkillsMetadata(pd.skillRegistry()));
                for (SkillLoadError err : pd.skillRegistry().loadErrors()) {
                    errors.add(Map.of(
                            "profileId", pd.id(),
                            "source", err.source(),
                            "message", err.message()
                    ));
                }
            }
            sendJson(exchange, 200, Map.of(
                    "reloaded", true,
                    "skills", skillsByProfile,
                    "errors", errors
            ));
        }

        private List<Map<String, Object>> encodeSkillsMetadata(SkillRegistry registry) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (SkillMetadata meta : registry.listMetadata()) {
                Optional<SkillDefinition> defOpt = registry.loadDefinition(meta.name());
                List<String> resources = defOpt.map(def -> def.resources().stream()
                        .map(SkillResource::relativePath)
                        .toList()).orElse(List.of());
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", meta.name());
                item.put("description", meta.description());
                item.put("license", meta.license());
                item.put("metadata", meta.metadata());
                item.put("resources", resources);
                out.add(item);
            }
            return out;
        }

        private int classifySandboxError(SandboxException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
            if (msg.contains("does not exist") || msg.contains("not a regular file")) {
                return 404;
            }
            return 400;
        }
    }

    private final class StaticHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }
            String reqPath = exchange.getRequestURI().getPath();
            if (reqPath == null || reqPath.isEmpty() || "/".equals(reqPath)) {
                reqPath = "/index.html";
            }

            if (reqPath.contains("..") || reqPath.indexOf('\\') >= 0 || reqPath.indexOf('\0') >= 0) {
                sendJson(exchange, 400, Map.of("error", "Invalid path"));
                return;
            }

            String rel = reqPath.startsWith("/") ? reqPath.substring(1) : reqPath;
            Optional<StaticAsset> asset = loadStaticAsset(rel);
            if (asset.isEmpty() && !rel.contains(".")) {
                asset = loadStaticAsset("index.html");
            }
            if (asset.isEmpty()) {
                byte[] fallback = ("OpenHusky Studio UI bundle not found. Run `npm run build` in `openhusky-studio/web/`.\n")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                exchange.sendResponseHeaders(404, fallback.length);
                if ("GET".equals(method)) {
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(fallback);
                    }
                }
                exchange.close();
                return;
            }

            StaticAsset found = asset.get();
            exchange.getResponseHeaders().set("Content-Type", found.contentType());
            exchange.getResponseHeaders().set("Cache-Control",
                    "index.html".equals(found.path()) ? "no-cache" : "public, max-age=3600");
            if ("HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(found.bytes().length));
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, found.bytes().length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(found.bytes());
                }
            }
            exchange.close();
        }

        private record StaticAsset(String path, String contentType, byte[] bytes) {}

        private Optional<StaticAsset> loadStaticAsset(String relPath) throws IOException {
            if (config.webDir() != null && Files.isDirectory(config.webDir())) {
                Path realRoot = config.webDir().toRealPath();
                Path candidate = realRoot.resolve(relPath).normalize();
                if (candidate.startsWith(realRoot) && Files.exists(candidate)) {
                    Path realCandidate = candidate.toRealPath();
                    if (realCandidate.startsWith(realRoot) && Files.isRegularFile(realCandidate)) {
                        return Optional.of(new StaticAsset(
                                relPath, contentTypeFor(relPath), Files.readAllBytes(realCandidate)));
                    }
                }
            }
            String cpPath = "static/" + relPath;
            try (InputStream is = StudioServer.class.getClassLoader().getResourceAsStream(cpPath)) {
                if (is != null) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    is.transferTo(baos);
                    return Optional.of(new StaticAsset(relPath, contentTypeFor(relPath), baos.toByteArray()));
                }
            }
            return Optional.empty();
        }
    }

    private static StudioSettingsStore.ProviderEntry parseProviderEntry(
            JsonNode body,
            String forcedId,
            StudioSettingsStore.ProviderEntry existing
    ) {
        String name = nonBlank(textOrNull(body, "name"));
        if (name == null && existing != null) {
            name = existing.name();
        }
        String rawId = forcedId != null ? forcedId : nonBlank(textOrNull(body, "id"));
        if (rawId == null && name != null) {
            rawId = slugify(name);
        }
        String protocol = nonBlank(textOrNull(body, "protocol"));
        if (protocol == null && existing != null) {
            protocol = existing.protocol();
        }
        String baseUrl = nonBlank(textOrNull(body, "baseUrl"));
        if (baseUrl == null && existing != null) {
            baseUrl = existing.baseUrl();
        }
        boolean clearApiKey = body.path("clearApiKey").asBoolean(false);
        String rawApiKey = nonBlank(textOrNull(body, "apiKey"));
        String apiKey = clearApiKey ? null : (rawApiKey != null ? rawApiKey : (existing != null ? existing.apiKey() : null));

        Map<String, String> headers = body.has("defaultHeaders")
                ? preserveMaskedHeaders(readStringMap(body.get("defaultHeaders")),
                        existing != null ? existing.defaultHeaders() : Map.of(), false)
                : (existing != null ? existing.defaultHeaders() : Map.of());
        boolean enabled = body.has("enabled")
                ? body.get("enabled").asBoolean(true)
                : (existing == null || existing.enabled());

        List<StudioSettingsStore.ModelEntry> models = new ArrayList<>();
        JsonNode modelsNode = body.get("models");
        if (modelsNode != null && modelsNode.isArray()) {
            for (JsonNode m : modelsNode) {
                if (m == null || !m.isObject()) {
                    continue;
                }
                String mId = nonBlank(textOrNull(m, "id"));
                String wireModelId = nonBlank(textOrNull(m, "modelId"));
                if (mId == null) {
                    mId = wireModelId;
                }
                if (mId == null) {
                    continue;
                }
                String displayName = nonBlank(textOrNull(m, "displayName"));
                int contextWindow = m.path("contextWindow").asInt(128_000);
                int maxOutputTokens = m.path("maxOutputTokens").asInt(16_384);
                boolean vision = m.path("vision").asBoolean(false);
                boolean reasoning = m.path("reasoning").asBoolean(false);
                boolean toolCalling = m.path("toolCalling").asBoolean(true);
                boolean promptCaching = m.path("promptCaching").asBoolean(false);
                boolean mEnabled = m.path("enabled").asBoolean(true);
                models.add(new StudioSettingsStore.ModelEntry(
                        mId, wireModelId, displayName, contextWindow, maxOutputTokens,
                        vision, reasoning, toolCalling, promptCaching, mEnabled));
            }
        } else if (existing != null && !body.has("models")) {
            models.addAll(existing.models());
        }

        return new StudioSettingsStore.ProviderEntry(
                rawId, name != null ? name : rawId, protocol, baseUrl, apiKey, headers, enabled, models);
    }

    private static void validateProviderEntry(StudioSettingsStore.ProviderEntry entry) {
        if (entry.id() == null || entry.id().isBlank()) {
            throw new IllegalArgumentException("Provider id or name is required");
        }
        if (entry.baseUrl() == null || entry.baseUrl().isBlank()) {
            throw new IllegalArgumentException("Provider baseUrl is required");
        }
        if (!entry.baseUrl().startsWith("http://") && !entry.baseUrl().startsWith("https://")) {
            throw new IllegalArgumentException("Provider baseUrl must start with http:// or https://");
        }
        StudioModelRegistry.parseProtocol(entry.protocol());
    }

    private static StudioSettingsStore.McpServerEntry parseMcpServerEntry(
            JsonNode body,
            String forcedName,
            StudioSettingsStore.McpServerEntry existing
    ) {
        String name = forcedName != null ? forcedName : nonBlank(textOrNull(body, "name"));
        String transport = nonBlank(textOrNull(body, "transport"));
        if (transport == null && existing != null) {
            transport = existing.transport();
        }
        if (transport == null) {
            transport = body.hasNonNull("command") ? "stdio" : "streamable-http";
        }
        boolean enabled = body.has("enabled")
                ? body.get("enabled").asBoolean(true)
                : (existing == null || existing.enabled());
        Integer timeoutSeconds = body.hasNonNull("timeoutSeconds")
                ? body.get("timeoutSeconds").asInt(30)
                : (existing != null ? existing.timeoutSeconds() : 30);
        Boolean trustReadOnly = body.has("trustReadOnlyHint")
                ? body.get("trustReadOnlyHint").asBoolean(false)
                : (existing != null ? existing.trustReadOnlyHint() : Boolean.FALSE);
        String url = body.has("url")
                ? nonBlank(textOrNull(body, "url"))
                : (existing != null ? existing.url() : null);
        Map<String, String> headers = body.has("headers")
                ? preserveMaskedHeaders(readStringMap(body.get("headers")),
                        existing != null ? existing.headers() : Map.of(), false)
                : (existing != null ? existing.headers() : Map.of());
        boolean oauthEnabled = body.has("oauthEnabled")
                ? body.get("oauthEnabled").asBoolean(false)
                : (existing != null && existing.oauthEnabled());
        boolean clearClientSecret = body.path("clearClientSecret").asBoolean(false);
        StudioSettingsStore.McpOAuthEntry oauth = body.has("oauth")
                ? parseOAuthEntry(body.get("oauth"), existing != null ? existing.oauth() : null, clearClientSecret)
                : (existing != null ? existing.oauth() : StudioSettingsStore.McpOAuthEntry.empty());
        String command = body.has("command")
                ? nonBlank(textOrNull(body, "command"))
                : (existing != null ? existing.command() : null);
        List<String> args = body.has("args")
                ? readStringList(body.get("args"))
                : (existing != null ? existing.args() : List.of());
        Map<String, String> env = body.has("env")
                ? preserveMaskedHeaders(readStringMap(body.get("env")),
                        existing != null ? existing.env() : Map.of(), true)
                : (existing != null ? existing.env() : Map.of());
        String workingDirectory = body.has("workingDirectory")
                ? nonBlank(textOrNull(body, "workingDirectory"))
                : (existing != null ? existing.workingDirectory() : null);

        return new StudioSettingsStore.McpServerEntry(
                name, transport, enabled, timeoutSeconds, trustReadOnly,
                url, headers, oauthEnabled, oauth, command, args, env, workingDirectory);
    }

    private static StudioSettingsStore.McpOAuthEntry parseOAuthEntry(
            JsonNode node,
            StudioSettingsStore.McpOAuthEntry existing,
            boolean clearClientSecret
    ) {
        if (node == null || !node.isObject()) {
            return existing != null ? existing : StudioSettingsStore.McpOAuthEntry.empty();
        }
        String clientId = node.has("clientId")
                ? nonBlank(textOrNull(node, "clientId"))
                : (existing != null ? existing.clientId() : null);
        boolean clear = clearClientSecret || node.path("clearClientSecret").asBoolean(false);
        String rawSecret = nonBlank(textOrNull(node, "clientSecret"));
        String clientSecret = clear
                ? null
                : (rawSecret != null ? rawSecret : (existing != null ? existing.clientSecret() : null));
        List<String> scopes = node.has("scopes")
                ? parseScopesNode(node.get("scopes"))
                : (existing != null ? existing.scopes() : List.of());
        String authServerUrl = node.has("authorizationServerUrl")
                ? nonBlank(textOrNull(node, "authorizationServerUrl"))
                : (existing != null ? existing.authorizationServerUrl() : null);
        return new StudioSettingsStore.McpOAuthEntry(clientId, clientSecret, scopes, authServerUrl);
    }

    private static List<String> parseScopesNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isArray()) {
            return readStringList(node);
        }
        if (node.isTextual() && !node.asText().isBlank()) {
            List<String> out = new ArrayList<>();
            for (String part : node.asText().trim().split("[\\s,]+")) {
                if (!part.isBlank()) {
                    out.add(part.trim());
                }
            }
            return List.copyOf(out);
        }
        return List.of();
    }

    private static void validateMcpServerEntry(StudioSettingsStore.McpServerEntry entry) {
        if (entry.name() == null || entry.name().isBlank()) {
            throw new IllegalArgumentException("MCP server name is required");
        }
        if ("stdio".equalsIgnoreCase(entry.transport())) {
            if (entry.command() == null || entry.command().isBlank()) {
                throw new IllegalArgumentException("Stdio MCP server requires 'command'");
            }
        } else if ("streamable-http".equalsIgnoreCase(entry.transport())) {
            if (entry.url() == null || entry.url().isBlank()) {
                throw new IllegalArgumentException("HTTP MCP server requires 'url'");
            }
            if (!entry.url().startsWith("http://") && !entry.url().startsWith("https://")) {
                throw new IllegalArgumentException("MCP server url must start with http:// or https://");
            }
        } else {
            throw new IllegalArgumentException("Unsupported MCP transport: " + entry.transport());
        }
    }

    private static Map<String, String> preserveMaskedHeaders(
            Map<String, String> incoming,
            Map<String, String> existing,
            boolean maskAll
    ) {
        if (incoming == null || incoming.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : incoming.entrySet()) {
            String key = e.getKey();
            String val = e.getValue();
            if (existing != null && existing.containsKey(key) && (maskAll || isSensitiveHeaderName(key))) {
                String oldVal = existing.get(key);
                String maskedOld = StudioSettingsStore.maskSecret(oldVal);
                if (Objects.equals(val, maskedOld)) {
                    out.put(key, oldVal);
                    continue;
                }
            }
            out.put(key, val);
        }
        return Map.copyOf(out);
    }

    private static Map<String, String> maskSensitiveHeaders(Map<String, String> headers) {
        return maskMap(headers, false);
    }

    private static Map<String, String> maskMap(Map<String, String> map, boolean maskAll) {
        if (map == null || map.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (maskAll || isSensitiveHeaderName(e.getKey())) {
                String masked = StudioSettingsStore.maskSecret(e.getValue());
                out.put(e.getKey(), masked != null ? masked : "****");
            } else {
                out.put(e.getKey(), e.getValue());
            }
        }
        return Map.copyOf(out);
    }

    private static boolean isSensitiveHeaderName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("auth")
                || lower.contains("key")
                || lower.contains("token")
                || lower.contains("secret")
                || lower.contains("password")
                || lower.contains("cookie")
                || lower.contains("credential");
    }

    private static String buildOAuthCallbackHtml(String serverName, boolean ok, String error) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("type", "openhusky-mcp-oauth-complete");
        msg.put("serverName", serverName);
        msg.put("ok", ok);
        msg.put("error", error);
        String jsonPayload;
        try {
            jsonPayload = MAPPER.writeValueAsString(msg).replace("<", "\\u003c");
        } catch (IOException e) {
            jsonPayload = "{\"type\":\"openhusky-mcp-oauth-complete\",\"ok\":false}";
        }
        String title = ok ? "Authorization Complete" : "Authorization Failed";
        String bodyText = ok
                ? "MCP server" + (serverName != null ? " \"" + escapeHtml(serverName) + "\"" : "")
                        + " is now authorized. You can close this window."
                : "Authorization could not be completed"
                        + (error != null ? ": " + escapeHtml(error) : ".");
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1" />
                  <title>%s - OpenHusky Studio</title>
                  <style>
                    body { font-family: system-ui, -apple-system, sans-serif; background: #0f1115; color: #f1f5f9;
                           display: flex; align-items: center; justify-content: center; min-height: 100vh; margin: 0; padding: 24px; }
                    .card { max-width: 420px; width: 100%%; background: #181b22; border: 1px solid #2b313f;
                            border-radius: 16px; padding: 24px; box-sizing: border-box; text-align: center; }
                    h1 { font-size: 18px; margin: 0 0 8px; }
                    p { font-size: 13px; color: #94a3b8; line-height: 1.5; margin: 0 0 20px; word-break: break-word; }
                    .badge { display: inline-block; padding: 4px 10px; border-radius: 999px; font-size: 12px; font-weight: 600; margin-bottom: 12px;
                             background: %s; color: %s; }
                    button { background: #3b82f6; color: #fff; border: 0; border-radius: 10px; padding: 9px 18px;
                             font-size: 13px; font-weight: 600; cursor: pointer; }
                    button:hover { background: #2563eb; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div class="badge">%s</div>
                    <h1>%s</h1>
                    <p>%s</p>
                    <button type="button" onclick="window.close()">Close Window</button>
                  </div>
                  <script>
                    (function () {
                      var payload = %s;
                      try {
                        if (window.opener && !window.opener.closed) {
                          window.opener.postMessage(payload, window.location.origin);
                        }
                      } catch (e) {}
                      if (payload.ok) {
                        setTimeout(function () { try { window.close(); } catch (e) {} }, 900);
                      }
                    })();
                  </script>
                </body>
                </html>
                """.formatted(
                title,
                ok ? "rgba(16,185,129,0.16)" : "rgba(244,63,94,0.16)",
                ok ? "#34d399" : "#fb7185",
                ok ? "Connected" : "Failed",
                title,
                bodyText,
                jsonPayload
        );
    }

    private static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static Map<String, String> readStringMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> f = fields.next();
            String k = nonBlank(f.getKey());
            if (k != null && f.getValue() != null && !f.getValue().isNull()) {
                map.put(k, f.getValue().asText());
            }
        }
        return map;
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual()) {
                list.add(item.asText());
            }
        }
        return list;
    }

    private static String slugify(String raw) {
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
        s = s.replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "custom-provider" : s;
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String trimTrailingSlashes(String s) {
        if (s == null) {
            return "";
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    private static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private JsonNode readOptionalJsonBody(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return MAPPER.createObjectNode();
        }
        return parseJsonObject(exchange, raw);
    }

    private JsonNode readRequiredJsonBody(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Request body must not be empty"));
            return null;
        }
        return parseJsonObject(exchange, raw);
    }

    private JsonNode parseJsonObject(HttpExchange exchange, String raw) throws IOException {
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node == null || !node.isObject()) {
                sendJson(exchange, 400, Map.of("error", "Request body must be a JSON object"));
                return null;
            }
            return node;
        } catch (IOException e) {
            sendJson(exchange, 400, Map.of("error", "Invalid JSON body: " + e.getMessage()));
            return null;
        }
    }

    private static void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
        applyCors(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = MAPPER.writeValueAsBytes(payload);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }

    private static void sendHtml(HttpExchange exchange, int status, String html) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }

    private static void sendMethodNotAllowed(HttpExchange exchange, String allowHeader) throws IOException {
        exchange.getResponseHeaders().set("Allow", allowHeader);
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + exchange.getRequestMethod()));
    }

    private static void applyCors(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization, Accept");
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? urlDecode(pair.substring(0, eq)) : urlDecode(pair);
            String val = eq >= 0 ? urlDecode(pair.substring(eq + 1)) : "";
            params.put(key, val);
        }
        return params;
    }

    private static String urlDecode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private static int parseIntOrDefault(String raw, int defaultVal) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer parameter: " + raw);
        }
    }

    private static String contentTypeFor(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".json") || lower.endsWith(".map")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (lower.endsWith(".woff2")) {
            return "font/woff2";
        }
        return "application/octet-stream";
    }
}
