package dev.openhusky.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.sandbox.FileEntry;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.skills.SkillDefinition;
import dev.openhusky.skills.SkillException;
import dev.openhusky.skills.SkillLoadError;
import dev.openhusky.skills.SkillMetadata;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillResource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Handles core Studio workbench REST endpoints: {@code /api/meta}, {@code /api/deepseek/balance},
 * {@code /api/sessions*}, {@code /api/workspace/*}, and {@code /api/skills/*}.
 */
final class StudioWorkspaceApiHandler {

    private static final int MAX_FILE_PREVIEW_BYTES = 64 * 1024;

    private final StudioConfig config;
    private final StudioModelRegistry modelRegistry;
    private final StudioProfiles profiles;
    private final StudioSessionManager sessionManager;

    StudioWorkspaceApiHandler(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            StudioProfiles profiles,
            StudioSessionManager sessionManager
    ) {
        this.config = config;
        this.modelRegistry = modelRegistry;
        this.profiles = profiles;
        this.sessionManager = sessionManager;
    }

    void handleGetMeta(HttpExchange exchange) throws IOException {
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
        meta.put("mcpServers", profiles.mcpServerStatuses());

        StudioHttp.sendJson(exchange, 200, meta);
    }

    void handleDeepSeekBalance(HttpExchange exchange) throws IOException {
        StudioHttp.sendJson(exchange, 200, profiles.deepSeekWebTools().fetchBalance());
    }

    void handleSessions(HttpExchange exchange, String method, Map<String, String> query) throws IOException {
        if ("GET".equals(method)) {
            String q = query.get("q");
            int limit = StudioHttp.parseIntOrDefault(query.get("limit"), 50);
            StudioHttp.sendJson(exchange, 200, Map.of("sessions", sessionManager.listSessions(q, limit)));
            return;
        }
        if ("POST".equals(method)) {
            handleCreateSession(exchange);
            return;
        }
        StudioHttp.sendMethodNotAllowed(exchange, "GET, POST, OPTIONS");
    }

    private void handleCreateSession(HttpExchange exchange) throws IOException {
        JsonNode body = StudioHttp.readOptionalJsonBody(exchange);
        if (body == null) {
            return;
        }
        String title = StudioHttp.textOrNull(body, "title");
        String profileId = StudioHttp.textOrNull(body, "profileId");
        String modelId = StudioHttp.textOrNull(body, "modelId");
        String effort = StudioHttp.textOrNull(body, "reasoningEffort");
        String permissionMode = StudioHttp.textOrNull(body, "permissionMode");
        StudioSessionManager.SessionSummaryDto created =
                sessionManager.createSession(title, profileId, modelId, effort, permissionMode);
        StudioHttp.sendJson(exchange, 201, created);
    }

    void handleSessionSubroute(HttpExchange exchange, String method, String tail) throws IOException {
        String[] parts = tail.split("/", 2);
        String sessionId = StudioHttp.urlDecode(parts[0]);
        if (parts.length == 1) {
            if ("GET".equals(method)) {
                Optional<StudioSessionManager.SessionDetailDto> detail = sessionManager.getSessionDetail(sessionId);
                if (detail.isEmpty()) {
                    StudioHttp.sendJson(exchange, 404, Map.of("error", "Session not found: " + sessionId));
                    return;
                }
                StudioHttp.sendJson(exchange, 200, detail.get());
                return;
            }
            if ("DELETE".equals(method)) {
                boolean deleted = sessionManager.deleteSession(sessionId);
                if (!deleted) {
                    StudioHttp.sendJson(exchange, 404, Map.of("error", "Session not found: " + sessionId));
                    return;
                }
                StudioHttp.sendJson(exchange, 200, Map.of("deleted", true, "id", sessionId));
                return;
            }
            StudioHttp.sendMethodNotAllowed(exchange, "GET, DELETE, OPTIONS");
            return;
        }

        if (!"POST".equals(method)) {
            StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
            return;
        }
        String action = parts[1];
        switch (action) {
            case "fork" -> {
                JsonNode body = StudioHttp.readOptionalJsonBody(exchange);
                if (body == null) {
                    return;
                }
                String fromEntryId = StudioHttp.textOrNull(body, "fromEntryId");
                String title = StudioHttp.textOrNull(body, "title");
                StudioHttp.sendJson(exchange, 201, sessionManager.forkSession(sessionId, fromEntryId, title));
            }
            case "rewind" -> {
                JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                String entryId = StudioHttp.textOrNull(body, "entryId");
                StudioHttp.sendJson(exchange, 200, sessionManager.rewindSession(sessionId, entryId));
            }
            case "model" -> {
                JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                String modelId = StudioHttp.textOrNull(body, "modelId");
                String effort = StudioHttp.textOrNull(body, "reasoningEffort");
                StudioHttp.sendJson(exchange, 200, sessionManager.updateModel(sessionId, modelId, effort));
            }
            case "permission" -> {
                JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
                if (body == null) {
                    return;
                }
                String mode = StudioHttp.textOrNull(body, "mode");
                StudioHttp.sendJson(exchange, 200, sessionManager.updatePermissionMode(sessionId, mode));
            }
            case "compact" -> StudioHttp.sendJson(exchange, 200, sessionManager.compactSession(sessionId));
            default -> StudioHttp.sendJson(exchange, 404, Map.of("error", "Unknown session action: " + action));
        }
    }

    void handleListWorkspaceFiles(HttpExchange exchange, String rawPath) throws IOException {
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
            StudioHttp.sendJson(exchange, 200, Map.of("root", dir, "files", files));
        } catch (SandboxException e) {
            StudioHttp.sendJson(exchange, classifySandboxError(e), Map.of("error", e.getMessage()));
        }
    }

    void handleReadWorkspaceFile(HttpExchange exchange, String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            StudioHttp.sendJson(exchange, 400, Map.of("error", "Query parameter 'path' is required"));
            return;
        }
        String relPath = rawPath.trim();
        try (InputStream is = profiles.codingSandbox().openReadStream(relPath)) {
            byte[] buffer = is.readNBytes(MAX_FILE_PREVIEW_BYTES + 1);
            boolean truncated = buffer.length > MAX_FILE_PREVIEW_BYTES;
            int len = truncated ? MAX_FILE_PREVIEW_BYTES : buffer.length;
            for (int i = 0; i < len; i++) {
                if (buffer[i] == 0) {
                    StudioHttp.sendJson(exchange, 415, Map.of("error", "Binary file cannot be previewed: " + relPath));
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
                StudioHttp.sendJson(exchange, 415, Map.of("error", "File is not valid UTF-8 text: " + relPath));
                return;
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("path", relPath);
            resp.put("content", text);
            resp.put("bytes", len);
            resp.put("truncated", truncated);
            StudioHttp.sendJson(exchange, 200, resp);
        } catch (SandboxException e) {
            StudioHttp.sendJson(exchange, classifySandboxError(e), Map.of("error", e.getMessage()));
        }
    }

    void handleGetSkill(HttpExchange exchange, String method, String tail, Map<String, String> query)
            throws IOException {
        if (!"GET".equals(method)) {
            StudioHttp.sendMethodNotAllowed(exchange, "GET, OPTIONS");
            return;
        }
        String[] parts = tail.split("/", 3);
        if (parts.length < 2) {
            StudioHttp.sendJson(exchange, 404, Map.of("error", "Expected /api/skills/{profileId}/{name}"));
            return;
        }
        String profileId = StudioHttp.urlDecode(parts[0]);
        String skillName = StudioHttp.urlDecode(parts[1]);
        StudioProfiles.ProfileDescriptor profile = profiles.find(profileId).orElse(null);
        if (profile == null) {
            StudioHttp.sendJson(exchange, 404, Map.of("error", "Unknown profile: " + profileId));
            return;
        }
        Optional<SkillDefinition> defOpt = profile.skillRegistry().loadDefinition(skillName);
        if (defOpt.isEmpty()) {
            StudioHttp.sendJson(exchange, 404, Map.of("error", "Unknown skill: " + skillName));
            return;
        }

        if (parts.length == 3 && "resource".equals(parts[2])) {
            String resPath = query.get("path");
            if (resPath == null || resPath.isBlank()) {
                StudioHttp.sendJson(exchange, 400, Map.of("error", "Query parameter 'path' is required"));
                return;
            }
            try {
                String content = profile.skillRegistry().readResourceText(skillName, resPath.trim());
                StudioHttp.sendJson(exchange, 200, Map.of("skillName", skillName, "path", resPath.trim(), "content", content));
            } catch (SkillException e) {
                StudioHttp.sendJson(exchange, 400, Map.of("error", e.getMessage()));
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
        StudioHttp.sendJson(exchange, 200, payload);
    }

    void handleReloadSkills(HttpExchange exchange) throws IOException {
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
        StudioHttp.sendJson(exchange, 200, Map.of(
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

    private static int classifySandboxError(SandboxException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        if (msg.contains("does not exist") || msg.contains("not a regular file")) {
            return 404;
        }
        return 400;
    }
}
