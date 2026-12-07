package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Handles {@code /api/settings/mcp} and {@code /api/settings/mcp/*} subroutes for
 * MCP server CRUD, reconnect, and JSON import/export.
 */
final class HarnessMcpSettingsHandler {

    private final HarnessSettingsStore settingsStore;
    private final HarnessMcpOAuthManager oauthManager;
    private final HarnessProfiles profiles;
    private final Consumer<HarnessSettingsStore.HarnessSettings> reloadAllFromSettings;

    HarnessMcpSettingsHandler(
            HarnessSettingsStore settingsStore,
            HarnessMcpOAuthManager oauthManager,
            HarnessProfiles profiles,
            Consumer<HarnessSettingsStore.HarnessSettings> reloadAllFromSettings
    ) {
        this.settingsStore = settingsStore;
        this.oauthManager = oauthManager;
        this.profiles = profiles;
        this.reloadAllFromSettings = reloadAllFromSettings;
    }

    void handleSubroute(HttpExchange exchange, String method, String tail) throws IOException {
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
        List<HarnessSettingsStore.McpServerEntry> importedEntries =
                HarnessSettingsCodec.parseMcpImportEntries(body);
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
}
