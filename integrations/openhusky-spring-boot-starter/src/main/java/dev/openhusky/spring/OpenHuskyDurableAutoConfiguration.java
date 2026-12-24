package dev.openhusky.spring;

import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.AdmissionInputSanitizer;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableTurnObserver;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnReconciliationPolicy;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptionsResolver;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import dev.openhusky.otel.OtelDurableTurnObserver;
import dev.openhusky.session.SessionStore;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Opt-in Spring Boot auto-configuration for OpenHusky's Durable Turn Runtime
 * ({@code openhusky.durable.enabled=true}, disabled by default — RFC-028 §7.2).
 *
 * <p>When JDBC cluster mode is active ({@code openhusky.cluster.mode=jdbc}), reuses the
 * JDBC-backed {@link TurnStore}, {@link ToolExecutionJournal}, and {@link ApprovalStore}
 * beans from {@link OpenHuskyClusterAutoConfiguration}; otherwise provides thread-safe
 * in-memory implementations sharing a single {@link SessionLeaseManager}.</p>
 */
@AutoConfiguration(
        after = {
                OpenHuskyClusterAutoConfiguration.class,
                OpenHuskyAutoConfiguration.class,
                OpenHuskyOtelAutoConfiguration.class
        },
        before = {
                OpenHuskyAgUiAutoConfiguration.class,
                OpenHuskyAgUiMvcAutoConfiguration.class
        }
)
@ConditionalOnClass(DurableTurnRuntime.class)
@Conditional(OpenHuskyDurableAutoConfiguration.DurableEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyDurableAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(SessionLeaseManager.class)
    public SessionLeaseManager openHuskyDurableSessionLeaseManager() {
        return new InMemorySessionLeaseManager();
    }

    @Bean
    @ConditionalOnMissingBean(ApprovalStore.class)
    public ApprovalStore openHuskyInMemoryApprovalStore() {
        return new InMemoryApprovalStore();
    }

    @Bean
    @ConditionalOnMissingBean(TurnStore.class)
    public InMemoryTurnStore openHuskyInMemoryTurnStore(
            SessionLeaseManager leaseManager,
            ApprovalStore approvalStore,
            SessionStore sessionStore
    ) {
        return new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean(ToolExecutionJournal.class)
    @ConditionalOnBean(InMemoryTurnStore.class)
    public InMemoryToolExecutionJournal openHuskyInMemoryToolExecutionJournal(
            InMemoryTurnStore turnStore,
            SessionStore sessionStore
    ) {
        return new InMemoryToolExecutionJournal(turnStore, sessionStore);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DurableTurnRuntime.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public DurableTurnRuntime openHuskyDurableTurnRuntime(
            AgentRuntime runtime,
            TurnStore turnStore,
            ToolExecutionJournal toolExecutionJournal,
            ApprovalStore approvalStore,
            OpenHuskyProperties properties,
            ObjectProvider<TurnReconciliationPolicy> reconciliationPolicyProvider,
            ObjectProvider<AdmissionInputSanitizer> inputSanitizerProvider,
            ObjectProvider<RunOptionsResolver> runOptionsResolverProvider,
            ObjectProvider<TurnWakeupChannel> wakeupChannelProvider,
            ObjectProvider<DurableTurnObserver> observers
    ) {
        OpenHuskyProperties.Durable d = properties.getDurable();
        DurableTurnRuntime.Builder builder = DurableTurnRuntime.builder(runtime)
                .turnStore(turnStore)
                .toolExecutionJournal(toolExecutionJournal)
                .approvalStore(approvalStore)
                .workerEnabled(d.isWorkerEnabled())
                .autoStart(false)
                .maxConcurrentTurns(d.getMaxConcurrentTurns())
                .defaultMaxAttempts(d.getDefaultMaxAttempts())
                .defaultMaxYields(d.getDefaultMaxYields())
                .quotas(new TurnQuotas(d.getMaxQueuedPerSession(), d.getMaxQueuedPerTenant()));

        if (d.getPollInterval() != null) {
            builder.pollInterval(d.getPollInterval());
        }
        if (d.getMaxPollInterval() != null) {
            builder.maxPollInterval(d.getMaxPollInterval());
        }
        if (d.getHeartbeatInterval() != null) {
            builder.heartbeatInterval(d.getHeartbeatInterval());
        }
        if (d.getBaseRetryBackoff() != null) {
            builder.baseRetryBackoff(d.getBaseRetryBackoff());
        }
        if (d.getMaxRetryBackoff() != null) {
            builder.maxRetryBackoff(d.getMaxRetryBackoff());
        }
        if (d.getTurnRetention() != null) {
            builder.turnRetention(d.getTurnRetention());
        }
        if (d.getReaperInterval() != null) {
            builder.reaperInterval(d.getReaperInterval());
        }
        if (d.getCleanupInterval() != null) {
            builder.cleanupInterval(d.getCleanupInterval());
        }

        TurnReconciliationPolicy reconciliationPolicy = SpringBeanResolution.resolveOptionalUnique(
                reconciliationPolicyProvider, TurnReconciliationPolicy.class,
                "Mark the intended TurnReconciliationPolicy bean @Primary or remove the duplicate bean.");
        if (reconciliationPolicy != null) {
            builder.reconciliationPolicy(reconciliationPolicy);
        }

        AdmissionInputSanitizer inputSanitizer = SpringBeanResolution.resolveOptionalUnique(
                inputSanitizerProvider, AdmissionInputSanitizer.class,
                "Mark the intended AdmissionInputSanitizer bean @Primary or remove the duplicate bean.");
        if (inputSanitizer != null) {
            builder.inputSanitizer(inputSanitizer);
        }

        RunOptionsResolver runOptionsResolver = SpringBeanResolution.resolveOptionalUnique(
                runOptionsResolverProvider, RunOptionsResolver.class,
                "Mark the intended RunOptionsResolver bean @Primary or remove the duplicate bean.");
        if (runOptionsResolver != null) {
            builder.runOptionsResolver(runOptionsResolver);
        }

        TurnWakeupChannel wakeupChannel = SpringBeanResolution.resolveOptionalUnique(
                wakeupChannelProvider, TurnWakeupChannel.class,
                "Mark the intended TurnWakeupChannel bean @Primary or remove the duplicate bean.");
        if (wakeupChannel != null) {
            builder.wakeupChannel(wakeupChannel);
        }

        observers.orderedStream().forEach(builder::observer);
        return builder.build();
    }

    @Bean
    @ConditionalOnBean(DurableTurnRuntime.class)
    public SmartLifecycle openHuskyDurableTurnRuntimeLifecycle(
            DurableTurnRuntime durableTurnRuntime,
            OpenHuskyProperties properties
    ) {
        return new OpenHuskyDurableLifecycle(
                durableTurnRuntime,
                properties.getDurable().getGracefulShutdownTimeout()
        );
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({OpenHuskyOtel.class, OtelDurableTurnObserver.class, OpenTelemetry.class})
    @ConditionalOnBean(OpenTelemetry.class)
    @ConditionalOnProperty(prefix = "openhusky.otel", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class OtelDurableObserverConfiguration {

        @Bean
        @ConditionalOnMissingBean(OtelDurableTurnObserver.class)
        public OtelDurableTurnObserver openHuskyOtelDurableTurnObserver(
                OpenTelemetry openTelemetry,
                ObjectProvider<AgentRuntime> runtimes,
                TurnStore turnStore,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Otel otel = properties.getOtel();
            AgentRuntime runtime = runtimes.getIfUnique();
            String agentName = OpenHuskyOtelAutoConfiguration.resolveOtelAgentName(
                    OpenHuskyAgentRegistry.resolveDefaultAgentName(properties),
                    runtime != null ? runtime.agentId() : null, properties);
            OpenHuskyOtelConfig config = OpenHuskyOtelConfig.builder()
                    .agentName(agentName)
                    .metricsEnabled(otel.isMetricsEnabled())
                    .build();
            return OpenHuskyOtel.durableTurnObserver(openTelemetry, config, turnStore);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({DurableAgUiStreamBridge.class, EventStreamLog.class})
    @ConditionalOnBean(EventStreamLog.class)
    static class AgUiDurableStreamBridgeConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(DurableAgUiStreamBridge.class)
        public DurableAgUiStreamBridge openHuskyDurableAgUiStreamBridge(
                EventStreamLog eventStreamLog,
                TurnStore turnStore,
                OpenHuskyProperties properties
        ) {
            Duration coalesceWindow = properties.getAgui().getDurableDeltaCoalesceWindow();
            return DurableAgUiStreamBridge.create(
                    eventStreamLog, turnStore,
                    properties.getAgui().isEmitInitialStateSnapshot(),
                    coalesceWindow != null ? coalesceWindow : DurableAgUiStreamBridge.DEFAULT_DELTA_COALESCE_WINDOW
            );
        }
    }

    static final class OpenHuskyDurableLifecycle implements SmartLifecycle {

        static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 75;

        private final DurableTurnRuntime runtime;
        private final Duration shutdownTimeout;
        private final AtomicBoolean running = new AtomicBoolean(false);

        OpenHuskyDurableLifecycle(DurableTurnRuntime runtime, Duration shutdownTimeout) {
            this.runtime = runtime;
            this.shutdownTimeout = shutdownTimeout != null ? shutdownTimeout : Duration.ofSeconds(15);
        }

        @Override
        public void start() {
            if (running.compareAndSet(false, true)) {
                runtime.start();
            }
        }

        @Override
        public void stop() {
            if (running.compareAndSet(true, false)) {
                runtime.shutdownGracefully(shutdownTimeout);
                runtime.close();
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

    static final class DurableEnabledCondition extends AllNestedConditions {

        DurableEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.durable", name = "enabled", havingValue = "true")
        static class DurableEnabled {}
    }
}
