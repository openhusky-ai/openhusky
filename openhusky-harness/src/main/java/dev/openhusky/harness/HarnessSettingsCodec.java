package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.mcp.McpServerConfig;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Facade for stateless JSON parsing, validation, secret/header masking, and DTO/export encoding
 * across Harness settings, providers, web search, and MCP server entries.
 *
 * <p>Provider-specific codecs live in {@link HarnessProviderSettingsCodec} and MCP-specific
 * codecs live in {@link HarnessMcpSettingsCodec}.</p>
 */
final class HarnessSettingsCodec {

    private HarnessSettingsCodec() {
    }

    static HarnessSettingsStore.ProviderEntry parseProviderEntry(
            JsonNode body,
            String forcedId,
            HarnessSettingsStore.ProviderEntry existing
    ) {
        return HarnessProviderSettingsCodec.parseProviderEntry(body, forcedId, existing);
    }

    static void validateProviderEntry(HarnessSettingsStore.ProviderEntry entry) {
        HarnessProviderSettingsCodec.validateProviderEntry(entry);
    }

    static HarnessSettingsStore.McpServerEntry parseMcpServerEntry(
            JsonNode body,
            String forcedName,
            HarnessSettingsStore.McpServerEntry existing
    ) {
        return HarnessMcpSettingsCodec.parseMcpServerEntry(body, forcedName, existing);
    }

    static HarnessSettingsStore.McpOAuthEntry parseOAuthEntry(
            JsonNode node,
            HarnessSettingsStore.McpOAuthEntry existing,
            boolean clearClientSecret
    ) {
        return HarnessMcpSettingsCodec.parseOAuthEntry(node, existing, clearClientSecret);
    }

    static void validateMcpServerEntry(HarnessSettingsStore.McpServerEntry entry) {
        HarnessMcpSettingsCodec.validateMcpServerEntry(entry);
    }

    static List<HarnessSettingsStore.McpServerEntry> parseMcpImportEntries(JsonNode body) throws IOException {
        return HarnessMcpSettingsCodec.parseMcpImportEntries(body);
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
        return HarnessProviderSettingsCodec.encodeEnvProviders(settings, modelRegistry);
    }

    static Map<String, Object> encodeProviderDto(HarnessSettingsStore.ProviderEntry entry) {
        return HarnessProviderSettingsCodec.encodeProviderDto(entry);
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
        return HarnessMcpSettingsCodec.buildMergedMcpDtos(settings, profiles);
    }

    static Map<String, Object> encodeMcpServerDto(
            HarnessSettingsStore.McpServerEntry entry,
            HarnessProfiles.McpServerRuntimeStatus status
    ) {
        return HarnessMcpSettingsCodec.encodeMcpServerDto(entry, status);
    }

    static Map<String, Object> encodeFileMcpServerDto(
            McpServerConfig cfg,
            HarnessProfiles.McpServerRuntimeStatus status
    ) {
        return HarnessMcpSettingsCodec.encodeFileMcpServerDto(cfg, status);
    }

    static ObjectNode buildMcpExportJson(HarnessSettingsStore.HarnessSettings settings) {
        return HarnessMcpSettingsCodec.buildMcpExportJson(settings);
    }
}
