package dev.openhusky.spring;

import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.runtime.AgentRuntime;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Optional Spring Boot auto-configuration exposing {@link AgUiApprovalBroker},
 * {@link AgUiRunner}, {@link OpenHuskyAgUiRunnerRegistry}, and graceful shutdown cancellation
 * when {@code openhusky-agui} is on the classpath.
 */
@AutoConfiguration(after = {OpenHuskyAutoConfiguration.class, OpenHuskyDurableAutoConfiguration.class})
@ConditionalOnClass(AgUiRunner.class)
@Conditional(OpenHuskyAgUiAutoConfiguration.AgUiEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyAgUiAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(AgUiApprovalBroker.class)
    public AgUiApprovalBroker openHuskyAgUiApprovalBroker(OpenHuskyProperties properties) {
        return new AgUiApprovalBroker(properties.getAgui().getApprovalTimeout());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgUiRunner.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    @Conditional(OpenHuskyAutoConfiguration.SingleAgentCondition.class)
    public AgUiRunner openHuskyAgUiRunner(
            AgentRuntime runtime,
            ObjectProvider<AgUiApprovalBroker> approvalBrokerProvider,
            ObjectProvider<EventStreamLog> eventStreamLogProvider,
            ObjectProvider<DurableTurnRuntime> durableTurnRuntimeProvider,
            ObjectProvider<DurableAgUiStreamBridge> durableStreamBridgeProvider,
            OpenHuskyProperties properties
    ) {
        return buildRunner(
                runtime,
                approvalBrokerProvider,
                eventStreamLogProvider,
                durableTurnRuntimeProvider,
                durableStreamBridgeProvider,
                properties
        );
    }

    @Bean
    @ConditionalOnMissingBean(OpenHuskyAgUiRunnerRegistry.class)
    @ConditionalOnSingleCandidate(AgUiRunner.class)
    @Conditional(OpenHuskyAutoConfiguration.SingleAgentCondition.class)
    public OpenHuskyAgUiRunnerRegistry openHuskyAgUiSingleRunnerRegistry(AgUiRunner runner) {
        return OpenHuskyAgUiRunnerRegistry.single("default", runner, false);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(OpenHuskyAgUiRunnerRegistry.class)
    @Conditional(OpenHuskyAutoConfiguration.MultiAgentCondition.class)
    public OpenHuskyAgUiRunnerRegistry openHuskyAgUiMultiRunnerRegistry(
            OpenHuskyAgentRegistry agentRegistry,
            ObjectProvider<AgUiApprovalBroker> approvalBrokerProvider,
            ObjectProvider<EventStreamLog> eventStreamLogProvider,
            ObjectProvider<DurableTurnRuntime> durableTurnRuntimeProvider,
            ObjectProvider<DurableAgUiStreamBridge> durableStreamBridgeProvider,
            OpenHuskyProperties properties
    ) {
        Map<String, AgUiRunner> runners = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, AgentRuntime> entry : agentRegistry.all().entrySet()) {
                runners.put(entry.getKey(), buildRunner(
                        entry.getValue(),
                        approvalBrokerProvider,
                        eventStreamLogProvider,
                        durableTurnRuntimeProvider,
                        durableStreamBridgeProvider,
                        properties
                ));
            }
            return new OpenHuskyAgUiRunnerRegistry(
                    runners, agentRegistry.defaultAgentName(), true, true);
        } catch (RuntimeException ex) {
            for (AgUiRunner created : runners.values()) {
                try {
                    created.close();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup
                }
            }
            throw ex;
        }
    }

    @Bean(destroyMethod = "")
    @Primary
    @ConditionalOnMissingBean(AgUiRunner.class)
    @Conditional(OpenHuskyAutoConfiguration.HasDefaultAgentCondition.class)
    public AgUiRunner openHuskyPrimaryAgUiRunner(OpenHuskyAgUiRunnerRegistry registry) {
        return registry.defaultRunner().orElseThrow();
    }

    @Bean
    @ConditionalOnSingleCandidate(AgUiRunner.class)
    @Conditional(OpenHuskyAutoConfiguration.SingleAgentCondition.class)
    public DisposableBean openHuskyAgUiShutdownHook(AgUiRunner runner) {
        return () -> runner.abortAll("Spring application shutting down");
    }

    @Bean
    @Conditional(OpenHuskyAutoConfiguration.MultiAgentCondition.class)
    public DisposableBean openHuskyAgUiRegistryShutdownHook(
            ObjectProvider<OpenHuskyAgUiRunnerRegistry> registryProvider
    ) {
        return () -> {
            OpenHuskyAgUiRunnerRegistry registry = registryProvider.getIfUnique();
            if (registry != null) {
                registry.abortAll("Spring application shutting down");
            }
        };
    }

    private static AgUiRunner buildRunner(
            AgentRuntime runtime,
            ObjectProvider<AgUiApprovalBroker> approvalBrokerProvider,
            ObjectProvider<EventStreamLog> eventStreamLogProvider,
            ObjectProvider<DurableTurnRuntime> durableTurnRuntimeProvider,
            ObjectProvider<DurableAgUiStreamBridge> durableStreamBridgeProvider,
            OpenHuskyProperties properties
    ) {
        AgUiRunner.Builder builder = AgUiRunner.builder(runtime)
                .emitInitialStateSnapshot(properties.getAgui().isEmitInitialStateSnapshot());
        approvalBrokerProvider.ifAvailable(builder::approvalBroker);
        EventStreamLog eventStreamLog = SpringBeanResolution.resolveOptionalUnique(
                eventStreamLogProvider, EventStreamLog.class,
                "Mark the intended EventStreamLog bean @Primary or remove the duplicate bean.");
        if (eventStreamLog != null) {
            builder.eventStreamLog(eventStreamLog);
        }
        DurableTurnRuntime durableTurnRuntime = SpringBeanResolution.resolveOptionalUnique(
                durableTurnRuntimeProvider, DurableTurnRuntime.class,
                "Mark the intended DurableTurnRuntime bean @Primary or remove the duplicate bean.");
        if (durableTurnRuntime != null && durableTurnRuntime.agentRuntime() == runtime) {
            builder.durableTurnRuntime(durableTurnRuntime);
            DurableAgUiStreamBridge durableStreamBridge = SpringBeanResolution.resolveOptionalUnique(
                    durableStreamBridgeProvider, DurableAgUiStreamBridge.class,
                    "Mark the intended DurableAgUiStreamBridge bean @Primary or remove the duplicate bean.");
            if (durableStreamBridge != null) {
                builder.durableStreamBridge(durableStreamBridge);
            }
        }
        return builder.build();
    }

    static final class AgUiEnabledCondition extends AllNestedConditions {
        AgUiEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.agui", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class AgUiEnabled {}
    }
}
