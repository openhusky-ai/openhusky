package dev.openhusky.spring;

import dev.openhusky.a2a.server.A2aTaskRunner;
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
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Optional Spring MVC auto-configuration exposing A2A AgentCard discovery and JSON-RPC 2.0 / SSE endpoints.
 *
 * <p>Fail-closed by default: refuses to activate unless either a
 * {@link SpringA2aPrincipalResolver} bean is registered or
 * {@code openhusky.a2a.allow-anonymous=true} is explicitly configured.</p>
 */
@AutoConfiguration(after = OpenHuskyA2aAutoConfiguration.class)
@ConditionalOnClass({DispatcherServlet.class, A2aTaskRunner.class, SseEmitter.class, RestController.class, HttpServletRequest.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(OpenHuskyA2aMvcAutoConfiguration.MvcEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyA2aMvcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(OpenHuskyA2aMvcController.class)
    public OpenHuskyA2aMvcController openHuskyA2aMvcController(
            ObjectProvider<OpenHuskyA2aRunnerRegistry> runnerRegistryProvider,
            ObjectProvider<A2aTaskRunner> runnerProvider,
            ObjectProvider<SpringA2aPrincipalResolver> principalResolverProvider,
            ObjectProvider<SpringA2aRunOptionsResolver> runOptionsResolverProvider,
            OpenHuskyProperties properties
    ) {
        OpenHuskyA2aRunnerRegistry registry = runnerRegistryProvider.getIfUnique();
        if (registry == null) {
            A2aTaskRunner singleRunner = runnerProvider.getIfUnique();
            if (singleRunner == null) {
                throw new IllegalStateException("No A2aTaskRunner or OpenHuskyA2aRunnerRegistry bean available");
            }
            registry = OpenHuskyA2aRunnerRegistry.single("default", singleRunner.agentCard(), singleRunner);
        }
        return new OpenHuskyA2aMvcController(
                registry,
                SpringBeanResolution.resolveOptionalUnique(
                        principalResolverProvider, SpringA2aPrincipalResolver.class,
                        "Mark the intended SpringA2aPrincipalResolver bean @Primary or remove the duplicate bean."),
                properties,
                SpringBeanResolution.resolveOptionalUnique(
                        runOptionsResolverProvider, SpringA2aRunOptionsResolver.class,
                        "Mark the intended SpringA2aRunOptionsResolver bean @Primary or remove the duplicate bean.")
        );
    }

    static final class RunnerOrRegistryAvailableCondition extends AnyNestedCondition {

        RunnerOrRegistryAvailableCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnSingleCandidate(A2aTaskRunner.class)
        static class HasSingleRunner {}

        @ConditionalOnBean(OpenHuskyA2aRunnerRegistry.class)
        static class HasRegistry {}
    }

    static final class MvcEnabledCondition extends AllNestedConditions {

        MvcEnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.a2a", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class A2aEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.a2a", name = "mvc-enabled", havingValue = "true", matchIfMissing = true)
        static class MvcEnabled {}

        @Conditional(PrincipalResolverOrAnonymousCondition.class)
        static class AuthConfigured {}

        @Conditional(RunnerOrRegistryAvailableCondition.class)
        static class RunnerOrRegistryAvailable {}
    }

    static final class PrincipalResolverOrAnonymousCondition extends AnyNestedCondition {

        PrincipalResolverOrAnonymousCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnBean(SpringA2aPrincipalResolver.class)
        static class HasPrincipalResolver {}

        @ConditionalOnProperty(prefix = "openhusky.a2a", name = "allow-anonymous", havingValue = "true")
        static class AllowAnonymous {}
    }
}
