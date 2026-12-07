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
        preferredDefault = firstNonNull(preferredDefault, registerGeminiEnvModels(safeEnv, catalog, models));
        preferredDefault = firstNonNull(preferredDefault, registerLiteLlmEnvModels(safeEnv, models));
        preferredDefault = firstNonNull(preferredDefault, registerOpenAiEnvModels(safeEnv, catalog, models));
        preferredDefault = firstNonNull(preferredDefault, registerAnthropicEnvModels(safeEnv, models));
        register(models, buildDemoModel());

        return new HarnessModelRegistry(models, preferredDefault);
    }

    public void applyCustomProviders(List<HarnessSettingsStore.ProviderEntry> customProviders) {
        applyCustomProviders(customProviders, List.of());
    }

    public void applyCustomProviders(
            List<HarnessSettingsStore.ProviderEntry> customProviders,
            List<String> disabledEnvProviders
    ) {
        Set<String> disabledSet = normalizeDisabledEnvProviders(disabledEnvProviders);
        Map<String, RegisteredModel> merged = new LinkedHashMap<>();

        String firstRemainingEnvModelId = copyEnabledEnvModels(disabledSet, merged);
        String firstCustomModelId = registerCustomProviderModels(customProviders, merged);

        RegisteredModel demoModel = baseEnvModels.get(DEMO_MODEL_ID);
        if (demoModel != null) {
            merged.put(DEMO_MODEL_ID, demoModel);
        }

        String nextDefault = selectNextDefaultModelId(
                snapshotRef.get().defaultModelId(),
                merged,
                firstCustomModelId,
                firstRemainingEnvModelId
        );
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

    private static String registerGeminiEnvModels(
            Map<String, String> env,
            ModelCatalog catalog,
            Map<String, RegisteredModel> models
    ) {
        String googleKey = nonBlank(env.get("GOOGLE_AI_STUDIO_API_KEY"));
        if (googleKey == null) {
            return null;
        }
        String geminiBaseUrl = nonBlank(env.get("GOOGLE_GEMINI_BASE_URL"));
        LlmProvider provider = geminiBaseUrl != null
                ? Providers.gemini(googleKey, geminiBaseUrl)
                : Providers.gemini(googleKey);
        LlmClient client = LlmClient.of(provider).withInterceptor(harnessRetryInterceptor());
        String firstModelId = null;
        for (String modelId : List.of("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-4-argon")) {
            ModelSpec spec = catalog.find(modelId).orElseGet(() -> new ModelSpec(
                    modelId, "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                    1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO
            ));
            register(models, new RegisteredModel(spec, modelId + " (Gemini)", "env:GOOGLE_AI_STUDIO_API_KEY", client, true));
            firstModelId = firstNonNull(firstModelId, modelId);
        }
        log.info("Registered Google Gemini models for OpenHusky Harness");
        return firstModelId;
    }

    private static String registerLiteLlmEnvModels(
            Map<String, String> env,
            Map<String, RegisteredModel> models
    ) {
        String litellmBaseUrl = nonBlank(env.get("LITELLM_BASE_URL"));
        String litellmKey = nonBlank(env.get("LITELLM_API_KEY"));
        if (litellmBaseUrl == null || litellmKey == null) {
            return null;
        }
        String rawList = nonBlank(env.get("LITELLM_MODELS"));
        List<String> modelIds = parseCsv(rawList, List.of());
        if (modelIds.isEmpty()) {
            return null;
        }
        int contextWindow = parsePositiveInt(env.get("LITELLM_CONTEXT_WINDOW"), 128_000);
        LlmClient client = LlmClient.of(Providers.litellm(litellmBaseUrl, litellmKey))
                .withInterceptor(harnessRetryInterceptor())
                .withInterceptor(reasoningEffortFallbackInterceptor());
        String firstModelId = null;
        for (String modelId : modelIds) {
            ModelSpec spec = new ModelSpec(
                    modelId, "litellm", ModelSpec.Protocol.LITELLM_PROXY,
                    contextWindow, 16_384, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO
            );
            register(models, new RegisteredModel(spec, modelId + " (LiteLLM)", "env:LITELLM_BASE_URL", client, true));
            firstModelId = firstNonNull(firstModelId, modelId);
        }
        log.info("Registered LiteLLM models ({}) for OpenHusky Harness", modelIds.size());
        return firstModelId;
    }

    private static String registerOpenAiEnvModels(
            Map<String, String> env,
            ModelCatalog catalog,
            Map<String, RegisteredModel> models
    ) {
        String openaiKey = nonBlank(env.get("OPENAI_API_KEY"));
        if (openaiKey == null) {
            return null;
        }
        String openaiBaseUrl = nonBlank(env.get("OPENAI_BASE_URL"));
        LlmProvider provider = openaiBaseUrl != null
                ? Providers.openai(openaiKey, openaiBaseUrl)
                : Providers.openai(openaiKey);
        LlmClient client = LlmClient.of(provider).withInterceptor(harnessRetryInterceptor());
        String firstModelId = null;
        for (String modelId : List.of("gpt-4o-mini", "gpt-4o")) {
            ModelSpec spec = catalog.find(modelId).orElseGet(() -> new ModelSpec(
                    modelId, "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    128_000, 16_384, new ModelSpec.Capabilities(true, false, true, true), ModelSpec.Pricing.ZERO
            ));
            register(models, new RegisteredModel(spec, modelId + " (OpenAI)", "env:OPENAI_API_KEY", client, true));
            firstModelId = firstNonNull(firstModelId, modelId);
        }
        log.info("Registered OpenAI models for OpenHusky Harness");
        return firstModelId;
    }

    private static String registerAnthropicEnvModels(
            Map<String, String> env,
            Map<String, RegisteredModel> models
    ) {
        String anthropicKey = nonBlank(env.get("ANTHROPIC_API_KEY"));
        if (anthropicKey == null) {
            return null;
        }
        String anthropicBaseUrl = nonBlank(env.get("ANTHROPIC_BASE_URL"));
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
        log.info("Registered Anthropic model for OpenHusky Harness");
        return modelId;
    }

    private static RegisteredModel buildDemoModel() {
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
        return new RegisteredModel(
                demoSpec,
                "demo-mock (Deterministic Offline)",
                "built-in",
                demoClient,
                false
        );
    }

    private static Set<String> normalizeDisabledEnvProviders(List<String> disabledEnvProviders) {
        Set<String> disabledSet = new LinkedHashSet<>();
        if (disabledEnvProviders != null) {
            for (String item : disabledEnvProviders) {
                String trimmed = nonBlank(item);
                if (trimmed != null) {
                    disabledSet.add(trimmed);
                }
            }
        }
        return disabledSet;
    }

    private String copyEnabledEnvModels(Set<String> disabledSet, Map<String, RegisteredModel> target) {
        String firstRemainingEnvModelId = null;
        for (Map.Entry<String, RegisteredModel> entry : baseEnvModels.entrySet()) {
            if (!DEMO_MODEL_ID.equals(entry.getKey())) {
                RegisteredModel rm = entry.getValue();
                if (!isEnvModelDisabled(rm, disabledSet)) {
                    target.put(entry.getKey(), rm);
                    firstRemainingEnvModelId = firstNonNull(firstRemainingEnvModelId, entry.getKey());
                }
            }
        }
        return firstRemainingEnvModelId;
    }

    private static String registerCustomProviderModels(
            List<HarnessSettingsStore.ProviderEntry> customProviders,
            Map<String, RegisteredModel> target
    ) {
        if (customProviders == null) {
            return null;
        }
        String firstCustomModelId = null;
        for (HarnessSettingsStore.ProviderEntry entry : customProviders) {
            if (entry == null || !entry.enabled() || entry.id() == null || entry.baseUrl() == null) {
                continue;
            }
            ModelSpec.Protocol protocol = parseProtocol(entry.protocol());
            LlmClient baseClient = buildCustomProviderClient(entry, protocol);
            for (HarnessSettingsStore.ModelEntry modelEntry : entry.models()) {
                if (modelEntry == null || !modelEntry.enabled() || modelEntry.id() == null
                        || DEMO_MODEL_ID.equals(modelEntry.id())) {
                    continue;
                }
                RegisteredModel registered = buildCustomRegisteredModel(entry, protocol, baseClient, modelEntry);
                target.put(registered.spec().id(), registered);
                firstCustomModelId = firstNonNull(firstCustomModelId, registered.spec().id());
            }
        }
        return firstCustomModelId;
    }

    private static RegisteredModel buildCustomRegisteredModel(
            HarnessSettingsStore.ProviderEntry entry,
            ModelSpec.Protocol protocol,
            LlmClient baseClient,
            HarnessSettingsStore.ModelEntry modelEntry
    ) {
        String harnessId = modelEntry.id();
        String wireModelId = modelEntry.modelId() != null ? modelEntry.modelId() : harnessId;
        ModelSpec.Capabilities caps = new ModelSpec.Capabilities(
                modelEntry.toolCalling(),
                modelEntry.reasoning(),
                modelEntry.vision(),
                modelEntry.promptCaching()
        );
        ModelSpec spec = new ModelSpec(
                harnessId, entry.id(), protocol,
                modelEntry.contextWindow(), modelEntry.maxOutputTokens(),
                caps, ModelSpec.Pricing.ZERO
        );
        LlmClient effectiveClient = withWireModelRewrite(baseClient, spec, wireModelId);
        String display = modelEntry.displayName() != null ? modelEntry.displayName() : harnessId;
        return new RegisteredModel(spec, display, "ui:" + entry.id(), effectiveClient, true);
    }

    private static LlmClient buildCustomProviderClient(
            HarnessSettingsStore.ProviderEntry entry,
            ModelSpec.Protocol protocol
    ) {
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
        return baseClient;
    }

    private static LlmClient withWireModelRewrite(LlmClient baseClient, ModelSpec harnessSpec, String wireModelId) {
        if (harnessSpec.id().equals(wireModelId)) {
            return baseClient;
        }
        ModelSpec wireSpec = new ModelSpec(
                wireModelId,
                harnessSpec.provider(),
                harnessSpec.protocol(),
                harnessSpec.contextWindow(),
                harnessSpec.maxOutputTokens(),
                harnessSpec.capabilities(),
                harnessSpec.pricing()
        );
        return baseClient.withInterceptor(
                (request, signal, onEvent, next) -> next.proceed(request.withModel(wireSpec), signal, onEvent));
    }

    private String selectNextDefaultModelId(
            String prevDefault,
            Map<String, RegisteredModel> merged,
            String firstCustomModelId,
            String firstRemainingEnvModelId
    ) {
        RegisteredModel prevRegistered = prevDefault != null ? merged.get(prevDefault) : null;
        boolean prevIsCustom = prevRegistered != null
                && !DEMO_MODEL_ID.equals(prevDefault)
                && prevRegistered.source().startsWith("ui:");
        if (prevIsCustom) {
            return prevDefault;
        }
        if (firstCustomModelId != null) {
            return firstCustomModelId;
        }
        if (basePreferredDefault != null && merged.containsKey(basePreferredDefault)) {
            return basePreferredDefault;
        }
        if (firstRemainingEnvModelId != null) {
            return firstRemainingEnvModelId;
        }
        return DEMO_MODEL_ID;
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

    private static String firstNonNull(String current, String candidate) {
        return current != null ? current : candidate;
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
