package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.model.*;
import dev.openhusky.core.cluster.RunControlPlane.Command.Inject;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JdbcScheduleWindowTest {
    private final AtomicInteger queries = new AtomicInteger();
    private final AtomicInteger rows = new AtomicInteger();

    private <T> T count(Class<T> type, T delegate) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            Object value;
            try {
                value = method.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (value instanceof Connection connection) return count(Connection.class, connection);
            if (value instanceof PreparedStatement statement) return count(PreparedStatement.class, statement);
            if (method.getName().equals("executeQuery")) {
                queries.incrementAndGet();
                return count(ResultSet.class, (ResultSet) value);
            }
            if (method.getName().equals("next") && Boolean.TRUE.equals(value)) rows.incrementAndGet();
            return value;
        }));
    }

    private record Cost(int window, int queries, int rows) {}

    @Test
    void compactedRetryCostIsIndependentOfOldAndAbandonedEntries() {
        Cost small = measure(2, 2);
        assertTrue(small.queries() > 0 && small.rows() >= small.window());
        assertEquals(small, measure(100, 2));
        assertEquals(small, measure(2, 100));
    }

    private Cost measure(int history, int side) {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "schedule_window");
        var store = JdbcSessionStore.builder(count(DataSource.class, ds)).schemaAutoInit(true).build();
        var principal = Principal.of("user");
        store.create(SessionHeader.builder("s").principalId(principal.id()).build());
        for (int i = 0; i < history + side; i++) {
            String id = "entry-" + i;
            store.appendToLeaf("s", parent -> new SessionEntry.MessageEntry(id, parent, Instant.now(),
                    Message.UserMessage.of("old")));
        }
        store.setLeaf("s", "entry-" + (history - 1));
        var calls = new AtomicInteger();
        try (var runtime = AgentRuntime.builder().sessionStore(store).model(ModelSpec.custom("local", 64000, 512))
                .contextStrategy(ContextPipeline.builder().protectedTailMessages(2).keepRecentTokens(0)
                        .compactor(req -> new ContextPipeline.CompactionOutcome("summary", List.of())).build())
                .provider((req, signal, sink) -> {
                    calls.incrementAndGet();
                    return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "local");
                }).build()) {
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED,
                    runtime.deliverInjectAsync("s", principal, schedule(0), true).join().status());
            var session = runtime.openSession("s", principal);
            session.prompt("tail");
            assertTrue(session.compactNow());
            int window = store.loadActiveWindow("s").orElseThrow().entries().size();
            queries.set(0);
            rows.set(0);
            assertEquals(WakeupOutcome.Status.DELIVERED_TO_ACTIVE,
                    runtime.deliverInjectAsync("s", principal, schedule(1), true).join().status());
            assertEquals(2, calls.get());
            return new Cost(window, queries.get(), rows.get());
        }
    }

    private static Inject schedule(int attempt) {
        return new Inject("sched:daily:1:a" + attempt, "s", "daily", "SCHEDULE",
                Map.of("scheduleId", "daily", "fireCount", 1), false, "user", Instant.now());
    }
}
