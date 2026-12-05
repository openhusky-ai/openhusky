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

import java.util.ArrayList;
import java.util.List;

/**
 * Optional Spring Boot auto-configuration exposing {@link AgentCard}, {@link A2aTaskStore},
 * and {@link A2aTaskRunner} when {@code openhusky-a2a} is on the classpath.
 */
@AutoConfiguration(after = OpenHuskyAutoConfiguration.class)
@ConditionalOnClass({A2aTaskRunner.class, AgentRuntime.class})
@Conditional(OpenHuskyA2aAutoConfiguration.A2aEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyA2aAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(AgentCard.class)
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

        List<AgentSkill> skills = new ArrayList<>();
        AgentRuntime runtime = runtimeProvider.getIfUnique();
        if (runtime != null && !runtime.tools().isEmpty()) {
            for (AgentTool tool : runtime.tools().values()) {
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
                .capabilities(AgentCapabilities.withStreaming(a2a.isStreamingEnabled()))
                .skills(skills)
                .build();
    }

    @Bean
    @ConditionalOnMissingBean(A2aTaskStore.class)
    public A2aTaskStore openHuskyA2aTaskStore() {
        return new InMemoryA2aTaskStore();
    }

    @Bean
    @ConditionalOnMissingBean(A2aTaskRunner.class)
    @ConditionalOnSingleCandidate(AgentRuntime.class)
    public A2aTaskRunner openHuskyA2aTaskRunner(
            AgentRuntime runtime,
            AgentCard agentCard,
            A2aTaskStore taskStore
    ) {
        return A2aTaskRunner.builder(runtime)
                .agentCard(agentCard)
                .taskStore(taskStore)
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
