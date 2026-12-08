package dev.openhusky.spring;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ModelBindingResolver;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Core Spring Boot auto-configuration exposing OpenHusky's native {@link LlmProvider},
 * {@link LlmClient}, {@link ModelSpec}, {@link SessionStore}, {@link PermissionPolicy},
 * and {@link AgentRuntime} beans.
 */
@AutoConfiguration
@ConditionalOnClass(AgentRuntime.class)
@ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyAutoConfiguration {

    private static final int DEFAULT_CUSTOM_CONTEXT_WINDOW = 128_000;
    private static final int DEFAULT_CUSTOM_MAX_OUTPUT_TOKENS = 8_192;
    private static final String AGUI_BROKER_CLASS = "dev.openhusky.agui.AgUiApprovalBroker";

    @Bean
    @ConditionalOnMissingBean(LlmProvider.class)
    @ConditionalOnProperty(prefix = "openhusky.provider", name = "type")
    public LlmProvider openHuskyLlmProvider(OpenHuskyProperties properties) {
        OpenHuskyProperties.Provider p = properties.getProvider();
        String type = p.getType().trim().toLowerCase(Locale.ROOT);
        String apiKey = p.getApiKey() != null ? p.getApiKey() : "";
        String baseUrl = p.getBaseUrl();
        boolean hasBaseUrl = baseUrl != null && !baseUrl.isBlank();
        String trimmedBaseUrl = hasBaseUrl ? baseUrl.trim() : null;

        return switch (type) {
            case "openai" -> hasBaseUrl ? Providers.openai(apiKey, trimmedBaseUrl) : Providers.openai(apiKey);
            case "openai-responses" -> hasBaseUrl
                    ? Providers.openaiResponses(apiKey, trimmedBaseUrl)
                    : Providers.openaiResponses(apiKey);
            case "anthropic" -> hasBaseUrl ? Providers.anthropic(apiKey, trimmedBaseUrl) : Providers.anthropic(apiKey);
            case "gemini" -> hasBaseUrl ? Providers.gemini(apiKey, trimmedBaseUrl) : Providers.gemini(apiKey);
            case "deepseek" -> hasBaseUrl ? Providers.deepseek(apiKey, trimmedBaseUrl) : Providers.deepseek(apiKey);
            case "qwen" -> hasBaseUrl ? Providers.qwen(apiKey, trimmedBaseUrl) : Providers.qwen(apiKey);
            case "zhipu" -> hasBaseUrl ? Providers.zhipu(apiKey, trimmedBaseUrl) : Providers.zhipu(apiKey);
            case "mistral" -> hasBaseUrl ? Providers.mistral(apiKey, trimmedBaseUrl) : Providers.mistral(apiKey);
            case "openrouter" -> hasBaseUrl ? Providers.openRouter(apiKey, trimmedBaseUrl) : Providers.openRouter(apiKey);
            case "ollama" -> hasBaseUrl ? Providers.ollama(trimmedBaseUrl) : Providers.ollama();
            case "litellm" -> {
                if (!hasBaseUrl) {
                    throw new IllegalStateException(
                            "openhusky.provider.base-url is required when openhusky.provider.type=litellm");
                }
                yield Providers.litellm(trimmedBaseUrl, apiKey);
            }
            default -> throw new IllegalArgumentException("Unsupported openhusky.provider.type: " + p.getType());
        };
    }

    @Bean
    @ConditionalOnMissingBean(LlmClient.class)
    @ConditionalOnSingleCandidate(LlmProvider.class)
    public LlmClient openHuskyLlmClient(
            LlmProvider provider,
            OpenHuskyProperties properties,
            ObjectProvider<LlmInterceptor> interceptors
    ) {
        List<LlmInterceptor> chain = new ArrayList<>();
        if (properties.getProvider().isRetryEnabled()) {
            chain.add(RetryInterceptor.defaults());
        }
        interceptors.orderedStream().forEach(chain::add);
        return new LlmClient(provider, chain);
    }

    @Bean
    @ConditionalOnMissingBean(ModelSpec.class)
    public ModelSpec openHuskyModelSpec(OpenHuskyProperties properties) {
        OpenHuskyProperties.Provider p = properties.getProvider();
        String modelId = p.getModel();
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalStateException(
                    "openhusky.provider.model must be configured (or provide a custom ModelSpec bean)");
        }
        String trimmedId = modelId.trim();
        Integer cwOverride = p.getContextWindow();
        Integer motOverride = p.getMaxOutputTokens();

        ModelSpec catalogSpec = ModelCatalog.defaults().find(trimmedId).orElse(null);
        if (catalogSpec != null) {
            if (cwOverride == null && motOverride == null) {
                return catalogSpec;
            }
            return new ModelSpec(
                    catalogSpec.id(),
                    catalogSpec.provider(),
                    catalogSpec.protocol(),
                    cwOverride != null ? cwOverride : catalogSpec.contextWindow(),
                    motOverride != null ? motOverride : catalogSpec.maxOutputTokens(),
                    catalogSpec.capabilities(),
                    catalogSpec.pricing()
            );
        }
        return ModelSpec.custom(
                trimmedId,
                cwOverride != null ? cwOverride : DEFAULT_CUSTOM_CONTEXT_WINDOW,
                motOverride != null ? motOverride : DEFAULT_CUSTOM_MAX_OUTPUT_TOKENS
        );
    }

    @Bean
    @ConditionalOnMissingBean(SessionStore.class)
    public SessionStore openHuskySessionStore(OpenHuskyProperties properties) {
        OpenHuskyProperties.Session session = properties.getSession();
        return switch (session.getStore()) {
            case IN_MEMORY -> new InMemorySessionStore();
            case JSONL -> {
                String path = session.getPath();
                if (path == null || path.isBlank()) {
                    throw new IllegalStateException(
                            "openhusky.session.path must be configured when openhusky.session.store=jsonl");
                }
                yield JsonlSessionStore.open(Path.of(path.trim()));
            }
            case SQLITE -> throw new IllegalStateException(
                    "openhusky.session.store=sqlite requires dev.openhusky:openhusky-session-sqlite on the classpath");
        };
    }

    @Bean
    @ConditionalOnMissingBean(PermissionPolicy.class)
    public PermissionPolicy openHuskyPermissionPolicy(OpenHuskyProperties properties) {
        OpenHuskyProperties.Permissions perms = properties.getPermissions();
        PermissionPolicy.Builder builder = PermissionPolicy.failClosed();
        switch (perms.getMode()) {
            case FAIL_CLOSED -> {
                if (perms.isAllowReadOnlyTools()) {
                    builder.allowReadOnlyTools();
                }
            }
            case READ_ONLY -> builder.allowReadOnlyTools();
            case REQUIRE_APPROVAL_FOR_WRITES -> builder.allowReadOnlyTools().requireApprovalForWrites();
            case ALLOW_ALL -> builder.allow("*");
        }
        if (!perms.getAllow().isEmpty()) {
            builder.allow(perms.getAllow().toArray(String[]::new));
        }
        if (!perms.getRequireApproval().isEmpty()) {
            builder.requireApproval(perms.getRequireApproval().toArray(String[]::new));
        }
        if (!perms.getDeny().isEmpty()) {
            builder.deny(perms.getDeny().toArray(String[]::new));
        }
        return builder.build();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentRuntime.class)
    @ConditionalOnBean({LlmClient.class, ModelSpec.class})
    public AgentRuntime openHuskyAgentRuntime(
            OpenHuskyProperties properties,
            LlmClient llmClient,
            ModelSpec modelSpec,
            SessionStore sessionStore,
            PermissionPolicy permissionPolicy,
            ObjectProvider<ContextStrategy> contextStrategyProvider,
            ObjectProvider<ApprovalDecision.Handler> approvalHandlerProvider,
            ObjectProvider<SessionLeaseManager> leaseManagerProvider,
            ObjectProvider<RunControlPlane> controlPlaneProvider,
            ObjectProvider<ModelBindingResolver> modelBindingResolverProvider,
            ObjectProvider<StepInterceptor> stepInterceptors,
            ObjectProvider<ToolInterceptor> toolInterceptors,
            ObjectProvider<AgentTool> agentTools,
            ObjectProvider<AgentRuntimeCustomizer> customizers,
            ApplicationContext applicationContext
    ) {
        OpenHuskyProperties.Runtime rt = properties.getRuntime();
        OpenHuskyProperties.Cluster cluster = properties.getCluster();
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .llmClient(llmClient)
                .model(modelSpec)
                .sessionStore(sessionStore)
                .permissionPolicy(permissionPolicy)
                .systemPrompt(rt.getSystemPrompt() != null ? rt.getSystemPrompt() : "")
                .maxStepsPerTurn(rt.getMaxStepsPerTurn())
                .reasoningEffort(rt.getReasoningEffort())
                .cacheRetention(rt.getCacheRetention())
                .maxTotalTokensPerRun(rt.getMaxTotalTokensPerRun())
                .sessionAccessPolicy(rt.getSessionAccessPolicy());

        if (rt.getTemperature() != null) {
            builder.temperature(rt.getTemperature());
        }
        if (rt.getMaxOutputTokens() != null) {
            builder.maxOutputTokens(rt.getMaxOutputTokens());
        }
        if (rt.getCacheKey() != null && !rt.getCacheKey().isBlank()) {
            builder.cacheKey(rt.getCacheKey());
        }
        if (rt.getToolTimeout() != null) {
            builder.toolTimeout(rt.getToolTimeout());
        }
        if (rt.getApprovalTimeout() != null) {
            builder.approvalTimeout(rt.getApprovalTimeout());
        }
        if (rt.getMaxRunDuration() != null) {
            builder.maxRunDuration(rt.getMaxRunDuration());
        }

        if (cluster.getApprovalMode() != null) {
            builder.approvalMode(cluster.getApprovalMode());
        }
        if (cluster.getConcurrentRunPolicy() != null) {
            builder.concurrentRunPolicy(cluster.getConcurrentRunPolicy());
        }
        if (cluster.getPendingApprovalPolicy() != null) {
            builder.pendingApprovalPolicy(cluster.getPendingApprovalPolicy());
        }
        if (cluster.getLeaseTtl() != null) {
            builder.leaseTtl(cluster.getLeaseTtl());
        }
        leaseManagerProvider.ifUnique(builder::leaseManager);
        controlPlaneProvider.ifUnique(builder::controlPlane);
        modelBindingResolverProvider.ifUnique(builder::modelBindingResolver);
        contextStrategyProvider.ifUnique(builder::contextStrategy);

        ApprovalDecision.Handler effectiveApprovalHandler = approvalHandlerProvider.orderedStream()
                .filter(handler -> !AGUI_BROKER_CLASS.equals(handler.getClass().getName()))
                .findFirst()
                .or(() -> approvalHandlerProvider.orderedStream().findFirst())
                .orElse(null);
        if (effectiveApprovalHandler != null) {
            builder.approvalHandler(effectiveApprovalHandler);
        }

        if (rt.isDoomLoopGuardEnabled()) {
            builder.stepInterceptor(DoomLoopGuardInterceptor.defaults());
        }
        if (rt.getOutputOffloadMaxBytes() > 0) {
            builder.toolInterceptor(OutputOffloadToolInterceptor.inMemory(rt.getOutputOffloadMaxBytes()));
        }

        stepInterceptors.orderedStream().forEach(builder::stepInterceptor);
        toolInterceptors.orderedStream().forEach(builder::toolInterceptor);

        if (properties.getTools().isAutoScan()) {
            agentTools.orderedStream().forEach(builder::tool);
            Collection<Object> annotatedBeans = applicationContext.getBeansWithAnnotation(OpenHuskyTools.class).values();
            if (!annotatedBeans.isEmpty()) {
                builder.tools(SpringAnnotatedToolScanner.scan(annotatedBeans.toArray()));
            }
        }

        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        return builder.build();
    }

    @Bean
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public SmartLifecycle openHuskyRuntimeGracefulShutdownLifecycle(
            AgentRuntime agentRuntime,
            OpenHuskyProperties properties
    ) {
        return new OpenHuskyRuntimeGracefulShutdownLifecycle(
                agentRuntime,
                properties.getCluster().getGracefulShutdownTimeout()
        );
    }

    static final class OpenHuskyRuntimeGracefulShutdownLifecycle implements SmartLifecycle {

        private final AgentRuntime runtime;
        private final Duration gracefulShutdownTimeout;
        private final AtomicBoolean running = new AtomicBoolean(false);

        OpenHuskyRuntimeGracefulShutdownLifecycle(AgentRuntime runtime, Duration gracefulShutdownTimeout) {
            this.runtime = runtime;
            this.gracefulShutdownTimeout = gracefulShutdownTimeout != null
                    ? gracefulShutdownTimeout
                    : Duration.ofSeconds(15);
        }

        @Override
        public void start() {
            running.set(true);
        }

        @Override
        public void stop() {
            if (running.compareAndSet(true, false)) {
                runtime.shutdownGracefully(gracefulShutdownTimeout);
            }
        }

        @Override
        public void stop(Runnable callback) {
            try {
                stop();
            } finally {
                callback.run();
            }
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }

        @Override
        public boolean isAutoStartup() {
            return true;
        }

        @Override
        public int getPhase() {
            return SmartLifecycle.DEFAULT_PHASE;
        }
    }
}
