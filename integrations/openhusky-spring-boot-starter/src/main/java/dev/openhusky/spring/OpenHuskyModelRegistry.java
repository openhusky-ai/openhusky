package dev.openhusky.spring;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ModelBindingResolver;
import org.springframework.context.ApplicationContext;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of configured {@link LlmProvider}s and named {@link RegisteredModel}s
 * supporting multi-model routing, {@link FallbackProvider} failover chains,
 * and cross-pod {@link ModelBindingResolver} rehydration.
 */
public final class OpenHuskyModelRegistry {

    private static final int DEFAULT_CUSTOM_CONTEXT_WINDOW = 128_000;
    private static final int DEFAULT_CUSTOM_MAX_OUTPUT_TOKENS = 8_192;

    public record RegisteredModel(
            String alias,
            String providerId,
            ModelSpec modelSpec,
            LlmProvider provider,
            LlmClient client,
            ReasoningEffort defaultReasoningEffort
    ) {
        public RegisteredModel {
            alias = Objects.requireNonNull(alias, "alias");
            providerId = Objects.requireNonNull(providerId, "providerId");
            modelSpec = Objects.requireNonNull(modelSpec, "modelSpec");
            provider = Objects.requireNonNull(provider, "provider");
            client = Objects.requireNonNull(client, "client");
            defaultReasoningEffort = defaultReasoningEffort != null ? defaultReasoningEffort : ReasoningEffort.NONE;
        }
    }

    private record ProviderEntry(
            String id,
            LlmProvider provider,
            boolean retryEnabled,
            ModelSpec.Protocol defaultProtocol
    ) {}

    private final Map<String, ProviderEntry> providers;
    private final Map<String, RegisteredModel> models;
    private final List<FallbackProvider.Route> allFallbackRoutes;
    private final String defaultAlias;
    private final List<LlmInterceptor> interceptors;
    private final ConcurrentHashMap<String, LlmClient> dynamicClientCache = new ConcurrentHashMap<>();

    private OpenHuskyModelRegistry(
            Map<String, ProviderEntry> providers,
            Map<String, RegisteredModel> models,
            List<FallbackProvider.Route> allFallbackRoutes,
            String defaultAlias,
            List<LlmInterceptor> interceptors
    ) {
        this.providers = Collections.unmodifiableMap(new LinkedHashMap<>(providers));
        this.models = Collections.unmodifiableMap(new LinkedHashMap<>(models));
        this.allFallbackRoutes = List.copyOf(allFallbackRoutes);
        this.defaultAlias = defaultAlias;
        this.interceptors = List.copyOf(interceptors);
    }

    static OpenHuskyModelRegistry singleModel(
            String alias,
            String providerId,
            ModelSpec modelSpec,
            LlmProvider provider,
            LlmClient client,
            ReasoningEffort defaultReasoningEffort,
            List<LlmInterceptor> interceptors
    ) {
        Map<String, ProviderEntry> provMap = new LinkedHashMap<>();
        if (provider != null) {
            provMap.put(providerId, new ProviderEntry(providerId, provider, true, modelSpec.protocol()));
        }
        Map<String, RegisteredModel> modMap = new LinkedHashMap<>();
        modMap.put(alias, new RegisteredModel(alias, providerId, modelSpec, provider, client, defaultReasoningEffort));
        return new OpenHuskyModelRegistry(provMap, modMap, List.of(), alias, interceptors != null ? interceptors : List.of());
    }

