package dev.openhusky.spring;

import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import dev.openhusky.session.SessionStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/** Exposes borrowed components before store defaults are evaluated. Only their owner closes them. */
class OpenHuskyInfrastructureConfiguration {

    @Bean(destroyMethod = "")
    @ConditionalOnBean(DurableInfrastructure.class)
    @ConditionalOnMissingBean
    RuntimeInfrastructure openHuskyRuntimeInfrastructure(DurableInfrastructure infrastructure) {
        return infrastructure.runtime();
    }

    @Bean(destroyMethod = "")
    @ConditionalOnBean(RuntimeInfrastructure.class)
    @ConditionalOnMissingBean
    SessionStore openHuskyInfrastructureSessionStore(RuntimeInfrastructure infrastructure) {
        return infrastructure.sessionStore();
    }

    @Bean(destroyMethod = "")
    @ConditionalOnBean(RuntimeInfrastructure.class)
    @ConditionalOnMissingBean
    SessionLeaseManager openHuskyInfrastructureLeases(RuntimeInfrastructure infrastructure) {
        return infrastructure.leaseManager();
    }

    @Bean(destroyMethod = "")
    @ConditionalOnBean(RuntimeInfrastructure.class)
    @ConditionalOnMissingBean
    RunControlPlane openHuskyInfrastructureControlPlane(RuntimeInfrastructure infrastructure) {
        return infrastructure.controlPlane();
    }

    @Bean(destroyMethod = "")
    @ConditionalOnBean(RuntimeInfrastructure.class)
    @ConditionalOnMissingBean
    ApprovalStore openHuskyInfrastructureApprovals(RuntimeInfrastructure infrastructure) {
        return infrastructure.approvalStore();
    }

    @Bean(destroyMethod = "")
    @ConditionalOnBean(DurableInfrastructure.class)
    @ConditionalOnMissingBean
    TurnStore openHuskyInfrastructureTurnStore(DurableInfrastructure infrastructure) {
        return infrastructure.turnStore();
    }

    @Bean(destroyMethod = "")
    @ConditionalOnBean(DurableInfrastructure.class)
    @ConditionalOnMissingBean
    ToolExecutionJournal openHuskyInfrastructureJournal(DurableInfrastructure infrastructure) {
        return infrastructure.toolExecutionJournal();
    }

    @Bean
    @ConditionalOnBean(RuntimeInfrastructure.class)
    static BeanPostProcessor openHuskyInfrastructureValidator(
            ObjectProvider<RuntimeInfrastructure> infrastructure, ObjectProvider<DurableInfrastructure> durable) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof AgentRuntime runtime) {
                    validateRuntime(runtime, infrastructure.getObject());
                    durable.ifAvailable(bundle -> {
                        validateRuntime(runtime, bundle.runtime());
                        requireSame("turnStore", runtime.turnStore(), bundle.turnStore());
                        requireSame("toolExecutionJournal", runtime.toolExecutionJournal(), bundle.toolExecutionJournal());
                    });
                }
                return bean;
            }
        };
    }

    private static void validateRuntime(AgentRuntime runtime, RuntimeInfrastructure bundle) {
        requireSame("sessionStore", runtime.sessionStore(), bundle.sessionStore());
        requireSame("leaseManager", runtime.leaseManager(), bundle.leaseManager());
        requireSame("controlPlane", runtime.controlPlane(), bundle.controlPlane());
        requireSame("approvalStore", runtime.approvalStore(), bundle.approvalStore());
    }

    private static void requireSame(String name, Object actual, Object expected) {
        if (actual != expected) {
            throw new IllegalStateException("Missing or conflicting AgentRuntime infrastructure component: " + name);
        }
    }

    @Bean
    @ConditionalOnBean(RuntimeInfrastructure.class)
    SmartInitializingSingleton openHuskyInfrastructureComponentValidator(
            RuntimeInfrastructure infrastructure,
            ObjectProvider<DurableInfrastructure> durable,
            ObjectProvider<SessionStore> sessionStores,
            ObjectProvider<SessionLeaseManager> leaseManagers,
            ObjectProvider<RunControlPlane> controlPlanes,
            ObjectProvider<ApprovalStore> approvalStores,
            ObjectProvider<TurnStore> turnStores,
            ObjectProvider<ToolExecutionJournal> journals) {
        return () -> {
            validateIndividualBeans("sessionStore", sessionStores, infrastructure.sessionStore());
            validateIndividualBeans("leaseManager", leaseManagers, infrastructure.leaseManager());
            validateIndividualBeans("controlPlane", controlPlanes, infrastructure.controlPlane());
            validateIndividualBeans("approvalStore", approvalStores, infrastructure.approvalStore());
            durable.ifAvailable(bundle -> {
                validateIndividualBeans("sessionStore", sessionStores, bundle.runtime().sessionStore());
                validateIndividualBeans("leaseManager", leaseManagers, bundle.runtime().leaseManager());
                validateIndividualBeans("controlPlane", controlPlanes, bundle.runtime().controlPlane());
                validateIndividualBeans("approvalStore", approvalStores, bundle.runtime().approvalStore());
                validateIndividualBeans("turnStore", turnStores, bundle.turnStore());
                validateIndividualBeans("toolExecutionJournal", journals, bundle.toolExecutionJournal());
            });
        };
    }

    private static <T> void validateIndividualBeans(String name, ObjectProvider<T> beans, T expected) {
        beans.forEach(actual -> requireSame(name, actual, expected));
    }

    @Bean
    @ConditionalOnBean(RuntimeInfrastructure.class)
    AgentRuntimeCustomizer openHuskyInfrastructureCustomizer(
            RuntimeInfrastructure infrastructure, ObjectProvider<DurableInfrastructure> durable) {
        return builder -> {
            builder.infrastructure(infrastructure);
            durable.ifAvailable(builder::infrastructure);
        };
    }
}
