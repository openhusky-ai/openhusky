package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.SqlDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenHuskyJdbcSessionAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyJdbcSessionAutoConfiguration.class,
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    private static DataSource newH2DataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static LlmProvider echoProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"),
                StopReason.END_TURN,
                new TokenUsage(5, 2, 0, 0),
                "gpt-4.1"
        );
    }

    @Test
    void standaloneJdbcSessionStoreActivatesWithoutClusterModeAndHonorsCustomSqlDialect() {
        DataSource ds = newH2DataSource("standalone_jdbc");
        SqlDialect customDialect = new SqlDialect() {
            @Override public String name() { return "custom-h2-pg"; }
            @Override public boolean matches(String product, String url) { return true; }
            @Override public String identityPrimaryKeySql() { return JdbcDialect.POSTGRESQL.identityPrimaryKeySql(); }
            @Override public String textTypeSql() { return JdbcDialect.POSTGRESQL.textTypeSql(); }
            @Override public String timestampTypeSql() { return JdbcDialect.POSTGRESQL.timestampTypeSql(); }
            @Override public boolean supportsCreateIndexIfNotExists() { return true; }
            @Override public boolean isDuplicateKeyException(SQLException e) { return JdbcDialect.isDuplicateKey(e); }
        };

        contextRunner
                .withPropertyValues(
                        "openhusky.session.store=jdbc",
                        "openhusky.session.jdbc.schema-auto-init=true",
                        "openhusky.session.jdbc.table-prefix=single_"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(SqlDialect.class, () -> customDialect)
                .withBean(LlmProvider.class, OpenHuskyJdbcSessionAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(JdbcSessionStore.class);
                    assertThat(context).doesNotHaveBean(SessionLeaseManager.class);
                    assertThat(context).doesNotHaveBean(RunControlPlane.class);

                    JdbcSessionStore store = context.getBean(JdbcSessionStore.class);
                    assertThat(store.tablePrefix()).isEqualTo("single_");
                    assertThat(store.sqlDialect()).isSameAs(customDialect);

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.sessionStore()).isSameAs(store);
                    assertThat(runtime.openSession("s-standalone", Principal.anonymous())
                            .prompt("hello").finalText()).isEqualTo("ok");
                    assertThat(store.getHeader("s-standalone")).isPresent();
                });
    }

    @Test
    void clusterModeJdbcReusesSingleJdbcSessionStoreAndHonorsClusterFallbacks() {
        DataSource ds = newH2DataSource("cluster_reuse");
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.table-prefix=cl_"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyJdbcSessionAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(SessionStore.class)).hasSize(1);
                    JdbcSessionStore store = context.getBean(JdbcSessionStore.class);
                    assertThat(store.tablePrefix()).isEqualTo("cl_");
                    store.append("cl-s1", new SessionEntry.MessageEntry(
                            "e1", null, Instant.now(), Message.UserMessage.of("hi")));
                    assertThat(store.getHeader("cl-s1")).isPresent();
                });
    }

    @Test
    void failsFastWhenSessionStoreJdbcConfiguredWithoutModuleOrDataSource() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(JdbcSessionStore.class))
                .withPropertyValues("openhusky.session.store=jdbc")
                .withBean(LlmProvider.class, OpenHuskyJdbcSessionAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("openhusky-session-jdbc");
                });
    }
}