    static OpenHuskyModelRegistry fromProperties(
            OpenHuskyProperties properties,
            List<LlmInterceptor> interceptors,
            ApplicationContext applicationContext
    ) {
        Objects.requireNonNull(properties, "properties");
        List<LlmInterceptor> effectiveInterceptors = interceptors != null ? List.copyOf(interceptors) : List.of();

        Map<String, ProviderEntry> resolvedProviders = new LinkedHashMap<>();
        for (Map.Entry<String, OpenHuskyProperties.Provider> entry : properties.getProviders().entrySet()) {
            String key = entry.getKey();
            OpenHuskyProperties.Provider cfg = entry.getValue();
            if (cfg == null) {
                continue;
            }
            LlmProvider provider = OpenHuskyProviderFactory.create(
                    "openhusky.providers." + key, cfg, applicationContext);
            resolvedProviders.put(key, new ProviderEntry(
                    key,
                    provider,
                    cfg.isRetryEnabled(),
                    OpenHuskyProviderFactory.protocolForProviderType(cfg.getType())
            ));
        }

        boolean legacyConfigured = properties.getProvider().getType() != null
                && !properties.getProvider().getType().isBlank();
        if (legacyConfigured && !resolvedProviders.containsKey("default")) {
            OpenHuskyProperties.Provider legacyCfg = properties.getProvider();
            LlmProvider legacyProvider = OpenHuskyProviderFactory.create(
                    "openhusky.provider", legacyCfg, applicationContext);
            resolvedProviders.put("default", new ProviderEntry(
                    "default",
                    legacyProvider,
                    legacyCfg.isRetryEnabled(),
                    OpenHuskyProviderFactory.protocolForProviderType(legacyCfg.getType())
            ));
        }

        Map<String, RegisteredModel> registeredModels = new LinkedHashMap<>();
        List<FallbackProvider.Route> fallbackRoutesCollector = new ArrayList<>();

        for (Map.Entry<String, OpenHuskyProperties.ModelProperties> entry : properties.getModels().entrySet()) {
            String alias = entry.getKey();
            OpenHuskyProperties.ModelProperties mp = entry.getValue();
            if (mp == null) {
                continue;
            }
            String providerKey = mp.getProvider();
            ProviderEntry primaryProvider = resolveProvider(
                    "openhusky.models." + alias + ".provider", providerKey, resolvedProviders, applicationContext);
            String modelId = requireNonBlank(mp.getModel(), "openhusky.models." + alias + ".model");
            ModelSpec primarySpec = resolveModelSpec(
                    modelId, mp.getContextWindow(), mp.getMaxOutputTokens(), primaryProvider);

            LlmProvider effectiveProvider = primaryProvider.provider();
            List<OpenHuskyProperties.ModelProperties.FallbackRoute> routesCfg = mp.getFallback().getRoutes();
            if (routesCfg != null && !routesCfg.isEmpty()) {
                List<FallbackProvider.Route> routes = new ArrayList<>(routesCfg.size() + 1);
                routes.add(new FallbackProvider.Route(primarySpec, primaryProvider.provider()));
                for (int i = 0; i < routesCfg.size(); i++) {
                    OpenHuskyProperties.ModelProperties.FallbackRoute routeCfg = routesCfg.get(i);
                    ProviderEntry routeProvider = resolveProvider(
                            "openhusky.models." + alias + ".fallback.routes[" + i + "].provider",
                            routeCfg.getProvider(),
                            resolvedProviders,
                            applicationContext
                    );
                    String routeModelId = requireNonBlank(
                            routeCfg.getModel(),
                            "openhusky.models." + alias + ".fallback.routes[" + i + "].model"
                    );
                    ModelSpec routeSpec = resolveModelSpec(
                            routeModelId, routeCfg.getContextWindow(), routeCfg.getMaxOutputTokens(), routeProvider);
                    FallbackProvider.Route route = new FallbackProvider.Route(routeSpec, routeProvider.provider());
                    routes.add(route);
                    fallbackRoutesCollector.add(route);
                }
                Duration cooldown = mp.getFallback().getCooldown() != null
                        ? mp.getFallback().getCooldown()
                        : FallbackProvider.DEFAULT_COOLDOWN;
                effectiveProvider = new FallbackProvider(routes, cooldown, Clock.systemUTC());
            }

            boolean retryEnabled = mp.getRetryEnabled() != null
                    ? mp.getRetryEnabled()
                    : primaryProvider.retryEnabled();
            LlmClient client = buildClient(effectiveProvider, retryEnabled, effectiveInterceptors);
            ReasoningEffort effort = mp.getReasoningEffort() != null
                    ? mp.getReasoningEffort()
                    : properties.getRuntime().getReasoningEffort();
            registeredModels.put(alias, new RegisteredModel(
                    alias,
                    primaryProvider.id(),
                    primarySpec,
                    effectiveProvider,
                    client,
                    effort
            ));
        }

        if (legacyConfigured && !registeredModels.containsKey("default")) {
            OpenHuskyProperties.Provider legacyCfg = properties.getProvider();
            ProviderEntry legacyEntry = resolvedProviders.get("default");
            String legacyModelId = requireNonBlank(legacyCfg.getModel(), "openhusky.provider.model");
            ModelSpec legacySpec = resolveModelSpec(
                    legacyModelId, legacyCfg.getContextWindow(), legacyCfg.getMaxOutputTokens(), legacyEntry);
            LlmClient legacyClient = buildClient(
                    legacyEntry.provider(), legacyEntry.retryEnabled(), effectiveInterceptors);
            registeredModels.put("default", new RegisteredModel(
                    "default",
                    legacyEntry.provider().id(),
                    legacySpec,
                    legacyEntry.provider(),
                    legacyClient,
                    properties.getRuntime().getReasoningEffort()
            ));
        }

        String defaultAlias = resolveDefaultAlias(properties, registeredModels);
        return new OpenHuskyModelRegistry(
                resolvedProviders, registeredModels, fallbackRoutesCollector, defaultAlias, effectiveInterceptors);
    }

