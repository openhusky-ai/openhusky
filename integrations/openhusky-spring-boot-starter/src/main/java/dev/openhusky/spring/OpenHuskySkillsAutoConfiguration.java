package dev.openhusky.spring;

import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.skills.InstructionLoader;
import dev.openhusky.skills.SkillContextComposer;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillSource;
import dev.openhusky.skills.SkillToolkit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.net.URI;
import java.nio.file.Path;

/**
 * Optional Spring Boot auto-configuration for {@link SkillRegistry} and {@link SkillToolkit}
 * when {@code openhusky-skills} is on the classpath.
 */
@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)
@ConditionalOnClass({SkillRegistry.class, AgentRuntime.class})
@Conditional(OpenHuskySkillsAutoConfiguration.SkillsEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskySkillsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(SkillRegistry.class)
    @Conditional(SkillsConfiguredCondition.class)
    public SkillRegistry openHuskySkillRegistry(
            OpenHuskyProperties properties,
            ResourceLoader resourceLoader,
            ObjectProvider<SkillSource> skillSources
    ) {
        OpenHuskyProperties.Skills skills = properties.getSkills();
        SkillRegistry.Builder builder = SkillRegistry.builder()
                .strict(skills.isStrict())
                .maxResourceBytes(skills.getMaxResourceBytes());

        ClassLoader classLoader = resourceLoader.getClassLoader();
        for (String rawLocation : skills.getLocations()) {
            if (rawLocation == null || rawLocation.isBlank()) {
                continue;
            }
            String loc = rawLocation.trim();
            if (loc.startsWith("classpath:")) {
                String prefix = loc.substring("classpath:".length());
                if (classLoader != null) {
                    builder.addClasspath(classLoader, prefix);
                } else {
                    builder.addClasspath(prefix);
                }
            } else if (loc.startsWith("file:")) {
                builder.addDirectory(Path.of(URI.create(loc)));
            } else {
                builder.addDirectory(Path.of(loc));
            }
        }

        skillSources.orderedStream().forEach(builder::addSource);
        return builder.build();
    }

    @Bean
    @ConditionalOnBean(SkillRegistry.class)
    @ConditionalOnProperty(prefix = "openhusky.skills", name = "auto-register-tools", havingValue = "true", matchIfMissing = true)
    public NamedAgentRuntimeCustomizer openHuskySkillsToolsetCustomizer(SkillRegistry skillRegistry) {
        return (agentName, builder) -> builder.tools(SkillToolkit.tools(skillRegistry));
    }

    @Bean
    @Order(0)
    @ConditionalOnBean(SkillRegistry.class)
    @ConditionalOnMissingBean(name = "openHuskySkillsSystemPromptDecorator")
    @ConditionalOnProperty(prefix = "openhusky.skills", name = "append-to-system-prompt", havingValue = "true", matchIfMissing = true)
    public SystemPromptDecorator openHuskySkillsSystemPromptDecorator(
            SkillRegistry skillRegistry,
            ObjectProvider<InstructionLoader> instructionLoaderProvider
    ) {
        InstructionLoader instructionLoader = instructionLoaderProvider.getIfUnique();
        return (agentName, basePrompt) -> {
            SkillContextComposer.Builder composer = SkillContextComposer.builder()
                    .baseSystemPrompt(basePrompt)
                    .skillRegistry(skillRegistry);
            if (instructionLoader != null) {
                composer.instructionLoader(instructionLoader);
            }
            return composer.build();
        };
    }

    static final class SkillsEnabledCondition extends AllNestedConditions {
        SkillsEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.skills", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class SkillsEnabled {}
    }

    static final class SkillsConfiguredCondition extends AnyNestedCondition {
        SkillsConfiguredCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnBean(SkillSource.class)
        static class HasSkillSourceBean {}

        @Conditional(HasLocationsCondition.class)
        static class HasLocations {}
    }

    static final class HasLocationsCondition extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties.Skills bound = Binder.get(context.getEnvironment())
                    .bind("openhusky.skills", OpenHuskyProperties.Skills.class)
                    .orElse(null);
            if (bound != null && bound.getLocations() != null) {
                for (String loc : bound.getLocations()) {
                    if (loc != null && !loc.isBlank()) {
                        return ConditionOutcome.match("openhusky.skills.locations configured");
                    }
                }
            }
            return ConditionOutcome.noMatch("No openhusky.skills.locations configured");
        }
    }
}
