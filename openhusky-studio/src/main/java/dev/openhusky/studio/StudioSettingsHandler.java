package dev.openhusky.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.mcp.McpServerConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Handles {@code /api/settings} and {@code /api/settings/*} endpoints for agent limits,
 * environment/custom LLM providers, web search configuration, and MCP server management.
 */
final class StudioSettingsHandler {

    private final StudioConfig config;
    private final StudioModelRegistry modelRegistry;
    private final StudioSettingsStore settingsStore;
    private final StudioMcpOAuthManager oauthManager;
    private final DeepSeekWebTools envDefaultWebTools;
    private final StudioProfiles profiles;
    private final Consumer<StudioSettingsStore.StudioSettings> reloadAllFromSettings;

    StudioSettingsHandler(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            StudioSettingsStore settingsStore,
            StudioMcpOAuthManager oauthManager,
            DeepSeekWebTools envDefaultWebTools,
            StudioProfiles profiles,
            Consumer<StudioSettingsStore.StudioSettings> reloadAllFromSettings
    ) {
        this.config = config;
        this.modelRegistry = modelRegistry;
        this.settingsStore = settingsStore;
        this.oauthManager = oauthManager;
        this.envDefaultWebTools = envDefaultWebTools;
        this.profiles = profiles;
        this.reloadAllFromSettings = reloadAllFromSettings;
    }

    void handleGetSettings(HttpExchange exchange) throws IOException {
        StudioSettingsStore.StudioSettings settings = settingsStore.load();
        StudioHttp.sendJson(exchange, 200, buildSettingsPayload(settings));
    }

    void handleSettingsSubroute(HttpExchange exchange, String method, String tail) throws IOException {
        if (!"GET".equals(method) && config.configMode() == StudioConfigMode.READONLY) {
            StudioHttp.sendJson(exchange, 403, Map.of("error", StudioHttp.READONLY_ERROR));
            return;
        }

        if ("agent".equals(tail)) {
            if (!"PUT".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleUpdateAgentSettings(exchange, body);
            return;
        }

        if ("env-providers".equals(tail)) {
            if (!"PUT".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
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
                    StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                String id = StudioHttp.urlDecode(sub.substring(0, sub.length() - "/toggle".length()));
                JsonNode body = StudioHttp.readOptionalJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleToggleEnvProvider(exchange, id, body);
                return;
            }
            if ("DELETE".equals(method)) {
                String id = StudioHttp.urlDecode(sub);
                handleSetEnvProviderEnabled(exchange, id, false);
                return;
            }
            StudioHttp.sendMethodNotAllowed(exchange, "POST, DELETE, OPTIONS");
            return;
        }

        if ("providers".equals(tail)) {
            if (!"POST".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleCreateProvider(exchange, body);
            return;
        }

        if ("providers/test".equals(tail)) {
            if (!"POST".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleTestProvider(exchange, body);
            return;
        }

        if (tail.startsWith("providers/")) {
            String id = StudioHttp.urlDecode(tail.substring("providers/".length()));
            if ("PUT".equals(method)) {
                JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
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
            StudioHttp.sendMethodNotAllowed(exchange, "PUT, DELETE, OPTIONS");
            return;
        }

        if ("web-search".equals(tail)) {
            if (!"PUT".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleUpdateWebSearch(exchange, body);
            return;
        }

        if ("mcp".equals(tail)) {
            if (!"POST".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleCreateMcpServer(exchange, body);
            return;
        }

        if ("mcp/import".equals(tail)) {
            if (!"POST".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleImportMcpServers(exchange, body);
            return;
        }

        if ("mcp/export".equals(tail)) {
            if (!"GET".equals(method)) {
                StudioHttp.sendMethodNotAllowed(exchange, "GET, OPTIONS");
                return;
            }
            handleExportMcpServers(exchange);
            return;
        }

        if (tail.startsWith("mcp/")) {
            String sub = tail.substring("mcp/".length());
            if (sub.endsWith("/reconnect")) {
                if (!"POST".equals(method)) {
                    StudioHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                String name = StudioHttp.urlDecode(sub.substring(0, sub.length() - "/reconnect".length()));
                handleReconnectMcpServer(exchange, name);
                return;
            }
            String name = StudioHttp.urlDecode(sub);
            if ("PUT".equals(method)) {
                JsonNode body = StudioHttp.readRequiredJsonBody(exchange);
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
            StudioHttp.sendMethodNotAllowed(exchange, "PUT, DELETE, OPTIONS");
            return;
        }

        StudioHttp.sendJson(exchange, 404, Map.of("error", "Not Found: /api/settings/" + tail));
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
    }

    private void handleUpdateEnvProviders(HttpExchange exchange, JsonNode body) throws IOException {
        if (body.has("disabledEnvProviders") && body.get("disabledEnvProviders").isArray()) {
            List<String> nextDisabled = StudioHttp.readStringList(body.get("disabledEnvProviders"));
            StudioSettingsStore.StudioSettings updated = settingsStore.update(cur ->
                    new StudioSettingsStore.StudioSettings(
                            cur.providers(),
                            cur.webSearch(),
                            cur.mcpServers(),
                            cur.maxStepsPerTurn(),
                            nextDisabled
                    ));
            reloadAllFromSettings.accept(updated);
            StudioHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
            return;
        }
        String id = StudioHttp.nonBlank(StudioHttp.textOrNull(body, "id"));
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
    }

    private String requireKnownEnvProviderId(String rawId) {
        String trimmed = StudioHttp.nonBlank(rawId);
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
        StudioSettingsStore.ProviderEntry parsed = StudioSettingsCodec.parseProviderEntry(body, null, null);
        StudioSettingsCodec.validateProviderEntry(parsed);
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 201, Map.of(
                "provider", StudioSettingsCodec.encodeProviderDto(parsed),
                "defaultModelId", modelRegistry.defaultModelId()));
    }

    private void handleUpdateProvider(HttpExchange exchange, String id, JsonNode body) throws IOException {
        StudioSettingsStore.StudioSettings current = settingsStore.load();
        StudioSettingsStore.ProviderEntry existing = current.providers().stream()
                .filter(p -> id.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Provider not found: " + id));
        StudioSettingsStore.ProviderEntry parsed = StudioSettingsCodec.parseProviderEntry(body, id, existing);
        StudioSettingsCodec.validateProviderEntry(parsed);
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, Map.of(
                "provider", StudioSettingsCodec.encodeProviderDto(parsed),
                "defaultModelId", modelRegistry.defaultModelId()));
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, Map.of("deleted", true, "id", id, "defaultModelId", modelRegistry.defaultModelId()));
    }

    private void handleTestProvider(HttpExchange exchange, JsonNode body) throws IOException {
        String refId = StudioHttp.nonBlank(StudioHttp.textOrNull(body, "id"));
        StudioSettingsStore.ProviderEntry existing = null;
        if (refId != null) {
            existing = settingsStore.load().providers().stream()
                    .filter(p -> refId.equals(p.id()))
                    .findFirst()
                    .orElse(null);
        }
        StudioSettingsStore.ProviderEntry probeEntry =
                StudioSettingsCodec.parseProviderEntry(body, refId != null ? refId : "probe", existing);
        StudioModelRegistry.ProviderTestResult result = modelRegistry.testAndDiscoverModels(probeEntry);
        StudioHttp.sendJson(exchange, 200, result);
    }

    private void handleUpdateWebSearch(HttpExchange exchange, JsonNode body) throws IOException {
        StudioSettingsStore.StudioSettings updated = settingsStore.update(cur -> {
            StudioSettingsStore.WebSearchSettings prev = cur.webSearch();
            Boolean enabled = body.has("enabled") && !body.get("enabled").isNull()
                    ? body.get("enabled").asBoolean()
                    : prev.enabled();
            boolean clearApiKey = body.path("clearApiKey").asBoolean(false);
            String rawKey = StudioHttp.nonBlank(StudioHttp.textOrNull(body, "deepseekApiKey"));
            String nextKey = clearApiKey ? null : (rawKey != null ? rawKey : prev.deepseekApiKey());
            String nextBaseUrl = body.has("deepseekBaseUrl")
                    ? StudioHttp.nonBlank(StudioHttp.textOrNull(body, "deepseekBaseUrl"))
                    : prev.deepseekBaseUrl();
            return new StudioSettingsStore.StudioSettings(
                    cur.providers(),
                    new StudioSettingsStore.WebSearchSettings(enabled, nextKey, nextBaseUrl),
                    cur.mcpServers(),
                    cur.maxStepsPerTurn(),
                    cur.disabledEnvProviders()
            );
        });
        reloadAllFromSettings.accept(updated);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("webSearch", StudioSettingsCodec.encodeWebSearchDto(
                updated.webSearch(), profiles.deepSeekWebTools(), envDefaultWebTools));
        resp.put("webToolsEnabled", profiles.deepSeekWebTools().isConfigured());
        StudioHttp.sendJson(exchange, 200, resp);
    }

    private void handleCreateMcpServer(HttpExchange exchange, JsonNode body) throws IOException {
        StudioSettingsStore.McpServerEntry entry = StudioSettingsCodec.parseMcpServerEntry(body, null, null);
        StudioSettingsCodec.validateMcpServerEntry(entry);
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 201, Map.of(
                "server", StudioSettingsCodec.encodeMcpServerDto(entry, profiles.mcpServerStatus(entry.name()).orElse(null))));
    }

    private void handleUpdateMcpServer(HttpExchange exchange, String name, JsonNode body) throws IOException {
        StudioSettingsStore.StudioSettings current = settingsStore.load();
        StudioSettingsStore.McpServerEntry existing = current.mcpServers().stream()
                .filter(s -> name.equals(s.name()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + name));
        StudioSettingsStore.McpServerEntry entry = StudioSettingsCodec.parseMcpServerEntry(body, name, existing);
        StudioSettingsCodec.validateMcpServerEntry(entry);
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, Map.of(
                "server", StudioSettingsCodec.encodeMcpServerDto(entry, profiles.mcpServerStatus(name).orElse(null))));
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, Map.of("deleted", true, "name", name));
    }

    private void handleReconnectMcpServer(HttpExchange exchange, String name) throws IOException {
        StudioSettingsStore.StudioSettings current = settingsStore.load();
        reloadAllFromSettings.accept(current);
        StudioProfiles.McpServerRuntimeStatus status = profiles.mcpServerStatus(name)
                .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + name));
        StudioHttp.sendJson(exchange, 200, Map.of("server", status));
    }

    private void handleImportMcpServers(HttpExchange exchange, JsonNode body) throws IOException {
        final JsonNode rootNode;
        if (body.has("json") && body.get("json").isTextual()) {
            try {
                rootNode = StudioHttp.MAPPER.readTree(body.get("json").asText());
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
        String normalizedJson = StudioHttp.MAPPER.writeValueAsString(rootNode);
        McpServerConfig.parseMcpJson(normalizedJson);

        List<StudioSettingsStore.McpServerEntry> importedEntries = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = rootNode.get("mcpServers").fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String name = StudioHttp.nonBlank(field.getKey());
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
            String url = StudioHttp.nonBlank(StudioHttp.textOrNull(cfg, "url"));
            Map<String, String> headers = StudioHttp.readStringMap(cfg.get("headers"));
            JsonNode oauthNode = cfg.get("oauth");
            boolean oauthEnabled = cfg.path("oauthEnabled").asBoolean(oauthNode != null && oauthNode.isObject());
            StudioSettingsStore.McpOAuthEntry oauthEntry = StudioSettingsCodec.parseOAuthEntry(oauthNode, null, false);
            String command = StudioHttp.nonBlank(StudioHttp.textOrNull(cfg, "command"));
            List<String> args = StudioHttp.readStringList(cfg.get("args"));
            Map<String, String> env = StudioHttp.readStringMap(cfg.get("env"));
            String cwd = StudioHttp.nonBlank(StudioHttp.textOrNull(cfg, "cwd"));
            if (cwd == null) {
                cwd = StudioHttp.nonBlank(StudioHttp.textOrNull(cfg, "workingDirectory"));
            }
            StudioSettingsStore.McpServerEntry entry = new StudioSettingsStore.McpServerEntry(
                    name, transport, enabled, timeoutSec, trustRo, url, headers,
                    oauthEnabled, oauthEntry, command, args, env, cwd);
            StudioSettingsCodec.validateMcpServerEntry(entry);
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
        reloadAllFromSettings.accept(updated);
        StudioHttp.sendJson(exchange, 200, Map.of(
                "imported", importedEntries.size(),
                "mcpServers", StudioSettingsCodec.buildMergedMcpDtos(updated, profiles)
        ));
    }

    private void handleExportMcpServers(HttpExchange exchange) throws IOException {
        StudioSettingsStore.StudioSettings settings = settingsStore.load();
        StudioHttp.sendJson(exchange, 200, StudioSettingsCodec.buildMcpExportJson(settings));
    }

    private Map<String, Object> buildSettingsPayload(StudioSettingsStore.StudioSettings settings) {
        return StudioSettingsCodec.buildSettingsPayload(
                settings, config.configMode(), modelRegistry, profiles, envDefaultWebTools);
    }
}