    static String resolveDefaultAlias(OpenHuskyProperties properties) {
        if (properties.getDefaultModel() != null && !properties.getDefaultModel().isBlank()) {
            return properties.getDefaultModel().trim();
        }
        String primaryAlias = null;
        for (Map.Entry<String, OpenHuskyProperties.ModelProperties> entry : properties.getModels().entrySet()) {
            if (entry.getValue() != null && entry.getValue().isPrimary()) {
                if (primaryAlias != null) {
                    throw new IllegalStateException("Multiple openhusky.models.* entries have primary=true");
                }
                primaryAlias = entry.getKey();
            }
        }
        if (primaryAlias != null) {
            return primaryAlias;
        }
        if (properties.getModels().size() == 1) {
            return properties.getModels().keySet().iterator().next();
        }
        if (properties.getProvider().getType() != null && !properties.getProvider().getType().isBlank()) {
            return "default";
        }
        return null;
    }

    private static String resolveDefaultAlias(
            OpenHuskyProperties properties,
            Map<String, RegisteredModel> registeredModels
    ) {
        String candidate = resolveDefaultAlias(properties);
        if (candidate != null && !registeredModels.containsKey(candidate)) {
            throw new IllegalStateException(
                    "openhusky.default-model '" + candidate + "' does not exist in openhusky.models: "
                            + registeredModels.keySet());
        }
        return candidate;
    }

    private static ProviderEntry resolveProvider(
            String propertyPath,
            String providerKey,
            Map<String, ProviderEntry> configuredProviders,
            ApplicationContext applicationContext
    ) {
        if (providerKey == null || providerKey.isBlank()) {
            throw new IllegalStateException(propertyPath + " must be configured");
        }
        String key = providerKey.trim();
        ProviderEntry found = configuredProviders.get(key);
        if (found != null) {
            return found;
        }
        if (applicationContext != null && applicationContext.containsBean(key)) {
            Object bean = applicationContext.getBean(key);
            if (bean instanceof LlmProvider customProvider) {
                ProviderEntry entry = new ProviderEntry(
                        key, customProvider, true, ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS);
                configuredProviders.put(key, entry);
                return entry;
            }
        }
        throw new IllegalStateException(
                propertyPath + " references unknown provider '" + key + "' (available: " + configuredProviders.keySet() + ")");
    }

    private static ModelSpec resolveModelSpec(
            String modelId,
            Integer contextWindowOverride,
            Integer maxOutputTokensOverride,
            ProviderEntry providerEntry
    ) {
        String trimmedId = modelId.trim();
        ModelSpec catalogSpec = ModelCatalog.defaults().find(trimmedId).orElse(null);
        if (catalogSpec != null) {
            ModelSpec resolved = catalogSpec.withId(trimmedId);
            if (contextWindowOverride == null && maxOutputTokensOverride == null) {
                return resolved;
            }
            return new ModelSpec(
                    resolved.id(),
                    resolved.provider(),
                    resolved.protocol(),
                    contextWindowOverride != null ? contextWindowOverride : resolved.contextWindow(),
                    maxOutputTokensOverride != null ? maxOutputTokensOverride : resolved.maxOutputTokens(),
                    resolved.capabilities(),
                    resolved.pricing()
            );
        }
        int cw = contextWindowOverride != null ? contextWindowOverride : DEFAULT_CUSTOM_CONTEXT_WINDOW;
        int mot = maxOutputTokensOverride != null ? maxOutputTokensOverride : DEFAULT_CUSTOM_MAX_OUTPUT_TOKENS;
        String providerName = (providerEntry != null && providerEntry.provider() != null
                && !providerEntry.provider().id().isBlank())
                ? providerEntry.provider().id()
                : (providerEntry != null ? providerEntry.id() : "custom");
        ModelSpec.Protocol protocol = providerEntry != null
                ? providerEntry.defaultProtocol()
                : ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        return new ModelSpec(
                trimmedId,
                providerName,
                protocol,
                cw,
                mot,
                ModelSpec.Capabilities.full(),
                ModelSpec.Pricing.ZERO
        );
    }

    private static LlmClient buildClient(
            LlmProvider provider,
            boolean retryEnabled,
            List<LlmInterceptor> interceptors
    ) {
        List<LlmInterceptor> chain = new ArrayList<>(interceptors.size() + 1);
        if (retryEnabled) {
            chain.add(RetryInterceptor.defaults());
        }
        chain.addAll(interceptors);
        return new LlmClient(provider, chain);
    }

