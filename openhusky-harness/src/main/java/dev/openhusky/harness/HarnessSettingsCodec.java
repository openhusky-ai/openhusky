package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.mcp.McpServerConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Stateless JSON parsing, validation, secret/header masking, and DTO/export encoding
 * for Harness settings, providers, web search, and MCP server entries.
 */
final class HarnessSettingsCodec {

    private HarnessSettingsCodec() {
    }

    static HarnessSettingsStore.ProviderEntry parseProviderEntry(
            JsonNode body,
            String forcedId,
            HarnessSettingsStore.ProviderEntry existing
    ) {
        String name = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "name"));
        if (name == null && existing != null) {
            name = existing.name();
        }
        String rawId = forcedId != null ? forcedId : HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "id"));
        if (rawId == null && name != null) {
            rawId = HarnessHttp.slugify(name);
        }
        String protocol = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "protocol"));
        if (protocol == null && existing != null) {
            protocol = existing.protocol();
        }
        String baseUrl = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "baseUrl"));
        if (baseUrl == null && existing != null) {
            baseUrl = existing.baseUrl();
        }
        boolean clearApiKey = body.path("clearApiKey").asBoolean(false);
        String rawApiKey = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "apiKey"));
        String apiKey = clearApiKey ? null : (rawApiKey != null ? rawApiKey : (existing != null ? existing.apiKey() : null));

        Map<String, String> headers = body.has("defaultHeaders")
                ? preserveMaskedHeaders(HarnessHttp.readStringMap(body.get("defaultHeaders")),
                        existing != null ? existing.defaultHeaders() : Map.of(), false)
                : (existing != null ? existing.defaultHeaders() : Map.of());
        boolean enabled = body.has("enabled")
                ? body.get("enabled").asBoolean(true)
                : (existing == null || existing.enabled());

        List<HarnessSettingsStore.ModelEntry> models = new ArrayList<>();
        JsonNode modelsNode = body.get("models");
        if (modelsNode != null && modelsNode.isArray()) {
            for (JsonNode m : modelsNode) {
                if (m == null || !m.isObject()) {
                    continue;
                }
                String mId = HarnessHttp.nonBlank(HarnessHttp.textOrNull(m, "id"));
                String wireModelId = HarnessHttp.nonBlank(HarnessHttp.textOrNull(m, "modelId"));
                if (mId == null) {
                    mId = wireModelId;
                }
                if (mId == null) {
                    continue;
                }
                String displayName = HarnessHttp.nonBlank(HarnessHttp.textOrNull(m, "displayName"));
                int contextWindow = m.path("contextWindow").asInt(128_000);
                int maxOutputTokens = m.path("maxOutputTokens").asInt(16_384);
                boolean vision = m.path("vision").asBoolean(false);
                boolean reasoning = m.path("reasoning").asBoolean(false);
                boolean toolCalling = m.path("toolCalling").asBoolean(true);
                boolean promptCaching = m.path("promptCaching").asBoolean(false);
                boolean mEnabled = m.path("enabled").asBoolean(true);
                models.add(new HarnessSettingsStore.ModelEntry(
                        mId, wireModelId, displayName, contextWindow, maxOutputTokens,
                        vision, reasoning, toolCalling, promptCaching, mEnabled));
            }
        } else if (existing != null && !body.has("models")) {
            models.addAll(existing.models());
        }

        return new HarnessSettingsStore.ProviderEntry(
                rawId, name != null ? name : rawId, protocol, baseUrl, apiKey, headers, enabled, models);
    }

    static void validateProviderEntry(HarnessSettingsStore.ProviderEntry entry) {
        if (entry.id() == null || entry.id().isBlank()) {
            throw new IllegalArgumentException("Provider id or name is required");
        }
        if (entry.baseUrl() == null || entry.baseUrl().isBlank()) {
            throw new IllegalArgumentException("Provider baseUrl is required");
        }
        if (!entry.baseUrl().startsWith("http://") && !entry.baseUrl().startsWith("https://")) {
            throw new IllegalArgumentException("Provider baseUrl must start with http:// or https://");
        }
        HarnessModelRegistry.parseProtocol(entry.protocol());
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
                ? preserveMaskedHeaders(HarnessHttp.readStringMap(body.get("headers")),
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
                ? preserveMaskedHeaders(HarnessHttp.readStringMap(body.get("env")),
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

    static Map<String, String> preserveMaskedHeaders(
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
                String maskedOld = HarnessSettingsStore.maskSecret(oldVal);
                if (Objects.equals(val, maskedOld)) {
                    out.put(key, oldVal);
                    continue;
                }
            }
            out.put(key, val);
        }
        return Map.copyOf(out);
    }

    static Map<String, String> maskSensitiveHeaders(Map<String, String> headers) {
        return maskMap(headers, false);
    }

    static Map<String, String> maskMap(Map<String, String> map, boolean maskAll) {
        if (map == null || map.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (maskAll || isSensitiveHeaderName(e.getKey())) {
                String masked = HarnessSettingsStore.maskSecret(e.getValue());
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

    static Map<String, Object> buildSettingsPayload(
            HarnessSettingsStore.HarnessSettings settings,
            HarnessConfigMode configMode,
            HarnessModelRegistry modelRegistry,
            HarnessProfiles profiles,
            DeepSeekWebTools envDefaultWebTools
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("configMode", configMode.id());
        payload.put("maxStepsPerTurn", settings.maxStepsPerTurn());

        Map<String, Object> providersObj = new LinkedHashMap<>();
        providersObj.put("env", encodeEnvProviders(settings, modelRegistry));
        providersObj.put("ui", settings.providers().stream().map(HarnessSettingsCodec::encodeProviderDto).toList());
        payload.put("providers", providersObj);

        payload.put("webSearch", encodeWebSearchDto(settings.webSearch(), profiles.deepSeekWebTools(), envDefaultWebTools));
        payload.put("mcpServers", buildMergedMcpDtos(settings, profiles));
        return payload;
    }

    static List<Map<String, Object>> encodeEnvProviders(
            HarnessSettingsStore.HarnessSettings settings,
            HarnessModelRegistry modelRegistry
    ) {
        Set<String> disabled = Set.copyOf(settings.disabledEnvProviders());
        Map<String, List<HarnessModelRegistry.RegisteredModel>> grouped = new LinkedHashMap<>();
        for (HarnessModelRegistry.RegisteredModel rm : modelRegistry.envModels()) {
            grouped.computeIfAbsent(HarnessModelRegistry.envProviderIdFor(rm), ignored -> new ArrayList<>()).add(rm);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, List<HarnessModelRegistry.RegisteredModel>> e : grouped.entrySet()) {
            HarnessModelRegistry.RegisteredModel first = e.getValue().getFirst();
            String providerKey = first.spec().provider();
            String displayName = switch (providerKey) {
                case "litellm" -> "LiteLLM";
                case "openai" -> "OpenAI";
                case "anthropic" -> "Anthropic";
                case "google" -> "Google Gemini";
                default -> HarnessHttp.capitalize(providerKey);
            };
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", e.getKey());
            item.put("name", displayName);
            item.put("protocol", first.spec().protocol().name());
            item.put("source", first.source());
            item.put("readOnly", true);
            item.put("enabled", !HarnessModelRegistry.isEnvModelDisabled(first, disabled));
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

    static Map<String, Object> encodeProviderDto(HarnessSettingsStore.ProviderEntry entry) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", entry.id());
        dto.put("name", entry.name());
        dto.put("protocol", entry.protocol());
        dto.put("baseUrl", entry.baseUrl());
        dto.put("hasApiKey", entry.apiKey() != null);
        dto.put("maskedApiKey", HarnessSettingsStore.maskSecret(entry.apiKey()));
        dto.put("defaultHeaders", maskSensitiveHeaders(entry.defaultHeaders()));
        dto.put("enabled", entry.enabled());
        dto.put("models", entry.models());
        return dto;
    }

    static Map<String, Object> encodeWebSearchDto(
            HarnessSettingsStore.WebSearchSettings ws,
            DeepSeekWebTools effective,
            DeepSeekWebTools envDefaultWebTools
    ) {
        boolean hasUiKey = ws != null && ws.deepseekApiKey() != null;
        boolean hasEnvKey = envDefaultWebTools.hasApiKey();
        String maskedKey = hasUiKey
                ? HarnessSettingsStore.maskSecret(ws.deepseekApiKey())
                : (hasEnvKey ? HarnessSettingsStore.maskSecret(envDefaultWebTools.rawApiKey()) : null);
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
        dto.put("headers", maskSensitiveHeaders(entry.headers()));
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
        dto.put("env", maskMap(entry.env(), true));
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
