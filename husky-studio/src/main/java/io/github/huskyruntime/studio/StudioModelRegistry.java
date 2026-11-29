package io.github.huskyruntime.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.error.InvalidRequestException;
import io.github.huskyruntime.ai.gateway.RetryInterceptor;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.provider.LlmInterceptor;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.ai.transport.Providers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Discovers live LLM providers from environment variables and persisted UI settings
 * (without ever logging or exposing secrets), supports hot-reload + connection testing,
 * and always provides a deterministic offline {@code demo-mock} provider.
 */
public final class StudioModelRegistry {

    public static final String DEMO_MODEL_ID = "demo-mock";

    private static final Logger log = LoggerFactory.getLogger(StudioModelRegistry.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MODEL_INFO_TIMEOUT = Duration.ofSeconds(5);

    public record RegisteredModel(
            ModelSpec spec,
            String displayName,
            String source,
            LlmClient client,
            boolean live
    ) {}

    public record DiscoveredModel(
            String id,
            String displayName,
            Integer contextWindow,
            Integer maxOutputTokens
    ) {
        public DiscoveredModel(String id, String displayName) {
            this(id, displayName, null, null);
        }
    }

    public record ProviderTestResult(
            boolean ok,
            long latencyMs,
            List<DiscoveredModel> discoveredModels,
            String error
    ) {
        public ProviderTestResult {
            discoveredModels = discoveredModels == null ? List.of() : List.copyOf(discoveredModels);
        }
    }

    private record RegistrySnapshot(
            Map<String, RegisteredModel> modelsById,
            String defaultModelId
    ) {}

    private final Map<String, RegisteredModel> baseEnvModels;
    private final String basePreferredDefault;
    private final AtomicReference<RegistrySnapshot> snapshotRef;

    private StudioModelRegistry(Map<String, RegisteredModel> baseEnvModels, String basePreferredDefault) {
        this.baseEnvModels = Collections.unmodifiableMap(new LinkedHashMap<>(baseEnvModels));
        this.basePreferredDefault = basePreferredDefault;
        String effectiveDefault = basePreferredDefault != null ? basePreferredDefault : DEMO_MODEL_ID;
        this.snapshotRef = new AtomicReference<>(new RegistrySnapshot(this.baseEnvModels, effectiveDefault));
    }

    public static StudioModelRegistry fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    public static StudioModelRegistry fromEnvironment(Map<String, String> env) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        ModelCatalog catalog = ModelCatalog.defaults();
        Map<String, RegisteredModel> models = new LinkedHashMap<>();
        String preferredDefault = null;

        // 1. Google Gemini (GOOGLE_AI_STUDIO_API_KEY)
        String googleKey = nonBlank(safeEnv.get("GOOGLE_AI_STUDIO_API_KEY"));
        if (googleKey != null) {
            String geminiBaseUrl = nonBlank(safeEnv.get("GOOGLE_GEMINI_BASE_URL"));
            LlmProvider provider = geminiBaseUrl != null
                    ? Providers.gemini(googleKey, geminiBaseUrl)
                    : Providers.gemini(googleKey);
            LlmClient client = LlmClient.of(provider).withInterceptor(studioRetryInterceptor());
            for (String modelId : List.of("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-4-argon")) {
                ModelSpec spec = catalog.find(modelId).orElseGet(() -> new ModelSpec(
                        modelId, "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                        1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO
                ));
                register(models, new RegisteredModel(spec, modelId + " (Gemini)", "env:GOOGLE_AI_STUDIO_API_KEY", client, true));
                if (preferredDefault == null) {
                    preferredDefault = modelId;
                }
            }
            log.info("Registered Google Gemini models for Husky Studio");
        }

        // 2. LiteLLM / OpenAI-compatible gateway (LITELLM_BASE_URL + LITELLM_API_KEY)
        String litellmBaseUrl = nonBlank(safeEnv.get("LITELLM_BASE_URL"));
        String litellmKey = nonBlank(safeEnv.get("LITELLM_API_KEY"));
        if (litellmBaseUrl != null && litellmKey != null) {
            String rawList = nonBlank(safeEnv.get("LITELLM_MODELS"));
            if (rawList != null) {
                List<String> modelIds = parseCsv(rawList, List.of());
                if (!modelIds.isEmpty()) {
                    int contextWindow = parsePositiveInt(safeEnv.get("LITELLM_CONTEXT_WINDOW"), 128_000);
                    LlmClient client = LlmClient.of(Providers.litellm(litellmBaseUrl, litellmKey))
                            .withInterceptor(studioRetryInterceptor())
                            .withInterceptor(reasoningEffortFallbackInterceptor());
                    for (String modelId : modelIds) {
                        ModelSpec spec = new ModelSpec(
                                modelId, "litellm", ModelSpec.Protocol.LITELLM_PROXY,
                                contextWindow, 16_384, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO
                        );
                        register(models, new RegisteredModel(spec, modelId + " (LiteLLM)", "env:LITELLM_BASE_URL", client, true));
                        if (preferredDefault == null) {
                            preferredDefault = modelId;
                        }
                    }
                    log.info("Registered LiteLLM models ({}) for Husky Studio", modelIds.size());
                }
            }
        }

        // 3. OpenAI (OPENAI_API_KEY)
        String openaiKey = nonBlank(safeEnv.get("OPENAI_API_KEY"));
        if (openaiKey != null) {
            String openaiBaseUrl = nonBlank(safeEnv.get("OPENAI_BASE_URL"));
            LlmProvider provider = openaiBaseUrl != null
                    ? Providers.openai(openaiKey, openaiBaseUrl)
                    : Providers.openai(openaiKey);
            LlmClient client = LlmClient.of(provider).withInterceptor(studioRetryInterceptor());
            for (String modelId : List.of("gpt-4o-mini", "gpt-4o")) {
                ModelSpec spec = catalog.find(modelId).orElseGet(() -> new ModelSpec(
                        modelId, "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                        128_000, 16_384, new ModelSpec.Capabilities(true, false, true, true), ModelSpec.Pricing.ZERO
                ));
                register(models, new RegisteredModel(spec, modelId + " (OpenAI)", "env:OPENAI_API_KEY", client, true));
                if (preferredDefault == null) {
                    preferredDefault = modelId;
                }
            }
            log.info("Registered OpenAI models for Husky Studio");
        }

        // 4. Anthropic (ANTHROPIC_API_KEY)
        String anthropicKey = nonBlank(safeEnv.get("ANTHROPIC_API_KEY"));
        if (anthropicKey != null) {
            String anthropicBaseUrl = nonBlank(safeEnv.get("ANTHROPIC_BASE_URL"));
            LlmProvider provider = anthropicBaseUrl != null
                    ? Providers.anthropic(anthropicKey, anthropicBaseUrl)
                    : Providers.anthropic(anthropicKey);
            LlmClient client = LlmClient.of(provider).withInterceptor(studioRetryInterceptor());
            String modelId = "claude-sonnet-4-5";
            ModelSpec spec = new ModelSpec(
                    modelId, "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                    200_000, 64_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO
            );
            register(models, new RegisteredModel(spec, modelId + " (Anthropic)", "env:ANTHROPIC_API_KEY", client, true));
            if (preferredDefault == null) {
                preferredDefault = modelId;
            }
            log.info("Registered Anthropic model for Husky Studio");
        }

        // 5. Built-in deterministic offline demo provider (ALWAYS registered)
        ModelSpec demoSpec = new ModelSpec(
                DEMO_MODEL_ID,
                "demo",
                ModelSpec.Protocol.CUSTOM,
                128_000,
                8_192,
                ModelSpec.Capabilities.full(),
                ModelSpec.Pricing.ZERO
        );
        LlmClient demoClient = LlmClient.of(new DemoMockLlmProvider(demoSpec));
        register(models, new RegisteredModel(
                demoSpec,
                "demo-mock (Deterministic Offline)",
                "built-in",
                demoClient,
                false
        ));

        return new StudioModelRegistry(models, preferredDefault);
    }

