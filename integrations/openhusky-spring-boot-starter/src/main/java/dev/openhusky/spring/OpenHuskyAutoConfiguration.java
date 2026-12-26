package dev.openhusky.spring;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.artifact.LocalFileArtifactStore;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.knowledge.KnowledgeToolkit;
import dev.openhusky.core.memory.AsyncMemoryIngestionListener;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryExtractor;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.memory.MemoryStore;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ModelBindingResolver;
import dev.openhusky.core.runtime.RunOptionsResolver;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.runtime.WakeupRunOptionsResolver;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.ScheduleToolkit;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskStore;
import dev.openhusky.core.subagent.InMemoryBackgroundTaskStore;
import dev.openhusky.core.subagent.SubagentControlToolkit;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionStore;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Core Spring Boot auto-configuration exposing OpenHusky's native {@link LlmProvider},
 * {@link LlmClient}, {@link ModelSpec}, {@link SessionStore}, {@link PermissionPolicy},
 * and {@link AgentRuntime} beans.
 */
@AutoConfiguration
@ConditionalOnClass(AgentRuntime.class)
@ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
@Import(OpenHuskyInfrastructureConfiguration.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyAutoConfiguration {

    private static final int DEFAULT_CUSTOM_CONTEXT_WINDOW = 128_000;
    private static final int DEFAULT_CUSTOM_MAX_OUTPUT_TOKENS = 8_192;
    private static final String AGUI_BROKER_CLASS = "dev.openhusky.agui.AgUiApprovalBroker";
    private static final String MCP_TOOLKIT_CLASS = "dev.openhusky.mcp.McpToolkit";

    @Bean
    @ConditionalOnMissingBean(LlmProvider.class)
    @ConditionalOnProperty(prefix = "openhusky.provider", name = "type")
    @Conditional(LegacySingleModelCondition.class)
    public LlmProvider openHuskyLlmProvider(
            OpenHuskyProperties properties,
            ApplicationContext applicationContext
    ) {
        return OpenHuskyProviderFactory.create("openhusky.provider", properties.getProvider(), applicationContext);
    }

    @Bean
    @ConditionalOnMissingBean(LlmClient.class)
    @ConditionalOnSingleCandidate(LlmProvider.class)
    @Conditional(LegacySingleModelCondition.class)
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
    @Conditional(LegacySingleModelCondition.class)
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
    @ConditionalOnMissingBean(OpenHuskyModelRegistry.class)
    @Conditional(MultiModelCondition.class)
    public OpenHuskyModelRegistry openHuskyMultiModelRegistry(
            OpenHuskyProperties properties,
            ObjectProvider<LlmInterceptor> interceptors,
            ApplicationContext applicationContext
    ) {
        return OpenHuskyModelRegistry.fromProperties(
                properties, interceptors.orderedStream().toList(), applicationContext);
    }

    @Bean
    @ConditionalOnMissingBean(OpenHuskyModelRegistry.class)
    @Conditional(LegacySingleModelCondition.class)
    public OpenHuskyModelRegistry openHuskySingleModelRegistry(
            ObjectProvider<LlmClient> clientProvider,
            ObjectProvider<ModelSpec> modelSpecProvider,
            ObjectProvider<LlmProvider> llmProviderProvider,
            ObjectProvider<LlmInterceptor> interceptors,
            OpenHuskyProperties properties
    ) {
        LlmClient client = clientProvider.getIfUnique();
        ModelSpec spec = modelSpecProvider.getIfUnique();
        if (client == null || spec == null) {
            return OpenHuskyModelRegistry.fromProperties(
                    properties, interceptors.orderedStream().toList(), null);
        }
        LlmProvider prov = llmProviderProvider.getIfUnique();
        String providerId = prov != null && prov.id() != null && !prov.id().isBlank()
                ? prov.id()
                : spec.provider();
        LlmProvider effectiveProv = prov != null ? prov : (req, sig, onEvent) -> client.stream(req, sig, onEvent);
        return OpenHuskyModelRegistry.singleModel(
                "default",
                providerId,
                spec,
                effectiveProv,
                client,
                properties.getRuntime().getReasoningEffort(),
                interceptors.orderedStream().toList()
        );
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(LlmClient.class)
    @Conditional(HasDefaultInMultiModelCondition.class)
    public LlmClient openHuskyPrimaryLlmClient(OpenHuskyModelRegistry registry) {
        return registry.defaultModel().client();
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(ModelSpec.class)
    @Conditional(HasDefaultInMultiModelCondition.class)
    public ModelSpec openHuskyPrimaryModelSpec(OpenHuskyModelRegistry registry) {
        return registry.defaultModel().modelSpec();
    }

    @Bean
    @ConditionalOnMissingBean(ModelBindingResolver.class)
    public ModelBindingResolver openHuskyModelBindingResolver(OpenHuskyModelRegistry registry) {
        return registry.asModelBindingResolver();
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
            case JDBC -> throw new IllegalStateException(
                    "openhusky.session.store=jdbc requires dev.openhusky:openhusky-session-jdbc and a DataSource bean");
        };
    }

    @Bean
    @ConditionalOnMissingBean(ArtifactStore.class)
    @Conditional(ArtifactStoreEnabledCondition.class)
    public ArtifactStore openHuskyArtifactStore(OpenHuskyProperties properties) {
        OpenHuskyProperties.Artifact artifact = properties.getArtifact();
        return switch (artifact.getStore()) {
            case MEMORY -> InMemoryArtifactStore.builder()
                    .maxObjectBytes(artifact.getMaxObjectBytes())
                    .maxTotalBytes(artifact.getMaxTotalBytes())
                    .maxEntries(artifact.getMaxEntries())
                    .build();
            case LOCAL -> {
                String dir = artifact.getLocalDir();
                if (dir == null || dir.isBlank()) {
                    throw new IllegalStateException(
                            "openhusky.artifact.local-dir must be configured when openhusky.artifact.store=local");
                }
                yield LocalFileArtifactStore.builder(Path.of(dir.trim()))
                        .maxObjectBytes(artifact.getMaxObjectBytes())
                        .build();
            }
            case JDBC -> throw new IllegalStateException(
                    "openhusky.artifact.store=jdbc requires dev.openhusky:openhusky-cluster-jdbc and a DataSource bean");
            case NONE -> throw new IllegalStateException("Unexpected Artifact.Store.NONE");
        };
    }

    @Bean
    @ConditionalOnMissingBean(MemoryStore.class)
    @Conditional(MemoryStoreEnabledCondition.class)
    public MemoryStore openHuskyMemoryStore(OpenHuskyProperties properties) {
        OpenHuskyProperties.Memory memory = properties.getMemory();
        return switch (memory.getStore()) {
            case MEMORY -> InMemoryMemoryStore.builder()
                    .maxEntries(memory.getMaxEntries())
                    .build();
            case JDBC -> throw new IllegalStateException(
                    "openhusky.memory.store=jdbc requires dev.openhusky:openhusky-cluster-jdbc and a DataSource bean");
            case NONE -> throw new IllegalStateException("Unexpected Memory.Store.NONE");
        };
    }

    @Bean
    @ConditionalOnBean({MemoryStore.class, MemoryExtractor.class})
    public MemoryIngestionListenerRegistry openHuskyMemoryIngestionListenerRegistry() {
        return new MemoryIngestionListenerRegistry();
    }

    @Bean
    @ConditionalOnMissingBean(PermissionPolicy.class)
    public PermissionPolicy openHuskyPermissionPolicy(OpenHuskyProperties properties) {
        return buildPermissionPolicy(properties.getPermissions());
    }

    private static PermissionPolicy buildPermissionPolicy(OpenHuskyProperties.Permissions perms) {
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
    @Conditional(SingleAgentCondition.class)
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
            ObjectProvider<RunOptionsResolver> runOptionsResolverProvider,
            ObjectProvider<WakeupRunOptionsResolver> wakeupRunOptionsResolverProvider,
            ObjectProvider<TurnStore> turnStoreProvider,
            ObjectProvider<ToolExecutionJournal> toolExecutionJournalProvider,
            ObjectProvider<ApprovalStore> approvalStoreProvider,
            ObjectProvider<ScheduleDispatcher> scheduleDispatcherProvider,
            ObjectProvider<BackgroundSubagentManager> backgroundSubagentManagerProvider,
            ObjectProvider<StepInterceptor> stepInterceptors,
            ObjectProvider<ToolInterceptor> toolInterceptors,
            ObjectProvider<InputGuardrail> inputGuardrails,
            ObjectProvider<OutputStreamGuardrail> outputStreamGuardrails,
            ObjectProvider<QuotaPolicy> quotaPolicyProvider,
            ObjectProvider<AgentTool> agentTools,
            ObjectProvider<ToolProvider> toolProviders,
            ObjectProvider<ArtifactStore> artifactStoreProvider,
            ObjectProvider<MemoryStore> memoryStoreProvider,
            ObjectProvider<MemoryExtractor> memoryExtractorProvider,
            ObjectProvider<MemoryIngestionListenerRegistry> memoryIngestionRegistryProvider,
            ObjectProvider<KnowledgeRetriever> knowledgeRetrieverProvider,
            ObjectProvider<SystemPromptDecorator> systemPromptDecorators,
            ObjectProvider<AgentRuntimeCustomizer> customizers,
            ObjectProvider<NamedAgentRuntimeCustomizer> namedCustomizers,
            ApplicationContext applicationContext
    ) {
        return buildAgentRuntime(
                "default",
                null,
                true,
                properties,
                llmClient,
                modelSpec,
                properties.getRuntime().getReasoningEffort(),
                sessionStore,
                permissionPolicy,
                contextStrategyProvider,
                approvalHandlerProvider,
                leaseManagerProvider,
                controlPlaneProvider,
                modelBindingResolverProvider,
                runOptionsResolverProvider,
                wakeupRunOptionsResolverProvider,
                turnStoreProvider,
                toolExecutionJournalProvider,
                approvalStoreProvider,
                scheduleDispatcherProvider,
                backgroundSubagentManagerProvider,
                stepInterceptors,
                toolInterceptors,
                inputGuardrails,
                outputStreamGuardrails,
                quotaPolicyProvider,
                agentTools,
                toolProviders,
                artifactStoreProvider,
                memoryStoreProvider,
                memoryExtractorProvider,
                memoryIngestionRegistryProvider,
                knowledgeRetrieverProvider,
                systemPromptDecorators,
                customizers,
                namedCustomizers,
                applicationContext
        );
    }

    @Bean
    @ConditionalOnMissingBean(OpenHuskyAgentRegistry.class)
    @Conditional(SingleAgentCondition.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public OpenHuskyAgentRegistry openHuskySingleAgentRegistry(AgentRuntime agentRuntime) {
        return OpenHuskyAgentRegistry.single("default", agentRuntime);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(OpenHuskyAgentRegistry.class)
    @Conditional(MultiAgentCondition.class)
    public OpenHuskyAgentRegistry openHuskyMultiAgentRegistry(
            OpenHuskyProperties properties,
            OpenHuskyModelRegistry modelRegistry,
            SessionStore sessionStore,
            PermissionPolicy defaultPermissionPolicy,
            ObjectProvider<ContextStrategy> contextStrategyProvider,
            ObjectProvider<ApprovalDecision.Handler> approvalHandlerProvider,
            ObjectProvider<SessionLeaseManager> leaseManagerProvider,
            ObjectProvider<RunControlPlane> controlPlaneProvider,
            ObjectProvider<ModelBindingResolver> modelBindingResolverProvider,
            ObjectProvider<RunOptionsResolver> runOptionsResolverProvider,
            ObjectProvider<WakeupRunOptionsResolver> wakeupRunOptionsResolverProvider,
            ObjectProvider<TurnStore> turnStoreProvider,
            ObjectProvider<ToolExecutionJournal> toolExecutionJournalProvider,
            ObjectProvider<ApprovalStore> approvalStoreProvider,
            ObjectProvider<ScheduleDispatcher> scheduleDispatcherProvider,
            ObjectProvider<BackgroundSubagentManager> backgroundSubagentManagerProvider,
            ObjectProvider<StepInterceptor> stepInterceptors,
            ObjectProvider<ToolInterceptor> toolInterceptors,
            ObjectProvider<InputGuardrail> inputGuardrails,
            ObjectProvider<OutputStreamGuardrail> outputStreamGuardrails,
            ObjectProvider<QuotaPolicy> quotaPolicyProvider,
            ObjectProvider<AgentTool> agentTools,
            ObjectProvider<ToolProvider> toolProviders,
            ObjectProvider<ArtifactStore> artifactStoreProvider,
            ObjectProvider<MemoryStore> memoryStoreProvider,
            ObjectProvider<MemoryExtractor> memoryExtractorProvider,
            ObjectProvider<MemoryIngestionListenerRegistry> memoryIngestionRegistryProvider,
            ObjectProvider<KnowledgeRetriever> knowledgeRetrieverProvider,
            ObjectProvider<SystemPromptDecorator> systemPromptDecorators,
            ObjectProvider<AgentRuntimeCustomizer> customizers,
            ObjectProvider<NamedAgentRuntimeCustomizer> namedCustomizers,
            ApplicationContext applicationContext
    ) {
        for (String name : properties.getAgents().keySet()) {
            OpenHuskyAgentRegistry.validateAgentName(name);
        }
        String defaultAgentName = OpenHuskyAgentRegistry.resolveDefaultAgentName(properties);

        Map<String, AgentRuntime> runtimes = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, OpenHuskyProperties.AgentProperties> entry : properties.getAgents().entrySet()) {
                String agentName = entry.getKey();
                OpenHuskyProperties.AgentProperties agentProps = entry.getValue() != null
                        ? entry.getValue()
                        : new OpenHuskyProperties.AgentProperties();
                OpenHuskyModelRegistry.RegisteredModel resolvedModel = (agentProps.getModel() != null && !agentProps.getModel().isBlank())
                        ? modelRegistry.require(agentProps.getModel().trim())
                        : modelRegistry.defaultModel();
                ReasoningEffort effectiveEffort = agentProps.getReasoningEffort() != null
                        ? agentProps.getReasoningEffort()
                        : resolvedModel.defaultReasoningEffort();
                PermissionPolicy agentPolicy = agentProps.getPermissions() != null
                        ? buildPermissionPolicy(agentProps.getPermissions())
                        : defaultPermissionPolicy;
                boolean isDefaultAgent = agentName.equals(defaultAgentName);

                AgentRuntime runtime = buildAgentRuntime(
                        agentName,
                        agentProps,
                        isDefaultAgent,
                        properties,
                        resolvedModel.client(),
                        resolvedModel.modelSpec(),
                        effectiveEffort,
                        sessionStore,
                        agentPolicy,
                        contextStrategyProvider,
                        approvalHandlerProvider,
                        leaseManagerProvider,
                        controlPlaneProvider,
                        modelBindingResolverProvider,
                        runOptionsResolverProvider,
                        wakeupRunOptionsResolverProvider,
                        turnStoreProvider,
                        toolExecutionJournalProvider,
                        approvalStoreProvider,
                        scheduleDispatcherProvider,
                        backgroundSubagentManagerProvider,
                        stepInterceptors,
                        toolInterceptors,
                        inputGuardrails,
                        outputStreamGuardrails,
                        quotaPolicyProvider,
                        agentTools,
                        toolProviders,
                        artifactStoreProvider,
                        memoryStoreProvider,
                        memoryExtractorProvider,
                        memoryIngestionRegistryProvider,
                        knowledgeRetrieverProvider,
                        systemPromptDecorators,
                        customizers,
                        namedCustomizers,
                        applicationContext
                );
                runtimes.put(agentName, runtime);
            }
            return new OpenHuskyAgentRegistry(runtimes, defaultAgentName, true, true);
        } catch (RuntimeException ex) {
            for (AgentRuntime created : runtimes.values()) {
                try {
                    created.close();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup on partial multi-agent startup failure
                }
            }
            throw ex;
        }
    }

    @Bean(destroyMethod = "")
    @Primary
    @ConditionalOnMissingBean(AgentRuntime.class)
    @Conditional(HasDefaultAgentCondition.class)
    public AgentRuntime openHuskyPrimaryAgentRuntime(OpenHuskyAgentRegistry agentRegistry) {
        return agentRegistry.defaultAgent().orElseThrow();
    }

    private static AgentRuntime buildAgentRuntime(
            String agentName,
            OpenHuskyProperties.AgentProperties agentProps,
            boolean includeWakeupTools,
            OpenHuskyProperties properties,
            LlmClient llmClient,
            ModelSpec modelSpec,
            ReasoningEffort reasoningEffort,
            SessionStore sessionStore,
            PermissionPolicy permissionPolicy,
            ObjectProvider<ContextStrategy> contextStrategyProvider,
            ObjectProvider<ApprovalDecision.Handler> approvalHandlerProvider,
            ObjectProvider<SessionLeaseManager> leaseManagerProvider,
            ObjectProvider<RunControlPlane> controlPlaneProvider,
            ObjectProvider<ModelBindingResolver> modelBindingResolverProvider,
            ObjectProvider<RunOptionsResolver> runOptionsResolverProvider,
            ObjectProvider<WakeupRunOptionsResolver> wakeupRunOptionsResolverProvider,
            ObjectProvider<TurnStore> turnStoreProvider,
            ObjectProvider<ToolExecutionJournal> toolExecutionJournalProvider,
            ObjectProvider<ApprovalStore> approvalStoreProvider,
            ObjectProvider<ScheduleDispatcher> scheduleDispatcherProvider,
            ObjectProvider<BackgroundSubagentManager> backgroundSubagentManagerProvider,
            ObjectProvider<StepInterceptor> stepInterceptors,
            ObjectProvider<ToolInterceptor> toolInterceptors,
            ObjectProvider<InputGuardrail> inputGuardrails,
            ObjectProvider<OutputStreamGuardrail> outputStreamGuardrails,
            ObjectProvider<QuotaPolicy> quotaPolicyProvider,
            ObjectProvider<AgentTool> agentTools,
            ObjectProvider<ToolProvider> toolProviders,
            ObjectProvider<ArtifactStore> artifactStoreProvider,
            ObjectProvider<MemoryStore> memoryStoreProvider,
            ObjectProvider<MemoryExtractor> memoryExtractorProvider,
            ObjectProvider<MemoryIngestionListenerRegistry> memoryIngestionRegistryProvider,
            ObjectProvider<KnowledgeRetriever> knowledgeRetrieverProvider,
            ObjectProvider<SystemPromptDecorator> systemPromptDecorators,
            ObjectProvider<AgentRuntimeCustomizer> customizers,
            ObjectProvider<NamedAgentRuntimeCustomizer> namedCustomizers,
            ApplicationContext applicationContext
    ) {
        OpenHuskyProperties.Runtime rt = properties.getRuntime();
        OpenHuskyProperties.Cluster cluster = properties.getCluster();
        OpenHuskyProperties.Artifact artifactProps = properties.getArtifact();
        OpenHuskyProperties.Memory memoryProps = properties.getMemory();
        OpenHuskyProperties.Knowledge knowledgeProps = properties.getKnowledge();

        String systemPrompt = (agentProps != null && agentProps.getSystemPrompt() != null)
                ? agentProps.getSystemPrompt()
                : (rt.getSystemPrompt() != null ? rt.getSystemPrompt() : "");
        Double temperature = (agentProps != null && agentProps.getTemperature() != null)
                ? agentProps.getTemperature()
                : rt.getTemperature();
        Integer maxOutputTokens = (agentProps != null && agentProps.getMaxOutputTokens() != null)
                ? agentProps.getMaxOutputTokens()
                : rt.getMaxOutputTokens();
        int maxStepsPerTurn = (agentProps != null && agentProps.getMaxStepsPerTurn() != null)
                ? agentProps.getMaxStepsPerTurn()
                : rt.getMaxStepsPerTurn();
        CacheRetention cacheRetention = (agentProps != null && agentProps.getCacheRetention() != null)
                ? agentProps.getCacheRetention()
                : rt.getCacheRetention();
        String cacheKey = (agentProps != null && agentProps.getCacheKey() != null)
                ? agentProps.getCacheKey()
                : rt.getCacheKey();
        Duration toolTimeout = (agentProps != null && agentProps.getToolTimeout() != null)
                ? agentProps.getToolTimeout()
                : rt.getToolTimeout();
        Duration approvalTimeout = (agentProps != null && agentProps.getApprovalTimeout() != null)
                ? agentProps.getApprovalTimeout()
                : rt.getApprovalTimeout();
        int maxTotalTokensPerRun = (agentProps != null && agentProps.getMaxTotalTokensPerRun() != null)
                ? agentProps.getMaxTotalTokensPerRun()
                : rt.getMaxTotalTokensPerRun();
        Duration maxRunDuration = (agentProps != null && agentProps.getMaxRunDuration() != null)
                ? agentProps.getMaxRunDuration()
                : rt.getMaxRunDuration();
        SessionAccessPolicy sessionAccessPolicy = (agentProps != null && agentProps.getSessionAccessPolicy() != null)
                ? agentProps.getSessionAccessPolicy()
                : rt.getSessionAccessPolicy();
        boolean eagerToolExecution = (agentProps != null && agentProps.getEagerToolExecution() != null)
                ? agentProps.getEagerToolExecution()
                : rt.isEagerToolExecution();
        boolean bufferOutput = (agentProps != null && agentProps.getBufferOutputUntilParallelGuardrailsPass() != null)
                ? agentProps.getBufferOutputUntilParallelGuardrailsPass()
                : rt.isBufferOutputUntilParallelGuardrailsPass();
        boolean doomLoopGuardEnabled = (agentProps != null && agentProps.getDoomLoopGuardEnabled() != null)
                ? agentProps.getDoomLoopGuardEnabled()
                : rt.isDoomLoopGuardEnabled();
        int outputOffloadMaxBytes = (agentProps != null && agentProps.getOutputOffloadMaxBytes() != null)
                ? agentProps.getOutputOffloadMaxBytes()
                : rt.getOutputOffloadMaxBytes();

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .agentId(agentName)
                .llmClient(llmClient)
                .model(modelSpec)
                .sessionStore(sessionStore)
                .permissionPolicy(permissionPolicy)
                .systemPrompt(systemPrompt)
                .maxStepsPerTurn(maxStepsPerTurn)
                .reasoningEffort(reasoningEffort != null ? reasoningEffort : ReasoningEffort.NONE)
                .cacheRetention(cacheRetention)
                .maxTotalTokensPerRun(maxTotalTokensPerRun)
                .sessionAccessPolicy(sessionAccessPolicy)
                .eagerToolExecution(eagerToolExecution)
                .bufferOutputUntilParallelGuardrailsPass(bufferOutput);

        List<SystemPromptDecorator> decorators = systemPromptDecorators.orderedStream().toList();
        if (!decorators.isEmpty()) {
            Function<AgentRuntime.SessionContext, String> supplier = null;
            for (SystemPromptDecorator decorator : decorators) {
                if (supplier == null) {
                    supplier = decorator.decorate(agentName, systemPrompt);
                } else {
                    supplier = decorator.compose(agentName, supplier);
                }
            }
            if (supplier != null) {
                builder.systemPromptSupplier(supplier);
            }
        }

        if (temperature != null) {
            builder.temperature(temperature);
        }
        if (maxOutputTokens != null) {
            builder.maxOutputTokens(maxOutputTokens);
        }
        if (cacheKey != null && !cacheKey.isBlank()) {
            builder.cacheKey(cacheKey);
        }
        if (toolTimeout != null) {
            builder.toolTimeout(toolTimeout);
        }
        if (approvalTimeout != null) {
            builder.approvalTimeout(approvalTimeout);
        }
        if (maxRunDuration != null) {
            builder.maxRunDuration(maxRunDuration);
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
        SessionLeaseManager leaseManager = SpringBeanResolution.resolveOptionalUnique(
                leaseManagerProvider, SessionLeaseManager.class,
                "Mark the intended SessionLeaseManager bean @Primary or remove the duplicate bean.");
        if (leaseManager != null) {
            builder.leaseManager(leaseManager);
        }
        RunControlPlane controlPlane = SpringBeanResolution.resolveOptionalUnique(
                controlPlaneProvider, RunControlPlane.class,
                "Mark the intended RunControlPlane bean @Primary or remove the duplicate bean.");
        if (controlPlane != null) {
            builder.controlPlane(controlPlane);
        }
        ModelBindingResolver modelBindingResolver = SpringBeanResolution.resolveOptionalUnique(
                modelBindingResolverProvider, ModelBindingResolver.class,
                "Mark the intended ModelBindingResolver bean @Primary or remove the duplicate bean.");
        if (modelBindingResolver != null) {
            builder.modelBindingResolver(modelBindingResolver);
        }
        WakeupRunOptionsResolver wakeupRunOptionsResolver = SpringBeanResolution.resolveOptionalUnique(
                wakeupRunOptionsResolverProvider, WakeupRunOptionsResolver.class,
                "Mark the intended WakeupRunOptionsResolver bean @Primary or remove the duplicate bean.");
        if (wakeupRunOptionsResolver != null) {
            builder.wakeupRunOptionsResolver(wakeupRunOptionsResolver);
        }
        RunOptionsResolver runOptionsResolver = SpringBeanResolution.resolveOptionalUnique(
                runOptionsResolverProvider, RunOptionsResolver.class,
                "Mark the intended RunOptionsResolver bean @Primary or remove the duplicate bean.");
        if (runOptionsResolver != null) {
            builder.runOptionsResolver(runOptionsResolver);
        }
        TurnStore turnStore = SpringBeanResolution.resolveOptionalUnique(
                turnStoreProvider, TurnStore.class,
                "Mark the intended TurnStore bean @Primary or remove the duplicate bean.");
        if (turnStore != null) {
            builder.turnStore(turnStore);
        }
        ToolExecutionJournal toolExecutionJournal = SpringBeanResolution.resolveOptionalUnique(
                toolExecutionJournalProvider, ToolExecutionJournal.class,
                "Mark the intended ToolExecutionJournal bean @Primary or remove the duplicate bean.");
        if (toolExecutionJournal != null) {
            builder.toolExecutionJournal(toolExecutionJournal);
        }
        ApprovalStore approvalStore = SpringBeanResolution.resolveOptionalUnique(
                approvalStoreProvider, ApprovalStore.class,
                "Mark the intended ApprovalStore bean @Primary or remove the duplicate bean.");
        if (approvalStore != null) {
            builder.approvalStore(approvalStore);
        }
        ContextStrategy contextStrategy = SpringBeanResolution.resolveOptionalUnique(
                contextStrategyProvider, ContextStrategy.class,
                "Mark the intended ContextStrategy bean @Primary or remove the duplicate bean.");
        if (contextStrategy != null) {
            builder.contextStrategy(contextStrategy);
        }

        ApprovalDecision.Handler effectiveApprovalHandler = approvalHandlerProvider.orderedStream()
                .filter(handler -> !AGUI_BROKER_CLASS.equals(handler.getClass().getName()))
                .findFirst()
                .or(() -> approvalHandlerProvider.orderedStream().findFirst())
                .orElse(null);
        if (effectiveApprovalHandler != null) {
            builder.approvalHandler(effectiveApprovalHandler);
        }

        if (doomLoopGuardEnabled) {
            builder.stepInterceptor(DoomLoopGuardInterceptor.defaults());
        }
        int effectiveOffloadChars = (agentProps != null && agentProps.getOutputOffloadMaxBytes() != null)
                ? agentProps.getOutputOffloadMaxBytes()
                : (artifactProps.getMaxInlineChars() != null
                        ? artifactProps.getMaxInlineChars()
                        : outputOffloadMaxBytes);
        ArtifactStore artifactStore = SpringBeanResolution.resolveOptionalUnique(
                artifactStoreProvider, ArtifactStore.class,
                "Mark the intended ArtifactStore bean @Primary or remove the duplicate bean.");
        if (effectiveOffloadChars > 0) {
            if (artifactStore != null) {
                builder.toolInterceptor(OutputOffloadToolInterceptor.builder()
                        .artifactStore(artifactStore)
                        .maxInlineChars(effectiveOffloadChars)
                        .artifactTtl(artifactProps.getTtl())
                        .build());
            } else {
                builder.toolInterceptor(OutputOffloadToolInterceptor.inMemory(effectiveOffloadChars));
            }
        }

        stepInterceptors.orderedStream().forEach(builder::stepInterceptor);
        toolInterceptors.orderedStream().forEach(builder::toolInterceptor);
        inputGuardrails.orderedStream().forEach(builder::inputGuardrail);
        outputStreamGuardrails.orderedStream().forEach(builder::outputStreamGuardrail);
        QuotaPolicy quotaPolicy = SpringBeanResolution.resolveOptionalUnique(
                quotaPolicyProvider, QuotaPolicy.class,
                "Mark the intended QuotaPolicy bean @Primary or combine them into a single composite QuotaPolicy.");
        if (quotaPolicy != null) {
            builder.quotaPolicy(quotaPolicy);
        }

        if (artifactStore != null && artifactProps.isRegisterToolkit()) {
            builder.tools(ArtifactToolkit.builder(artifactStore)
                    .allowUserScope(artifactProps.isAllowUserScope())
                    .allowTenantScope(artifactProps.isAllowTenantScope())
                    .build()
                    .tools());
        }

        MemoryStore memoryStore = SpringBeanResolution.resolveOptionalUnique(
                memoryStoreProvider, MemoryStore.class,
                "Mark the intended MemoryStore bean @Primary or remove the duplicate bean.");
        String memoryAgentId = memoryProps.isShareAcrossAgents()
                ? MemoryScope.DEFAULT_AGENT_ID
                : agentName;
        if (memoryStore != null && memoryProps.isRegisterToolkit()) {
            MemoryToolkit.Builder memBuilder = MemoryToolkit.builder(memoryStore)
                    .agentId(memoryAgentId)
                    .namespace(memoryProps.getNamespace())
                    .defaultRecallLimit(memoryProps.getDefaultRecallLimit())
                    .maxContentChars(memoryProps.getMaxContentChars());
            if (memoryProps.getDefaultTtl() != null) {
                memBuilder.defaultTtl(memoryProps.getDefaultTtl());
            }
            builder.tools(memBuilder.build().tools());
        }

        MemoryExtractor memoryExtractor = SpringBeanResolution.resolveOptionalUnique(
                memoryExtractorProvider, MemoryExtractor.class,
                "Mark the intended MemoryExtractor bean @Primary or remove the duplicate bean.");
        if (memoryStore != null && memoryExtractor != null && memoryProps.isAsyncIngestionEnabled()) {
            AsyncMemoryIngestionListener listener = AsyncMemoryIngestionListener
                    .builder(sessionStore, memoryStore, memoryExtractor)
                    .agentId(memoryAgentId)
                    .namespace(memoryProps.getNamespace())
                    .build();
            MemoryIngestionListenerRegistry registry = SpringBeanResolution.resolveOptionalUnique(
                    memoryIngestionRegistryProvider, MemoryIngestionListenerRegistry.class,
                    "Mark the intended MemoryIngestionListenerRegistry bean @Primary or remove the duplicate bean.");
            if (registry != null) {
                registry.register(listener);
            }
            builder.eventListener(listener);
        }

        KnowledgeRetriever knowledgeRetriever = SpringBeanResolution.resolveOptionalUnique(
                knowledgeRetrieverProvider, KnowledgeRetriever.class,
                "Mark the intended KnowledgeRetriever bean @Primary or remove the duplicate bean.");
        if (knowledgeRetriever != null && knowledgeProps.isRegisterToolkit()) {
            KnowledgeToolkit.Builder kbBuilder = KnowledgeToolkit.builder(knowledgeRetriever)
                    .toolName(knowledgeProps.getToolName())
                    .defaultTopK(knowledgeProps.getDefaultTopK())
                    .maxTopK(knowledgeProps.getMaxTopK())
                    .maxSnippetChars(knowledgeProps.getMaxSnippetChars())
                    .maxChunkChars(knowledgeProps.getMaxChunkChars())
                    .allowedFilterKeys(knowledgeProps.getAllowedFilterKeys() == null
                            ? Set.of()
                            : Set.copyOf(knowledgeProps.getAllowedFilterKeys()));
            if (knowledgeProps.getToolDescription() != null && !knowledgeProps.getToolDescription().isBlank()) {
                kbBuilder.description(knowledgeProps.getToolDescription());
            }
            builder.tool(kbBuilder.build());
        }

        OpenHuskyProperties.Wakeup wakeup = properties.getWakeup();
        if (wakeup.isEnabled() && includeWakeupTools) {
            if (wakeup.isRegisterScheduleTools()) {
                builder.tools(ScheduleToolkit.tools(scheduleDispatcherProvider::getObject));
            }
            if (wakeup.isRegisterSubagentControlTools()) {
                builder.tools(SubagentControlToolkit.tools(backgroundSubagentManagerProvider::getObject));
            }
        }

        if (properties.getTools().isAutoScan()) {
            agentTools.orderedStream().forEach(builder::tool);
            toolProviders.orderedStream().forEach(tp -> {
                if (MCP_TOOLKIT_CLASS.equals(tp.getClass().getName())
                        && (!properties.getMcp().isEnabled()
                                || !properties.getMcp().isAutoRegisterTools()
                                || applicationContext.containsBean("openHuskyMcpToolsCustomizer"))) {
                    return;
                }
                builder.toolProvider(tp);
            });
            Collection<Object> annotatedBeans = applicationContext.getBeansWithAnnotation(OpenHuskyTools.class).values();
            if (!annotatedBeans.isEmpty()) {
                List<Object> scopedBeans = new ArrayList<>();
                for (Object bean : annotatedBeans) {
                    if (isToolBeanVisibleToAgent(bean, agentName)) {
                        scopedBeans.add(bean);
                    }
                }
                if (!scopedBeans.isEmpty()) {
                    builder.tools(SpringAnnotatedToolScanner.scan(scopedBeans.toArray()));
                }
            }
        }

        if (properties.getDurable().getInteractions().isEnabled()) {
            builder.interactionConfig(dev.openhusky.core.interaction.InteractionConfig.builder().enabled(true).build());
        }
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        namedCustomizers.orderedStream().forEach(customizer -> customizer.customize(agentName, builder));

        List<String> toolPatterns = agentProps != null ? agentProps.getTools() : List.of();
        if (toolPatterns != null && !toolPatterns.isEmpty()) {
            builder.filterTools(name -> OpenHuskyAgentRegistry.matchesAnyToolPattern(name, toolPatterns));
        }
        return builder.build();
    }

    private static boolean isToolBeanVisibleToAgent(Object bean, String agentName) {
        Class<?> targetClass = AopProxyUtils.ultimateTargetClass(bean);
        OpenHuskyTools ann = AnnotationUtils.findAnnotation(targetClass, OpenHuskyTools.class);
        if (ann == null) {
            ann = AnnotationUtils.findAnnotation(bean.getClass(), OpenHuskyTools.class);
        }
        if (ann == null || ann.agents().length == 0) {
            return true;
        }
        for (String allowed : ann.agents()) {
            if (allowed != null && allowed.trim().equals(agentName)) {
                return true;
            }
        }
        return false;
    }

    @Bean
    @ConditionalOnBean(OpenHuskyAgentRegistry.class)
    public SmartLifecycle openHuskyRuntimeGracefulShutdownLifecycle(
            OpenHuskyAgentRegistry agentRegistry,
            OpenHuskyProperties properties
    ) {
        return new OpenHuskyRuntimeGracefulShutdownLifecycle(
                agentRegistry,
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
            ObjectProvider<DurableTurnRuntime> durableTurnRuntimeProvider,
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
        ScheduleStore scheduleStore = SpringBeanResolution.resolveOptionalUnique(
                scheduleStoreProvider, ScheduleStore.class,
                "Mark the intended ScheduleStore bean @Primary or remove the duplicate bean.");
        if (scheduleStore != null) {
            builder.scheduleStore(scheduleStore);
        }
        DurableTurnRuntime durableTurnRuntime = SpringBeanResolution.resolveOptionalUnique(
                durableTurnRuntimeProvider, DurableTurnRuntime.class,
                "Mark the intended DurableTurnRuntime bean @Primary or remove the duplicate bean.");
        if (durableTurnRuntime != null) {
            builder.durableTurnRuntime(durableTurnRuntime);
        }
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
            ObjectProvider<DurableTurnRuntime> durableTurnRuntimeProvider,
            ObjectProvider<ScheduleWakeupChannel> scheduleWakeupChannelProvider,
            OpenHuskyProperties properties
    ) {
        OpenHuskyProperties.Wakeup w = properties.getWakeup();
        ScheduleDispatcher.Builder builder = ScheduleDispatcher.builder(agentRuntime)
                .scheduleStore(scheduleStore)
                .scheduleNotifyEnabled(w.isScheduleNotifyEnabled())
                .quotas(new ScheduleQuotas(w.getMaxActivePerSession(), w.getMaxActivePerTenant()))
                .defaultMaxFires(w.getDefaultMaxFires())
                .defaultJitterMaxMs(w.getDefaultJitterMaxMs())
                .maxFailures(w.getMaxFailures())
                .maxAutonomousWakeupsWithoutHumanInput(w.getMaxAutonomousWakeupsWithoutHumanInput());
        if (w.getSchedulePollInterval() != null) {
            builder.pollInterval(w.getSchedulePollInterval());
        }
        if (w.getScheduleMaxPollInterval() != null) {
            builder.maxPollInterval(w.getScheduleMaxPollInterval());
        }
        if (w.getScheduleNotifiedMaxPollInterval() != null) {
            builder.notifiedMaxPollInterval(w.getScheduleNotifiedMaxPollInterval());
        }
        if (w.isScheduleNotifyEnabled()) {
            ScheduleWakeupChannel wakeupChannel = SpringBeanResolution.resolveOptionalUnique(
                    scheduleWakeupChannelProvider, ScheduleWakeupChannel.class,
                    "Mark the intended ScheduleWakeupChannel bean @Primary or remove the duplicate bean.");
            if (wakeupChannel != null) {
                builder.scheduleWakeupChannel(wakeupChannel);
            }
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
        BackgroundTaskStore backgroundTaskStore = SpringBeanResolution.resolveOptionalUnique(
                backgroundTaskStoreProvider, BackgroundTaskStore.class,
                "Mark the intended BackgroundTaskStore bean @Primary or remove the duplicate bean.");
        if (backgroundTaskStore != null) {
            builder.backgroundTaskStore(backgroundTaskStore);
        }
        DurableTurnRuntime durableTurnRuntime = SpringBeanResolution.resolveOptionalUnique(
                durableTurnRuntimeProvider, DurableTurnRuntime.class,
                "Mark the intended DurableTurnRuntime bean @Primary or remove the duplicate bean.");
        if (durableTurnRuntime != null) {
            builder.durableTurnRuntime(durableTurnRuntime);
        }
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
                SpringBeanResolution.resolveOptionalUnique(
                        scheduleDispatcherProvider, ScheduleDispatcher.class,
                        "Mark the intended ScheduleDispatcher bean @Primary or remove the duplicate bean."),
                SpringBeanResolution.resolveOptionalUnique(
                        backgroundSubagentManagerProvider, BackgroundSubagentManager.class,
                        "Mark the intended BackgroundSubagentManager bean @Primary or remove the duplicate bean.")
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
        ScheduleStore scheduleStore = SpringBeanResolution.resolveOptionalUnique(
                scheduleStoreProvider, ScheduleStore.class,
                "Mark the intended ScheduleStore bean @Primary or remove the duplicate bean.");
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

        private final OpenHuskyAgentRegistry agentRegistry;
        private final Duration gracefulShutdownTimeout;
        private final AtomicBoolean running = new AtomicBoolean(false);

        OpenHuskyRuntimeGracefulShutdownLifecycle(
                OpenHuskyAgentRegistry agentRegistry,
                Duration gracefulShutdownTimeout
        ) {
            this.agentRegistry = agentRegistry;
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
                agentRegistry.shutdownGracefully(gracefulShutdownTimeout);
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

    static final class SingleAgentCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            return props == null || props.getAgents().isEmpty();
        }
    }

    static final class MultiAgentCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            return props != null && !props.getAgents().isEmpty();
        }
    }

    static final class HasDefaultAgentCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            if (props == null || props.getAgents().isEmpty()) {
                return false;
            }
            return OpenHuskyAgentRegistry.resolveDefaultAgentName(props) != null;
        }
    }

    static final class LegacySingleModelCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            return props == null || props.getModels().isEmpty();
        }
    }

    static final class MultiModelCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            return props != null && !props.getModels().isEmpty();
        }
    }

    static final class HasDefaultInMultiModelCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            if (props == null || props.getModels().isEmpty()) {
                return false;
            }
            return OpenHuskyModelRegistry.resolveDefaultAlias(props) != null;
        }
    }

    static final class MemoryIngestionListenerRegistry implements DisposableBean {
        private final ReentrantLock lock = new ReentrantLock();
        private final List<AsyncMemoryIngestionListener> listeners = new ArrayList<>();

        void register(AsyncMemoryIngestionListener listener) {
            if (listener == null) {
                return;
            }
            lock.lock();
            try {
                listeners.add(listener);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void destroy() {
            List<AsyncMemoryIngestionListener> toClose;
            lock.lock();
            try {
                toClose = List.copyOf(listeners);
                listeners.clear();
            } finally {
                lock.unlock();
            }
            for (AsyncMemoryIngestionListener listener : toClose) {
                try {
                    listener.close();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup during context shutdown
                }
            }
        }
    }

    static final class ArtifactStoreEnabledCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            return props != null && props.getArtifact().getStore() != OpenHuskyProperties.Artifact.Store.NONE;
        }
    }

    static final class MemoryStoreEnabledCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties props = bindProperties(context);
            return props != null && props.getMemory().getStore() != OpenHuskyProperties.Memory.Store.NONE;
        }
    }

    static OpenHuskyProperties bindProperties(ConditionContext context) {
        try {
            return Binder.get(context.getEnvironment())
                    .bind("openhusky", OpenHuskyProperties.class)
                    .orElse(null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
