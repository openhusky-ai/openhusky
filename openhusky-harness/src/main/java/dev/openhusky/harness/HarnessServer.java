package dev.openhusky.harness;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.mcp.McpServerConfig;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

/**
 * Pure JDK 21 HTTP + Virtual-Thread coding harness workbench daemon serving:
 * <ul>
 *   <li>{@code /ag-ui/*} via {@link AgUiJdkHttpHandler}</li>
 *   <li>{@code /api/*} REST endpoints for sessions, models, permissions, workspace, skills, settings, and MCP OAuth 2.1</li>
 *   <li>{@code /*} static React SPA assets from {@code --web-dir} or {@code classpath:/static/}</li>
 * </ul>
 */
public final class HarnessServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HarnessServer.class);

    private final HarnessConfig config;
    private final HarnessModelRegistry modelRegistry;
    private final SqliteSessionStore sessionStore;
    private final AgUiApprovalBroker approvalBroker;
    private final HarnessMcpOAuthManager oauthManager;
    private final DeepSeekWebTools envDefaultWebTools;
    private final HarnessProfiles profiles;
    private final HarnessSessionManager sessionManager;
    private final AgUiRunner agUiRunner;
    private final HttpServer httpServer;
    private final ExecutorService executor;
    private final HarnessWorkspaceApiHandler workspaceHandler;
    private final HarnessSettingsHandler settingsHandler;
    private final HarnessMcpOAuthHandler mcpOAuthHandler;

    private HarnessServer(
            HarnessConfig config,
            HarnessModelRegistry modelRegistry,
            SqliteSessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            HarnessSettingsStore settingsStore,
            HarnessMcpOAuthManager oauthManager,
            DeepSeekWebTools envDefaultWebTools,
            HarnessProfiles profiles,
            HarnessSessionManager sessionManager,
            AgUiRunner agUiRunner,
            HttpServer httpServer,
            ExecutorService executor
    ) {
        this.config = config;
        this.modelRegistry = modelRegistry;
        this.sessionStore = sessionStore;
        this.approvalBroker = approvalBroker;
        this.oauthManager = oauthManager;
        this.envDefaultWebTools = envDefaultWebTools;
        this.profiles = profiles;
        this.sessionManager = sessionManager;
        this.agUiRunner = agUiRunner;
        this.httpServer = httpServer;
        this.executor = executor;
        this.workspaceHandler = new HarnessWorkspaceApiHandler(config, modelRegistry, profiles, sessionManager);
        this.settingsHandler = new HarnessSettingsHandler(
                config, modelRegistry, settingsStore, oauthManager, envDefaultWebTools, profiles, this::reloadAllFromSettings);
        this.mcpOAuthHandler = new HarnessMcpOAuthHandler(
                config, settingsStore, oauthManager, profiles, this::port, this::reloadAllFromSettings);
    }

    public static HarnessServer start(HarnessConfig config) throws IOException {
        return start(config, HarnessModelRegistry.fromEnvironment(), DeepSeekWebTools.fromEnvironment());
    }

    public static HarnessServer start(HarnessConfig config, HarnessModelRegistry modelRegistry) throws IOException {
        return start(config, modelRegistry, DeepSeekWebTools.fromEnvironment());
    }

    public static HarnessServer start(
            HarnessConfig config,
            HarnessModelRegistry modelRegistry,
            DeepSeekWebTools deepSeekWebTools
    ) throws IOException {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(modelRegistry, "modelRegistry");
        HarnessConfig.migrateLegacyDataDirIfNeeded(config.workspaceDir());
        DeepSeekWebTools envWeb = deepSeekWebTools != null ? deepSeekWebTools : DeepSeekWebTools.fromEnvironment();

        HarnessSettingsStore settingsStore = new HarnessSettingsStore(config.settingsPath());
        HarnessSettingsStore.HarnessSettings initialSettings = settingsStore.load();
        // Keep studio-oauth-tokens.json filename for backward compatibility with existing .openhusky/ deployments
        HarnessMcpOAuthManager oauthManager = new HarnessMcpOAuthManager(
                config.settingsPath().resolveSibling("studio-oauth-tokens.json"));

        modelRegistry.applyCustomProviders(initialSettings.providers(), initialSettings.disabledEnvProviders());

        DeepSeekWebTools effectiveWeb = resolveEffectiveWebTools(envWeb, initialSettings.webSearch());
        SqliteSessionStore sessionStore = SqliteSessionStore.open(config.dbPath());
        AgUiApprovalBroker approvalBroker = new AgUiApprovalBroker(Duration.ofMinutes(10));
        HarnessProfiles profiles = HarnessProfiles.create(
                config,
                modelRegistry,
                sessionStore,
                approvalBroker,
                effectiveWeb,
                initialSettings.maxStepsPerTurn()
        );
        HarnessSessionManager sessionManager = new HarnessSessionManager(sessionStore, profiles, modelRegistry);

        if (!initialSettings.mcpServers().isEmpty() || !profiles.fileMcpConfigs().isEmpty()) {
            reloadRuntimeConfig(profiles, sessionManager, oauthManager, effectiveWeb, initialSettings);
        }

        HarnessProfiles.ProfileDescriptor defaultProfile = profiles.require(HarnessProfiles.CODING_OPS);
        AgUiRunner runner = AgUiRunner.builder(defaultProfile.runtime())
                .approvalBroker(approvalBroker)
                .sessionResolver(sessionManager::resolveForAgUiRun)
                .build();
        sessionManager.attachRunner(runner);

        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 0);
        httpServer.setExecutor(executor);
        httpServer.createContext("/ag-ui", AgUiJdkHttpHandler.builder(runner).corsAllowOrigin("*").build());

        HarnessServer server = new HarnessServer(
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
        httpServer.createContext("/api", server.new ApiHandler());
        httpServer.createContext("/", new HarnessStaticHandler(config.webDir()));
        httpServer.start();

        log.info("OpenHusky Harness listening on http://{}:{} (workspace={}, defaultModel={}, configMode={})",
                config.host(), server.port(), config.workspaceDir(), modelRegistry.defaultModelId(),
                config.configMode().id());
        return server;
    }

    public int port() {
        return httpServer.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://" + config.host() + ":" + port();
    }

    public HarnessConfig config() {
        return config;
    }

    public HarnessSessionManager sessionManager() {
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
        agUiRunner.abortAll("Server shutting down");
        try {
            httpServer.stop(0);
        } finally {
            try {
                profiles.close();
            } finally {
                try {
                    sessionStore.close();
                } finally {
                    HuskyExecutors.close(executor);
                }
            }
        }
    }

    private static DeepSeekWebTools resolveEffectiveWebTools(
            DeepSeekWebTools envDefault,
            HarnessSettingsStore.WebSearchSettings ui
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
            HarnessProfiles profiles,
            HarnessSessionManager sessionManager,
            HarnessMcpOAuthManager oauthManager,
            DeepSeekWebTools effectiveWeb,
            HarnessSettingsStore.HarnessSettings settings
    ) {
        List<McpServerConfig> uiConfigs = new ArrayList<>();
        Map<String, HarnessSettingsStore.McpServerEntry> uiMeta = new LinkedHashMap<>();
        for (HarnessSettingsStore.McpServerEntry entry : settings.mcpServers()) {
            if (entry == null || entry.name() == null) {
                continue;
            }
            uiMeta.put(entry.name(), entry);
            if (entry.enabled()) {
                try {
                    uiConfigs.add(HarnessProfiles.toMcpServerConfig(entry));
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

    private void reloadAllFromSettings(HarnessSettingsStore.HarnessSettings settings) {
        modelRegistry.applyCustomProviders(settings.providers(), settings.disabledEnvProviders());
        DeepSeekWebTools effectiveWeb = resolveEffectiveWebTools(envDefaultWebTools, settings.webSearch());
        reloadRuntimeConfig(profiles, sessionManager, oauthManager, effectiveWeb, settings);
    }

    private final class ApiHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if ("OPTIONS".equals(method)) {
                HarnessHttp.applyCors(exchange.getResponseHeaders());
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String rel = path.startsWith("/api") ? path.substring("/api".length()) : path;
            if (rel.endsWith("/") && rel.length() > 1) {
                rel = rel.substring(0, rel.length() - 1);
            }
            Map<String, String> query = HarnessHttp.parseQueryParams(exchange.getRequestURI().getRawQuery());

            try {
                routeApi(exchange, method, rel, query);
            } catch (IllegalArgumentException e) {
                HarnessHttp.sendJson(exchange, 400, Map.of("error", e.getMessage()));
            } catch (IllegalStateException e) {
                HarnessHttp.sendJson(exchange, 409, Map.of("error", e.getMessage()));
            } catch (SessionException e) {
                HarnessHttp.sendJson(exchange, 400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                log.warn("API error on {} {}: {}", method, path, e.getMessage(), e);
                HarnessHttp.sendJson(exchange, 500, Map.of(
                        "error", e.getMessage() != null ? e.getMessage() : "Internal server error"));
            }
        }

        private void routeApi(HttpExchange exchange, String method, String rel, Map<String, String> query)
                throws IOException {
            if ("/meta".equals(rel) && "GET".equals(method)) {
                workspaceHandler.handleGetMeta(exchange);
                return;
            }
            if ("/deepseek/balance".equals(rel) && "GET".equals(method)) {
                workspaceHandler.handleDeepSeekBalance(exchange);
                return;
            }
            if ("/settings".equals(rel) && "GET".equals(method)) {
                settingsHandler.handleGetSettings(exchange);
                return;
            }
            if (rel.startsWith("/settings/")) {
                settingsHandler.handleSettingsSubroute(exchange, method, rel.substring("/settings/".length()));
                return;
            }
            if (rel.startsWith("/mcp/oauth/")) {
                mcpOAuthHandler.handleMcpOAuthSubroute(exchange, method, rel.substring("/mcp/oauth/".length()), query);
                return;
            }
            if ("/sessions".equals(rel)) {
                workspaceHandler.handleSessions(exchange, method, query);
                return;
            }
            if (rel.startsWith("/sessions/")) {
                workspaceHandler.handleSessionSubroute(exchange, method, rel.substring("/sessions/".length()));
                return;
            }
            if ("/workspace/files".equals(rel) && "GET".equals(method)) {
                workspaceHandler.handleListWorkspaceFiles(exchange, query.get("path"));
                return;
            }
            if ("/workspace/file".equals(rel) && "GET".equals(method)) {
                workspaceHandler.handleReadWorkspaceFile(exchange, query.get("path"));
                return;
            }
            if ("/skills/reload".equals(rel) && "POST".equals(method)) {
                workspaceHandler.handleReloadSkills(exchange);
                return;
            }
            if (rel.startsWith("/skills/")) {
                workspaceHandler.handleGetSkill(exchange, method, rel.substring("/skills/".length()), query);
                return;
            }
            HarnessHttp.sendJson(exchange, 404, Map.of("error", "Not Found: /api" + rel));
        }
    }
}