    public void applyCustomProviders(List<StudioSettingsStore.ProviderEntry> customProviders) {
        applyCustomProviders(customProviders, List.of());
    }

    public void applyCustomProviders(
            List<StudioSettingsStore.ProviderEntry> customProviders,
            List<String> disabledEnvProviders
    ) {
        Set<String> disabledSet = new LinkedHashSet<>();
        if (disabledEnvProviders != null) {
            for (String item : disabledEnvProviders) {
                String trimmed = nonBlank(item);
                if (trimmed != null) {
                    disabledSet.add(trimmed);
                }
            }
        }

        Map<String, RegisteredModel> merged = new LinkedHashMap<>();
        String firstRemainingEnvModelId = null;
        for (Map.Entry<String, RegisteredModel> entry : baseEnvModels.entrySet()) {
            if (!DEMO_MODEL_ID.equals(entry.getKey())) {
                RegisteredModel rm = entry.getValue();
                if (!isEnvModelDisabled(rm, disabledSet)) {
                    merged.put(entry.getKey(), rm);
                    if (firstRemainingEnvModelId == null) {
                        firstRemainingEnvModelId = entry.getKey();
                    }
                }
            }
        }

        String firstCustomModelId = null;
        if (customProviders != null) {
            for (StudioSettingsStore.ProviderEntry entry : customProviders) {
                if (entry == null || !entry.enabled() || entry.id() == null || entry.baseUrl() == null) {
                    continue;
                }
                ModelSpec.Protocol protocol = parseProtocol(entry.protocol());
                String trimmedBase = trimTrailingSlashes(entry.baseUrl());
                ProviderConfig.Builder cfgBuilder = ProviderConfig.builder(entry.id(), trimmedBase)
                        .apiKey(entry.apiKey() != null ? entry.apiKey() : "")
                        .defaultHeaders(entry.defaultHeaders());
                applyEndpointPathIfNeeded(cfgBuilder, protocol, trimmedBase);

                LlmProvider provider = Providers.forConfig(protocol, cfgBuilder.build());
                LlmClient baseClient = LlmClient.of(provider).withInterceptor(studioRetryInterceptor());
                if (protocol == ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS
                        || protocol == ModelSpec.Protocol.LITELLM_PROXY
                        || protocol == ModelSpec.Protocol.OPENAI_RESPONSES) {
                    baseClient = baseClient.withInterceptor(reasoningEffortFallbackInterceptor());
                }

                for (StudioSettingsStore.ModelEntry modelEntry : entry.models()) {
                    if (modelEntry == null || !modelEntry.enabled() || modelEntry.id() == null) {
                        continue;
                    }
                    String studioId = modelEntry.id();
                    if (DEMO_MODEL_ID.equals(studioId)) {
                        continue;
                    }
                    String wireModelId = modelEntry.modelId() != null ? modelEntry.modelId() : studioId;
                    ModelSpec.Capabilities caps = new ModelSpec.Capabilities(
                            modelEntry.toolCalling(),
                            modelEntry.reasoning(),
                            modelEntry.vision(),
                            modelEntry.promptCaching()
                    );
                    ModelSpec spec = new ModelSpec(
                            studioId,
                            entry.id(),
                            protocol,
                            modelEntry.contextWindow(),
                            modelEntry.maxOutputTokens(),
                            caps,
                            ModelSpec.Pricing.ZERO
                    );
                    LlmClient effectiveClient = baseClient;
                    if (!studioId.equals(wireModelId)) {
                        ModelSpec wireSpec = new ModelSpec(
                                wireModelId,
                                entry.id(),
                                protocol,
                                modelEntry.contextWindow(),
                                modelEntry.maxOutputTokens(),
                                caps,
                                ModelSpec.Pricing.ZERO
                        );
                        effectiveClient = baseClient.withInterceptor(
                                (request, signal, onEvent, next) ->
                                        next.proceed(request.withModel(wireSpec), signal, onEvent));
                    }
                    String display = modelEntry.displayName() != null ? modelEntry.displayName() : studioId;
                    merged.put(studioId, new RegisteredModel(
                            spec, display, "ui:" + entry.id(), effectiveClient, true));
                    if (firstCustomModelId == null) {
                        firstCustomModelId = studioId;
                    }
                }
            }
        }

        RegisteredModel demoModel = baseEnvModels.get(DEMO_MODEL_ID);
        if (demoModel != null) {
            merged.put(DEMO_MODEL_ID, demoModel);
        }

        String prevDefault = snapshotRef.get().defaultModelId();
        RegisteredModel prevRegistered = prevDefault != null ? merged.get(prevDefault) : null;
        boolean prevIsCustom = prevRegistered != null
                && !DEMO_MODEL_ID.equals(prevDefault)
                && prevRegistered.source().startsWith("ui:");

        String nextDefault;
        if (prevIsCustom) {
            nextDefault = prevDefault;
        } else if (firstCustomModelId != null) {
            nextDefault = firstCustomModelId;
        } else if (basePreferredDefault != null && merged.containsKey(basePreferredDefault)) {
            nextDefault = basePreferredDefault;
        } else if (firstRemainingEnvModelId != null) {
            nextDefault = firstRemainingEnvModelId;
        } else {
            nextDefault = DEMO_MODEL_ID;
        }

        snapshotRef.set(new RegistrySnapshot(Collections.unmodifiableMap(new LinkedHashMap<>(merged)), nextDefault));
    }

