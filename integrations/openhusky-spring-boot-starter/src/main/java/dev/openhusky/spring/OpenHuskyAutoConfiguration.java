package dev.openhusky.spring;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.OpenAiCompat;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ModelBindingResolver;
import dev.openhusky.core.runtime.WakeupRunOptionsResolver;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.ScheduleToolkit;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskStore;
import dev.openhusky.core.subagent.InMemoryBackgroundTaskStore;
import dev.openhusky.core.subagent.SubagentControlToolkit;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionStore;
import org.springframework.beans.factory.DisposableBean;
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
import java.time.Clock;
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
            case "openai" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyProviderTimeouts(ProviderConfig.builder("openai",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OPENAI_BASE_URL).apiKey(apiKey), p).build());
            case "openai-responses" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_RESPONSES,
                    applyProviderTimeouts(ProviderConfig.builder("openai",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OPENAI_BASE_URL).apiKey(apiKey), p).build());
            case "anthropic" -> Providers.forConfig(ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                    applyProviderTimeouts(ProviderConfig.builder("anthropic",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_ANTHROPIC_BASE_URL).apiKey(apiKey), p).build());
            case "gemini" -> Providers.forConfig(ModelSpec.Protocol.GOOGLE_GEMINI,
                    applyProviderTimeouts(ProviderConfig.builder("google",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_GEMINI_BASE_URL).apiKey(apiKey), p).build());
            case "deepseek" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyProviderTimeouts(ProviderConfig.builder("deepseek",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_DEEPSEEK_BASE_URL).apiKey(apiKey), p).build());
            case "qwen" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyProviderTimeouts(ProviderConfig.builder("qwen",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_QWEN_BASE_URL)
                            .apiKey(apiKey).openAiCompat(OpenAiCompat.qwen()), p).build());
            case "zhipu" -> {
                ProviderConfig.Builder zhipu = ProviderConfig.builder("zhipu",
                                hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_ZHIPU_BASE_URL)
                        .apiKey(apiKey)
                        .openAiCompat(OpenAiCompat.zhipu());
                if (!hasBaseUrl) {
                    zhipu.endpointPath("/chat/completions");
                }
                yield Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                        applyProviderTimeouts(zhipu, p).build());
            }
            case "mistral" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyProviderTimeouts(ProviderConfig.builder("mistral",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_MISTRAL_BASE_URL)
                            .apiKey(apiKey).openAiCompat(OpenAiCompat.mistral()), p).build());
            case "openrouter" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyProviderTimeouts(ProviderConfig.builder("openrouter",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OPENROUTER_BASE_URL).apiKey(apiKey), p).build());
            case "ollama" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyProviderTimeouts(ProviderConfig.builder("ollama",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OLLAMA_BASE_URL).apiKey("ollama"), p).build());
            case "litellm" -> {
                if (!hasBaseUrl) {
                    throw new IllegalStateException(
                            "openhusky.provider.base-url is required when openhusky.provider.type=litellm");
                }
                yield Providers.forConfig(ModelSpec.Protocol.LITELLM_PROXY,
                        applyProviderTimeouts(ProviderConfig.builder("litellm", trimmedBaseUrl).apiKey(apiKey), p).build());
            }
            default -> throw new IllegalArgumentException("Unsupported openhusky.provider.type: " + p.getType());
        };
    }

    private static ProviderConfig.Builder applyProviderTimeouts(
            ProviderConfig.Builder builder,
            OpenHuskyProperties.Provider p
    ) {
        if (p.getConnectTimeout() != null) {
            builder.connectTimeout(p.getConnectTimeout());
        }
        if (p.getReadTimeout() != null) {
            builder.readTimeout(p.getReadTimeout());
        }
        if (p.getStreamIdleTimeout() != null) {
            builder.streamIdleTimeout(p.getStreamIdleTimeout());
        }
        if (p.getStreamTotalTimeout() != null) {
            builder.streamTotalTimeout(p.getStreamTotalTimeout());
        }
        return builder;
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
            ModelSpec resolved = catalogSpec.withId(trimmedId);
            if (cwOverride == null && motOverride == null) {
                return resolved;
            }
            return new ModelSpec(
                    resolved.id(),
                    resolved.provider(),
                    resolved.protocol(),
                    cwOverride != null ? cwOverride : resolved.contextWindow(),
                    motOverride != null ? motOverride : resolved.maxOutputTokens(),
                    resolved.capabilities(),
                    resolved.pricing()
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
            ObjectProvider<WakeupRunOptionsResolver> wakeupRunOptionsResolverProvider,
            ObjectProvider<ScheduleDispatcher> scheduleDispatcherProvider,
            ObjectProvider<BackgroundSubagentManager> backgroundSubagentManagerProvider,
            ObjectProvider<StepInterceptor> stepInterceptors,
            ObjectProvider<ToolInterceptor> toolInterceptors,
            ObjectProvider<InputGuardrail> inputGuardrails,
            ObjectProvider<OutputStreamGuardrail> outputStreamGuardrails,
            ObjectProvider<QuotaPolicy> quotaPolicyProvider,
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
        wakeupRunOptionsResolverProvider.ifAvailable(builder::wakeupRunOptionsResolver);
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
        inputGuardrails.orderedStream().forEach(builder::inputGuardrail);
        outputStreamGuardrails.orderedStream().forEach(builder::outputStreamGuardrail);
        quotaPolicyProvider.ifUnique(builder::quotaPolicy);

        OpenHuskyProperties.Wakeup wakeup = properties.getWakeup();
        if (wakeup.isEnabled()) {
            if (wakeup.isRegisterScheduleTools()) {
                builder.tools(ScheduleToolkit.tools(scheduleDispatcherProvider::getObject));
            }
            if (wakeup.isRegisterSubagentControlTools()) {
                builder.tools(SubagentControlToolkit.tools(backgroundSubagentManagerProvider::getObject));
            }
        }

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

    @Bean
    @ConditionalOnProperty(prefix = "openhusky.wakeup", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(BackgroundTaskStore.class)
    public BackgroundTaskStore openHuskyBackgroundTaskStore() {
        return new InMemoryBackgroundTaskStore();
    }

    @Bean
    @ConditionalOnProperty(prefix = "openhusky.wakeup", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(ScheduleStore.class)
    public ScheduleStore openHuskyScheduleStore() {
        return new InMemoryScheduleStore();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "openhusky.wakeup", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(BackgroundSubagentManager.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public BackgroundSubagentManager openHuskyBackgroundSubagentManager(
            AgentRuntime agentRuntime,
            BackgroundTaskStore backgroundTaskStore,
            ObjectProvider<ScheduleStore> scheduleStoreProvider,
            OpenHuskyProperties properties
    ) {
        OpenHuskyProperties.Wakeup w = properties.getWakeup();
        BackgroundSubagentManager.Builder builder = BackgroundSubagentManager.builder(agentRuntime)
                .taskStore(backgroundTaskStore)
                .maxConcurrentPerSession(w.getMaxConcurrentSubagentsPerSession())
                .maxChildrenPerSession(w.getMaxSubagentsPerSession())
                .globalMaxConcurrent(w.getGlobalMaxConcurrentSubagents())
                .allowCompletionWakeups(w.isAllowCompletionWakeups());
        if (w.getSubagentTimeout() != null) {
            builder.childTimeout(w.getSubagentTimeout());
        }
        if (w.getSubagentCollectWindow() != null) {
            builder.collectWindow(w.getSubagentCollectWindow());
        }
        scheduleStoreProvider.ifUnique(builder::scheduleStore);
        return builder.build();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "openhusky.wakeup", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(ScheduleDispatcher.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public ScheduleDispatcher openHuskyScheduleDispatcher(
            AgentRuntime agentRuntime,
            ScheduleStore scheduleStore,
            ObjectProvider<BackgroundTaskStore> backgroundTaskStoreProvider,
            OpenHuskyProperties properties
    ) {
        OpenHuskyProperties.Wakeup w = properties.getWakeup();
        ScheduleDispatcher.Builder builder = ScheduleDispatcher.builder(agentRuntime)
                .scheduleStore(scheduleStore)
                .quotas(new ScheduleQuotas(w.getMaxActivePerSession(), w.getMaxActivePerTenant()))
                .defaultMaxFires(w.getDefaultMaxFires())
                .defaultJitterMaxMs(w.getDefaultJitterMaxMs())
                .maxFailures(w.getMaxFailures())
                .maxAutonomousWakeupsWithoutHumanInput(w.getMaxAutonomousWakeupsWithoutHumanInput());
        if (w.getSchedulePollInterval() != null) {
            builder.pollInterval(w.getSchedulePollInterval());
        }
        if (w.getScheduleClaimLease() != null) {
            builder.claimLease(w.getScheduleClaimLease());
        }
        if (w.getMinInterval() != null) {
            builder.minInterval(w.getMinInterval());
        }
        if (w.getDefaultTtl() != null) {
            builder.defaultTtl(w.getDefaultTtl());
        }
        backgroundTaskStoreProvider.ifUnique(builder::backgroundTaskStore);
        return builder.build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "openhusky.wakeup", name = "enabled", havingValue = "true")
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public SmartLifecycle openHuskyWakeupLifecycle(
            ObjectProvider<ScheduleDispatcher> scheduleDispatcherProvider,
            ObjectProvider<BackgroundSubagentManager> backgroundSubagentManagerProvider
    ) {
        return new OpenHuskyWakeupLifecycle(
                scheduleDispatcherProvider.getIfUnique(),
                backgroundSubagentManagerProvider.getIfUnique()
        );
    }

    @Bean
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    @ConditionalOnBean(ScheduleStore.class)
    @ConditionalOnMissingBean(ScheduleDispatcher.class)
    public DisposableBean openHuskyScheduleConditionCancelHook(
            AgentRuntime agentRuntime,
            ObjectProvider<ScheduleStore> scheduleStoreProvider
    ) {
        ScheduleStore scheduleStore = scheduleStoreProvider.getIfUnique();
        if (scheduleStore == null) {
            return () -> {};
        }
        AutoCloseable subscription = ScheduleDispatcher.registerConditionCancelHook(
                agentRuntime, scheduleStore, Clock.systemUTC());
        return subscription::close;
    }

    static final class OpenHuskyWakeupLifecycle implements SmartLifecycle {

        static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 50;

        private final ScheduleDispatcher scheduleDispatcher;
        private final BackgroundSubagentManager backgroundSubagentManager;
        private final AtomicBoolean running = new AtomicBoolean(false);

        OpenHuskyWakeupLifecycle(
                ScheduleDispatcher scheduleDispatcher,
                BackgroundSubagentManager backgroundSubagentManager
        ) {
            this.scheduleDispatcher = scheduleDispatcher;
            this.backgroundSubagentManager = backgroundSubagentManager;
        }

        @Override
        public void start() {
            if (running.compareAndSet(false, true) && scheduleDispatcher != null) {
                scheduleDispatcher.start();
            }
        }

        @Override
        public void stop() {
            if (running.compareAndSet(true, false)) {
                if (scheduleDispatcher != null) {
                    scheduleDispatcher.close();
                }
                if (backgroundSubagentManager != null) {
                    backgroundSubagentManager.close();
                }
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
            return PHASE;
        }
    }

    static final class OpenHuskyRuntimeGracefulShutdownLifecycle implements SmartLifecycle {

        static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 100;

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
            return PHASE;
        }
    }
}
