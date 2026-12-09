package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryEventStreamLogTest {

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

    @Test
    void monotonicSequenceRingBufferEvictionAndHasCursorBounds() {
        InMemoryEventStreamLog log = new InMemoryEventStreamLog(3, Duration.ofMinutes(5));
        String runId = "run-ring-1";

        assertFalse(log.hasCursor(runId, 0));
        assertFalse(log.isTerminal(runId));
        assertTrue(log.readAfter(runId, 0, 10).isEmpty());

        AgUiEvent e1 = new AgUiEvent.RunStarted("t1", runId, 1L, Map.of());
        AgUiEvent e2 = new AgUiEvent.TextMessageContent("m1", "a", 2L, Map.of());
        AgUiEvent e3 = new AgUiEvent.TextMessageContent("m1", "b", 3L, Map.of());
        AgUiEvent e4 = new AgUiEvent.TextMessageContent("m1", "c", 4L, Map.of());
        AgUiEvent e5 = new AgUiEvent.RunFinished("t1", runId, "success", null, Map.of(), 5L, Map.of());

        assertEquals(1L, log.append(runId, e1));
        assertEquals(2L, log.append(runId, e2));
        assertEquals(3L, log.append(runId, e3));

        // All 3 events retained: cursors 0..3 are valid, 4 is out of range
        assertTrue(log.hasCursor(runId, 0));
        assertTrue(log.hasCursor(runId, 1));
        assertTrue(log.hasCursor(runId, 3));
        assertFalse(log.hasCursor(runId, 4));
        assertEquals(3, log.readAfter(runId, 0, 10).size());
        assertEquals(1, log.readAfter(runId, 0, 1).size());

        // Appending 4 and 5 evicts 1 and 2 (buffer retains 3, 4, 5; trimmedThroughSeq == 2)
        assertEquals(4L, log.append(runId, e4));
        assertEquals(5L, log.append(runId, e5));

        assertFalse(log.hasCursor(runId, 0), "Evicted seq 1..2 makes cursor 0 invalid");
        assertFalse(log.hasCursor(runId, 1), "Evicted seq 2 makes cursor 1 invalid");
        assertTrue(log.hasCursor(runId, 2), "Cursor 2 wants seq > 2 (3,4,5), all retained");
        assertTrue(log.hasCursor(runId, 3));
        assertTrue(log.hasCursor(runId, 5));
        assertFalse(log.hasCursor(runId, 6));

        List<EventStreamLog.SequencedEvent> remaining = log.readAfter(runId, 2, 10);
        assertEquals(List.of(3L, 4L, 5L), remaining.stream().map(EventStreamLog.SequencedEvent::sequenceId).toList());
    }

    @Test
    void retentionTtlExpiresTerminalStreamsAndNotifiesSubscribers() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InMemoryEventStreamLog log = new InMemoryEventStreamLog(100, Duration.ofSeconds(30), clock);
        String runId = "run-ttl-1";
        log.registerRunThread(runId, "thread-ttl-1");
        assertEquals(Optional.of("thread-ttl-1"), log.threadIdForRun(runId));
        assertEquals(Optional.of(runId), log.activeRunIdForThread("thread-ttl-1"));

        List<EventStreamLog.SequencedEvent> live = new CopyOnWriteArrayList<>();
        AtomicBoolean terminalNotified = new AtomicBoolean(false);

        try (AutoCloseable sub = log.subscribe(runId, live::add);
             AutoCloseable badSub = log.subscribe(runId, se -> { throw new RuntimeException("boom"); });
             AutoCloseable termSub = log.onTerminal(runId, () -> terminalNotified.set(true))) {

            long s1 = log.append(runId, new AgUiEvent.RunStarted("thread-ttl-1", runId, 1L, Map.of()));
            assertEquals(1L, s1);
            assertEquals(1, live.size());
            assertEquals(1L, live.get(0).sequenceId());

            log.markTerminal(runId);
            assertTrue(terminalNotified.get());
            assertTrue(log.isTerminal(runId));
            assertEquals(Optional.empty(), log.activeRunIdForThread("thread-ttl-1"));
            assertEquals(Optional.of("thread-ttl-1"), log.threadIdForRun(runId));
        }

        // Before TTL expires, cursor and events are still available
        clock.advance(Duration.ofSeconds(29));
        assertTrue(log.hasCursor(runId, 0));
        assertTrue(log.isTerminal(runId));
        assertEquals(1, log.readAfter(runId, 0, 10).size());

        // Past TTL, buffer expires cleanly
        clock.advance(Duration.ofSeconds(2));
        assertFalse(log.hasCursor(runId, 0));
        assertFalse(log.isTerminal(runId));
        assertTrue(log.readAfter(runId, 0, 10).isEmpty());
    }

    @Test
    void sseCodecEncodesAndDecodesSequenceIds() throws Exception {
        AgUiEvent.RunStarted started = new AgUiEvent.RunStarted("t1", "r1", 10L, Map.of());
        AgUiEvent.StateSnapshot snap = new AgUiEvent.StateSnapshot(Map.of("k", "v"), 11L, Map.of());

        String seqFrame = AgUiSseCodec.encodeSseFrame(7L, started);
        assertTrue(seqFrame.startsWith("id: 7\ndata: "));
        assertTrue(seqFrame.endsWith("\n\n"));

        String zeroSeqFrame = AgUiSseCodec.encodeSseFrame(0L, snap);
        assertFalse(zeroSeqFrame.contains("id:"));
        assertTrue(zeroSeqFrame.startsWith("data: "));

        String wire = seqFrame + zeroSeqFrame;
        List<String> ids = new ArrayList<>();
        List<String> types = new ArrayList<>();
        AgUiSseCodec.readSseStreamWithIds(
                new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)),
                AbortSignal.none(),
                (id, node) -> {
                    ids.add(id);
                    types.add(node.get("type").asText());
                });
        assertEquals(2, ids.size());
        assertEquals("7", ids.get(0));
        assertNull(ids.get(1));
        assertEquals(List.of("RUN_STARTED", "STATE_SNAPSHOT"), types);
    }

    @Test
    void eventMapperPopulatesSuspendedApprovalMetadataOnRunFinished() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");

        mapper.map(new AgentEvent.RunStarted("t1", "r1", now, Map.of()));
        mapper.map(new AgentEvent.StepStarted("t1", "r1", 1, now));
        mapper.map(new AgentEvent.ApprovalRequested("t1", "r1", "ap-99", "tc-9", "refund_order", "{\"amt\":50}", "Needs review", now));

        List<AgUiEvent> finishedEvents = mapper.map(new AgentEvent.RunFinished(
                "t1", "r1", StopReason.TOOL_USE, RunTerminationReason.SUSPENDED_WAITING_APPROVAL,
                TokenUsage.ZERO, 12L, null, now));
        AgUiEvent.RunFinished rf = finishedEvents.stream()
                .filter(AgUiEvent.RunFinished.class::isInstance)
                .map(AgUiEvent.RunFinished.class::cast)
                .findFirst().orElseThrow();

        assertEquals("SUSPENDED_WAITING_APPROVAL", rf.metadata().get("terminationReason"));
        assertEquals("ap-99", rf.metadata().get("approvalId"));
        assertEquals("tc-9", rf.metadata().get("toolCallId"));
        assertEquals("refund_order", rf.metadata().get("toolName"));

        // After approval is resolved, a normal COMPLETED RunFinished must NOT carry stale approvalId
        mapper.map(new AgentEvent.ApprovalResolved("t1", "r1", "ap-99", "refund_order", true, null, false, null, now));
        List<AgUiEvent> completedEvents = mapper.map(new AgentEvent.RunFinished(
                "t1", "r1", StopReason.END_TURN, RunTerminationReason.COMPLETED, TokenUsage.ZERO, 20L, null, now));
        AgUiEvent.RunFinished completed = (AgUiEvent.RunFinished) completedEvents.get(0);
        assertEquals("COMPLETED", completed.metadata().get("terminationReason"));
        assertFalse(completed.metadata().containsKey("approvalId"));
    }
}
