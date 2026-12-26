package dev.openhusky.cluster.jdbc;

import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JdbcTurnInteractionTest {

    private static JdbcDataSource newH2(String name, String mode) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + ";MODE=" + mode + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "MySQL"})
    void fullInteractionLifecycleFairnessCascadeAndA2aBinding(String h2Mode) throws Exception {
        JdbcDataSource ds = newH2("inter_" + h2Mode + "_" + System.nanoTime(), h2Mode);
        JdbcDialect dialect = "MySQL".equals(h2Mode) ? JdbcDialect.MYSQL : JdbcDialect.POSTGRESQL;
        Instant base = Instant.parse("2026-12-27T00:00:00Z");
        Clock clock = Clock.fixed(base, ZoneOffset.UTC);
        String prefix = "ohx_";

        JdbcSessionLeaseManager lm = JdbcSessionLeaseManager.builder(ds)
                .dialect(dialect).tablePrefix(prefix).clock(clock).schemaAutoInit(true).build();
        JdbcSessionStore ss = JdbcSessionStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).fencingGuard(lm.fencingGuard()).schemaAutoInit(true).build();
        JdbcApprovalStore as = JdbcApprovalStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).clock(clock).schemaAutoInit(true).build();

        // 1. V5 disabled mode does NOT fail when V6 table is absent
        JdbcTurnStore v5Disabled = JdbcTurnStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).leaseManager(lm).sessionStore(ss).approvalStore(as)
                .clock(clock).schemaAutoInit(true).interactionsEnabled(false).build();
        assertFalse(v5Disabled.supportsInteractions());
        assertEquals(0L, v5Disabled.queryMetrics(base).suspendedInteractionCount());

        // 2. Enabling interactions WITHOUT V6 table fails fast!
        assertThrows(IllegalStateException.class, () -> JdbcTurnStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).leaseManager(lm).sessionStore(ss).approvalStore(as)
                .clock(clock).schemaAutoInit(false).interactionsEnabled(true).build());

        // 3. Apply V6 interaction table via schema helper & verify cross-instance recovery
        JdbcClusterSchema.initInteractionTable(ds, dialect, prefix);
        JdbcTurnStore node1 = JdbcTurnStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).leaseManager(lm).sessionStore(ss).approvalStore(as)
                .clock(clock).schemaAutoInit(false).interactionsEnabled(true).build();
        JdbcTurnStore node2 = JdbcTurnStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).leaseManager(lm).sessionStore(ss).approvalStore(as)
                .clock(clock).schemaAutoInit(false).interactionsEnabled(true).build();
        JdbcToolExecutionJournal j1 = JdbcToolExecutionJournal.builder(ds, node1)
                .dialect(dialect).tablePrefix(prefix).sessionStore(ss).clock(clock).build();
        JdbcToolExecutionJournal j2 = JdbcToolExecutionJournal.builder(ds, node2)
                .dialect(dialect).tablePrefix(prefix).sessionStore(ss).clock(clock).build();

        Principal alice = Principal.of("alice", "t1");
        TurnRecord turn = node1.submit(alice, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.builder("s1", "book").build(), TurnQuotas.unlimited(), base);
        ClaimedTurn c1 = node1.claimNextRunnable("n1", Duration.ofSeconds(30), base).orElseThrow();
        ToolInvocationId inv = new ToolInvocationId(turn.turnId(), "asst-1", "call-1");
        node1.parkInteraction(turn.turnId(), c1.ownership(), turn.checkpoint(),
                new InteractionParkSpec("int-1", inv, 1, "book_pickup", null, "{}", "dig",
                        ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                        "{\"o\":\"1\"}", "pickup", "fp", null, base.plus(Duration.ofHours(1))), base);
        assertEquals(1L, node2.queryMetrics(base).suspendedInteractionCount());

        // Exhaust 3 dispatch attempts on Node 1 -> expire -> Node 2 marks UNKNOWN -> ALLOW_RETRY forbidden -> SUPPLY_RESULT
        for (int a = 1; a <= 3; a++) {
            var dc = node1.claimInteractionDispatch("int-1", 3, Duration.ofSeconds(10), base).orElseThrow();
            if (a < 3) {
                node1.recordDispatchUncertain("int-1", dc.claimToken(), "ERR", Duration.ofSeconds(1), base);
                base = base.plusSeconds(2);
            } else {
                assertTrue(dc.finalAttempt());
                assertNull(node2.getInteraction("int-1").orElseThrow().nextDispatchAt());
            }
        }
        Instant expiredAt = base.plus(Duration.ofHours(2));
        List<InteractionRecord> expired = node2.expireDueInteractions(32, expiredAt);
        assertEquals(1, expired.size());
        assertEquals(InteractionState.UNCERTAIN, expired.get(0).state());

        ClaimedTurn c2 = node2.claimNextRunnable("n2", Duration.ofSeconds(30), expiredAt).orElseThrow();
        assertTrue(j2.markWaitingUnknown("s1", c2.ownership(), inv, expiredAt));
        node2.suspend(turn.turnId(), c2.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                c2.turn().checkpoint().toBuilder().phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                        .unknownToolCallId("call-1").build(), expiredAt);

        assertThrows(DurableException.class, () -> j1.reconcile(
                turn.turnId(), inv, ReconciliationResolution.allowRetry("nope"), "op", expiredAt));
        var rec = j2.reconcile(turn.turnId(), inv,
                ReconciliationResolution.supplyResult(JournalResultPayload.okText("A123"), "verified"), "op", expiredAt);
        assertTrue(rec.turnResumed());

        // Complete turn & verify FK ON DELETE CASCADE cleans up turn_interactions even when V5 cleaner deletes turn!
        ClaimedTurn c3 = node2.claimNextRunnable("n2", Duration.ofSeconds(30), expiredAt).orElseThrow();
        node2.markTerminal(turn.turnId(), c3.ownership(), TurnStatus.COMPLETED,
                c3.turn().checkpoint().toBuilder().phase(ContinuationPhase.TERMINAL).build(),
                dev.openhusky.core.runtime.RunTerminationReason.COMPLETED, "done", null, null, expiredAt);
        v5Disabled.purgeTerminalTurns(expiredAt.plusSeconds(60), 100);
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + prefix + "turn_interactions")) {
            rs.next();
            assertEquals(0, rs.getInt(1), "FK ON DELETE CASCADE must delete V6 rows when turn is purged");
        }

        // 4. JdbcA2aTaskStore V2 compatibility & V6 durable binding checks
        JdbcA2aTaskStore v2Store = JdbcA2aTaskStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).clock(clock).schemaAutoInit(true).durableBindingEnabled(false).build();
        assertFalse(v2Store.supportsDurableBinding());
        A2aTask direct = new A2aTask("t-direct", "ctx-d", A2aTaskStatus.of(A2aTaskState.WORKING, null),
                List.of(), List.of(), Map.of());
        v2Store.save(direct, alice);

        JdbcA2aTaskStore v6Store = JdbcA2aTaskStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).clock(clock).schemaAutoInit(true).durableBindingEnabled(true).build();
        assertTrue(v6Store.supportsDurableBinding());
        assertTrue(v6Store.getDurableIncarnation("t-direct").isEmpty());
        A2aTask bound = new A2aTask("t-bound", "ctx-b", A2aTaskStatus.of(A2aTaskState.WORKING, null),
                List.of(), List.of(), Map.of());
        v6Store.saveDurableBinding(bound, alice, "inc-1");
        assertEquals("inc-1", v6Store.getDurableIncarnation("t-bound").orElseThrow());
        assertThrows(IllegalStateException.class, () -> v6Store.save(bound, alice));
        assertThrows(IllegalStateException.class, () -> v6Store.saveDurableBinding(bound, alice, "inc-2"));
    }
}
