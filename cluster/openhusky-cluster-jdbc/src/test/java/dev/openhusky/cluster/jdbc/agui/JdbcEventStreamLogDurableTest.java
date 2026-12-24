package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.StaleStreamWriteException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * H2-backed verification of RFC-028 Step 3 {@link JdbcEventStreamLog} upgrades:
 * {@code writer_generation} fencing, persisted {@code open_spans_json} cross-pod crash takeover,
 * and {@code purgeStaleUnterminated} using {@code idx_oh_run_streams_stale}.
 */
class JdbcEventStreamLogDurableTest {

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

    private static JdbcDataSource newH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:evstream_durable_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void jdbcEventStreamLogEnforcesWriterGenerationFencingPersistsOpenSpansAndReapsStaleStreams() {
        JdbcDataSource ds = newH2DataSource();
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));

        try (JdbcEventStreamLog pod1Log = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .clock(clock)
                .build();
             JdbcEventStreamLog pod2Log = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .clock(clock)
                     .build()) {

            // Pod 1 claims generation 1 and writes open text + reasoning + toolCall + step spans
            EventStreamLog.WriterClaimResult claim1 = pod1Log.claimWriterGeneration("turn-jdbc-1", "sess-jdbc-1", 1L);
            assertEquals(1L, claim1.writerGeneration());
            assertEquals(0L, claim1.lastSequenceId());
            assertFalse(claim1.openSpans().hasOpenSpans());

            EventStreamLog.OpenSpansSnapshot spans = new EventStreamLog.OpenSpansSnapshot(
                    "msg-abc", "reason-1", List.of("call_0", "call_1"), 2);
            long seq1 = pod1Log.appendFenced(
                    "turn-jdbc-1", 1L,
                    new AgUiEvent.RunStarted("sess-jdbc-1", "turn-jdbc-1", 100L, Map.of()),
                    spans);
            assertEquals(1L, seq1);
            assertEquals(1L, pod2Log.writerGeneration("turn-jdbc-1"));
            assertEquals(spans, pod2Log.loadOpenSpans("turn-jdbc-1"));

            // Pod 2 claims generation 2 and recovers persisted open_spans_json from DB
            EventStreamLog.WriterClaimResult claim2 = pod2Log.claimWriterGeneration("turn-jdbc-1", "sess-jdbc-1", 2L);
            assertEquals(2L, claim2.writerGeneration());
            assertEquals(1L, claim2.lastSequenceId());
            assertEquals(spans, claim2.openSpans());
            assertFalse(claim2.terminal());

            // Zombie Pod 1 attempts fenced append, open-spans update, and markTerminal with stale gen 1 -> ALL rejected!
            assertThrows(StaleStreamWriteException.class, () ->
                    pod1Log.appendFenced("turn-jdbc-1", 1L, new AgUiEvent.TextMessageContent("msg-abc", "zombie", 200L, Map.of()), spans));
            assertThrows(StaleStreamWriteException.class, () ->
                    pod1Log.updateOpenSpans("turn-jdbc-1", 1L, EventStreamLog.OpenSpansSnapshot.EMPTY));
            assertThrows(StaleStreamWriteException.class, () ->
                    pod1Log.markTerminalFenced("turn-jdbc-1", 1L));

            // Stream must be completely untouched by Pod 1's rejected writes
            assertEquals(1, pod2Log.readAfter("turn-jdbc-1", 0L, 50).size());
            assertFalse(pod2Log.isTerminal("turn-jdbc-1"));
            assertEquals(spans, pod2Log.loadOpenSpans("turn-jdbc-1"));

            // Pod 2 completes the stream cleanly with generation 2
            long seq2 = pod2Log.appendFenced(
                    "turn-jdbc-1", 2L,
                    new AgUiEvent.RunFinished("sess-jdbc-1", "turn-jdbc-1", "success", null, null, 300L, Map.of()),
                    EventStreamLog.OpenSpansSnapshot.EMPTY);
            assertEquals(2L, seq2);
            pod2Log.markTerminalFenced("turn-jdbc-1", 2L);
            assertTrue(pod2Log.isTerminal("turn-jdbc-1"));
            assertFalse(pod2Log.loadOpenSpans("turn-jdbc-1").hasOpenSpans());

            // Verify purgeStaleUnterminated deletes only old non-terminal streams
            pod1Log.claimWriterGeneration("turn-abandoned", "sess-stale", 1L);
            pod1Log.appendFenced("turn-abandoned", 1L,
                    new AgUiEvent.RunStarted("sess-stale", "turn-abandoned", 400L, Map.of()),
                    new EventStreamLog.OpenSpansSnapshot("msg-stale", null, List.of(), 1));
            clock.advance(Duration.ofMinutes(2));
            pod2Log.claimWriterGeneration("turn-active", "sess-active", 1L);
            pod2Log.appendFenced("turn-active", 1L,
                    new AgUiEvent.RunStarted("sess-active", "turn-active", 500L, Map.of()),
                    EventStreamLog.OpenSpansSnapshot.EMPTY);

            int purged = pod2Log.purgeStaleUnterminated(clock.instant().minus(Duration.ofMinutes(1)));
            assertEquals(1, purged);
            assertTrue(pod2Log.readAfter("turn-abandoned", 0L, 10).isEmpty());
            assertEquals(1, pod2Log.readAfter("turn-active", 0L, 10).size());
            assertTrue(pod2Log.isTerminal("turn-jdbc-1"), "Terminal stream must NOT be touched by purgeStaleUnterminated");
        }
    }

    @Test
    void durableAgUiStreamBridgeCrossPodTakeoverOnJdbcEventStreamLog() {
        JdbcDataSource ds = newH2DataSource();
        Instant now = Instant.parse("2026-06-01T11:00:00Z");

        try (JdbcEventStreamLog pod1Log = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .build();
             JdbcEventStreamLog pod2Log = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .build();
             DurableAgUiStreamBridge pod1Bridge = DurableAgUiStreamBridge.create(pod1Log, false);
             DurableAgUiStreamBridge pod2Bridge = DurableAgUiStreamBridge.create(pod2Log, false)) {

            TurnSubmission sub = TurnSubmission.builder("sess-takeover", "run task").turnId("turn-takeover-1").build();
            TurnRecord turn = new TurnRecord(
                    sub.turnId(), sub.sessionId(), 1L, "t1", "u1", null, sub.computePayloadDigest(),
                    TurnStatus.RUNNING, ContinuationCheckpoint.initial(null, null, null), sub.encodeInputJson(),
                    sub.source(), null, null, null, Map.of(),
                    1L, 0, 3, 0, 5, "pod-1", 1L, now, now, false, null,
                    null, null, null, null, now, now, now, null);

            DurableOwnership gen1 = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());
            pod1Bridge.onTurnSubmitted(turn);
            pod1Bridge.onTurnAttemptStarted(turn, gen1);
            pod1Bridge.onTurnEvent(turn, gen1, new AgentEvent.RunStarted("sess-takeover", "turn-takeover-1", now, Map.of()));
            pod1Bridge.onTurnEvent(turn, gen1, new AgentEvent.StepStarted("sess-takeover", "turn-takeover-1", 1, now));
            pod1Bridge.onTurnEvent(turn, gen1, new AgentEvent.ToolCallDelta("sess-takeover", "turn-takeover-1", "call_0", "toolA", "{\"x\":1}", now));

            // Pod 1 crashes leaving step-1 and call_0 open in H2 open_spans_json!
            EventStreamLog.OpenSpansSnapshot persistedSpans = pod2Log.loadOpenSpans("turn-takeover-1");
            assertEquals(List.of("call_0"), persistedSpans.openToolCallIds());
            assertEquals(1, persistedSpans.openStepIndex());

            // Pod 2 claims generation 2 and finishes cleanly
            DurableOwnership gen2 = new DurableOwnership("pod-2", 2L, 2L, turn.executionIncarnation());
            pod2Bridge.onTurnAttemptStarted(turn, gen2);
            pod2Bridge.onTurnEvent(turn, gen2, new AgentEvent.RunStarted("sess-takeover", "turn-takeover-1", now, Map.of()));
            pod2Bridge.onTurnEvent(turn, gen2, new AgentEvent.TurnRecovered("sess-takeover", "turn-takeover-1", 2L, 1, "EXECUTE_TOOLS_PENDING", now));
            pod2Bridge.onTurnEvent(turn, gen2, new AgentEvent.StepStarted("sess-takeover", "turn-takeover-1", 2, now));
            pod2Bridge.onTurnEvent(turn, gen2, new AgentEvent.TextDelta("sess-takeover", "turn-takeover-1", "recovered!", now));

            TurnRecord done = new TurnRecord(
                    turn.turnId(), turn.sessionId(), 1L, "t1", "u1", null, turn.payloadDigest(),
                    TurnStatus.COMPLETED, turn.checkpoint(), turn.inputJson(),
                    turn.source(), null, null, null, Map.of(),
                    2L, 1, 3, 0, 5, "pod-2", 2L, now, now, false, null,
                    RunTerminationReason.COMPLETED, "recovered!", null, null,
                    now, now, now, now, turn.executionIncarnation());
            pod2Bridge.onTurnCompleted(done, gen2);

            List<AgUiEvent> all = pod2Log.readAfter("turn-takeover-1", 0L, 100).stream()
                    .map(EventStreamLog.SequencedEvent::event)
                    .toList();

            assertEquals(1, all.stream().filter(AgUiEvent.RunStarted.class::isInstance).count());
            assertEquals(1, all.stream().filter(AgUiEvent.RunFinished.class::isInstance).count());
            assertEquals(1, all.stream().filter(AgUiEvent.ToolCallStart.class::isInstance).count());
            assertEquals(1, all.stream().filter(AgUiEvent.ToolCallEnd.class::isInstance).count());
            assertEquals(2, all.stream().filter(AgUiEvent.StepStarted.class::isInstance).count());
            assertEquals(2, all.stream().filter(AgUiEvent.StepFinished.class::isInstance).count());
            assertTrue(all.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c && "openhusky:turn_recovered".equals(c.name())));
            assertTrue(pod2Log.isTerminal("turn-takeover-1"));
        }
    }

    @Test
    void openSpansStreamIncompleteRoundTripsWithLegacyJsonBackwardCompatibility() throws Exception {
        JdbcDataSource ds = newH2DataSource();
        try (JdbcEventStreamLog pod1 = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .build();
             JdbcEventStreamLog pod2 = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .build()) {

            pod1.claimWriterGeneration("t-inc-empty", "s1", 1L, "inc-1");
            // streamIncomplete=true with NO open spans MUST still persist non-null JSON
            pod1.updateOpenSpans("t-inc-empty", 1L, "inc-1", EventStreamLog.OpenSpansSnapshot.EMPTY.withStreamIncomplete());
            EventStreamLog.OpenSpansSnapshot loaded = pod2.loadOpenSpans("t-inc-empty");
            assertFalse(loaded.hasOpenSpans());
            assertTrue(loaded.streamIncomplete());

            // Wrong incarnation must be rejected
            assertThrows(StaleStreamWriteException.class, () ->
                    pod1.updateOpenSpans("t-inc-empty", 1L, "inc-wrong", EventStreamLog.OpenSpansSnapshot.EMPTY));
            assertTrue(pod2.loadOpenSpans("t-inc-empty").streamIncomplete());

            // Legacy JSON without streamIncomplete field must decode as streamIncomplete=false
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE openhusky_run_streams SET open_spans_json = ? WHERE run_id = ?")) {
                ps.setString(1, "{\"openTextMessageId\":\"msg-1\",\"openReasoningId\":null,"
                        + "\"openToolCallIds\":[],\"openStepIndex\":1,\"reasoningEnvelopeOnly\":false}");
                ps.setString(2, "t-inc-empty");
                assertEquals(1, ps.executeUpdate());
            }
            EventStreamLog.OpenSpansSnapshot legacy = pod2.loadOpenSpans("t-inc-empty");
            assertEquals("msg-1", legacy.openTextMessageId());
            assertEquals(1, legacy.openStepIndex());
            assertFalse(legacy.streamIncomplete());
        }
    }

    @Test
    void scenarioACrossPodApiPodReconcileOnJdbcEventStreamLogEmitsStreamIncomplete() {
        JdbcDataSource ds = newH2DataSource();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        Principal alice = Principal.of("alice", "t1");
        Instant now = Instant.parse("2026-12-23T16:00:00Z");

        TurnRecord turn = turnStore.submit(alice, TurnSubmission.builder("s-jdbc-a", "hi")
                .turnId("t-jdbc-a").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (JdbcEventStreamLog workerJdbc = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .build();
             JdbcEventStreamLog apiJdbc = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .build()) {

            AtomicReference<RuntimeException> failNextAppend = new AtomicReference<>();
            EventStreamLog flakyWorkerLog = new EventStreamLog() {
                @Override public WriterClaimResult claimWriterGeneration(String r, String t, long g, String inc) {
                    return workerJdbc.claimWriterGeneration(r, t, g, inc);
                }
                @Override public boolean revokeWriter(String r, long g, String inc) {
                    return workerJdbc.revokeWriter(r, g, inc);
                }
                @Override public long appendFenced(String r, long g, String inc, AgUiEvent e, OpenSpansSnapshot s) {
                    RuntimeException ex = failNextAppend.getAndSet(null);
                    if (ex != null) {
                        throw ex;
                    }
                    return workerJdbc.appendFenced(r, g, inc, e, s);
                }
                @Override public void updateOpenSpans(String r, long g, String inc, OpenSpansSnapshot s) {
                    workerJdbc.updateOpenSpans(r, g, inc, s);
                }
                @Override public OpenSpansSnapshot loadOpenSpans(String r) {
                    return workerJdbc.loadOpenSpans(r);
                }
                @Override public void markTerminalFenced(String r, long g, String inc) {
                    workerJdbc.markTerminalFenced(r, g, inc);
                }
                @Override public java.util.Optional<StreamMetadata> streamMetadata(String r) {
                    return workerJdbc.streamMetadata(r);
                }
                @Override public long append(String r, AgUiEvent e) { return workerJdbc.append(r, e); }
                @Override public List<SequencedEvent> readAfter(String r, long a, int l) { return workerJdbc.readAfter(r, a, l); }
                @Override public boolean hasCursor(String r, long a) { return workerJdbc.hasCursor(r, a); }
                @Override public boolean isTerminal(String r) { return workerJdbc.isTerminal(r); }
                @Override public void markTerminal(String r) { workerJdbc.markTerminal(r); }
                @Override public AutoCloseable subscribe(String r, java.util.function.Consumer<SequencedEvent> l) {
                    return workerJdbc.subscribe(r, l);
                }
                @Override public AutoCloseable onTerminal(String r, Runnable l) { return workerJdbc.onTerminal(r, l); }
                @Override public void registerRunThread(String r, String t, String inc) { workerJdbc.registerRunThread(r, t, inc); }
                @Override public void registerRunThread(String r, String t) { workerJdbc.registerRunThread(r, t); }
                @Override public java.util.Optional<String> threadIdForRun(String r) { return workerJdbc.threadIdForRun(r); }
                @Override public java.util.Optional<String> activeRunIdForThread(String t) { return workerJdbc.activeRunIdForThread(t); }
                @Override public void purgeIfIncarnationMatches(String r, String inc) { workerJdbc.purgeIfIncarnationMatches(r, inc); }
            };

            try (DurableAgUiStreamBridge workerBridge = DurableAgUiStreamBridge.create(
                    flakyWorkerLog, turnStore, false, Duration.ofSeconds(5));
                 DurableAgUiStreamBridge apiBridge = DurableAgUiStreamBridge.create(
                         apiJdbc, turnStore, false, Duration.ofSeconds(5))) {

                workerBridge.onTurnSubmitted(turn);
                workerBridge.onTurnAttemptStarted(turn, claim.ownership());
                workerBridge.onTurnEvent(turn, claim.ownership(),
                        new AgentEvent.TextDelta("s-jdbc-a", "t-jdbc-a", "chunk-1", now));

                failNextAppend.set(new IllegalStateException("ambiguous JDBC write failure"));
                assertThrows(IllegalStateException.class, () -> workerBridge.onTurnEvent(turn, claim.ownership(),
                        new AgentEvent.ToolCallStarted("s-jdbc-a", "t-jdbc-a", "c1", "lookup", "{}", now)));
                assertTrue(apiJdbc.loadOpenSpans("t-jdbc-a").streamIncomplete());

                // Separate API pod reconciles BEFORE worker
                TurnRecord done = turnStore.markTerminal("t-jdbc-a", claim.ownership(), TurnStatus.COMPLETED,
                        claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
                apiBridge.onTurnCompleted(done, claim.ownership());

                assertTrue(apiJdbc.isTerminal("t-jdbc-a"));
                List<AgUiEvent> events = apiJdbc.readAfter("t-jdbc-a", 0L, 50).stream()
                        .map(EventStreamLog.SequencedEvent::event).toList();
                assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
                assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c
                        && "openhusky:stream_incomplete".equals(c.name())));
                assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err
                        && "STREAM_INCOMPLETE".equals(err.code())));
            }
        }
    }

    @Test
    void scenarioCOnJdbcEventStreamLogDoesNotAppendContradictoryRunFinishedAfterMarkTerminalFailure() {
        JdbcDataSource ds = newH2DataSource();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        Principal alice = Principal.of("alice", "t1");
        Instant now = Instant.parse("2026-12-23T16:05:00Z");

        TurnRecord turn = turnStore.submit(alice, TurnSubmission.builder("s-jdbc-c", "hi")
                .turnId("t-jdbc-c").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (JdbcEventStreamLog log1 = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .build();
             JdbcEventStreamLog log2 = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .build()) {

            AtomicInteger failTerminal = new AtomicInteger(1);
            AtomicReference<RuntimeException> failAppend = new AtomicReference<>();
            EventStreamLog flakyLog = new EventStreamLog() {
                @Override public WriterClaimResult claimWriterGeneration(String r, String t, long g, String inc) {
                    return log1.claimWriterGeneration(r, t, g, inc);
                }
                @Override public boolean revokeWriter(String r, long g, String inc) {
                    return log1.revokeWriter(r, g, inc);
                }
                @Override public long appendFenced(String r, long g, String inc, AgUiEvent e, OpenSpansSnapshot s) {
                    RuntimeException ex = failAppend.getAndSet(null);
                    if (ex != null) {
                        throw ex;
                    }
                    return log1.appendFenced(r, g, inc, e, s);
                }
                @Override public void updateOpenSpans(String r, long g, String inc, OpenSpansSnapshot s) {
                    log1.updateOpenSpans(r, g, inc, s);
                }
                @Override public OpenSpansSnapshot loadOpenSpans(String r) {
                    return log1.loadOpenSpans(r);
                }
                @Override public void markTerminalFenced(String r, long g, String inc) {
                    if (failTerminal.getAndDecrement() > 0) {
                        throw new IllegalStateException("simulated markTerminalFenced failure");
                    }
                    log1.markTerminalFenced(r, g, inc);
                }
                @Override public java.util.Optional<StreamMetadata> streamMetadata(String r) {
                    return log1.streamMetadata(r);
                }
                @Override public long append(String r, AgUiEvent e) { return log1.append(r, e); }
                @Override public List<SequencedEvent> readAfter(String r, long a, int l) { return log1.readAfter(r, a, l); }
                @Override public boolean hasCursor(String r, long a) { return log1.hasCursor(r, a); }
                @Override public boolean isTerminal(String r) { return log1.isTerminal(r); }
                @Override public void markTerminal(String r) { log1.markTerminal(r); }
                @Override public AutoCloseable subscribe(String r, java.util.function.Consumer<SequencedEvent> l) {
                    return log1.subscribe(r, l);
                }
                @Override public AutoCloseable onTerminal(String r, Runnable l) { return log1.onTerminal(r, l); }
                @Override public void registerRunThread(String r, String t, String inc) { log1.registerRunThread(r, t, inc); }
                @Override public void registerRunThread(String r, String t) { log1.registerRunThread(r, t); }
                @Override public java.util.Optional<String> threadIdForRun(String r) { return log1.threadIdForRun(r); }
                @Override public java.util.Optional<String> activeRunIdForThread(String t) { return log1.activeRunIdForThread(t); }
                @Override public void purgeIfIncarnationMatches(String r, String inc) { log1.purgeIfIncarnationMatches(r, inc); }
            };

            try (DurableAgUiStreamBridge bridge1 = DurableAgUiStreamBridge.create(
                    flakyLog, turnStore, false, Duration.ofSeconds(5));
                 DurableAgUiStreamBridge bridge2 = DurableAgUiStreamBridge.create(
                         log2, turnStore, false, Duration.ofSeconds(5))) {

                bridge1.onTurnSubmitted(turn);
                bridge1.onTurnAttemptStarted(turn, claim.ownership());
                bridge1.onTurnEvent(turn, claim.ownership(),
                        new AgentEvent.TextDelta("s-jdbc-c", "t-jdbc-c", "partial", now));

                failAppend.set(new IllegalStateException("ambiguous write"));
                assertThrows(IllegalStateException.class, () -> bridge1.onTurnEvent(turn, claim.ownership(),
                        new AgentEvent.ToolCallStarted("s-jdbc-c", "t-jdbc-c", "c1", "tool", "{}", now)));

                TurnRecord done = turnStore.markTerminal("t-jdbc-c", claim.ownership(), TurnStatus.COMPLETED,
                        claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
                assertThrows(IllegalStateException.class, () -> bridge1.onTurnCompleted(done, claim.ownership()));
                assertFalse(log2.isTerminal("t-jdbc-c"));

                bridge2.onTurnCompleted(done, claim.ownership());
                assertTrue(log2.isTerminal("t-jdbc-c"));

                List<AgUiEvent> events = log2.readAfter("t-jdbc-c", 0L, 50).stream()
                        .map(EventStreamLog.SequencedEvent::event).toList();
                assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
                assertEquals(1L, events.stream()
                        .filter(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code()))
                        .count());
            }
        }
    }

    @Test
    void p1PreCommitFlushBarrierCrossPodOnJdbcEventStreamLog() {
        ModelSpec model = ModelSpec.custom("jdbc-p1-model", 32_000, 1_024);
        Principal alice = Principal.of("alice", "t1");
        JdbcDataSource ds = newH2DataSource();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        AtomicInteger failGetTurn = new AtomicInteger();
        AtomicInteger failCountForNextRun = new AtomicInteger(1);
        AtomicReference<java.util.function.Consumer<TurnRecord>> onMarkTerminal = new AtomicReference<>();

        TurnStore turnStore = new TurnStore() {
            @Override public java.util.Optional<TurnRecord> getTurn(String turnId) {
                boolean fromBridge = java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                        .anyMatch(f -> f.getClassName().endsWith("DurableAgUiStreamBridge"));
                if (fromBridge) {
                    int r = failGetTurn.get();
                    if (r > 0 && failGetTurn.compareAndSet(r, r - 1)) {
                        throw new IllegalStateException("transient JDBC turnStore outage");
                    }
                }
                return rawStore.getTurn(turnId);
            }
            @Override public TurnRecord submit(Principal p, SessionAccessPolicy ap, TurnSubmission s, TurnQuotas q, Instant n) {
                return rawStore.submit(p, ap, s, q, n);
            }
            @Override public List<TurnRecord> listTurnsBySession(String sid, int l) { return rawStore.listTurnsBySession(sid, l); }
            @Override public java.util.Optional<TurnRecord> findActiveTurn(String sid) { return rawStore.findActiveTurn(sid); }
            @Override public java.util.Optional<Principal> getSessionOwner(String sid) { return rawStore.getSessionOwner(sid); }
            @Override public java.util.Optional<dev.openhusky.core.durable.ClaimedTurn> claimNextRunnable(String o, Duration ttl, Instant n) {
                return rawStore.claimNextRunnable(o, ttl, n);
            }
            @Override public boolean renewHeartbeat(String t, DurableOwnership o, Duration ttl, Instant n) {
                return rawStore.renewHeartbeat(t, o, ttl, n);
            }
            @Override public TurnRecord updateCheckpoint(String t, DurableOwnership o, ContinuationCheckpoint cp, Instant n) {
                return rawStore.updateCheckpoint(t, o, cp, n);
            }
            @Override public TurnRecord suspend(String t, DurableOwnership o, TurnStatus st, ContinuationCheckpoint cp, Instant n) {
                return rawStore.suspend(t, o, st, cp, n);
            }
            @Override public TurnRecord yieldForShutdown(String t, DurableOwnership o, ContinuationCheckpoint cp, Duration d, Instant n) {
                return rawStore.yieldForShutdown(t, o, cp, d, n);
            }
            @Override public TurnRecord requeueForRetry(String t, DurableOwnership o, ContinuationCheckpoint cp, Duration d, String ec, String em, Instant n) {
                return rawStore.requeueForRetry(t, o, cp, d, ec, em, n);
            }
            @Override public TurnRecord markTerminal(String t, DurableOwnership o, TurnStatus st, ContinuationCheckpoint cp,
                                                     RunTerminationReason tr, String out, String ec, String em, Instant n) {
                TurnRecord committed = rawStore.markTerminal(t, o, st, cp, tr, out, ec, em, n);
                var hook = onMarkTerminal.get();
                if (hook != null) {
                    hook.accept(committed);
                }
                return committed;
            }
            @Override public TurnRecord quarantineSessionAndFailTurn(String t, DurableOwnership o, String qr, String ec, String em, Instant n) {
                return rawStore.quarantineSessionAndFailTurn(t, o, qr, ec, em, n);
            }
            @Override public List<TurnRecord> reclaimStaleRunning(int max, Duration backoff, Instant n) {
                return rawStore.reclaimStaleRunning(max, backoff, n);
            }
            @Override public TurnRecord requestCancel(String t, String inc, String actor, String reason, Instant n) {
                return rawStore.requestCancel(t, inc, actor, reason, n);
            }
            @Override public TurnRecord recordApprovalAndResume(String t, String inc, String aid, dev.openhusky.core.policy.ApprovalDecision d,
                                                                String actor, String fp, Instant n) {
                return rawStore.recordApprovalAndResume(t, inc, aid, d, actor, fp, n);
            }
            @Override public boolean isDurableMode(String sid) { return rawStore.isDurableMode(sid); }
            @Override public boolean isQuarantined(String sid) { return rawStore.isQuarantined(sid); }
            @Override public java.util.Optional<String> getQuarantineReason(String sid) { return rawStore.getQuarantineReason(sid); }
            @Override public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int max) { return rawStore.purgeTerminalTurns(cutoff, max); }
        };

        try (JdbcEventStreamLog workerLog = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .build();
             JdbcEventStreamLog apiLog = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .build();
             AgentRuntime rt = AgentRuntime.builder()
                     .provider((req, sig, listener) -> {
                         listener.accept(new StreamEvent.TextDelta("tail"));
                         failGetTurn.set(failCountForNextRun.get());
                         return new ChatResponse(Message.AssistantMessage.text("tail"),
                                 StopReason.END_TURN, TokenUsage.ZERO, model.id());
                     })
                     .model(model)
                     .sessionStore(sessions)
                     .leaseManager(leases)
                     .turnStore(turnStore)
                     .toolExecutionJournal(new InMemoryToolExecutionJournal(rawStore, sessions))
                     .approvalStore(approvals)
                     .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt).autoStart(false).build();
             DurableAgUiStreamBridge workerBridge = DurableAgUiStreamBridge.attach(dtr, workerLog, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge apiBridge = DurableAgUiStreamBridge.create(apiLog, rawStore, false, Duration.ofSeconds(5))) {

            // Case 1: single transient getTurn() error -> onBeforeTurnOutcomeCommit flushes "tail" BEFORE markTerminal
            failCountForNextRun.set(1);
            onMarkTerminal.set(committed -> apiBridge.onTurnCompleted(committed, null));
            dtr.submit(alice, TurnSubmission.builder("s-jdbc-p1-ok", "ok").turnId("t-jdbc-p1-ok").build());
            assertTrue(dtr.processNextTurnOnce());
            assertTrue(apiLog.isTerminal("t-jdbc-p1-ok"));
            List<AgUiEvent> okEvents = apiLog.readAfter("t-jdbc-p1-ok", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertTrue(okEvents.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent c && "tail".equals(c.delta())));
            assertEquals(1L, okEvents.stream().filter(AgUiEvent.RunFinished.class::isInstance).count());

            // Case 2: persistent getTurn() error -> streamIncomplete persisted in H2 before markTerminal
            failCountForNextRun.set(2);
            AtomicReference<Boolean> markerAtCommit = new AtomicReference<>(Boolean.FALSE);
            onMarkTerminal.set(committed -> {
                markerAtCommit.set(apiLog.loadOpenSpans(committed.turnId()).streamIncomplete());
                apiBridge.onTurnCompleted(committed, null);
            });
            dtr.submit(alice, TurnSubmission.builder("s-jdbc-p1-broken", "broken").turnId("t-jdbc-p1-broken").build());
            assertTrue(dtr.processNextTurnOnce());
            assertEquals(Boolean.TRUE, markerAtCommit.get());
            assertTrue(apiLog.isTerminal("t-jdbc-p1-broken"));
            List<AgUiEvent> brokenEvents = apiLog.readAfter("t-jdbc-p1-broken", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(brokenEvents.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
            assertEquals(1L, brokenEvents.stream()
                    .filter(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code()))
                    .count());
        }
    }
}
