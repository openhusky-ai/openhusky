package dev.openhusky.spring;

import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.EventStreamLog;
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

/**
 * Optional Spring Boot auto-configuration exposing {@link AgUiApprovalBroker},
 * {@link AgUiRunner}, and graceful shutdown cancellation when {@code openhusky-agui} is on the classpath.
 */
@AutoConfiguration(after = OpenHuskyAutoConfiguration.class)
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
    public AgUiRunner openHuskyAgUiRunner(
            AgentRuntime runtime,
            ObjectProvider<AgUiApprovalBroker> approvalBrokerProvider,
            ObjectProvider<EventStreamLog> eventStreamLogProvider,
            OpenHuskyProperties properties
    ) {
        AgUiRunner.Builder builder = AgUiRunner.builder(runtime)
                .emitInitialStateSnapshot(properties.getAgui().isEmitInitialStateSnapshot());
        approvalBrokerProvider.ifAvailable(builder::approvalBroker);
        eventStreamLogProvider.ifUnique(builder::eventStreamLog);
        return builder.build();
    }

    @Bean
    @ConditionalOnSingleCandidate(AgUiRunner.class)
    public DisposableBean openHuskyAgUiShutdownHook(AgUiRunner runner) {
        return () -> runner.abortAll("Spring application shutting down");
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
