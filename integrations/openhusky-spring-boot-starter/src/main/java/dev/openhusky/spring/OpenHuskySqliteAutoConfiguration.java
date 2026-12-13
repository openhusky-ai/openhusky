package dev.openhusky.spring;

import dev.openhusky.session.SessionStore;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Import;

import java.nio.file.Path;

/**
 * Optional Spring Boot auto-configuration for {@link SqliteSessionStore}
 * when {@code openhusky-session-sqlite} is on the classpath and {@code openhusky.session.store=sqlite}.
 */
@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)
@ConditionalOnClass(SqliteSessionStore.class)
@Conditional(OpenHuskySqliteAutoConfiguration.SqliteEnabledCondition.class)
@Import(OpenHuskyInfrastructureConfiguration.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskySqliteAutoConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(SessionStore.class)
    public SqliteSessionStore openHuskySqliteSessionStore(OpenHuskyProperties properties) {
        String path = properties.getSession().getPath();
        if (path == null || path.isBlank()) {
            throw new IllegalStateException(
                    "openhusky.session.path must be configured when openhusky.session.store=sqlite");
        }
        return SqliteSessionStore.open(Path.of(path.trim()));
    }

    static final class SqliteEnabledCondition extends AllNestedConditions {
        SqliteEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.session", name = "store", havingValue = "sqlite")
        static class SqliteStoreSelected {}
    }
}
