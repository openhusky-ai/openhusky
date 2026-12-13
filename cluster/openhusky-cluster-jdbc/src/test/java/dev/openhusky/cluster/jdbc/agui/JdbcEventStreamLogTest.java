package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.JsonPatchOp;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class JdbcEventStreamLogTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static DataSource createDataSource(JdbcDialect mode, String prefix) {
        String dbName = prefix + "_" + mode.name().toLowerCase() + "_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        if (mode == JdbcDialect.POSTGRESQL) {
            ds.setURL("jdbc:h2:mem:" + dbName
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        } else {
            ds.setURL("jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        }
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void roundTripsAllTwentyOneAgUiEventSubtypes(JdbcDialect mode) {
        DataSource ds = createDataSource(mode, "evt_roundtrip");
        try (JdbcEventStreamLog log = JdbcEventStreamLog.builder(ds)
                .schemaAutoInit(true)
                .build()) {

            String runId = "run-all-21";
            List<AgUiEvent> all = List.of(
                    new AgUiEvent.RunStarted("t1", runId, 1L, Map.of("k", "v")),
                    new AgUiEvent.StepStarted("step-1", 2L, Map.of()),
                    new AgUiEvent.ReasoningStart("r1", 3L, Map.of()),
                    new AgUiEvent.ReasoningMessageStart("r1", "reasoning", 4L, Map.of()),
                    new AgUiEvent.ReasoningMessageContent("r1", "thinking...", 5L, Map.of()),
                    new AgUiEvent.ReasoningMessageEnd("r1", 6L, Map.of()),
                    new AgUiEvent.ReasoningEnd("r1", 7L, Map.of()),
                    new AgUiEvent.TextMessageStart("m1", "assistant", 8L, Map.of()),
                    new AgUiEvent.TextMessageContent("m1", "hello", 9L, Map.of()),
                    new AgUiEvent.TextMessageEnd("m1", 10L, Map.of()),
                    new AgUiEvent.ToolCallStart("tc1", "refund", "m1", 11L, Map.of()),
                    new AgUiEvent.ToolCallArgs("tc1", "{\"a\":1}", 12L, Map.of()),
                    new AgUiEvent.ToolCallEnd("tc1", 13L, Map.of()),
                    new AgUiEvent.ToolCallResult("tm1", "tc1", "ok", "tool", 14L, Map.of()),
                    new AgUiEvent.StateSnapshot(Map.of("cart", Map.of("qty", 2)), 15L, Map.of()),
                    new AgUiEvent.StateDelta(List.of(JsonPatchOp.replace("/cart/qty", 3), JsonPatchOp.remove("/old")), 16L, Map.of()),
                    new AgUiEvent.MessagesSnapshot(List.of(Map.of("role", "user", "content", "hi")), 17L, Map.of()),
                    new AgUiEvent.Custom("openhusky:approval_requested", Map.of("approvalId", "ap-1"), 18L, Map.of()),
                    new AgUiEvent.StepFinished("step-1", 19L, Map.of()),
                    new AgUiEvent.RunError("oops", "ERR_1", 20L, Map.of()),
                    new AgUiEvent.RunFinished("t1", runId, "success", "done", Map.of("totalTokens", 42), 21L, Map.of("terminationReason", "COMPLETED"))
            );

            for (int i = 0; i < all.size(); i++) {
                assertEquals(i + 1L, log.append(runId, all.get(i)));
            }

            List<EventStreamLog.SequencedEvent> loaded = log.readAfter(runId, 0L, 100);
            assertEquals(all.size(), loaded.size());
            for (int i = 0; i < all.size(); i++) {
                assertEquals(i + 1L, loaded.get(i).sequenceId());
                assertEquals(all.get(i).type(), loaded.get(i).event().type());
                assertEquals(all.get(i), loaded.get(i).event());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void boundedTrimmingHasCursorRetentionTtlAndCrossInstanceSubscribe(JdbcDialect mode) throws Exception {
        DataSource ds = createDataSource(mode, "evt_cross");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T12:00:00Z"));

        try (JdbcEventStreamLog podA = JdbcEventStreamLog.builder(ds)
                .schemaAutoInit(true)
                .maxEventsPerRun(3)
                .retentionTtl(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(20))
                .clock(clock)
                .build();
             JdbcEventStreamLog podB = JdbcEventStreamLog.builder(ds)
                     .schemaAutoInit(true)
                     .maxEventsPerRun(3)
                     .retentionTtl(Duration.ofSeconds(30))
                     .pollInterval(Duration.ofMillis(20))
                     .clock(clock)
                     .build()) {

            String runId = "run-cross-1";
            podA.registerRunThread(runId, "thread-cross-1");
            assertEquals(Optional.of("thread-cross-1"), podB.threadIdForRun(runId));
            assertEquals(Optional.of(runId), podB.activeRunIdForThread("thread-cross-1"));
            assertFalse(podB.hasCursor(runId, 0L));

            // Pod B subscribes BEFORE Pod A appends events
            List<EventStreamLog.SequencedEvent> receivedOnB = new CopyOnWriteArrayList<>();
            CountDownLatch gotFive = new CountDownLatch(5);
            CountDownLatch terminalOnB = new CountDownLatch(1);

            try (AutoCloseable sub = podB.subscribe(runId, se -> {
                     receivedOnB.add(se);
                     gotFive.countDown();
                 });
                 AutoCloseable termSub = podB.onTerminal(runId, terminalOnB::countDown)) {

                assertEquals(1L, podA.append(runId, new AgUiEvent.RunStarted("thread-cross-1", runId, 1L, Map.of())));
                assertEquals(2L, podA.append(runId, new AgUiEvent.TextMessageContent("m1", "a", 2L, Map.of())));
                assertEquals(3L, podA.append(runId, new AgUiEvent.TextMessageContent("m1", "b", 3L, Map.of())));
                // Wait briefly so poller can see early events, or append 4 and 5 (which triggers trimming of 1..2)
                assertTrue(podB.hasCursor(runId, 0L));
                assertTrue(podB.hasCursor(runId, 3L));
                assertFalse(podB.hasCursor(runId, 4L));

                // Wait for 1..3 to arrive before trimming them so we verify live delivery of all 5
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (receivedOnB.size() < 3 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }

                assertEquals(4L, podA.append(runId, new AgUiEvent.TextMessageContent("m1", "c", 4L, Map.of())));
                assertEquals(5L, podA.append(runId, new AgUiEvent.RunFinished("thread-cross-1", runId, "success", null, Map.of(), 5L, Map.of())));
                podA.markTerminal(runId);

                assertTrue(gotFive.await(3, TimeUnit.SECONDS), "Pod B must receive all 5 live events; got: " + receivedOnB.size());
                assertTrue(terminalOnB.await(3, TimeUnit.SECONDS), "Pod B must receive terminal notification");
                assertEquals(List.of(1L, 2L, 3L, 4L, 5L),
                        receivedOnB.stream().map(EventStreamLog.SequencedEvent::sequenceId).toList());
            }

            // Trimming bounds: maxEventsPerRun=3 -> seq 1..2 trimmed; cursor 2..5 valid, cursor 0..1 invalid
            assertFalse(podB.hasCursor(runId, 0L));
            assertFalse(podB.hasCursor(runId, 1L));
            assertTrue(podB.hasCursor(runId, 2L));
            assertTrue(podB.hasCursor(runId, 5L));
            assertFalse(podB.hasCursor(runId, 6L));
            assertEquals(List.of(3L, 4L, 5L),
                    podB.readAfter(runId, 2L, 10).stream().map(EventStreamLog.SequencedEvent::sequenceId).toList());
            assertTrue(podB.isTerminal(runId));
            assertEquals(Optional.empty(), podB.activeRunIdForThread("thread-cross-1"));

            // Advance past retention TTL -> expires and prunes cleanly
            clock.advance(Duration.ofSeconds(31));
            assertFalse(podB.hasCursor(runId, 2L));
            assertFalse(podB.isTerminal(runId));
            assertTrue(podB.readAfter(runId, 2L, 10).isEmpty());
            assertEquals(1, podA.pruneExpired());
            assertEquals(0, podA.pruneExpired());
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void readAfterWithTerminalShortCircuitsWhenLastSeqUnchangedAndDetectsTerminalInSingleRead(JdbcDialect mode) {
        DataSource rawDs = createDataSource(mode, "evt_poll_opt");
        AtomicInteger connectionCheckouts = new AtomicInteger();
        AtomicInteger streamMetaSelects = new AtomicInteger();
        AtomicInteger runEventsSelects = new AtomicInteger();
        DataSource countingDs = wrapCountingDataSource(rawDs, connectionCheckouts, streamMetaSelects, runEventsSelects, () -> {});

        try (JdbcEventStreamLog log = JdbcEventStreamLog.builder(countingDs)
                .dialect(mode)
                .schemaAutoInit(true)
                .build()) {

            String runId = "run-poll-opt";
            log.append(runId, new AgUiEvent.RunStarted("t1", runId, 1L, Map.of()));
            log.append(runId, new AgUiEvent.TextMessageContent("m1", "hi", 2L, Map.of()));

            // 1. lastSeq == afterSeq (2 <= 2): must short-circuit run_events SELECT in 1 connection checkout!
            connectionCheckouts.set(0);
            streamMetaSelects.set(0);
            runEventsSelects.set(0);
            JdbcEventStreamLog.PollResult idle = log.readAfterWithTerminal(runId, 2L, 100);
            assertTrue(idle.events().isEmpty());
            assertFalse(idle.terminal());
            assertEquals(1, connectionCheckouts.get(), "Must check out exactly 1 connection");
            assertEquals(1, streamMetaSelects.get(), "Must read run_streams once");
            assertEquals(0, runEventsSelects.get(), "Must short-circuit run_events SELECT when lastSeq <= afterSeq");

            // 2. Mark terminal: detects terminal in 1 read with 0 run_events SELECTs!
            log.markTerminal(runId);
            connectionCheckouts.set(0);
            streamMetaSelects.set(0);
            runEventsSelects.set(0);
            JdbcEventStreamLog.PollResult termIdle = log.readAfterWithTerminal(runId, 2L, 100);
            assertTrue(termIdle.events().isEmpty());
            assertTrue(termIdle.terminal());
            assertEquals(1, connectionCheckouts.get());
            assertEquals(1, streamMetaSelects.get());
            assertEquals(0, runEventsSelects.get());

            // 3. Reading with new events available fetches both events and terminal flag in 1 connection checkout
            connectionCheckouts.set(0);
            streamMetaSelects.set(0);
            runEventsSelects.set(0);
            JdbcEventStreamLog.PollResult catchUp = log.readAfterWithTerminal(runId, 0L, 100);
            assertEquals(2, catchUp.events().size());
            assertTrue(catchUp.terminal());
            assertEquals(1, connectionCheckouts.get(), "Must fetch events + terminal in 1 connection checkout");
            assertEquals(1, streamMetaSelects.get());
            assertEquals(1, runEventsSelects.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void pollCannotPairOldMetadataWithReusedRunPayload(JdbcDialect mode) {
        var ds = createDataSource(mode, "poll_reuse");
        try (var writer = JdbcEventStreamLog.builder(ds).dialect(mode).schemaAutoInit(true).build()) {
            writer.claimWriterGeneration("t", "s", 1, "old");
            writer.appendFenced("t", 1, "old", new AgUiEvent.TextMessageContent("m", "old", 1, Map.of()), null);
            var readerDs = wrapCountingDataSource(ds, new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), () -> {
                writer.purgeIncarnation("t", "old");
                writer.claimWriterGeneration("t", "s", 1, "new");
                writer.appendFenced("t", 1, "new", new AgUiEvent.TextMessageContent("m", "private", 2, Map.of()), null);
            });
            try (var reader = JdbcEventStreamLog.builder(readerDs).dialect(mode).build()) {
                assertTrue(reader.readAfterWithTerminal("t", 0, 10).events().isEmpty());
                assertEquals("new", writer.streamMetadata("t").orElseThrow().incarnation());
                assertTrue(writer.readAfter("t", new EventStreamLog.StreamIdentity("s", "old"), 0, 10).isEmpty());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void newStreamsRemoveOrphanFramesBeforeAllocatingSequenceOne(JdbcDialect mode) throws SQLException {
        var ds = createDataSource(mode, "orphan");
        try (var log = JdbcEventStreamLog.builder(ds).dialect(mode).schemaAutoInit(true).build();
             var conn = ds.getConnection();
             var sql = conn.createStatement()) {
            for (String id : List.of("register", "claim", "append")) {
                log.append(id, new AgUiEvent.RunStarted("alice", id, 1, Map.of()));
            }
            sql.executeUpdate("DELETE FROM openhusky_run_streams");
            log.registerRunThread("register", "bob", "new");
            log.claimWriterGeneration("claim", "bob", 1, "new");
            assertAll(
                    () -> assertEquals(1, log.append("append", new AgUiEvent.RunStarted("bob", "append", 2, Map.of()))),
                    () -> assertEquals(1, log.appendFenced("claim", 1, "new",
                            new AgUiEvent.RunStarted("bob", "claim", 2, Map.of()), null)),
                    () -> {
                        try (var rows = sql.executeQuery("SELECT 1 FROM openhusky_run_events WHERE run_id = 'register'")) {
                            assertFalse(rows.next());
                        }
                    });
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void replayExcludesRowsOutsideStreamSequenceRange(JdbcDialect mode) throws SQLException {
        var ds = createDataSource(mode, "replay_bounds");
        try (var log = JdbcEventStreamLog.builder(ds).dialect(mode).schemaAutoInit(true).build();
             var conn = ds.getConnection();
             var sql = conn.createStatement()) {
            for (int seq = 1; seq <= 3; seq++) {
                log.append("t", new AgUiEvent.TextMessageContent("m", "text-" + seq, seq, Map.of()));
            }
            sql.executeUpdate("UPDATE openhusky_run_streams SET trimmed_through_seq = 1, last_seq = 2");
            assertEquals(List.of(2L), log.readAfter("t", 0, 10).stream().map(EventStreamLog.SequencedEvent::sequenceId).toList());
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void retentionRequiresExactIncarnationAndPreservesInlineAndReplacementStreams(JdbcDialect mode) {
        var ds = createDataSource(mode, "retire");
        try (var log = JdbcEventStreamLog.builder(ds).dialect(mode).schemaAutoInit(true).build()) {
            // Newly registered inline stream (null incarnation) must NOT be deleted by a delayed durable purge.
            log.registerRunThread("t-inline", "other-session");
            log.append("t-inline", new AgUiEvent.RunStarted("other-session", "t-inline", 1, Map.of()));
            log.purgeIfIncarnationMatches("t-inline", "old");
            assertTrue(log.streamMetadata("t-inline").isPresent());
            assertEquals("other-session", log.streamMetadata("t-inline").orElseThrow().sessionId());
            assertEquals(1, log.readAfter("t-inline", 0, 10).size());

            // Exact incarnation match deletes old durable stream and preserves replacement incarnation.
            log.claimWriterGeneration("t", "alice", 1, "old");
            log.appendFenced("t", 1, "old", new AgUiEvent.RunStarted("alice", "t", 1, Map.of()), null);
            log.purgeIfIncarnationMatches("t", "old");
            assertTrue(log.streamMetadata("t").isEmpty());
            log.purgeIfIncarnationMatches("t", "old");
            log.claimWriterGeneration("t", "bob", 1, "new");
            log.appendFenced("t", 1, "new", new AgUiEvent.RunStarted("bob", "t", 2, Map.of()), null);
            log.purgeIfIncarnationMatches("t", "old");
            assertEquals("new", log.streamMetadata("t").orElseThrow().incarnation());
            assertEquals(1, log.readAfter("t", 0, 10).size());
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void interleavedMultiInstanceWritesPreserveExactOrderAndDeferTerminalUntilCaughtUp(JdbcDialect mode)
            throws Exception {
        DataSource ds = createDataSource(mode, "evt_interleaved");
        try (JdbcEventStreamLog podA = JdbcEventStreamLog.builder(ds)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofSeconds(10))
                .build();
             JdbcEventStreamLog podB = JdbcEventStreamLog.builder(ds)
                     .schemaAutoInit(true)
                     .pollInterval(Duration.ofSeconds(10))
                     .build()) {

            String runId = "run-interleaved-1";
            podB.pausePollingForTest();

            List<String> timeline = new CopyOnWriteArrayList<>();
            CountDownLatch gotTwo = new CountDownLatch(2);
            CountDownLatch gotTerminal = new CountDownLatch(1);

            try (AutoCloseable sub = podB.subscribe(runId, se -> {
                     timeline.add("event:" + se.sequenceId());
                     gotTwo.countDown();
                 });
                 AutoCloseable term = podB.onTerminal(runId, () -> {
                     timeline.add("terminal");
                     gotTerminal.countDown();
                 })) {

                // Pod A writes seq 1; Pod B writes seq 2 while polling is paused -> gap detected on B (0 -> 2)
                assertEquals(1L, podA.append(runId, new AgUiEvent.RunStarted("t1", runId, 1L, Map.of())));
                assertEquals(2L, podB.append(runId, new AgUiEvent.RunFinished(
                        "t1", runId, "success", null, Map.of(), 2L, Map.of())));
                // Pod B marks terminal while subscriber has not yet received seq 1 or seq 2
                podB.markTerminal(runId);

                // Neither seq 2 nor terminal should have been prematurely delivered out of order
                assertTrue(timeline.isEmpty(), "Expected no out-of-order delivery while paused, got: " + timeline);

                // Resume polling -> immediate poll drains [1, 2] in order, then fires terminal
                podB.resumePollingForTest();
                assertTrue(gotTwo.await(3, TimeUnit.SECONDS), "Expected both events; timeline=" + timeline);
                assertTrue(gotTerminal.await(3, TimeUnit.SECONDS), "Expected terminal; timeline=" + timeline);
                assertEquals(List.of("event:1", "event:2", "terminal"), timeline);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void pollerCatchUpHandlesRetentionTrimmingGapWithoutStalling(JdbcDialect mode) throws Exception {
        DataSource ds = createDataSource(mode, "evt_trim_catchup");
        try (JdbcEventStreamLog podA = JdbcEventStreamLog.builder(ds)
                .schemaAutoInit(true)
                .maxEventsPerRun(2)
                .pollInterval(Duration.ofSeconds(10))
                .build();
             JdbcEventStreamLog podB = JdbcEventStreamLog.builder(ds)
                     .schemaAutoInit(true)
                     .maxEventsPerRun(2)
                     .pollInterval(Duration.ofSeconds(10))
                     .build()) {

            String runId = "run-trim-catchup";
            podB.pausePollingForTest();

            List<Long> receivedSeqs = new CopyOnWriteArrayList<>();
            CountDownLatch gotTrimmed = new CountDownLatch(2);

            try (AutoCloseable sub = podB.subscribe(runId, se -> {
                receivedSeqs.add(se.sequenceId());
                gotTrimmed.countDown();
            })) {
                // Pod A writes 1, 2, 3 (trims 1), Pod B writes 4 (trims 2) while Pod B polling is paused
                assertEquals(1L, podA.append(runId, new AgUiEvent.TextMessageContent("m1", "1", 1L, Map.of())));
                assertEquals(2L, podA.append(runId, new AgUiEvent.TextMessageContent("m1", "2", 2L, Map.of())));
                assertEquals(3L, podA.append(runId, new AgUiEvent.TextMessageContent("m1", "3", 3L, Map.of())));
                assertEquals(4L, podB.append(runId, new AgUiEvent.TextMessageContent("m1", "4", 4L, Map.of())));

                assertTrue(receivedSeqs.isEmpty(), "Local gap write 4 must defer to poller");

                podB.resumePollingForTest();
                assertTrue(gotTrimmed.await(3, TimeUnit.SECONDS),
                        "Poller must cleanly deliver retained events [3, 4]; got: " + receivedSeqs);
                assertEquals(List.of(3L, 4L), receivedSeqs);
            }
        }
    }

    private static DataSource wrapCountingDataSource(
            DataSource delegate,
            AtomicInteger connectionCheckouts,
            AtomicInteger streamMetaSelects,
            AtomicInteger runEventsSelects,
            Runnable beforeEventRead
    ) {
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                connectionCheckouts.incrementAndGet();
                return wrapConnection(delegate.getConnection(), streamMetaSelects, runEventsSelects, beforeEventRead);
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                connectionCheckouts.incrementAndGet();
                return wrapConnection(delegate.getConnection(username, password), streamMetaSelects, runEventsSelects, beforeEventRead);
            }

            @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
            @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
            @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
            @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
            @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return delegate.getParentLogger(); }
            @Override public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
            @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
        };
    }

    private static Connection wrapConnection(
            Connection delegate,
            AtomicInteger streamMetaSelects,
            AtomicInteger runEventsSelects,
            Runnable beforeEventRead
    ) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String sql) {
                        String lower = sql.toLowerCase(Locale.ROOT);
                        if (lower.startsWith("select") && lower.contains("run_events")) {
                            runEventsSelects.incrementAndGet();
                            beforeEventRead.run();
                        } else if (lower.startsWith("select") && lower.contains("run_streams")) {
                            streamMetaSelects.incrementAndGet();
                        }
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }
}
