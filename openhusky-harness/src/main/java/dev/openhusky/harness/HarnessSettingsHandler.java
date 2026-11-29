package dev.openhusky.harness;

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
final class HarnessSettingsHandler {

    private final HarnessConfig config;
    private final HarnessModelRegistry modelRegistry;
    private final HarnessSettingsStore settingsStore;
    private final HarnessMcpOAuthManager oauthManager;
    private final DeepSeekWebTools envDefaultWebTools;
    private final HarnessProfiles profiles;
    private final Consumer<HarnessSettingsStore.HarnessSettings> reloadAllFromSettings;

    HarnessSettingsHandler(
            HarnessConfig config,
            HarnessModelRegistry modelRegistry,
            HarnessSettingsStore settingsStore,
            HarnessMcpOAuthManager oauthManager,
            DeepSeekWebTools envDefaultWebTools,
            HarnessProfiles profiles,
            Consumer<HarnessSettingsStore.HarnessSettings> reloadAllFromSettings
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
        HarnessSettingsStore.HarnessSettings settings = settingsStore.load();
        HarnessHttp.sendJson(exchange, 200, buildSettingsPayload(settings));
    }

    void handleSettingsSubroute(HttpExchange exchange, String method, String tail) throws IOException {
        if (!"GET".equals(method) && config.configMode() == HarnessConfigMode.READONLY) {
            HarnessHttp.sendJson(exchange, 403, Map.of("error", HarnessHttp.READONLY_ERROR));
            return;
        }

        if ("agent".equals(tail)) {
            if (!"PUT".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleUpdateAgentSettings(exchange, body);
            return;
        }

        if ("env-providers".equals(tail)) {
            if (!"PUT".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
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
                    HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                String id = HarnessHttp.urlDecode(sub.substring(0, sub.length() - "/toggle".length()));
                JsonNode body = HarnessHttp.readOptionalJsonBody(exchange);
                if (body == null) {
                    return;
                }
                handleToggleEnvProvider(exchange, id, body);
                return;
            }
            if ("DELETE".equals(method)) {
                String id = HarnessHttp.urlDecode(sub);
                handleSetEnvProviderEnabled(exchange, id, false);
                return;
            }
            HarnessHttp.sendMethodNotAllowed(exchange, "POST, DELETE, OPTIONS");
            return;
        }

        if ("providers".equals(tail)) {
            if (!"POST".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleCreateProvider(exchange, body);
            return;
        }

        if ("providers/test".equals(tail)) {
            if (!"POST".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleTestProvider(exchange, body);
            return;
        }

        if (tail.startsWith("providers/")) {
            String id = HarnessHttp.urlDecode(tail.substring("providers/".length()));
            if ("PUT".equals(method)) {
                JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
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
            HarnessHttp.sendMethodNotAllowed(exchange, "PUT, DELETE, OPTIONS");
            return;
        }

        if ("web-search".equals(tail)) {
            if (!"PUT".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "PUT, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleUpdateWebSearch(exchange, body);
            return;
        }

        if ("mcp".equals(tail)) {
            if (!"POST".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleCreateMcpServer(exchange, body);
            return;
        }

        if ("mcp/import".equals(tail)) {
            if (!"POST".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                return;
            }
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
            if (body == null) {
                return;
            }
            handleImportMcpServers(exchange, body);
            return;
        }

        if ("mcp/export".equals(tail)) {
            if (!"GET".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "GET, OPTIONS");
                return;
            }
            handleExportMcpServers(exchange);
            return;
        }

        if (tail.startsWith("mcp/")) {
            String sub = tail.substring("mcp/".length());
            if (sub.endsWith("/reconnect")) {
                if (!"POST".equals(method)) {
                    HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
                    return;
                }
                String name = HarnessHttp.urlDecode(sub.substring(0, sub.length() - "/reconnect".length()));
                handleReconnectMcpServer(exchange, name);
                return;
            }
            String name = HarnessHttp.urlDecode(sub);
            if ("PUT".equals(method)) {
                JsonNode body = HarnessHttp.readRequiredJsonBody(exchange);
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
            HarnessHttp.sendMethodNotAllowed(exchange, "PUT, DELETE, OPTIONS");
            return;
        }

        HarnessHttp.sendJson(exchange, 404, Map.of("error", "Not Found: /api/settings/" + tail));
    }

    private void handleUpdateAgentSettings(HttpExchange exchange, JsonNode body) throws IOException {
        JsonNode maxStepsNode = body.get("maxStepsPerTurn");
        if (maxStepsNode == null || maxStepsNode.isNull() || !maxStepsNode.isIntegralNumber() || !maxStepsNode.canConvertToInt()) {
            throw new IllegalArgumentException(
                    "Field 'maxStepsPerTurn' must be an integer between "
                            + HarnessSettingsStore.MIN_MAX_STEPS_PER_TURN
                            + " and "
                            + HarnessSettingsStore.MAX_MAX_STEPS_PER_TURN);
        }
        int maxSteps = maxStepsNode.asInt();
        if (maxSteps < HarnessSettingsStore.MIN_MAX_STEPS_PER_TURN
                || maxSteps > HarnessSettingsStore.MAX_MAX_STEPS_PER_TURN) {
            throw new IllegalArgumentException(
                    "Field 'maxStepsPerTurn' must be between "
                            + HarnessSettingsStore.MIN_MAX_STEPS_PER_TURN
                            + " and "
                            + HarnessSettingsStore.MAX_MAX_STEPS_PER_TURN);
        }
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur ->
                new HarnessSettingsStore.HarnessSettings(
                        cur.providers(),
                        cur.webSearch(),
                        cur.mcpServers(),
                        maxSteps,
                        cur.disabledEnvProviders()
                ));
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
    }

    private void handleUpdateEnvProviders(HttpExchange exchange, JsonNode body) throws IOException {
        if (body.has("disabledEnvProviders") && body.get("disabledEnvProviders").isArray()) {
            List<String> nextDisabled = HarnessHttp.readStringList(body.get("disabledEnvProviders"));
            HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur ->
                    new HarnessSettingsStore.HarnessSettings(
                            cur.providers(),
                            cur.webSearch(),
                            cur.mcpServers(),
                            cur.maxStepsPerTurn(),
                            nextDisabled
                    ));
            reloadAllFromSettings.accept(updated);
            HarnessHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
            return;
        }
        String id = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "id"));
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
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            Set<String> disabled = new LinkedHashSet<>(cur.disabledEnvProviders());
            boolean currentlyDisabled = isEnvProviderKeyDisabled(targetId, disabled);
            boolean nextEnabled = explicitEnabled != null ? explicitEnabled : currentlyDisabled;
            updateDisabledSet(disabled, targetId, nextEnabled);
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(),
                    cur.webSearch(),
                    cur.mcpServers(),
                    cur.maxStepsPerTurn(),
                    List.copyOf(disabled)
            );
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
    }

    private void handleSetEnvProviderEnabled(HttpExchange exchange, String id, boolean enabled) throws IOException {
        String targetId = requireKnownEnvProviderId(id);
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            Set<String> disabled = new LinkedHashSet<>(cur.disabledEnvProviders());
            updateDisabledSet(disabled, targetId, enabled);
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(),
                    cur.webSearch(),
                    cur.mcpServers(),
                    cur.maxStepsPerTurn(),
                    List.copyOf(disabled)
            );
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, buildSettingsPayload(updated));
    }

    private String requireKnownEnvProviderId(String rawId) {
        String trimmed = HarnessHttp.nonBlank(rawId);
        if (trimmed == null) {
            throw new IllegalArgumentException("Environment provider id is required");
        }
        for (HarnessModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
            String envId = HarnessModelRegistry.envProviderIdFor(rm);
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
            for (HarnessModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
                if (envProviderId.equals(HarnessModelRegistry.envProviderIdFor(rm))) {
                    disabled.remove(rm.source());
                }
            }
        } else {
            disabled.add(envProviderId);
        }
    }

    private boolean isEnvProviderKeyDisabled(String envProviderId, Set<String> disabled) {
        for (HarnessModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
            if (envProviderId.equals(HarnessModelRegistry.envProviderIdFor(rm))) {
                return HarnessModelRegistry.isEnvModelDisabled(rm, disabled);
            }
        }
        return disabled.contains(envProviderId);
    }

    private void handleCreateProvider(HttpExchange exchange, JsonNode body) throws IOException {
        HarnessSettingsStore.ProviderEntry parsed = HarnessSettingsCodec.parseProviderEntry(body, null, null);
        HarnessSettingsCodec.validateProviderEntry(parsed);
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            for (HarnessSettingsStore.ProviderEntry existing : cur.providers()) {
                if (parsed.id().equals(existing.id())) {
                    throw new IllegalStateException("Provider already exists: " + parsed.id());
                }
            }
            List<HarnessSettingsStore.ProviderEntry> next = new ArrayList<>(cur.providers());
            next.add(parsed);
            return new HarnessSettingsStore.HarnessSettings(
                    next, cur.webSearch(), cur.mcpServers(), cur.maxStepsPerTurn(), cur.disabledEnvProviders());
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 201, Map.of(
                "provider", HarnessSettingsCodec.encodeProviderDto(parsed),
                "defaultModelId", modelRegistry.defaultModelId()));
    }

    private void handleUpdateProvider(HttpExchange exchange, String id, JsonNode body) throws IOException {
        HarnessSettingsStore.HarnessSettings current = settingsStore.load();
        HarnessSettingsStore.ProviderEntry existing = current.providers().stream()
                .filter(p -> id.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Provider not found: " + id));
        HarnessSettingsStore.ProviderEntry parsed = HarnessSettingsCodec.parseProviderEntry(body, id, existing);
        HarnessSettingsCodec.validateProviderEntry(parsed);
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            List<HarnessSettingsStore.ProviderEntry> next = new ArrayList<>();
            boolean replaced = false;
            for (HarnessSettingsStore.ProviderEntry p : cur.providers()) {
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
            return new HarnessSettingsStore.HarnessSettings(
                    next, cur.webSearch(), cur.mcpServers(), cur.maxStepsPerTurn(), cur.disabledEnvProviders());
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, Map.of(
                "provider", HarnessSettingsCodec.encodeProviderDto(parsed),
                "defaultModelId", modelRegistry.defaultModelId()));
    }

    private void handleDeleteProvider(HttpExchange exchange, String id) throws IOException {
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            List<HarnessSettingsStore.ProviderEntry> next = cur.providers().stream()
                    .filter(p -> !id.equals(p.id()))
                    .toList();
            if (next.size() == cur.providers().size()) {
                throw new IllegalArgumentException("Provider not found: " + id);
            }
            return new HarnessSettingsStore.HarnessSettings(
                    next, cur.webSearch(), cur.mcpServers(), cur.maxStepsPerTurn(), cur.disabledEnvProviders());
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, Map.of("deleted", true, "id", id, "defaultModelId", modelRegistry.defaultModelId()));
    }

    private void handleTestProvider(HttpExchange exchange, JsonNode body) throws IOException {
        String refId = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "id"));
        HarnessSettingsStore.ProviderEntry existing = null;
        if (refId != null) {
            existing = settingsStore.load().providers().stream()
                    .filter(p -> refId.equals(p.id()))
                    .findFirst()
                    .orElse(null);
        }
        HarnessSettingsStore.ProviderEntry probeEntry =
                HarnessSettingsCodec.parseProviderEntry(body, refId != null ? refId : "probe", existing);
        HarnessModelRegistry.ProviderTestResult result = modelRegistry.testAndDiscoverModels(probeEntry);
        HarnessHttp.sendJson(exchange, 200, result);
    }

    private void handleUpdateWebSearch(HttpExchange exchange, JsonNode body) throws IOException {
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            HarnessSettingsStore.WebSearchSettings prev = cur.webSearch();
            Boolean enabled = body.has("enabled") && !body.get("enabled").isNull()
                    ? body.get("enabled").asBoolean()
                    : prev.enabled();
            boolean clearApiKey = body.path("clearApiKey").asBoolean(false);
            String rawKey = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "deepseekApiKey"));
            String nextKey = clearApiKey ? null : (rawKey != null ? rawKey : prev.deepseekApiKey());
            String nextBaseUrl = body.has("deepseekBaseUrl")
                    ? HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "deepseekBaseUrl"))
                    : prev.deepseekBaseUrl();
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(),
                    new HarnessSettingsStore.WebSearchSettings(enabled, nextKey, nextBaseUrl),
                    cur.mcpServers(),
                    cur.maxStepsPerTurn(),
                    cur.disabledEnvProviders()
            );
        });
        reloadAllFromSettings.accept(updated);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("webSearch", HarnessSettingsCodec.encodeWebSearchDto(
                updated.webSearch(), profiles.deepSeekWebTools(), envDefaultWebTools));
        resp.put("webToolsEnabled", profiles.deepSeekWebTools().isConfigured());
        HarnessHttp.sendJson(exchange, 200, resp);
    }

    private void handleCreateMcpServer(HttpExchange exchange, JsonNode body) throws IOException {
        HarnessSettingsStore.McpServerEntry entry = HarnessSettingsCodec.parseMcpServerEntry(body, null, null);
        HarnessSettingsCodec.validateMcpServerEntry(entry);
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            for (HarnessSettingsStore.McpServerEntry existing : cur.mcpServers()) {
                if (entry.name().equals(existing.name())) {
                    throw new IllegalStateException("MCP server already exists: " + entry.name());
                }
            }
            List<HarnessSettingsStore.McpServerEntry> next = new ArrayList<>(cur.mcpServers());
            next.add(entry);
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(), cur.webSearch(), next, cur.maxStepsPerTurn(), cur.disabledEnvProviders());
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 201, Map.of(
                "server", HarnessSettingsCodec.encodeMcpServerDto(entry, profiles.mcpServerStatus(entry.name()).orElse(null))));
    }

    private void handleUpdateMcpServer(HttpExchange exchange, String name, JsonNode body) throws IOException {
        HarnessSettingsStore.HarnessSettings current = settingsStore.load();
        HarnessSettingsStore.McpServerEntry existing = current.mcpServers().stream()
                .filter(s -> name.equals(s.name()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + name));
        HarnessSettingsStore.McpServerEntry entry = HarnessSettingsCodec.parseMcpServerEntry(body, name, existing);
        HarnessSettingsCodec.validateMcpServerEntry(entry);
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            List<HarnessSettingsStore.McpServerEntry> next = new ArrayList<>();
            boolean replaced = false;
            for (HarnessSettingsStore.McpServerEntry s : cur.mcpServers()) {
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
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(), cur.webSearch(), next, cur.maxStepsPerTurn(), cur.disabledEnvProviders());
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, Map.of(
                "server", HarnessSettingsCodec.encodeMcpServerDto(entry, profiles.mcpServerStatus(name).orElse(null))));
    }

    private void handleDeleteMcpServer(HttpExchange exchange, String name) throws IOException {
        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            List<HarnessSettingsStore.McpServerEntry> next = cur.mcpServers().stream()
                    .filter(s -> !name.equals(s.name()))
                    .toList();
            if (next.size() == cur.mcpServers().size()) {
                throw new IllegalArgumentException("MCP server not found: " + name);
            }
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(), cur.webSearch(), next, cur.maxStepsPerTurn(), cur.disabledEnvProviders());
        });
        oauthManager.disconnect(name);
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, Map.of("deleted", true, "name", name));
    }

    private void handleReconnectMcpServer(HttpExchange exchange, String name) throws IOException {
        HarnessSettingsStore.HarnessSettings current = settingsStore.load();
        reloadAllFromSettings.accept(current);
        HarnessProfiles.McpServerRuntimeStatus status = profiles.mcpServerStatus(name)
                .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + name));
        HarnessHttp.sendJson(exchange, 200, Map.of("server", status));
    }

    private void handleImportMcpServers(HttpExchange exchange, JsonNode body) throws IOException {
        final JsonNode rootNode;
        if (body.has("json") && body.get("json").isTextual()) {
            try {
                rootNode = HarnessHttp.MAPPER.readTree(body.get("json").asText());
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
        String normalizedJson = HarnessHttp.MAPPER.writeValueAsString(rootNode);
        McpServerConfig.parseMcpJson(normalizedJson);

        List<HarnessSettingsStore.McpServerEntry> importedEntries = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = rootNode.get("mcpServers").fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String name = HarnessHttp.nonBlank(field.getKey());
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
            String url = HarnessHttp.nonBlank(HarnessHttp.textOrNull(cfg, "url"));
            Map<String, String> headers = HarnessHttp.readStringMap(cfg.get("headers"));
            JsonNode oauthNode = cfg.get("oauth");
            boolean oauthEnabled = cfg.path("oauthEnabled").asBoolean(oauthNode != null && oauthNode.isObject());
            HarnessSettingsStore.McpOAuthEntry oauthEntry = HarnessSettingsCodec.parseOAuthEntry(oauthNode, null, false);
            String command = HarnessHttp.nonBlank(HarnessHttp.textOrNull(cfg, "command"));
            List<String> args = HarnessHttp.readStringList(cfg.get("args"));
            Map<String, String> env = HarnessHttp.readStringMap(cfg.get("env"));
            String cwd = HarnessHttp.nonBlank(HarnessHttp.textOrNull(cfg, "cwd"));
            if (cwd == null) {
                cwd = HarnessHttp.nonBlank(HarnessHttp.textOrNull(cfg, "workingDirectory"));
            }
            HarnessSettingsStore.McpServerEntry entry = new HarnessSettingsStore.McpServerEntry(
                    name, transport, enabled, timeoutSec, trustRo, url, headers,
                    oauthEnabled, oauthEntry, command, args, env, cwd);
            HarnessSettingsCodec.validateMcpServerEntry(entry);
            importedEntries.add(entry);
        }

        HarnessSettingsStore.HarnessSettings updated = settingsStore.update(cur -> {
            Map<String, HarnessSettingsStore.McpServerEntry> byName = new LinkedHashMap<>();
            for (HarnessSettingsStore.McpServerEntry existing : cur.mcpServers()) {
                byName.put(existing.name(), existing);
            }
            for (HarnessSettingsStore.McpServerEntry imp : importedEntries) {
                byName.put(imp.name(), imp);
            }
            return new HarnessSettingsStore.HarnessSettings(
                    cur.providers(),
                    cur.webSearch(),
                    List.copyOf(byName.values()),
                    cur.maxStepsPerTurn(),
                    cur.disabledEnvProviders());
        });
        reloadAllFromSettings.accept(updated);
        HarnessHttp.sendJson(exchange, 200, Map.of(
                "imported", importedEntries.size(),
                "mcpServers", HarnessSettingsCodec.buildMergedMcpDtos(updated, profiles)
        ));
    }

    private void handleExportMcpServers(HttpExchange exchange) throws IOException {
        HarnessSettingsStore.HarnessSettings settings = settingsStore.load();
        HarnessHttp.sendJson(exchange, 200, HarnessSettingsCodec.buildMcpExportJson(settings));
    }

    private Map<String, Object> buildSettingsPayload(HarnessSettingsStore.HarnessSettings settings) {
        return HarnessSettingsCodec.buildSettingsPayload(
                settings, config.configMode(), modelRegistry, profiles, envDefaultWebTools);
    }
}
