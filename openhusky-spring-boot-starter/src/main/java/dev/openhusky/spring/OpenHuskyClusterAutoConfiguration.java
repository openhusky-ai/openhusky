package dev.openhusky.spring;

import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/**
 * Optional Spring Boot auto-configuration wiring JDBC-backed cluster beans for stateless
 * multi-pod deployments ({@code openhusky.cluster.mode=jdbc}) when a {@link DataSource} bean
 * and the optional {@code openhusky-session-jdbc} / {@code openhusky-cluster-jdbc} modules
 * are present on the classpath.
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        before = {
                OpenHuskyAutoConfiguration.class,
                OpenHuskyAgUiAutoConfiguration.class,
                OpenHuskyAgUiMvcAutoConfiguration.class
        }
)
@ConditionalOnClass(DataSource.class)
@Conditional(OpenHuskyClusterAutoConfiguration.JdbcClusterEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyClusterAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(JdbcSessionStore.class)
    static class JdbcSessionStoreConfiguration {

        @Bean
        @ConditionalOnMissingBean(SessionStore.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcSessionStore openHuskyJdbcSessionStore(
                DataSource dataSource,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcSessionStore.Builder builder = JdbcSessionStore.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            return builder.build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({JdbcSessionLeaseManager.class, JdbcRunControlPlane.class})
    static class JdbcClusterCoordinationConfiguration {

        @Bean
        @ConditionalOnMissingBean(SessionLeaseManager.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcSessionLeaseManager openHuskyJdbcSessionLeaseManager(
                DataSource dataSource,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcSessionLeaseManager.Builder builder = JdbcSessionLeaseManager.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            return builder.build();
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(RunControlPlane.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcRunControlPlane openHuskyJdbcRunControlPlane(
                DataSource dataSource,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcRunControlPlane.Builder builder = JdbcRunControlPlane.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            if (cluster.getControlPollInterval() != null) {
                builder.pollInterval(cluster.getControlPollInterval());
            }
            return builder.build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({EventStreamLog.class, JdbcEventStreamLog.class})
    static class JdbcEventStreamConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(EventStreamLog.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcEventStreamLog openHuskyJdbcEventStreamLog(
                DataSource dataSource,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcEventStreamLog.Builder builder = JdbcEventStreamLog.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            if (cluster.getEventStreamPollInterval() != null) {
                builder.pollInterval(cluster.getEventStreamPollInterval());
            }
            return builder.build();
        }
    }

    static final class JdbcClusterEnabledCondition extends AllNestedConditions {

        JdbcClusterEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.cluster", name = "mode", havingValue = "jdbc")
        static class JdbcModeSelected {}
    }
}
