package dev.openhusky.spring;

import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.devui.DevUiApiService;
import dev.openhusky.devui.DevUiEvalExportBridge;
import dev.openhusky.devui.DevUiStaticAssets;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Optional Fail-Closed Spring MVC auto-configuration mounting {@link OpenHuskyDevUiMvcController}.
 *
 * <p>Strictly opt-in: NEVER activates unless {@code openhusky.devui.enabled=true}.</p>
 */
@AutoConfiguration(after = {OpenHuskyAutoConfiguration.class, OpenHuskyAgUiAutoConfiguration.class})
@ConditionalOnClass({
        DevUiApiService.class,
        DispatcherServlet.class,
        SseEmitter.class,
        RestController.class,
        HttpServletRequest.class
})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(OpenHuskyDevUiMvcAutoConfiguration.DevUiEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyDevUiMvcAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyDevUiMvcAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean(DevUiStaticAssets.class)
    public DevUiStaticAssets openHuskyDevUiStaticAssets() {
        return new DevUiStaticAssets();
    }

    @Bean
    @ConditionalOnMissingBean(DevUiApiService.class)
    public DevUiApiService openHuskyDevUiApiService(
            ObjectProvider<OpenHuskyAgentRegistry> agentRegistryProvider,
            ObjectProvider<AgentRuntime> singleRuntimeProvider,
            ObjectProvider<OpenHuskyAgUiRunnerRegistry> agUiRunnerRegistryProvider,
            ObjectProvider<AgUiRunner> singleRunnerProvider,
            ObjectProvider<AgUiApprovalBroker> singleBrokerProvider,
            OpenHuskyProperties properties,
            ObjectProvider<DevUiOwnedRunnersCleanup> cleanupProvider
    ) {
        OpenHuskyAgentRegistry agentRegistry = agentRegistryProvider.getIfUnique();
        if (agentRegistry == null) {
            AgentRuntime singleRuntime = singleRuntimeProvider.getIfUnique();
            if (singleRuntime == null) {
                throw new IllegalStateException(
                        "OpenHusky DevUI requires an OpenHuskyAgentRegistry or unique AgentRuntime bean");
            }
            agentRegistry = OpenHuskyAgentRegistry.single("default", singleRuntime);
        }

        OpenHuskyAgUiRunnerRegistry runnerRegistry = agUiRunnerRegistryProvider.getIfUnique();
        AgUiRunner singleRunner = singleRunnerProvider.getIfUnique();
        AgUiApprovalBroker sharedBroker = singleBrokerProvider.getIfUnique();
        DevUiOwnedRunnersCleanup cleanup = cleanupProvider.getIfUnique();

        Map<String, DevUiApiService.AgentRegistration> registrations = new LinkedHashMap<>();
        for (Map.Entry<String, AgentRuntime> entry : agentRegistry.all().entrySet()) {
            String agentName = entry.getKey();
            AgentRuntime runtime = entry.getValue();

            AgUiRunner runner = null;
            if (runnerRegistry != null) {
                runner = runnerRegistry.find(agentName).orElse(null);
            } else if (singleRunner != null && singleRunner.runtime() == runtime) {
                runner = singleRunner;
            }

            AgUiApprovalBroker broker;
            if (runner != null) {
                broker = runner.approvalBroker() != null ? runner.approvalBroker() : sharedBroker;
            } else {
                if (runtime.approvalHandler() instanceof AgUiApprovalBroker rtBroker) {
                    broker = rtBroker;
                } else if (sharedBroker != null) {
                    broker = sharedBroker;
                } else if (runtime.approvalMode() == ApprovalMode.BLOCKING && runtime.approvalHandler() == null) {
                    broker = new AgUiApprovalBroker();
                } else {
                    broker = null;
                }
                AgUiRunner.Builder rb = AgUiRunner.builder(runtime)
                        .emitInitialStateSnapshot(properties.getAgui().isEmitInitialStateSnapshot());
                if (broker != null) {
                    rb.approvalBroker(broker);
                }
                runner = rb.build();
                if (cleanup != null) {
                    cleanup.register(runner);
                }
            }

            registrations.put(agentName, new DevUiApiService.AgentRegistration(agentName, runtime, runner, broker));
        }

        return new DevUiApiService(
                registrations,
                agentRegistry.defaultAgentName(),
                properties.getDevui().isReadOnly(),
                new DevUiEvalExportBridge()
        );
    }

    @Bean
    public DevUiOwnedRunnersCleanup openHuskyDevUiOwnedRunnersCleanup() {
        return new DevUiOwnedRunnersCleanup();
    }

    @Bean
    @ConditionalOnMissingBean(OpenHuskyDevUiMvcController.class)
    public OpenHuskyDevUiMvcController openHuskyDevUiMvcController(
            DevUiApiService apiService,
            DevUiStaticAssets staticAssets,
            ObjectProvider<SpringDevUiPrincipalResolver> devUiPrincipalResolverProvider,
            ObjectProvider<SpringAgUiPrincipalResolver> agUiPrincipalResolverProvider,
            ObjectProvider<SpringAgUiRunOptionsResolver> runOptionsResolverProvider,
            OpenHuskyProperties properties
    ) {
        OpenHuskyProperties.DevUi devUiProps = properties.getDevui();
        SpringDevUiPrincipalResolver effectiveResolver = SpringBeanResolution.resolveOptionalUnique(
                devUiPrincipalResolverProvider, SpringDevUiPrincipalResolver.class,
                "Mark the intended SpringDevUiPrincipalResolver bean @Primary or remove the duplicate bean.");
        if (effectiveResolver == null) {
            SpringAgUiPrincipalResolver agUiResolver = SpringBeanResolution.resolveOptionalUnique(
                    agUiPrincipalResolverProvider, SpringAgUiPrincipalResolver.class,
                    "Mark the intended SpringAgUiPrincipalResolver bean @Primary or remove the duplicate bean.");
            if (agUiResolver != null) {
                effectiveResolver = agUiResolver::resolve;
            }
        }

        if (devUiProps.isAllowRemote() && effectiveResolver == null) {
            if (!devUiProps.isAllowAnonymousRemote()) {
                throw new IllegalStateException(
                        "Refusing to start OpenHusky DevUI with openhusky.devui.allow-remote=true without a "
                                + "SpringDevUiPrincipalResolver / SpringAgUiPrincipalResolver bean or "
                                + "openhusky.devui.allow-anonymous-remote=true");
            }
            log.warn("SECURITY WARNING: OpenHusky DevUI is mounted with openhusky.devui.allow-remote=true and "
                    + "openhusky.devui.allow-anonymous-remote=true with NO principal resolver configured.");
        }

        return new OpenHuskyDevUiMvcController(
                apiService,
                staticAssets,
                effectiveResolver,
                SpringBeanResolution.resolveOptionalUnique(
                        runOptionsResolverProvider, SpringAgUiRunOptionsResolver.class,
                        "Mark the intended SpringAgUiRunOptionsResolver bean @Primary or remove the duplicate bean."),
                properties
        );
    }

    public static final class DevUiOwnedRunnersCleanup implements DisposableBean {
        private final List<AgUiRunner> ownedRunners = new ArrayList<>();

        void register(AgUiRunner runner) {
            if (runner != null) {
                ownedRunners.add(runner);
            }
        }

        @Override
        public void destroy() {
            for (AgUiRunner runner : ownedRunners) {
                try {
                    runner.abortAll("Spring Boot shutting down");
                } catch (RuntimeException ignored) {}
                try {
                    runner.close();
                } catch (RuntimeException ignored) {}
            }
        }
    }

    static final class DevUiEnabledCondition extends AllNestedConditions {

        DevUiEnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.devui", name = "enabled", havingValue = "true", matchIfMissing = false)
        static class DevUiEnabled {}

        @Conditional(AgentOrRegistryAvailableCondition.class)
        static class AgentAvailable {}
    }

    static final class AgentOrRegistryAvailableCondition extends AnyNestedCondition {

        AgentOrRegistryAvailableCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnBean(OpenHuskyAgentRegistry.class)
        static class HasRegistry {}

        @ConditionalOnSingleCandidate(AgentRuntime.class)
        static class HasSingleRuntime {}
    }
}