    public static String envProviderIdFor(RegisteredModel rm) {
        return "env-" + rm.spec().provider();
    }

    public static boolean isEnvModelDisabled(RegisteredModel rm, Set<String> disabledEnvProviders) {
        if (rm == null || disabledEnvProviders == null || disabledEnvProviders.isEmpty()) {
            return false;
        }
        return disabledEnvProviders.contains(envProviderIdFor(rm))
                || disabledEnvProviders.contains(rm.spec().provider())
                || disabledEnvProviders.contains(rm.source());
    }

    public List<RegisteredModel> envModels() {
        return baseEnvModels.values().stream()
                .filter(rm -> !DEMO_MODEL_ID.equals(rm.spec().id()))
                .toList();
    }

    public ProviderTestResult testAndDiscoverModels(StudioSettingsStore.ProviderEntry entry) {
        if (entry == null || entry.baseUrl() == null || entry.baseUrl().isBlank()) {
            return new ProviderTestResult(false, 0, List.of(), "Base URL is required");
        }
        String rawBase = trimTrailingSlashes(entry.baseUrl().trim());
        URI parsedBase;
        try {
            parsedBase = URI.create(rawBase);
            String scheme = parsedBase.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || parsedBase.getHost() == null || parsedBase.getHost().isBlank()) {
                return new ProviderTestResult(false, 0, List.of(), "Base URL must be a valid http:// or https:// URL");
            }
        } catch (IllegalArgumentException e) {
            return new ProviderTestResult(false, 0, List.of(), "Invalid Base URL");
        }

