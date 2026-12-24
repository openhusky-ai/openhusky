package dev.openhusky.spring;

import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.Message;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.redis.RedisClientConfig;
import dev.openhusky.cluster.redis.agui.RedisEventStreamLog;
import dev.openhusky.cluster.redis.jdbc.JdbcRedisOverlay;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("live")
class RedisAgUiMvcLiveTest {
    @Test
    void missingHistoryAndUnavailableBackendRespectCallerAndTurnIdentity() throws Exception {
        String uri = System.getenv("REDIS_URL");
        assumeTrue(uri != null && !uri.isBlank());
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var owner = Principal.of("owner", "acme");
        try (var jdbc = JdbcCluster.builder(ds).schemaAutoInit(true).build();
             var overlay = JdbcRedisOverlay.wrap(jdbc, RedisClientConfig.uri(uri))
                     .keyPrefix("mvc-" + UUID.randomUUID() + ":").build();
             var runtime = AgentRuntime.builder().infrastructure(overlay.durableInfrastructure())
                     .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED).build();
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).workerEnabled(false).build();
             var log = RedisEventStreamLog.from(overlay)) {
            runtime.sessionStore().create(SessionHeader.builder("s").principalId("owner").tenantId("acme").build());
            runtime.sessionStore().append("s", new SessionEntry.MessageEntry("e", null, Instant.now(),
                    Message.UserMessage.of("committed")));
            var store = worker.turnStore();
            store.submit(owner, runtime.sessionAccessPolicy(), TurnSubmission.builder("s", "hi").turnId("t").build(),
                    TurnQuotas.unlimited(), null);
            var attempt = store.claimNextRunnable("worker", Duration.ofSeconds(30), null).orElseThrow();
            store.markTerminal("t", attempt.ownership(), TurnStatus.COMPLETED, attempt.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "done", null, null, null);
            try (var runner = AgUiRunner.builder(runtime).durableTurnRuntime(worker).eventStreamLog(log).build()) {
                var controller = new OpenHuskyAgUiMvcController(runner,
                        request -> request.getHeader("other") == null ? owner : Principal.of("other", "other"),
                        new OpenHuskyProperties(), null);
                var mvc = MockMvcBuilders.standaloneSetup(controller)
                        .addPlaceholderValue("openhusky.agui.mvc.base-path", "/agui").build();
                mvc.perform(get("/agui/runs/absent/stream")).andExpect(status().isNotFound());
                for (String code : new String[]{"STREAM_INCOMPLETE", "STREAM_BACKEND_UNAVAILABLE"}) {
                    for (String path : new String[]{"/agui/runs/t/stream", "/agui/turns/t/events"}) {
                        mvc.perform(get(path).header("other", "1")).andExpect(status().isForbidden());
                        for (int cursor : new int[]{0, 1, 3}) {
                            var pending = mvc.perform(get(path).header("Last-Event-ID", cursor)).andReturn();
                            pending.getAsyncResult(5000);
                            var response = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk())
                                    .andReturn().getResponse();
                            assertThat(response.getContentAsString()).contains("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT",
                                    "committed", code).doesNotContain("RUN_FINISHED");
                        }
                    }
                    overlay.connectionProvider().close();
                }
                mvc.perform(get("/agui/runs/absent/stream")).andExpect(status().isServiceUnavailable());
            }
        }
    }
}
