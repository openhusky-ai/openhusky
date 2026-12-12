package dev.openhusky.spring;

import dev.openhusky.cluster.jdbc.JdbcArtifactStore;
import dev.openhusky.cluster.jdbc.JdbcMemoryStore;
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.memory.MemoryStore;
import dev.openhusky.session.jdbc.SqlDialect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;

/**
 * Optional Spring Boot auto-configuration wiring {@link JdbcArtifactStore} and
 * {@link JdbcMemoryStore} when opted in via {@code openhusky.artifact.store=jdbc}
 * or {@code openhusky.memory.store=jdbc} and a {@link DataSource} + {@code openhusky-cluster-jdbc}
 * are available on the classpath.
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        after = {
                OpenHuskyJdbcSessionAutoConfiguration.class,
                OpenHuskyClusterAutoConfiguration.class
        },
        before = OpenHuskyAutoConfiguration.class
)
@ConditionalOnClass({DataSource.class, JdbcArtifactStore.class, JdbcMemoryStore.class})
@ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyJdbcArtifactMemoryAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(ArtifactStore.class)
    @ConditionalOnSingleCandidate(DataSource.class)
    @ConditionalOnProperty(prefix = "openhusky.artifact", name = "store", havingValue = "jdbc")
    public JdbcArtifactStore openHuskyJdbcArtifactStore(
            DataSource dataSource,
            OpenHuskyProperties properties,
            ObjectProvider<SqlDialect> sqlDialectProvider
    ) {
        OpenHuskyProperties.Artifact artifact = properties.getArtifact();
        OpenHuskyProperties.Cluster cluster = properties.getCluster();
        boolean schemaAutoInit = resolveSchemaAutoInit(artifact.getJdbc().getSchemaAutoInit(), cluster);
        String tablePrefix = resolveTablePrefix(artifact.getJdbc().getTablePrefix(), cluster);

        JdbcArtifactStore.Builder builder = JdbcArtifactStore.builder(dataSource)
                .schemaAutoInit(schemaAutoInit)
                .maxObjectBytes(artifact.getMaxObjectBytes());
        if (tablePrefix != null) {
            builder.tablePrefix(tablePrefix);
        }
        SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                sqlDialectProvider, SqlDialect.class,
                "Mark the intended SqlDialect bean @Primary or remove the duplicate SqlDialect bean.");
        if (dialect != null) {
            builder.dialect(dialect);
        }
        return builder.build();
    }

    @Bean
    @ConditionalOnMissingBean(MemoryStore.class)
    @ConditionalOnSingleCandidate(DataSource.class)
    @ConditionalOnProperty(prefix = "openhusky.memory", name = "store", havingValue = "jdbc")
    public JdbcMemoryStore openHuskyJdbcMemoryStore(
            DataSource dataSource,
            OpenHuskyProperties properties,
            ObjectProvider<SqlDialect> sqlDialectProvider
    ) {
        OpenHuskyProperties.Memory memory = properties.getMemory();
        OpenHuskyProperties.Cluster cluster = properties.getCluster();
        boolean schemaAutoInit = resolveSchemaAutoInit(memory.getJdbc().getSchemaAutoInit(), cluster);
        String tablePrefix = resolveTablePrefix(memory.getJdbc().getTablePrefix(), cluster);

        JdbcMemoryStore.Builder builder = JdbcMemoryStore.builder(dataSource)
                .schemaAutoInit(schemaAutoInit);
        if (tablePrefix != null) {
            builder.tablePrefix(tablePrefix);
        }
        SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                sqlDialectProvider, SqlDialect.class,
                "Mark the intended SqlDialect bean @Primary or remove the duplicate SqlDialect bean.");
        if (dialect != null) {
            builder.dialect(dialect);
        }
        return builder.build();
    }

    private static boolean resolveSchemaAutoInit(Boolean override, OpenHuskyProperties.Cluster cluster) {
        if (override != null) {
            return override;
        }
        return cluster.getMode() == OpenHuskyProperties.Cluster.Mode.JDBC && cluster.isSchemaAutoInit();
    }

    private static String resolveTablePrefix(String override, OpenHuskyProperties.Cluster cluster) {
        if (override != null && !override.isBlank()) {
            return override.trim();
        }
        if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
            return cluster.getTablePrefix().trim();
        }
        return null;
    }
}
