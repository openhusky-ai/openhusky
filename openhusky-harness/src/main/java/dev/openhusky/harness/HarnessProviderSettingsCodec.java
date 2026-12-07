package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stateless JSON parsing, validation, and DTO encoding for environment and custom LLM providers.
 */
final class HarnessProviderSettingsCodec {

    private HarnessProviderSettingsCodec() {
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
                ? HarnessSettingsCodec.preserveMaskedHeaders(HarnessHttp.readStringMap(body.get("defaultHeaders")),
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
            HarnessModelRegistry.RegisteredModel first = e.getValue().get(0);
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
        dto.put("defaultHeaders", HarnessSettingsCodec.maskSensitiveHeaders(entry.defaultHeaders()));
        dto.put("enabled", entry.enabled());
        dto.put("models", entry.models());
        return dto;
    }
}