        ModelSpec.Protocol protocol;
        try {
            protocol = parseProtocol(entry.protocol());
        } catch (IllegalArgumentException e) {
            return new ProviderTestResult(false, 0, List.of(), e.getMessage());
        }

        String apiKey = nonBlank(entry.apiKey());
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
            HttpResponse<String> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                return new ProviderTestResult(false, latencyMs, List.of(),
                        "Endpoint returned redirect (HTTP " + status + ")");
            }
            if (status < 200 || status >= 300) {
                String msg = extractProbeError(response.body(), status);
                return new ProviderTestResult(false, latencyMs, List.of(), redactSecret(msg, apiKey));
            }
            List<DiscoveredModel> discovered = parseDiscoveredModels(protocol, response.body());
            if (!discovered.isEmpty() && (protocol == ModelSpec.Protocol.LITELLM_PROXY
                    || protocol == ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS
                    || protocol == ModelSpec.Protocol.OPENAI_RESPONSES)) {
                discovered = enrichWithLiteLlmModelInfo(client, rawBase, protocol, apiKey, entry.defaultHeaders(), discovered);
            }
            return new ProviderTestResult(true, latencyMs, discovered, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new ProviderTestResult(false, latencyMs, List.of(), "Connection test interrupted");
        } catch (Exception e) {
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new ProviderTestResult(false, latencyMs, List.of(), redactSecret("Connection failed: " + msg, apiKey));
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

    public List<RegisteredModel> list() {
        return List.copyOf(snapshotRef.get().modelsById().values());
    }

    public Optional<RegisteredModel> find(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshotRef.get().modelsById().get(modelId.trim()));
    }

    public RegisteredModel require(String modelId) {
        return find(modelId).orElseThrow(() -> new IllegalArgumentException("Unknown model: " + modelId));
    }

    public RegisteredModel defaultModel() {
        RegistrySnapshot snap = snapshotRef.get();
        return snap.modelsById().get(snap.defaultModelId());
    }

    public String defaultModelId() {
        return snapshotRef.get().defaultModelId();
    }

    public static ModelSpec.Protocol parseProtocol(String raw) {
        if (raw == null || raw.isBlank()) {
            return ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        }
        try {
            ModelSpec.Protocol protocol = ModelSpec.Protocol.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            if (protocol == ModelSpec.Protocol.CUSTOM) {
                throw new IllegalArgumentException("Unsupported provider protocol: " + raw);
            }
            return protocol;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported provider protocol: " + raw);
        }
    }

    private static void applyEndpointPathIfNeeded(
            ProviderConfig.Builder builder,
            ModelSpec.Protocol protocol,
            String trimmedBase
    ) {
        if (trimmedBase.endsWith("/v1")) {
            switch (protocol) {
                case OPENAI_CHAT_COMPLETIONS, LITELLM_PROXY -> builder.endpointPath("/chat/completions");
                case OPENAI_RESPONSES -> builder.endpointPath("/responses");
                case ANTHROPIC_MESSAGES -> builder.endpointPath("/messages");
                default -> {}
            }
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

    private static List<DiscoveredModel> enrichWithLiteLlmModelInfo(
            HttpClient client,
            String rawBase,
            ModelSpec.Protocol protocol,
            String apiKey,
            Map<String, String> defaultHeaders,
            List<DiscoveredModel> discovered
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
            List<DiscoveredModel> enriched = new ArrayList<>(discovered.size());
            for (DiscoveredModel dm : discovered) {
                ModelLimits limits = limitsByModel.get(dm.id());
                if (limits == null) {
                    enriched.add(dm);
                } else {
                    Integer ctx = dm.contextWindow() != null ? dm.contextWindow() : limits.contextWindow();
                    Integer maxOut = dm.maxOutputTokens() != null ? dm.maxOutputTokens() : limits.maxOutputTokens();
                    enriched.add(new DiscoveredModel(dm.id(), dm.displayName(), ctx, maxOut));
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

    private record ModelLimits(Integer contextWindow, Integer maxOutputTokens) {}

    private static Map<String, ModelLimits> parseModelInfoLimits(String body) {
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null) {
                return Map.of();
            }
            JsonNode arr = root.has("data") && root.get("data").isArray()
                    ? root.get("data")
                    : (root.has("models") && root.get("models").isArray()
                    ? root.get("models")
                    : (root.isArray() ? root : null));
            if (arr == null) {
                return Map.of();
            }
            Map<String, ModelLimits> out = new LinkedHashMap<>();
            for (JsonNode item : arr) {
                if (!item.isObject()) {
                    continue;
                }
                String name = nonBlank(textOrNull(item, "model_name"));
                if (name == null) {
                    name = nonBlank(textOrNull(item, "id"));
                }
                if (name == null) {
                    name = nonBlank(textOrNull(item, "model"));
                }
                if (name == null) {
                    name = nonBlank(textOrNull(item, "name"));
                }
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

    static List<DiscoveredModel> parseDiscoveredModels(ModelSpec.Protocol protocol, String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null) {
                return List.of();
            }
            Map<String, DiscoveredModel> seen = new LinkedHashMap<>();
            if (protocol == ModelSpec.Protocol.GOOGLE_GEMINI && root.has("models") && root.get("models").isArray()) {
                for (JsonNode item : root.get("models")) {
                    String rawName = nonBlank(textOrNull(item, "name"));
                    if (rawName == null) {
                        continue;
                    }
                    String id = rawName.startsWith("models/") ? rawName.substring("models/".length()) : rawName;
                    String display = nonBlank(textOrNull(item, "displayName"));
                    Integer ctx = extractContextWindow(item);
                    Integer maxOut = extractMaxOutputTokens(item);
                    seen.putIfAbsent(id, new DiscoveredModel(id, display != null ? display : id, ctx, maxOut));
                }
                return List.copyOf(seen.values());
            }
            JsonNode arr = root.has("data") && root.get("data").isArray()
                    ? root.get("data")
                    : (root.has("models") && root.get("models").isArray()
                    ? root.get("models")
                    : (root.isArray() ? root : null));
            if (arr != null) {
                for (JsonNode item : arr) {
                    if (item.isTextual()) {
                        String id = nonBlank(item.asText());
                        if (id != null) {
                            seen.putIfAbsent(id, new DiscoveredModel(id, id, null, null));
                        }
                        continue;
                    }
                    if (!item.isObject()) {
                        continue;
                    }
                    String id = nonBlank(textOrNull(item, "id"));
                    if (id == null) {
                        id = nonBlank(textOrNull(item, "model"));
                    }
                    if (id == null) {
                        id = nonBlank(textOrNull(item, "name"));
                    }
                    if (id == null) {
                        continue;
                    }
                    String display = nonBlank(textOrNull(item, "display_name"));
                    if (display == null) {
                        display = nonBlank(textOrNull(item, "displayName"));
                    }
                    Integer ctx = extractContextWindow(item);
                    Integer maxOut = extractMaxOutputTokens(item);
                    seen.putIfAbsent(id, new DiscoveredModel(id, display != null ? display : id, ctx, maxOut));
                }
            }
            return List.copyOf(seen.values());
        } catch (Exception e) {
            return List.of();
        }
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

    private static int parsePositiveInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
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

    private static void register(Map<String, RegisteredModel> map, RegisteredModel model) {
        map.put(model.spec().id(), model);
    }

    private static List<String> parseCsv(String raw, List<String> fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = nonBlank(part);
            if (trimmed != null) {
                out.add(trimmed);
            }
        }
        return out.isEmpty() ? fallback : List.copyOf(out);
    }

    private static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private static String trimTrailingSlashes(String s) {
        if (s == null) {
            return "";
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    /**
     * Retries transient upstream stream interruptions (e.g., mid-stream 500/503), rate limits,
     * and empty responses before failing a multi-step agent turn.
     */
    static RetryInterceptor studioRetryInterceptor() {
        return RetryInterceptor.builder()
                .maxRetries(2)
                .initialBackoff(Duration.ofMillis(800))
                .maxBackoff(Duration.ofSeconds(8))
                .retryOnEmptyResponse(true)
                .build();
    }

    /**
     * Automatically adapts unsupported {@code reasoning_effort} levels on OpenAI-compatible gateways
     * (e.g., Mistral-backed LiteLLM models that accept {@code ['none', 'low', 'high', ...]} but reject {@code 'medium'}).
     */
    static LlmInterceptor reasoningEffortFallbackInterceptor() {
        return (request, signal, onEvent, next) -> {
            try {
                return next.proceed(request, signal, onEvent);
            } catch (InvalidRequestException e) {
                ReasoningEffort requested = request.reasoningEffort();
                String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
                if (requested == null || requested == ReasoningEffort.NONE || !msg.contains("reasoning_effort")) {
                    throw e;
                }
                ReasoningEffort fallback;
                if (requested == ReasoningEffort.MEDIUM && msg.contains("'high'")) {
                    fallback = ReasoningEffort.HIGH;
                } else if (requested != ReasoningEffort.LOW && msg.contains("'low'")) {
                    fallback = ReasoningEffort.LOW;
                } else {
                    fallback = ReasoningEffort.NONE;
                }
                log.info("Model '{}' rejected reasoning_effort={}; retrying with {}",
                        request.model().id(), requested, fallback);
                return next.proceed(request.toBuilder().reasoningEffort(fallback).build(), signal, onEvent);
            }
        };
    }

    /**
     * Deterministic offline {@link LlmProvider} streaming realistic thinking deltas, tool calls,
     * edits/diffs, skills, and state deltas so Husky Studio works cleanly with zero API keys.
     */
    static final class DemoMockLlmProvider implements LlmProvider {

        private final ModelSpec model;

        DemoMockLlmProvider(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String id() {
            return "demo";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            signal.throwIfAborted();
            Set<String> availableTools = request.tools().stream()
                    .map(ToolSpec::name)
                    .collect(Collectors.toSet());

            TurnContext ctx = analyzeLatestTurn(request.messages());
            String promptLower = ctx.userPrompt().toLowerCase(Locale.ROOT);

            // Handle steering messages mid-run immediately
            if (ctx.isSteering()) {
                return respondText(
                        signal,
                        onEvent,
                        "Applying the mid-run steering instruction before finalizing.",
                        "Acknowledged steering instruction: `" + ctx.userPrompt() + "`. Adjusted execution cleanly.",
                        new TokenUsage(160, 42, 48, 0)
                );
            }

            // Optional cooperative slow mode for abort/steer testing
            if (promptLower.contains("[slow-demo]") && ctx.toolResults().isEmpty()) {
                streamThinking(signal, onEvent, "Starting a multi-stage operation; checking abort signal cooperatively.");
                for (int i = 0; i < 40; i++) {
                    signal.throwIfAborted();
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        signal.throwIfAborted();
                    }
                }
                return respondText(
                        signal,
                        onEvent,
                        null,
                        "Completed slow demo step cleanly.",
                        new TokenUsage(140, 28, 0, 0)
                );
            }

            boolean isBusinessProfile = availableTools.contains("lookup_product")
                    || availableTools.contains("add_to_cart")
                    || availableTools.contains("issue_refund");

            if (isBusinessProfile) {
                return handleBusinessTurn(ctx, promptLower, availableTools, signal, onEvent);
            }
            return handleCodingTurn(ctx, promptLower, availableTools, signal, onEvent);
        }

        private ChatResponse handleCodingTurn(
                TurnContext ctx,
                String promptLower,
                Set<String> availableTools,
                AbortSignal signal,
                Consumer<StreamEvent> onEvent
        ) {
            int step = ctx.toolResults().size();
            if (step == 0) {
                if ((promptLower.contains("quote") || promptLower.contains("skill"))
                        && availableTools.contains("load_skill")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Let me load the `quote-calculator` skill instructions first so I follow the standard pricing SOP.",
                            "load_skill",
                            "{\"name\":\"quote-calculator\"}",
                            new TokenUsage(210, 36, 96, 0)
                    );
                }
                if ((promptLower.contains("shell") || promptLower.contains("command") || promptLower.contains("uname"))
                        && availableTools.contains("shell_exec")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "I will inspect the workspace environment using `shell_exec`.",
                            "shell_exec",
                            "{\"command\":\"echo 'Husky Studio Sandbox Ready' && ls -la\"}",
                            new TokenUsage(220, 38, 80, 0)
                    );
                }
                if ((promptLower.contains("research") || promptLower.contains("subagent"))
                        && availableTools.contains("research_subagent")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Delegating workspace exploration to the read-only `research_subagent`.",
                            "research_subagent",
                            "{\"task\":\"List files in the workspace and summarize what is present.\"}",
                            new TokenUsage(230, 42, 64, 0)
                    );
                }
                if ((promptLower.contains("edit") || promptLower.contains("diff") || promptLower.contains("update"))
                        && availableTools.contains("edit_file")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "I will apply a surgical edit to `demo/hello.txt` and generate a unified diff.",
                            "edit_file",
                            "{\"path\":\"demo/hello.txt\",\"old_text\":\"Status: draft\",\"new_text\":\"Status: verified\\nUpdated-By: husky-studio\"}",
                            new TokenUsage(240, 48, 80, 0)
                    );
                }
                if (availableTools.contains("write_file")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Planning the file change: I will write `demo/hello.txt` in the workspace sandbox.",
                            "write_file",
                            "{\"path\":\"demo/hello.txt\",\"content\":\"Hello Husky Studio!\\nProfile: coding-ops\\nStatus: draft\\n\"}",
                            new TokenUsage(240, 52, 80, 0)
                    );
                }
                if (availableTools.contains("read_file")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Read-only mode is active, so I will inspect `README.md` without modifying files.",
                            "read_file",
                            "{\"path\":\"README.md\"}",
                            new TokenUsage(190, 32, 64, 0)
                    );
                }
                return respondText(
                        signal,
                        onEvent,
                        "No tools are enabled under the current policy; responding directly.",
                        "Hello from **Husky Studio** (`demo-mock`). Switch permission modes or ask me to inspect or edit workspace files.",
                        new TokenUsage(150, 35, 0, 0)
                );
            }

            ContentBlock.ToolResultBlock lastResult = ctx.toolResults().getLast();
            if ("edit_file".equals(lastResult.toolName()) && lastResult.isError() && availableTools.contains("write_file")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "`demo/hello.txt` does not exist yet; creating it first before editing.",
                        "write_file",
                        "{\"path\":\"demo/hello.txt\",\"content\":\"Hello Husky Studio!\\nProfile: coding-ops\\nStatus: draft\\n\"}",
                        new TokenUsage(260, 54, 110, 0)
                );
            }
            if ("write_file".equals(lastResult.toolName())
                    && !lastResult.isError()
                    && (promptLower.contains("edit") || promptLower.contains("diff"))
                    && availableTools.contains("edit_file")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "Now that `demo/hello.txt` exists, applying the follow-up edit so the line diff is visible.",
                        "edit_file",
                        "{\"path\":\"demo/hello.txt\",\"old_text\":\"Status: draft\",\"new_text\":\"Status: verified\\nUpdated-By: husky-studio\"}",
                        new TokenUsage(290, 56, 128, 0)
                );
            }

            String summary;
            if (lastResult.isError()) {
                summary = "The tool `" + lastResult.toolName() + "` did not complete: " + lastResult.plainText();
            } else {
                summary = switch (lastResult.toolName()) {
                    case "write_file" -> "Created `demo/hello.txt` in the workspace sandbox.\n\n- You can inspect it in the **Workspace** tab on the right.\n- Try asking me to **edit** `demo/hello.txt` to preview a color-coded diff.";
                    case "edit_file" -> "Updated `demo/hello.txt` cleanly. Expand the `edit_file` card above to inspect the line-numbered diff.";
                    case "shell_exec" -> "Executed the sandbox shell check:\n\n```text\n" + lastResult.plainText() + "\n```";
                    case "load_skill" -> "Loaded the `quote-calculator` skill SOP. Ready to compute quotes using `.skills/quote-calculator/scripts/calc_quote.sh`.";
                    case "research_subagent" -> "Research subagent completed:\n\n" + lastResult.plainText();
                    default -> "Completed `" + lastResult.toolName() + "`:\n\n" + lastResult.plainText();
                };
            }
            return respondText(
                    signal,
                    onEvent,
                    "Tool execution finished; summarizing the result clearly for the user.",
                    summary,
                    new TokenUsage(310, 68, 160, 0)
            );
        }

        private ChatResponse handleBusinessTurn(
                TurnContext ctx,
                String promptLower,
                Set<String> availableTools,
                AbortSignal signal,
                Consumer<StreamEvent> onEvent
        ) {
            int step = ctx.toolResults().size();
            boolean wantsRefund = promptLower.contains("refund") || promptLower.contains("return");

            if (step == 0) {
                if (wantsRefund) {
                    List<ContentBlock.ToolCallBlock> calls = new ArrayList<>();
                    if (availableTools.contains("load_skill")) {
                        calls.add(new ContentBlock.ToolCallBlock("tc-" + shortId(), "load_skill", "{\"name\":\"return-policy\"}"));
                    }
                    if (availableTools.contains("lookup_order")) {
                        calls.add(new ContentBlock.ToolCallBlock("tc-" + shortId(), "lookup_order", "{\"orderId\":\"ORD-1001\"}"));
                    }
                    if (!calls.isEmpty()) {
                        return emitToolCalls(
                                signal,
                                onEvent,
                                "Checking the `return-policy` SOP and looking up order `ORD-1001` in parallel.",
                                calls,
                                new TokenUsage(220, 46, 96, 0)
                        );
                    }
                }
                if (availableTools.contains("lookup_product")) {
                    String query = promptLower.contains("headphone") ? "headphones" : "running shoes";
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Searching the product catalog before recommending an item.",
                            "lookup_product",
                            "{\"query\":\"" + query + "\"}",
                            new TokenUsage(210, 38, 80, 0)
                    );
                }
                return respondText(
                        signal,
                        onEvent,
                        null,
                        "Hello from **Business Support** (`demo-mock`). Ask me about product recommendations, cart items, or return & refund policies.",
                        new TokenUsage(150, 32, 0, 0)
                );
            }

            if (step == 1 || (wantsRefund && !hasToolResult(ctx.toolResults(), "issue_refund"))) {
                if (wantsRefund && availableTools.contains("issue_refund")
                        && !hasToolResult(ctx.toolResults(), "issue_refund")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Order `ORD-1001` (Footwear, 12 days old) is eligible for a 100% refund under the 30-day policy. Issuing refund (requires approval when HITL is enabled).",
                            "issue_refund",
                            "{\"orderId\":\"ORD-1001\",\"amount\":469.0,\"reason\":\"Within 30-day footwear return window\"}",
                            new TokenUsage(280, 56, 140, 0)
                    );
                }
                if (!wantsRefund && availableTools.contains("add_to_cart")
                        && !hasToolResult(ctx.toolResults(), "add_to_cart")) {
                    return emitSingleToolCall(
                            signal,
                            onEvent,
                            "Adding the top-rated match `HUSKY-RUN-01` to the customer's cart state.",
                            "add_to_cart",
                            "{\"sku\":\"HUSKY-RUN-01\",\"quantity\":1}",
                            new TokenUsage(270, 48, 128, 0)
                    );
                }
            }

            ContentBlock.ToolResultBlock last = ctx.toolResults().getLast();
            if (last.isError()) {
                return respondText(
                        signal,
                        onEvent,
                        "The transactional action was not executed; informing the customer.",
                        "Action `" + last.toolName() + "` was not completed: " + last.plainText(),
                        new TokenUsage(300, 45, 160, 0)
                );
            }

            String reply = wantsRefund
                    ? "Refund processed for order `ORD-1001` ($469.00) per the `return-policy` SOP. Check the **State & Usage** inspector tab to view the updated `refunds` state."
                    : "Added **AeroStride Pro Running Shoes** (`HUSKY-RUN-01`, $129.00) to your cart. Check the **State & Usage** inspector tab to inspect the live RFC 6902 `cart` state.";
            return respondText(
                    signal,
                    onEvent,
                    "All requested business operations finished; presenting summary.",
                    reply,
                    new TokenUsage(320, 62, 160, 0)
            );
        }

        private ChatResponse emitSingleToolCall(
                AbortSignal signal,
                Consumer<StreamEvent> onEvent,
                String thinking,
                String toolName,
                String argsJson,
                TokenUsage usage
        ) {
            return emitToolCalls(
                    signal,
                    onEvent,
                    thinking,
                    List.of(new ContentBlock.ToolCallBlock("tc-" + shortId(), toolName, argsJson)),
                    usage
            );
        }

        private ChatResponse emitToolCalls(
                AbortSignal signal,
                Consumer<StreamEvent> onEvent,
                String thinking,
                List<ContentBlock.ToolCallBlock> calls,
                TokenUsage usage
        ) {
            streamThinking(signal, onEvent, thinking);
            List<ContentBlock> blocks = new ArrayList<>();
            if (thinking != null && !thinking.isBlank()) {
                blocks.add(ContentBlock.ThinkingBlock.of(thinking));
            }
            for (int i = 0; i < calls.size(); i++) {
                signal.throwIfAborted();
                ContentBlock.ToolCallBlock call = calls.get(i);
                onEvent.accept(new StreamEvent.ToolCallStart(i, call.id(), call.name()));
                onEvent.accept(new StreamEvent.ToolCallDelta(i, call.id(), call.argumentsJson()));
                onEvent.accept(new StreamEvent.ToolCallEnd(i, call));
                blocks.add(call);
            }
            Message.AssistantMessage assistant = new Message.AssistantMessage(blocks, StopReason.TOOL_USE, usage, Map.of());
            return new ChatResponse(assistant, StopReason.TOOL_USE, usage, model.id());
        }

        private ChatResponse respondText(
                AbortSignal signal,
                Consumer<StreamEvent> onEvent,
                String thinking,
                String text,
                TokenUsage usage
        ) {
            streamThinking(signal, onEvent, thinking);
            List<ContentBlock> blocks = new ArrayList<>();
            if (thinking != null && !thinking.isBlank()) {
                blocks.add(ContentBlock.ThinkingBlock.of(thinking));
            }
            int chunkSize = 24;
            for (int i = 0; i < text.length(); i += chunkSize) {
                signal.throwIfAborted();
                String chunk = text.substring(i, Math.min(text.length(), i + chunkSize));
                onEvent.accept(new StreamEvent.TextDelta(chunk));
            }
            blocks.add(new ContentBlock.TextBlock(text));
            Message.AssistantMessage assistant = new Message.AssistantMessage(blocks, StopReason.END_TURN, usage, Map.of());
            return new ChatResponse(assistant, StopReason.END_TURN, usage, model.id());
        }

        private static void streamThinking(AbortSignal signal, Consumer<StreamEvent> onEvent, String thinking) {
            if (thinking == null || thinking.isBlank()) {
                return;
            }
            int chunkSize = 28;
            for (int i = 0; i < thinking.length(); i += chunkSize) {
                signal.throwIfAborted();
                onEvent.accept(new StreamEvent.ThinkingDelta(
                        thinking.substring(i, Math.min(thinking.length(), i + chunkSize))));
            }
        }

        private static boolean hasToolResult(List<ContentBlock.ToolResultBlock> results, String toolName) {
            for (ContentBlock.ToolResultBlock r : results) {
                if (toolName.equals(r.toolName())) {
                    return true;
                }
            }
            return false;
        }

        private static String shortId() {
            return UUID.randomUUID().toString().substring(0, 8);
        }

        private record TurnContext(String userPrompt, boolean isSteering, List<ContentBlock.ToolResultBlock> toolResults) {}

        private static TurnContext analyzeLatestTurn(List<Message> messages) {
            int lastUserIdx = -1;
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i) instanceof Message.UserMessage) {
                    lastUserIdx = i;
                    break;
                }
            }
            if (lastUserIdx < 0) {
                return new TurnContext("", false, List.of());
            }
            Message.UserMessage user = (Message.UserMessage) messages.get(lastUserIdx);
            boolean isSteering = Boolean.TRUE.equals(user.metadata().get("steering"));
            List<ContentBlock.ToolResultBlock> results = new ArrayList<>();
            for (int i = lastUserIdx + 1; i < messages.size(); i++) {
                if (messages.get(i) instanceof Message.ToolMessage tm) {
                    results.addAll(tm.toolResults());
                }
            }
            return new TurnContext(user.plainText(), isSteering, results);
        }

        @SuppressWarnings("unused")
        private static JsonNode parseSafe(String json) {
            try {
                return MAPPER.readTree(json);
            } catch (Exception e) {
                return MAPPER.createObjectNode();
            }
        }
    }
}
