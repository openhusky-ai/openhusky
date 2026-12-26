package dev.openhusky.spring;

import dev.openhusky.a2a.server.A2aTaskStore;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.cluster.jdbc.JdbcApprovalStore;
import dev.openhusky.cluster.jdbc.JdbcBackgroundTaskStore;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.JdbcToolExecutionJournal;
import dev.openhusky.cluster.jdbc.JdbcTurnStore;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import dev.openhusky.core.subagent.BackgroundTaskStore;
import dev.openhusky.session.jdbc.JdbcFencingGuard;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.SqlDialect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Optional Spring Boot auto-configuration wiring JDBC-backed cluster beans for stateless
 * multi-pod deployments ({@code openhusky.cluster.mode=jdbc}) when a {@link DataSource} bean
 * and the optional {@code openhusky-session-jdbc} / {@code openhusky-cluster-jdbc} modules
 * are present on the classpath.
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        after = OpenHuskyJdbcSessionAutoConfiguration.class,
        before = {
                OpenHuskyAutoConfiguration.class,
                OpenHuskyAgUiAutoConfiguration.class,
                OpenHuskyAgUiMvcAutoConfiguration.class,
                OpenHuskyA2aAutoConfiguration.class,
                OpenHuskyA2aMvcAutoConfiguration.class
        }
)
@Import(OpenHuskyJdbcSessionAutoConfiguration.class)
@ConditionalOnClass(DataSource.class)
@Conditional(OpenHuskyClusterAutoConfiguration.JdbcClusterEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyClusterAutoConfiguration {

    private static final String SQL_DIALECT_HINT =
            "Mark the intended SqlDialect bean @Primary or remove the duplicate SqlDialect bean.";

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({JdbcSessionLeaseManager.class, JdbcRunControlPlane.class, JdbcFencingGuard.class})
    static class JdbcClusterCoordinationConfiguration {

        @Configuration(proxyBeanMethods = false)
        static class JdbcSessionLeaseConfiguration {

            @Bean
            @ConditionalOnMissingBean(SessionLeaseManager.class)
            @ConditionalOnSingleCandidate(DataSource.class)
            public JdbcSessionLeaseManager openHuskyJdbcSessionLeaseManager(
                    DataSource dataSource,
                    OpenHuskyProperties properties,
                    ObjectProvider<SqlDialect> sqlDialectProvider
            ) {
                OpenHuskyProperties.Cluster cluster = properties.getCluster();
                OpenHuskyProperties.Session.Jdbc sessionJdbc = properties.getSession().getJdbc();
                JdbcSessionLeaseManager.Builder builder = JdbcSessionLeaseManager.builder(dataSource)
                        .schemaAutoInit(cluster.isSchemaAutoInit());
                if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                    builder.tablePrefix(cluster.getTablePrefix().trim());
                }
                if (sessionJdbc.getTablePrefix() != null && !sessionJdbc.getTablePrefix().isBlank()) {
                    builder.sessionTablePrefix(sessionJdbc.getTablePrefix().trim());
                } else if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                    builder.sessionTablePrefix(cluster.getTablePrefix().trim());
                }
                SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                        sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
                if (dialect != null) {
                    builder.dialect(dialect);
                }
                return builder.build();
            }
        }

        @Bean
        @ConditionalOnBean(JdbcSessionLeaseManager.class)
        @ConditionalOnMissingBean(JdbcFencingGuard.class)
        public JdbcFencingGuard openHuskyJdbcFencingGuard(JdbcSessionLeaseManager leaseManager) {
            return leaseManager.fencingGuard();
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(RunControlPlane.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcRunControlPlane openHuskyJdbcRunControlPlane(
                DataSource dataSource,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider,
                ObjectProvider<JdbcApprovalStore> approvalStoreProvider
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
            if (cluster.getPgNotifyChannel() != null && !cluster.getPgNotifyChannel().isBlank()) {
                builder.pgNotifyChannel(cluster.getPgNotifyChannel().trim());
                builder.pgListenConnectionSupplier(() -> openPgListenConnection(dataSource));
            }
            if (cluster.getPgFallbackPollInterval() != null) {
                builder.pgFallbackPollInterval(cluster.getPgFallbackPollInterval());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            JdbcApprovalStore approvalStore = approvalStoreProvider.getIfUnique();
            if (approvalStore != null) {
                builder.approvalStore(approvalStore);
            }
            return builder.build();
        }

        @Bean
        @ConditionalOnMissingBean(TurnWakeupChannel.class)
        @ConditionalOnBean(JdbcRunControlPlane.class)
        @ConditionalOnProperty(prefix = "openhusky.cluster", name = "pg-notify-channel")
        public TurnWakeupChannel openHuskyJdbcTurnWakeupChannel(JdbcRunControlPlane controlPlane) {
            return controlPlane.turnWakeupChannel().orElseGet(TurnWakeupChannel::noop);
        }

        @Bean
        @ConditionalOnMissingBean(ScheduleWakeupChannel.class)
        @ConditionalOnBean(JdbcRunControlPlane.class)
        @Conditional(PgScheduleNotifyCondition.class)
        public ScheduleWakeupChannel openHuskyJdbcScheduleWakeupChannel(JdbcRunControlPlane controlPlane) {
            return controlPlane.scheduleWakeupChannel().orElseGet(ScheduleWakeupChannel::noop);
        }

        private static Connection openPgListenConnection(DataSource dataSource) {
            try {
                return dataSource.getConnection();
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to open PostgreSQL LISTEN connection", ex);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({JdbcApprovalStore.class, JdbcTurnStore.class, JdbcToolExecutionJournal.class, JdbcSessionStore.class})
    @ConditionalOnProperty(prefix = "openhusky.durable", name = "enabled", havingValue = "true")
    static class JdbcDurableStoreConfiguration {

        @Bean
        @ConditionalOnMissingBean(ApprovalStore.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcApprovalStore openHuskyJdbcApprovalStore(
                DataSource dataSource,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcApprovalStore.Builder builder = JdbcApprovalStore.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            return builder.build();
        }

        @Bean
        @ConditionalOnMissingBean(TurnStore.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcTurnStore openHuskyJdbcTurnStore(
                DataSource dataSource,
                JdbcSessionLeaseManager leaseManager,
                JdbcApprovalStore approvalStore,
                JdbcSessionStore sessionStore,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider,
                ObjectProvider<TurnWakeupChannel> wakeupChannelProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcTurnStore.Builder builder = JdbcTurnStore.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit())
                    .interactionsEnabled(properties.getDurable().getInteractions().isEnabled())
                    .leaseManager(leaseManager)
                    .approvalStore(approvalStore)
                    .sessionStore(sessionStore);
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            TurnWakeupChannel wakeupChannel = SpringBeanResolution.resolveOptionalUnique(
                    wakeupChannelProvider, TurnWakeupChannel.class,
                    "Mark the intended TurnWakeupChannel bean @Primary or remove the duplicate bean.");
            if (wakeupChannel != null) {
                builder.wakeupChannel(wakeupChannel);
            }
            return builder.build();
        }

        @Bean
        @ConditionalOnMissingBean(ToolExecutionJournal.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcToolExecutionJournal openHuskyJdbcToolExecutionJournal(
                DataSource dataSource,
                JdbcTurnStore turnStore,
                JdbcSessionStore sessionStore,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcToolExecutionJournal.Builder builder = JdbcToolExecutionJournal.builder(dataSource, turnStore)
                    .schemaAutoInit(cluster.isSchemaAutoInit())
                    .sessionStore(sessionStore);
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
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
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider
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
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            return builder.build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({A2aTaskStore.class, JdbcA2aTaskStore.class})
    static class JdbcA2aTaskStoreConfiguration {

        @Bean
        @ConditionalOnMissingBean(A2aTaskStore.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcA2aTaskStore openHuskyJdbcA2aTaskStore(
                DataSource dataSource,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcA2aTaskStore.Builder builder = JdbcA2aTaskStore.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit())
                    .durableBindingEnabled(properties.getA2a().isDurableEnabled());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            return builder.build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({JdbcBackgroundTaskStore.class, JdbcScheduleStore.class})
    static class JdbcWakeupStoreConfiguration {

        @Bean
        @ConditionalOnMissingBean(BackgroundTaskStore.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcBackgroundTaskStore openHuskyJdbcBackgroundTaskStore(
                DataSource dataSource,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcBackgroundTaskStore.Builder builder = JdbcBackgroundTaskStore.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            return builder.build();
        }

        @Bean
        @ConditionalOnMissingBean(ScheduleStore.class)
        @ConditionalOnSingleCandidate(DataSource.class)
        public JdbcScheduleStore openHuskyJdbcScheduleStore(
                DataSource dataSource,
                OpenHuskyProperties properties,
                ObjectProvider<SqlDialect> sqlDialectProvider,
                ObjectProvider<ScheduleWakeupChannel> scheduleWakeupChannelProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            JdbcScheduleStore.Builder builder = JdbcScheduleStore.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                builder.tablePrefix(cluster.getTablePrefix());
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                builder.dialect(dialect);
            }
            if (properties.getWakeup().isScheduleNotifyEnabled()) {
                ScheduleWakeupChannel wakeupChannel = SpringBeanResolution.resolveOptionalUnique(
                        scheduleWakeupChannelProvider, ScheduleWakeupChannel.class,
                        "Mark the intended ScheduleWakeupChannel bean @Primary or remove the duplicate bean.");
                if (wakeupChannel != null) {
                    builder.wakeupChannel(wakeupChannel);
                }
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

    static final class PgScheduleNotifyCondition extends AllNestedConditions {

        PgScheduleNotifyCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "openhusky.cluster", name = "pg-notify-channel")
        static class PgNotifyConfigured {}

        @ConditionalOnProperty(
                prefix = "openhusky.wakeup",
                name = "schedule-notify-enabled",
                havingValue = "true",
                matchIfMissing = true)
        static class ScheduleNotifyEnabled {}
    }
}
