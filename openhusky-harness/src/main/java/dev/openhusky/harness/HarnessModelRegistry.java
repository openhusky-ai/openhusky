package dev.openhusky.harness;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Discovers live LLM providers from environment variables and persisted UI settings
 * (without ever logging or exposing secrets), supports hot-reload + connection testing,
 * and always provides a deterministic offline {@code demo-mock} provider.
 */
public final class HarnessModelRegistry {

    public static final String DEMO_MODEL_ID = "demo-mock";

    private static final Logger log = LoggerFactory.getLogger(HarnessModelRegistry.class);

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

    private HarnessModelRegistry(Map<String, RegisteredModel> baseEnvModels, String basePreferredDefault) {
        this.baseEnvModels = Collections.unmodifiableMap(new LinkedHashMap<>(baseEnvModels));
        this.basePreferredDefault = basePreferredDefault;
        String effectiveDefault = basePreferredDefault != null ? basePreferredDefault : DEMO_MODEL_ID;
        this.snapshotRef = new AtomicReference<>(new RegistrySnapshot(this.baseEnvModels, effectiveDefault));
    }

    public static HarnessModelRegistry fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    public static HarnessModelRegistry fromEnvironment(Map<String, String> env) {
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
            LlmClient client = LlmClient.of(provider).withInterceptor(harnessRetryInterceptor());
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
            log.info("Registered Google Gemini models for OpenHusky Harness");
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
                            .withInterceptor(harnessRetryInterceptor())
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
                    log.info("Registered LiteLLM models ({}) for OpenHusky Harness", modelIds.size());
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
            LlmClient client = LlmClient.of(provider).withInterceptor(harnessRetryInterceptor());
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
            log.info("Registered OpenAI models for OpenHusky Harness");
        }

        // 4. Anthropic (ANTHROPIC_API_KEY)
        String anthropicKey = nonBlank(safeEnv.get("ANTHROPIC_API_KEY"));
        if (anthropicKey != null) {
            String anthropicBaseUrl = nonBlank(safeEnv.get("ANTHROPIC_BASE_URL"));
            LlmProvider provider = anthropicBaseUrl != null
                    ? Providers.anthropic(anthropicKey, anthropicBaseUrl)
                    : Providers.anthropic(anthropicKey);
            LlmClient client = LlmClient.of(provider).withInterceptor(harnessRetryInterceptor());
            String modelId = "claude-sonnet-4-5";
            ModelSpec spec = new ModelSpec(
                    modelId, "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                    200_000, 64_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO
            );
            register(models, new RegisteredModel(spec, modelId + " (Anthropic)", "env:ANTHROPIC_API_KEY", client, true));
            if (preferredDefault == null) {
                preferredDefault = modelId;
            }
            log.info("Registered Anthropic model for OpenHusky Harness");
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

        return new HarnessModelRegistry(models, preferredDefault);
    }

    public void applyCustomProviders(List<HarnessSettingsStore.ProviderEntry> customProviders) {
        applyCustomProviders(customProviders, List.of());
    }

    public void applyCustomProviders(
            List<HarnessSettingsStore.ProviderEntry> customProviders,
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
            for (HarnessSettingsStore.ProviderEntry entry : customProviders) {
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
                LlmClient baseClient = LlmClient.of(provider).withInterceptor(harnessRetryInterceptor());
                if (protocol == ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS
                        || protocol == ModelSpec.Protocol.LITELLM_PROXY
                        || protocol == ModelSpec.Protocol.OPENAI_RESPONSES) {
                    baseClient = baseClient.withInterceptor(reasoningEffortFallbackInterceptor());
                }

                for (HarnessSettingsStore.ModelEntry modelEntry : entry.models()) {
                    if (modelEntry == null || !modelEntry.enabled() || modelEntry.id() == null) {
                        continue;
                    }
                    String harnessId = modelEntry.id();
                    if (DEMO_MODEL_ID.equals(harnessId)) {
                        continue;
                    }
                    String wireModelId = modelEntry.modelId() != null ? modelEntry.modelId() : harnessId;
                    ModelSpec.Capabilities caps = new ModelSpec.Capabilities(
                            modelEntry.toolCalling(),
                            modelEntry.reasoning(),
                            modelEntry.vision(),
                            modelEntry.promptCaching()
                    );
                    ModelSpec spec = new ModelSpec(
                            harnessId,
                            entry.id(),
                            protocol,
                            modelEntry.contextWindow(),
                            modelEntry.maxOutputTokens(),
                            caps,
                            ModelSpec.Pricing.ZERO
                    );
                    LlmClient effectiveClient = baseClient;
                    if (!harnessId.equals(wireModelId)) {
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
                    String display = modelEntry.displayName() != null ? modelEntry.displayName() : harnessId;
                    merged.put(harnessId, new RegisteredModel(
                            spec, display, "ui:" + entry.id(), effectiveClient, true));
                    if (firstCustomModelId == null) {
                        firstCustomModelId = harnessId;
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

    public ProviderTestResult testAndDiscoverModels(HarnessSettingsStore.ProviderEntry entry) {
        return HarnessProviderProber.testAndDiscoverModels(entry);
    }

    static List<DiscoveredModel> parseDiscoveredModels(ModelSpec.Protocol protocol, String body) {
        return HarnessProviderProber.parseDiscoveredModels(protocol, body);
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

    static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    static String trimTrailingSlashes(String s) {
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
    static RetryInterceptor harnessRetryInterceptor() {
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
}
