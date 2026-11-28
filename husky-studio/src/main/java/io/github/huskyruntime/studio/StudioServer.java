package io.github.huskyruntime.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.github.huskyruntime.agui.AgUiApprovalBroker;
import io.github.huskyruntime.agui.AgUiJdkHttpHandler;
import io.github.huskyruntime.agui.AgUiRunner;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.sandbox.FileEntry;
import io.github.huskyruntime.sandbox.SandboxException;
import io.github.huskyruntime.session.SessionException;
import io.github.huskyruntime.session.sqlite.SqliteSessionStore;
import io.github.huskyruntime.skills.SkillDefinition;
import io.github.huskyruntime.skills.SkillException;
import io.github.huskyruntime.skills.SkillLoadError;
import io.github.huskyruntime.skills.SkillMetadata;
import io.github.huskyruntime.skills.SkillRegistry;
import io.github.huskyruntime.skills.SkillResource;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure JDK 21 HTTP + Virtual-Thread workbench daemon serving:
 * <ul>
 *   <li>{@code /ag-ui/*} via {@link AgUiJdkHttpHandler}</li>
 *   <li>{@code /api/*} REST endpoints for sessions, models, permissions, workspace, and skills</li>
 *   <li>{@code /*} static React SPA assets from {@code --web-dir} or {@code classpath:/static/}</li>
 * </ul>
 */
public final class StudioServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StudioServer.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final int MAX_FILE_PREVIEW_BYTES = 64 * 1024;

    private final StudioConfig config;
    private final StudioModelRegistry modelRegistry;
    private final SqliteSessionStore sessionStore;
    private final AgUiApprovalBroker approvalBroker;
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

        SqliteSessionStore sessionStore = SqliteSessionStore.open(config.dbPath());
        AgUiApprovalBroker approvalBroker = new AgUiApprovalBroker(Duration.ofMinutes(10));
        StudioProfiles profiles = StudioProfiles.create(config, modelRegistry, sessionStore, approvalBroker, deepSeekWebTools);
        StudioSessionManager sessionManager = new StudioSessionManager(sessionStore, profiles, modelRegistry);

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
                config, modelRegistry, sessionStore, approvalBroker, profiles, sessionManager, runner, httpServer, executor);
        httpServer.createContext("/api", studio.new ApiHandler());
        httpServer.createContext("/", studio.new StaticHandler());
        httpServer.start();

        log.info("Husky Studio listening on http://{}:{} (workspace={}, defaultModel={})",
                config.host(), studio.port(), config.workspaceDir(), modelRegistry.defaultModelId());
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
            meta.put("name", "husky-studio");
            meta.put("version", "0.1.0-SNAPSHOT");
            meta.put("workspaceDir", config.workspaceDir().toString());
            meta.put("osSandboxEnabled", config.osSandbox());
            meta.put("osSandboxCapability", profiles.osSandboxCapability().name());
            meta.put("webToolsEnabled", profiles.deepSeekWebTools().isConfigured());
            meta.put("defaultProfileId", StudioProfiles.CODING_OPS);
            meta.put("defaultModelId", modelRegistry.defaultModelId());

            List<Map<String, Object>> modelDtos = new ArrayList<>();
            for (StudioModelRegistry.RegisteredModel rm : modelRegistry.list()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rm.spec().id());
                m.put("provider", rm.spec().provider());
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

            sendJson(exchange, 200, meta);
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
                    if (".husky".equals(relPath) || relPath.startsWith(".husky/")) {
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
                // SPA fallback for client-side routes
                asset = loadStaticAsset("index.html");
            }
            if (asset.isEmpty()) {
                byte[] fallback = ("Husky Studio UI bundle not found. Run `pnpm run build` in `husky-studio/web/`.\n")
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

    private static void sendMethodNotAllowed(HttpExchange exchange, String allowHeader) throws IOException {
        exchange.getResponseHeaders().set("Allow", allowHeader);
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + exchange.getRequestMethod()));
    }

    private static void applyCors(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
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
