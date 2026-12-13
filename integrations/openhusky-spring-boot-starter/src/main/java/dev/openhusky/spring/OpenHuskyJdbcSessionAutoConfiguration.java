package dev.openhusky.spring;

import dev.openhusky.session.SessionStore;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcFencingGuard;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.SqlDialect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;

/**
 * Standalone Spring Boot auto-configuration for {@link JdbcSessionStore} when
 * {@code openhusky.session.store=jdbc} OR {@code openhusky.cluster.mode=jdbc}.
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        before = {
                OpenHuskyClusterAutoConfiguration.class,
                OpenHuskyAutoConfiguration.class
        }
)
@ConditionalOnClass({DataSource.class, JdbcSessionStore.class})
@Conditional(OpenHuskyJdbcSessionAutoConfiguration.JdbcSessionEnabledCondition.class)
@Import(OpenHuskyInfrastructureConfiguration.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyJdbcSessionAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(SessionStore.class)
    @ConditionalOnSingleCandidate(DataSource.class)
    public JdbcSessionStore openHuskyJdbcSessionStore(
            DataSource dataSource,
            OpenHuskyProperties properties,
            ObjectProvider<SqlDialect> sqlDialectProvider,
            ObjectProvider<JdbcFencingGuard> fencingGuardProvider
    ) {
        OpenHuskyProperties.Session.Jdbc jdbc = properties.getSession().getJdbc();
        OpenHuskyProperties.Cluster cluster = properties.getCluster();

        boolean schemaAutoInit = jdbc.getSchemaAutoInit() != null
                ? jdbc.getSchemaAutoInit()
                : (cluster.getMode() == OpenHuskyProperties.Cluster.Mode.JDBC && cluster.isSchemaAutoInit());

        String tablePrefix = null;
        if (jdbc.getTablePrefix() != null && !jdbc.getTablePrefix().isBlank()) {
            tablePrefix = jdbc.getTablePrefix().trim();
        } else if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
            tablePrefix = cluster.getTablePrefix().trim();
        }

        JdbcSessionStore.Builder builder = JdbcSessionStore.builder(dataSource)
                .schemaAutoInit(schemaAutoInit);
        if (tablePrefix != null) {
            builder.tablePrefix(tablePrefix);
        } else {
            builder.tablePrefix(JdbcDialect.DEFAULT_TABLE_PREFIX);
        }
        SqlDialect customDialect = SpringBeanResolution.resolveOptionalUnique(
                sqlDialectProvider, SqlDialect.class,
                "Mark the intended SqlDialect bean @Primary or remove the duplicate SqlDialect bean.");
        if (customDialect != null) {
            builder.dialect(customDialect);
        }
        JdbcFencingGuard fencingGuard = SpringBeanResolution.resolveOptionalUnique(
                fencingGuardProvider, JdbcFencingGuard.class,
                "Mark the intended JdbcFencingGuard bean @Primary or remove the duplicate JdbcFencingGuard bean.");
        if (fencingGuard != null) {
            builder.fencingGuard(fencingGuard);
        }
        return builder.build();
    }

    static final class JdbcSessionEnabledCondition extends AllNestedConditions {
        JdbcSessionEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @Conditional(JdbcStoreOrClusterModeCondition.class)
        static class StoreOrClusterSelected {}
    }

    static final class JdbcStoreOrClusterModeCondition extends AnyNestedCondition {
        JdbcStoreOrClusterModeCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky.session", name = "store", havingValue = "jdbc")
        static class SessionStoreJdbc {}

        @ConditionalOnProperty(prefix = "openhusky.cluster", name = "mode", havingValue = "jdbc")
        static class ClusterModeJdbc {}
    }
}
