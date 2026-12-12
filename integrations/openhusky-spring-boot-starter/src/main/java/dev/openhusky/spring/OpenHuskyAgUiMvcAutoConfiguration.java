package dev.openhusky.spring;

import dev.openhusky.agui.AgUiRunner;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Optional Spring MVC auto-configuration exposing AG-UI HTTP/SSE endpoints.
 *
 * <p>Fail-closed by default: refuses to activate unless either a
 * {@link SpringAgUiPrincipalResolver} bean is registered or
 * {@code openhusky.agui.mvc.allow-anonymous=true} is explicitly configured.</p>
 */
@AutoConfiguration(after = OpenHuskyAgUiAutoConfiguration.class)
@ConditionalOnClass({AgUiRunner.class, SseEmitter.class, RestController.class, HttpServletRequest.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(OpenHuskyAgUiMvcAutoConfiguration.MvcEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyAgUiMvcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(OpenHuskyAgUiMvcController.class)
    public OpenHuskyAgUiMvcController openHuskyAgUiMvcController(
            ObjectProvider<OpenHuskyAgUiRunnerRegistry> registryProvider,
            ObjectProvider<AgUiRunner> runnerProvider,
            ObjectProvider<SpringAgUiPrincipalResolver> principalResolverProvider,
            ObjectProvider<SpringAgUiRunOptionsResolver> runOptionsResolverProvider,
            OpenHuskyProperties properties
    ) {
        OpenHuskyAgUiRunnerRegistry registry = registryProvider.getIfUnique();
        if (registry == null) {
            AgUiRunner runner = runnerProvider.getIfUnique();
            if (runner == null) {
                throw new IllegalStateException("No OpenHuskyAgUiRunnerRegistry or unique AgUiRunner bean available");
            }
            registry = OpenHuskyAgUiRunnerRegistry.single("default", runner, false);
        }
        return new OpenHuskyAgUiMvcController(
                registry,
                SpringBeanResolution.resolveOptionalUnique(
                        principalResolverProvider, SpringAgUiPrincipalResolver.class,
                        "Mark the intended SpringAgUiPrincipalResolver bean @Primary or remove the duplicate bean."),
                properties,
                SpringBeanResolution.resolveOptionalUnique(
                        runOptionsResolverProvider, SpringAgUiRunOptionsResolver.class,
                        "Mark the intended SpringAgUiRunOptionsResolver bean @Primary or remove the duplicate bean.")
        );
    }

    static final class MvcEnabledCondition extends AllNestedConditions {

        MvcEnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.agui", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class AgUiEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.agui.mvc", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class MvcEnabled {}

        @Conditional(RunnerOrRegistryAvailableCondition.class)
        static class RunnerAvailable {}

        @Conditional(PrincipalResolverOrAnonymousCondition.class)
        static class AuthConfigured {}
    }

    static final class RunnerOrRegistryAvailableCondition extends AnyNestedCondition {

        RunnerOrRegistryAvailableCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnBean(OpenHuskyAgUiRunnerRegistry.class)
        static class HasRegistry {}

        @ConditionalOnSingleCandidate(AgUiRunner.class)
        static class HasSingleRunner {}
    }

    static final class PrincipalResolverOrAnonymousCondition extends AnyNestedCondition {

        PrincipalResolverOrAnonymousCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnBean(SpringAgUiPrincipalResolver.class)
        static class HasPrincipalResolver {}

        @ConditionalOnProperty(prefix = "openhusky.agui.mvc", name = "allow-anonymous", havingValue = "true")
        static class AllowAnonymous {}
    }
}
