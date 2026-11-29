package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.transport.ProviderConfig;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stateless HTTP provider connection tester and model discovery probe for OpenHusky Harness.
 * Enforces {@link HttpClient.Redirect#NEVER}, explicit 3xx rejection, and API-key redaction
 * on all error and non-2xx paths.
 */
final class HarnessProviderProber {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MODEL_INFO_TIMEOUT = Duration.ofSeconds(5);

    private record ModelLimits(Integer contextWindow, Integer maxOutputTokens) {}

    private HarnessProviderProber() {}

    static HarnessModelRegistry.ProviderTestResult testAndDiscoverModels(HarnessSettingsStore.ProviderEntry entry) {
        if (entry == null || entry.baseUrl() == null || entry.baseUrl().isBlank()) {
            return new HarnessModelRegistry.ProviderTestResult(false, 0, List.of(), "Base URL is required");
        }
        String rawBase = HarnessModelRegistry.trimTrailingSlashes(entry.baseUrl().trim());
        URI parsedBase;
        try {
            parsedBase = URI.create(rawBase);
            String scheme = parsedBase.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || parsedBase.getHost() == null || parsedBase.getHost().isBlank()) {
                return new HarnessModelRegistry.ProviderTestResult(
                        false, 0, List.of(), "Base URL must be a valid http:// or https:// URL");
            }
        } catch (IllegalArgumentException e) {
            return new HarnessModelRegistry.ProviderTestResult(false, 0, List.of(), "Invalid Base URL");
        }

        ModelSpec.Protocol protocol;
        try {
            protocol = HarnessModelRegistry.parseProtocol(entry.protocol());
        } catch (IllegalArgumentException e) {
            return new HarnessModelRegistry.ProviderTestResult(false, 0, List.of(), e.getMessage());
        }

        String apiKey = HarnessModelRegistry.nonBlank(entry.apiKey());
        String probeUrl = buildModelsProbeUrl(protocol, rawBase, apiKey);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(PROBE_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(probeUrl))
                .timeout(PROBE_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        applyProbeHeaders(reqBuilder, protocol, apiKey, entry.defaultHeaders());

        long startNanos = System.nanoTime();
        try {
            HttpResponse<String> response = client.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                return new HarnessModelRegistry.ProviderTestResult(false, latencyMs, List.of(),
                        "Endpoint returned redirect (HTTP " + status + ")");
            }
            if (status < 200 || status >= 300) {
                String msg = extractProbeError(response.body(), status);
                return new HarnessModelRegistry.ProviderTestResult(
                        false, latencyMs, List.of(), redactSecret(msg, apiKey));
            }
            List<HarnessModelRegistry.DiscoveredModel> discovered = parseDiscoveredModels(protocol, response.body());
            if (!discovered.isEmpty() && (protocol == ModelSpec.Protocol.LITELLM_PROXY
                    || protocol == ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS
                    || protocol == ModelSpec.Protocol.OPENAI_RESPONSES)) {
                discovered = enrichWithLiteLlmModelInfo(
                        client, rawBase, protocol, apiKey, entry.defaultHeaders(), discovered);
            }
            return new HarnessModelRegistry.ProviderTestResult(true, latencyMs, discovered, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new HarnessModelRegistry.ProviderTestResult(
                    false, latencyMs, List.of(), "Connection test interrupted");
        } catch (Exception e) {
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new HarnessModelRegistry.ProviderTestResult(
                    false, latencyMs, List.of(), redactSecret("Connection failed: " + msg, apiKey));
        }
    }

    static List<HarnessModelRegistry.DiscoveredModel> parseDiscoveredModels(
            ModelSpec.Protocol protocol,
            String body
    ) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null) {
                return List.of();
            }
            Map<String, HarnessModelRegistry.DiscoveredModel> seen = new LinkedHashMap<>();
            if (protocol == ModelSpec.Protocol.GOOGLE_GEMINI && root.has("models") && root.get("models").isArray()) {
                for (JsonNode item : root.get("models")) {
                    String rawName = HarnessModelRegistry.nonBlank(textOrNull(item, "name"));
                    if (rawName == null) {
                        continue;
                    }
                    String id = rawName.startsWith("models/") ? rawName.substring("models/".length()) : rawName;
                    String display = HarnessModelRegistry.nonBlank(textOrNull(item, "displayName"));
                    Integer ctx = extractContextWindow(item);
                    Integer maxOut = extractMaxOutputTokens(item);
                    seen.putIfAbsent(id, new HarnessModelRegistry.DiscoveredModel(
                            id, display != null ? display : id, ctx, maxOut));
                }
                return List.copyOf(seen.values());
            }
            JsonNode arr = extractModelsArray(root);
            if (arr != null) {
                for (JsonNode item : arr) {
                    if (item.isTextual()) {
                        String id = HarnessModelRegistry.nonBlank(item.asText());
                        if (id != null) {
                            seen.putIfAbsent(id, new HarnessModelRegistry.DiscoveredModel(id, id, null, null));
                        }
                        continue;
                    }
                    if (!item.isObject()) {
                        continue;
                    }
                    String id = firstNonBlankField(item, "id", "model", "name");
                    if (id == null) {
                        continue;
                    }
                    String display = firstNonBlankField(item, "display_name", "displayName");
                    Integer ctx = extractContextWindow(item);
                    Integer maxOut = extractMaxOutputTokens(item);
                    seen.putIfAbsent(id, new HarnessModelRegistry.DiscoveredModel(
                            id, display != null ? display : id, ctx, maxOut));
                }
            }
            return List.copyOf(seen.values());
        } catch (Exception e) {
            return List.of();
        }
    }

    private static void applyProbeHeaders(
            HttpRequest.Builder reqBuilder,
            ModelSpec.Protocol protocol,
            String apiKey,
            Map<String, String> defaultHeaders
    ) {
        if (defaultHeaders != null) {
            for (Map.Entry<String, String> h : defaultHeaders.entrySet()) {
                if (h.getKey() != null && !h.getKey().isBlank() && h.getValue() != null) {
                    reqBuilder.header(h.getKey().trim(), h.getValue());
                }
            }
        }
        if (apiKey != null) {
            switch (protocol) {
                case ANTHROPIC_MESSAGES -> {
                    reqBuilder.header("x-api-key", apiKey);
                    reqBuilder.header("anthropic-version", "2023-06-01");
                }
                case GOOGLE_GEMINI -> {
                    // Key already passed in ?key=... query parameter; also no auth header conflict
                }
                default -> reqBuilder.header("Authorization", "Bearer " + apiKey);
            }
        } else if (protocol == ModelSpec.Protocol.ANTHROPIC_MESSAGES) {
            reqBuilder.header("anthropic-version", "2023-06-01");
        }
    }

    private static String buildModelsProbeUrl(ModelSpec.Protocol protocol, String rawBase, String apiKey) {
        return switch (protocol) {
            case GOOGLE_GEMINI -> {
                String path = (rawBase.endsWith("/v1beta") || rawBase.endsWith("/v1"))
                        ? rawBase + "/models"
                        : rawBase + "/v1beta/models";
                if (apiKey != null) {
                    yield path + "?key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
                }
                yield path;
            }
            default -> rawBase.endsWith("/v1") ? rawBase + "/models" : rawBase + "/v1/models";
        };
    }

    private static List<HarnessModelRegistry.DiscoveredModel> enrichWithLiteLlmModelInfo(
            HttpClient client,
            String rawBase,
            ModelSpec.Protocol protocol,
            String apiKey,
            Map<String, String> defaultHeaders,
            List<HarnessModelRegistry.DiscoveredModel> discovered
    ) {
        try {
            String infoBase = rawBase.endsWith("/v1")
                    ? rawBase.substring(0, rawBase.length() - 3)
                    : rawBase;
            String infoUrl = infoBase + "/model/info";
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(infoUrl))
                    .timeout(MODEL_INFO_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET();
            applyProbeHeaders(reqBuilder, protocol, apiKey, defaultHeaders);
            HttpResponse<String> resp = client.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body() == null || resp.body().isBlank()) {
                return discovered;
            }
            Map<String, ModelLimits> limitsByModel = parseModelInfoLimits(resp.body());
            if (limitsByModel.isEmpty()) {
                return discovered;
            }
            List<HarnessModelRegistry.DiscoveredModel> enriched = new ArrayList<>(discovered.size());
            for (HarnessModelRegistry.DiscoveredModel dm : discovered) {
                ModelLimits limits = limitsByModel.get(dm.id());
                if (limits == null) {
                    enriched.add(dm);
                } else {
                    Integer ctx = dm.contextWindow() != null ? dm.contextWindow() : limits.contextWindow();
                    Integer maxOut = dm.maxOutputTokens() != null ? dm.maxOutputTokens() : limits.maxOutputTokens();
                    enriched.add(new HarnessModelRegistry.DiscoveredModel(dm.id(), dm.displayName(), ctx, maxOut));
                }
            }
            return List.copyOf(enriched);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return discovered;
        } catch (Exception ignored) {
            return discovered;
        }
    }

    private static Map<String, ModelLimits> parseModelInfoLimits(String body) {
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null) {
                return Map.of();
            }
            JsonNode arr = extractModelsArray(root);
            if (arr == null) {
                return Map.of();
            }
            Map<String, ModelLimits> out = new LinkedHashMap<>();
            for (JsonNode item : arr) {
                if (!item.isObject()) {
                    continue;
                }
                String name = firstNonBlankField(item, "model_name", "id", "model", "name");
                if (name == null) {
                    continue;
                }
                Integer ctx = extractContextWindow(item);
                Integer maxOut = extractMaxOutputTokens(item);
                if (ctx != null || maxOut != null) {
                    out.putIfAbsent(name, new ModelLimits(ctx, maxOut));
                }
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static JsonNode extractModelsArray(JsonNode root) {
        if (root.has("data") && root.get("data").isArray()) {
            return root.get("data");
        }
        if (root.has("models") && root.get("models").isArray()) {
            return root.get("models");
        }
        return root.isArray() ? root : null;
    }

    private static String firstNonBlankField(JsonNode node, String... fieldNames) {
        for (String field : fieldNames) {
            String value = HarnessModelRegistry.nonBlank(textOrNull(node, field));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Integer extractContextWindow(JsonNode item) {
        Integer direct = firstPositiveInt(item,
                "context_length", "context_window", "max_input_tokens", "inputTokenLimit", "max_model_len");
        if (direct != null) {
            return direct;
        }
        JsonNode modelInfo = item.get("model_info");
        if (modelInfo != null && modelInfo.isObject()) {
            return firstPositiveInt(modelInfo,
                    "max_input_tokens", "max_tokens", "context_length", "context_window");
        }
        return null;
    }

    private static Integer extractMaxOutputTokens(JsonNode item) {
        Integer direct = firstPositiveInt(item, "max_output_tokens", "outputTokenLimit");
        if (direct != null) {
            return direct;
        }
        JsonNode modelInfo = item.get("model_info");
        if (modelInfo != null && modelInfo.isObject()) {
            return firstPositiveInt(modelInfo, "max_output_tokens", "outputTokenLimit");
        }
        return null;
    }

    private static Integer firstPositiveInt(JsonNode node, String... fieldNames) {
        for (String field : fieldNames) {
            JsonNode child = node.get(field);
            if (child != null && child.isNumber()) {
                long v = child.asLong();
                if (v > 0 && v <= Integer.MAX_VALUE) {
                    return (int) v;
                }
            }
        }
        return null;
    }

    private static String extractProbeError(String body, int status) {
        String base = "HTTP " + status;
        if (body == null || body.isBlank()) {
            return base;
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root != null && root.isObject()) {
                JsonNode err = root.get("error");
                if (err != null && err.isTextual() && !err.asText().isBlank()) {
                    return base + ": " + err.asText();
                }
                if (err != null && err.isObject() && err.hasNonNull("message")) {
                    return base + ": " + err.get("message").asText();
                }
                if (root.hasNonNull("message")) {
                    return base + ": " + root.get("message").asText();
                }
            }
        } catch (Exception ignored) {
            // Non-JSON error body
        }
        return base;
    }

    private static String redactSecret(String message, String secret) {
        if (message == null || secret == null || secret.isBlank()) {
            return message;
        }
        String sanitized = message.replace(secret, "[REDACTED]");
        String encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8);
        if (!encoded.isEmpty()) {
            sanitized = sanitized.replace(encoded, "[REDACTED]");
        }
        return sanitized;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }
}
