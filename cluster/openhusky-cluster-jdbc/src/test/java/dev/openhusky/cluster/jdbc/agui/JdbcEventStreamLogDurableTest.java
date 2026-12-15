package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.StaleStreamWriteException;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
}
