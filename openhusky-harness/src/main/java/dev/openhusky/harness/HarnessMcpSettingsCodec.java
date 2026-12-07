package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.mcp.McpServerConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stateless JSON parsing, validation, import/export, and DTO encoding for MCP server settings.
 */
final class HarnessMcpSettingsCodec {

    private HarnessMcpSettingsCodec() {
    }

    static HarnessSettingsStore.McpServerEntry parseMcpServerEntry(
            JsonNode body,
            String forcedName,
            HarnessSettingsStore.McpServerEntry existing
    ) {
        String name = forcedName != null ? forcedName : HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "name"));
        String transport = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "transport"));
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
                ? HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "url"))
                : (existing != null ? existing.url() : null);
        Map<String, String> headers = body.has("headers")
                ? HarnessSettingsCodec.preserveMaskedHeaders(HarnessHttp.readStringMap(body.get("headers")),
                        existing != null ? existing.headers() : Map.of(), false)
                : (existing != null ? existing.headers() : Map.of());
        boolean oauthEnabled = body.has("oauthEnabled")
                ? body.get("oauthEnabled").asBoolean(false)
                : (existing != null && existing.oauthEnabled());
        boolean clearClientSecret = body.path("clearClientSecret").asBoolean(false);
        HarnessSettingsStore.McpOAuthEntry oauth = body.has("oauth")
                ? parseOAuthEntry(body.get("oauth"), existing != null ? existing.oauth() : null, clearClientSecret)
                : (existing != null ? existing.oauth() : HarnessSettingsStore.McpOAuthEntry.empty());
        String command = body.has("command")
                ? HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "command"))
                : (existing != null ? existing.command() : null);
        List<String> args = body.has("args")
                ? HarnessHttp.readStringList(body.get("args"))
                : (existing != null ? existing.args() : List.of());
        Map<String, String> env = body.has("env")
                ? HarnessSettingsCodec.preserveMaskedHeaders(HarnessHttp.readStringMap(body.get("env")),
                        existing != null ? existing.env() : Map.of(), true)
                : (existing != null ? existing.env() : Map.of());
        String workingDirectory = body.has("workingDirectory")
                ? HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "workingDirectory"))
                : (existing != null ? existing.workingDirectory() : null);

        return new HarnessSettingsStore.McpServerEntry(
                name, transport, enabled, timeoutSeconds, trustReadOnly,
                url, headers, oauthEnabled, oauth, command, args, env, workingDirectory);
    }

    static HarnessSettingsStore.McpOAuthEntry parseOAuthEntry(
            JsonNode node,
            HarnessSettingsStore.McpOAuthEntry existing,
            boolean clearClientSecret
    ) {
        if (node == null || !node.isObject()) {
            return existing != null ? existing : HarnessSettingsStore.McpOAuthEntry.empty();
        }
        String clientId = node.has("clientId")
                ? HarnessHttp.nonBlank(HarnessHttp.textOrNull(node, "clientId"))
                : (existing != null ? existing.clientId() : null);
        boolean clear = clearClientSecret || node.path("clearClientSecret").asBoolean(false);
        String rawSecret = HarnessHttp.nonBlank(HarnessHttp.textOrNull(node, "clientSecret"));
        String clientSecret = clear
                ? null
                : (rawSecret != null ? rawSecret : (existing != null ? existing.clientSecret() : null));
        List<String> scopes = node.has("scopes")
                ? parseScopesNode(node.get("scopes"))
                : (existing != null ? existing.scopes() : List.of());
        String authServerUrl = node.has("authorizationServerUrl")
                ? HarnessHttp.nonBlank(HarnessHttp.textOrNull(node, "authorizationServerUrl"))
                : (existing != null ? existing.authorizationServerUrl() : null);
        return new HarnessSettingsStore.McpOAuthEntry(clientId, clientSecret, scopes, authServerUrl);
    }

    private static List<String> parseScopesNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isArray()) {
            return HarnessHttp.readStringList(node);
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

    static void validateMcpServerEntry(HarnessSettingsStore.McpServerEntry entry) {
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

    static List<HarnessSettingsStore.McpServerEntry> parseMcpImportEntries(JsonNode body) throws IOException {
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
            HarnessSettingsStore.McpOAuthEntry oauthEntry = parseOAuthEntry(oauthNode, null, false);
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
            validateMcpServerEntry(entry);
            importedEntries.add(entry);
        }
        return importedEntries;
    }

    static List<Map<String, Object>> buildMergedMcpDtos(
            HarnessSettingsStore.HarnessSettings settings,
            HarnessProfiles profiles
    ) {
        Map<String, HarnessSettingsStore.McpServerEntry> uiByName = new LinkedHashMap<>();
        for (HarnessSettingsStore.McpServerEntry entry : settings.mcpServers()) {
            if (entry != null && entry.name() != null) {
                uiByName.put(entry.name(), entry);
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (HarnessSettingsStore.McpServerEntry entry : uiByName.values()) {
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

    static Map<String, Object> encodeMcpServerDto(
            HarnessSettingsStore.McpServerEntry entry,
            HarnessProfiles.McpServerRuntimeStatus status
    ) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("name", entry.name());
        dto.put("transport", entry.transport());
        dto.put("enabled", entry.enabled());
        dto.put("timeoutSeconds", entry.timeoutSeconds());
        dto.put("trustReadOnlyHint", Boolean.TRUE.equals(entry.trustReadOnlyHint()));
        dto.put("url", entry.url());
        dto.put("headers", HarnessSettingsCodec.maskSensitiveHeaders(entry.headers()));
        dto.put("oauthEnabled", entry.oauthEnabled());

        HarnessSettingsStore.McpOAuthEntry o = entry.oauth() != null
                ? entry.oauth()
                : HarnessSettingsStore.McpOAuthEntry.empty();
        Map<String, Object> oauthDto = new LinkedHashMap<>();
        oauthDto.put("clientId", o.clientId());
        oauthDto.put("hasClientSecret", o.clientSecret() != null);
        oauthDto.put("maskedClientSecret", HarnessSettingsStore.maskSecret(o.clientSecret()));
        oauthDto.put("scopes", o.scopes());
        oauthDto.put("authorizationServerUrl", o.authorizationServerUrl());
        dto.put("oauth", oauthDto);

        dto.put("command", entry.command());
        dto.put("args", entry.args());
        dto.put("env", HarnessSettingsCodec.maskMap(entry.env(), true));
        dto.put("workingDirectory", entry.workingDirectory());
        dto.put("source", "ui");
        dto.put("readOnly", false);

        attachStatusFields(dto, status);
        return dto;
    }

    static Map<String, Object> encodeFileMcpServerDto(
            McpServerConfig cfg,
            HarnessProfiles.McpServerRuntimeStatus status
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
            dto.put("command", stdio.command().get(0));
            dto.put("args", stdio.command().size() > 1
                    ? stdio.command().subList(1, stdio.command().size())
                    : List.of());
            dto.put("env", HarnessSettingsCodec.maskMap(stdio.env(), true));
            dto.put("workingDirectory", stdio.workingDirectory() != null ? stdio.workingDirectory().toString() : null);
            dto.put("headers", Map.of());
            dto.put("oauthEnabled", false);
            dto.put("oauth", Map.of("scopes", List.of(), "hasClientSecret", false));
        } else if (cfg instanceof McpServerConfig.StreamableHttp http) {
            dto.put("transport", "streamable-http");
            dto.put("url", http.url());
            dto.put("headers", HarnessSettingsCodec.maskSensitiveHeaders(http.headers()));
            boolean hasOAuth = http.oauth().clientId() != null || http.oauth().authorizationServerUrl() != null;
            dto.put("oauthEnabled", hasOAuth);
            Map<String, Object> oauthDto = new LinkedHashMap<>();
            oauthDto.put("clientId", http.oauth().clientId());
            oauthDto.put("hasClientSecret", http.oauth().clientSecret() != null);
            oauthDto.put("maskedClientSecret", HarnessSettingsStore.maskSecret(http.oauth().clientSecret()));
            oauthDto.put("scopes", http.oauth().scopes());
            oauthDto.put("authorizationServerUrl", http.oauth().authorizationServerUrl());
            dto.put("oauth", oauthDto);
            dto.put("args", List.of());
            dto.put("env", Map.of());
        }
        attachStatusFields(dto, status);
        return dto;
    }

    private static void attachStatusFields(Map<String, Object> dto, HarnessProfiles.McpServerRuntimeStatus status) {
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

    static ObjectNode buildMcpExportJson(HarnessSettingsStore.HarnessSettings settings) {
        ObjectNode root = HarnessHttp.MAPPER.createObjectNode();
        ObjectNode serversObj = root.putObject("mcpServers");
        for (HarnessSettingsStore.McpServerEntry entry : settings.mcpServers()) {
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
                    HarnessSettingsCodec.maskMap(entry.env(), true).forEach(envObj::put);
                }
                if (entry.workingDirectory() != null) {
                    s.put("cwd", entry.workingDirectory());
                }
            } else {
                s.put("url", entry.url());
                if (!entry.headers().isEmpty()) {
                    ObjectNode hObj = s.putObject("headers");
                    HarnessSettingsCodec.maskSensitiveHeaders(entry.headers()).forEach(hObj::put);
                }
                if (entry.oauthEnabled()) {
                    s.put("oauthEnabled", true);
                    ObjectNode oObj = s.putObject("oauth");
                    if (entry.oauth().clientId() != null) {
                        oObj.put("clientId", entry.oauth().clientId());
                    }
                    if (entry.oauth().clientSecret() != null) {
                        oObj.put("clientSecret", HarnessSettingsStore.maskSecret(entry.oauth().clientSecret()));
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
        return root;
    }
}