    public Optional<RegisteredModel> find(String alias) {
        if (alias == null || alias.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(models.get(alias.trim()));
    }

    public RegisteredModel require(String alias) {
        return find(alias).orElseThrow(() -> new IllegalStateException(
                "Unknown OpenHusky model alias '" + alias + "' (configured: " + models.keySet() + ")"));
    }

    public Optional<RegisteredModel> findByProviderAndModel(String providerId, String modelId) {
        if (providerId == null || providerId.isBlank() || modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        String p = providerId.trim();
        String m = modelId.trim();
        for (RegisteredModel reg : models.values()) {
            boolean providerMatches = p.equals(reg.providerId())
                    || p.equals(reg.modelSpec().provider())
                    || p.equals(reg.provider().id());
            if (providerMatches && m.equals(reg.modelSpec().id())) {
                return Optional.of(reg);
            }
        }
        return Optional.empty();
    }

    public Optional<RegisteredModel> findDefault() {
        return defaultAlias != null ? Optional.ofNullable(models.get(defaultAlias)) : Optional.empty();
    }

    public RegisteredModel defaultModel() {
        return findDefault().orElseThrow(() -> new IllegalStateException(
                "No default model configured in OpenHuskyModelRegistry (set openhusky.default-model or primary: true)"));
    }

    public String defaultAlias() {
        return defaultAlias;
    }

    public Map<String, RegisteredModel> all() {
        return models;
    }

    public Set<String> aliases() {
        return models.keySet();
    }

    /**
     * Returns a {@link ModelBindingResolver} that rehydrates persisted {@code ModelChangeEntry}
     * records across pods/restarts by matching {@code (providerId, modelId)}, then alias/modelId,
     * and finally any registered provider entry.
     */
    public ModelBindingResolver asModelBindingResolver() {
        return (providerId, modelId, reasoningEffort, principal) -> {
            if (modelId == null || modelId.isBlank()) {
                return Optional.empty();
            }
            String trimmedModelId = modelId.trim();
            String trimmedProviderId = (providerId == null || providerId.isBlank()) ? null : providerId.trim();

            if (trimmedProviderId != null) {
                Optional<RegisteredModel> exact = findByProviderAndModel(trimmedProviderId, trimmedModelId);
                if (exact.isPresent()) {
                    RegisteredModel reg = exact.get();
                    return Optional.of(new AgentSession.ModelBinding(
                            reg.modelSpec(),
                            reg.client(),
                            reasoningEffort != null ? reasoningEffort : reg.defaultReasoningEffort()
                    ));
                }
                for (FallbackProvider.Route route : allFallbackRoutes) {
                    boolean matchesRouteProvider = trimmedProviderId.equals(route.model().provider())
                            || trimmedProviderId.equals(route.provider().id());
                    if (matchesRouteProvider && trimmedModelId.equals(route.model().id())) {
                        LlmClient routeClient = dynamicClientCache.computeIfAbsent(
                                trimmedProviderId + "::fallback::" + route.provider().id(),
                                ignored -> buildClient(route.provider(), true, interceptors));
                        return Optional.of(new AgentSession.ModelBinding(
                                route.model(),
                                routeClient,
                                reasoningEffort
                        ));
                    }
                }
            }

            Optional<RegisteredModel> byAlias = find(trimmedModelId);
            if (byAlias.isPresent()) {
                RegisteredModel reg = byAlias.get();
                return Optional.of(new AgentSession.ModelBinding(
                        reg.modelSpec(),
                        reg.client(),
                        reasoningEffort != null ? reasoningEffort : reg.defaultReasoningEffort()
                ));
            }

            RegisteredModel uniqueModelMatch = null;
            for (RegisteredModel reg : models.values()) {
                if (trimmedModelId.equals(reg.modelSpec().id())) {
                    if (uniqueModelMatch != null) {
                        uniqueModelMatch = null;
                        break;
                    }
                    uniqueModelMatch = reg;
                }
            }
            if (uniqueModelMatch != null) {
                return Optional.of(new AgentSession.ModelBinding(
                        uniqueModelMatch.modelSpec(),
                        uniqueModelMatch.client(),
                        reasoningEffort != null ? reasoningEffort : uniqueModelMatch.defaultReasoningEffort()
                ));
            }

            if (trimmedProviderId != null) {
                ProviderEntry prov = providers.get(trimmedProviderId);
                if (prov == null) {
                    for (ProviderEntry candidate : providers.values()) {
                        if (trimmedProviderId.equals(candidate.provider().id())) {
                            prov = candidate;
                            break;
                        }
                    }
                }
                if (prov != null) {
                    ModelSpec spec = resolveModelSpec(trimmedModelId, null, null, prov);
                    ProviderEntry targetProv = prov;
                    LlmClient client = dynamicClientCache.computeIfAbsent(
                            prov.id(),
                            ignored -> buildClient(targetProv.provider(), targetProv.retryEnabled(), interceptors));
                    return Optional.of(new AgentSession.ModelBinding(spec, client, reasoningEffort));
                }
            }
            return Optional.empty();
        };
    }

    private static String requireNonBlank(String value, String propertyPath) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyPath + " must not be blank");
        }
        return value.trim();
    }
}
