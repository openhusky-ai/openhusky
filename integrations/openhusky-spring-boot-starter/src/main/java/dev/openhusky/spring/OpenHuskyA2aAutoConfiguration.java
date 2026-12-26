package dev.openhusky.spring;

import dev.openhusky.a2a.model.AgentCapabilities;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentSkill;
import dev.openhusky.a2a.server.A2aJdkHttpHandler;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.server.A2aTaskStore;
import dev.openhusky.a2a.server.InMemoryA2aTaskStore;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Optional Spring Boot auto-configuration exposing {@link AgentCard}, {@link A2aTaskStore},
 * and {@link A2aTaskRunner} when {@code openhusky-a2a} is on the classpath.
 */
@AutoConfiguration(after = {OpenHuskyAutoConfiguration.class, OpenHuskyDurableAutoConfiguration.class})
@ConditionalOnClass({A2aTaskRunner.class, AgentRuntime.class})
@Conditional(OpenHuskyA2aAutoConfiguration.A2aEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyA2aAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(AgentCard.class)
    @Conditional(OpenHuskyAutoConfiguration.SingleAgentCondition.class)
    public AgentCard openHuskyA2aAgentCard(
            OpenHuskyProperties properties,
            ObjectProvider<AgentRuntime> runtimeProvider
    ) {
        OpenHuskyProperties.A2a a2a = properties.getA2a();
        String name = (a2a.getAgentName() != null && !a2a.getAgentName().isBlank())
                ? a2a.getAgentName().trim()
                : "openhusky-agent";
        String description = a2a.getAgentDescription() != null
                ? a2a.getAgentDescription()
                : "OpenHusky AI Agent";
        String version = (a2a.getAgentVersion() != null && !a2a.getAgentVersion().isBlank())
                ? a2a.getAgentVersion().trim()
                : "1.0.0";
        String effectiveUrl = (a2a.getPublicUrl() != null && !a2a.getPublicUrl().isBlank())
                ? a2a.getPublicUrl().trim()
                : normalizePath(a2a.getRpcPath());

        AgentRuntime runtime = runtimeProvider.getIfUnique();
        return buildAgentCard(name, description, version, effectiveUrl, a2a.isStreamingEnabled(), runtime);
    }

    @Bean
    @ConditionalOnMissingBean(A2aTaskStore.class)
    public A2aTaskStore openHuskyA2aTaskStore() {
        return new InMemoryA2aTaskStore();
    }

    @Bean
    @ConditionalOnMissingBean(A2aTaskRunner.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    @Conditional(OpenHuskyAutoConfiguration.SingleAgentCondition.class)
    public A2aTaskRunner openHuskyA2aTaskRunner(
            AgentRuntime runtime,
            AgentCard agentCard,
            A2aTaskStore taskStore,
            OpenHuskyProperties properties,
            ObjectProvider<dev.openhusky.core.durable.DurableTurnRuntime> durableTurnRuntimeProvider,
            ObjectProvider<SpringA2aPrincipalResolver> principalResolverProvider
    ) {
        A2aTaskRunner.Builder builder = A2aTaskRunner.builder(runtime)
                .agentCard(agentCard)
                .taskStore(taskStore);
        if (properties.getA2a().isDurableEnabled()) {
            dev.openhusky.core.durable.DurableTurnRuntime dtr = durableTurnRuntimeProvider.getIfUnique();
            if (dtr == null) {
                throw new IllegalStateException(
                        "openhusky.a2a.durable-enabled=true requires a unique DurableTurnRuntime bean");
            }
            if (principalResolverProvider.getIfUnique() == null) {
                throw new IllegalStateException(
                        "openhusky.a2a.durable-enabled=true requires a trusted SpringA2aPrincipalResolver bean");
            }
            if (!runtime.interactionConfig().enabled() || !dtr.turnStore().supportsInteractions()) {
                throw new IllegalStateException(
                        "openhusky.a2a.durable-enabled=true requires TurnStore with RFC-033 interaction support");
            }
            if (!taskStore.supportsDurableBinding()) {
                throw new IllegalStateException(
                        "openhusky.a2a.durable-enabled=true requires A2aTaskStore with durable binding support");
            }
            builder.durableTurnRuntime(dtr);
        }
        return builder.build();
    }

    @Bean
    @ConditionalOnMissingBean(OpenHuskyA2aRunnerRegistry.class)
    @ConditionalOnSingleCandidate(A2aTaskRunner.class)
    @Conditional(OpenHuskyAutoConfiguration.SingleAgentCondition.class)
    public OpenHuskyA2aRunnerRegistry openHuskyA2aSingleRunnerRegistry(
            A2aTaskRunner taskRunner
    ) {
        return OpenHuskyA2aRunnerRegistry.single("default", taskRunner.agentCard(), taskRunner);
    }

    @Bean
    @ConditionalOnMissingBean(OpenHuskyA2aRunnerRegistry.class)
    @Conditional(OpenHuskyAutoConfiguration.MultiAgentCondition.class)
    public OpenHuskyA2aRunnerRegistry openHuskyA2aMultiRunnerRegistry(
            OpenHuskyAgentRegistry agentRegistry,
            A2aTaskStore taskStore,
            OpenHuskyProperties properties
    ) {
        OpenHuskyProperties.A2a a2a = properties.getA2a();
        if (a2a.isDurableEnabled()) {
            throw new IllegalStateException("Durable multi-agent A2A requires a dedicated runner registry with isolated stores");
        }
        String baseRpcPath = normalizePath(a2a.getRpcPath());
        String defaultDesc = a2a.getAgentDescription() != null
                ? a2a.getAgentDescription()
                : "OpenHusky AI Agent";
        String defaultVersion = (a2a.getAgentVersion() != null && !a2a.getAgentVersion().isBlank())
                ? a2a.getAgentVersion().trim()
                : "1.0.0";

        Map<String, OpenHuskyA2aRunnerRegistry.RegisteredA2aAgent> entries = new LinkedHashMap<>();
        for (Map.Entry<String, AgentRuntime> entry : agentRegistry.all().entrySet()) {
            String agentName = entry.getKey();
            AgentRuntime runtime = entry.getValue();
            OpenHuskyProperties.AgentProperties agentProps = properties.getAgents().get(agentName);
            OpenHuskyProperties.AgentProperties.AgentA2a agentA2a =
                    agentProps != null ? agentProps.getA2a() : null;

            String description = (agentA2a != null
                    && agentA2a.getDescription() != null
                    && !agentA2a.getDescription().isBlank())
                    ? agentA2a.getDescription()
                    : defaultDesc;
            String version = (agentA2a != null
                    && agentA2a.getVersion() != null
                    && !agentA2a.getVersion().isBlank())
                    ? agentA2a.getVersion().trim()
                    : defaultVersion;
            String effectiveUrl = (agentA2a != null
                    && agentA2a.getPublicUrl() != null
                    && !agentA2a.getPublicUrl().isBlank())
                    ? agentA2a.getPublicUrl().trim()
                    : baseRpcPath + "/" + agentName;

            AgentCard card = buildAgentCard(
                    agentName,
                    description,
                    version,
                    effectiveUrl,
                    a2a.isStreamingEnabled(),
                    runtime
            );
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                    .agentCard(card)
                    .taskStore(taskStore)
                    .build();
            entries.put(agentName, new OpenHuskyA2aRunnerRegistry.RegisteredA2aAgent(agentName, card, runner));
        }
        return new OpenHuskyA2aRunnerRegistry(entries, agentRegistry.defaultAgentName(), true);
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(AgentCard.class)
    @Conditional(OpenHuskyAutoConfiguration.HasDefaultAgentCondition.class)
    public AgentCard openHuskyPrimaryA2aAgentCard(OpenHuskyA2aRunnerRegistry registry) {
        return registry.defaultAgent().orElseThrow().agentCard();
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(A2aTaskRunner.class)
    @Conditional(OpenHuskyAutoConfiguration.HasDefaultAgentCondition.class)
    public A2aTaskRunner openHuskyPrimaryA2aTaskRunner(OpenHuskyA2aRunnerRegistry registry) {
        return registry.defaultAgent().orElseThrow().taskRunner();
    }

    private static AgentCard buildAgentCard(
            String name,
            String description,
            String version,
            String effectiveUrl,
            boolean streamingEnabled,
            AgentRuntime runtime
    ) {
        List<AgentSkill> skills = new ArrayList<>();
        if (runtime != null && !runtime.tools().isEmpty()) {
            for (AgentTool tool : runtime.tools().values()) {
                if (tool instanceof dev.openhusky.core.interaction.InteractionTool) {
                    continue;
                }
                skills.add(AgentSkill.of(
                        tool.spec().name(),
                        tool.spec().name(),
                        tool.spec().description()
                ));
            }
        }

        return AgentCard.builder(name)
                .description(description)
                .version(version)
                .url(effectiveUrl)
                .capabilities(AgentCapabilities.withStreaming(streamingEnabled))
                .skills(skills)
                .build();
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return A2aJdkHttpHandler.DEFAULT_RPC_PATH;
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    static final class A2aEnabledCondition extends AllNestedConditions {
        A2aEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.a2a", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class A2aEnabled {}
    }
}
