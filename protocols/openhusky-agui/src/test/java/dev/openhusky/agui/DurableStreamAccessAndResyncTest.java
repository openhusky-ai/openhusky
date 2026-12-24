package dev.openhusky.agui;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DurableStreamAccessAndResyncTest {

    private static final Principal ALICE = Principal.of("alice", "acme");
    private static final Principal BOB = Principal.of("bob", "globex");

    @Test
    void bridgeRespectsExistencePreservingLifecycleAndFlushProof() {
        DurableInfrastructure infra = DurableInfrastructure.inMemory();
        AgentRuntime runtime = AgentRuntime.builder().infrastructure(infra.runtime()).build();
        TurnRecord submitted = infra.turnStore().submit(
                ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.builder("s1", "hello").turnId("t1").build(),
                dev.openhusky.core.durable.TurnQuotas.unlimited(), null);

        RecordingDurableLog log = new RecordingDurableLog();
        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(log, infra.turnStore(), true, Duration.ZERO)) {
            // 1. Genuinely unstarted submit calls initializeIfAbsent
            bridge.onTurnSubmitted(submitted);
            assertEquals(1, log.initCalls.get());
            assertEquals(0, log.attachCalls.get());

            // 2. Claim turn -> gen 1 running
            var claimed = infra.turnStore().claimNextRunnable("w1", Duration.ofSeconds(30), null).orElseThrow();
            // Idempotent resubmit of started turn MUST only call attachExisting!
            bridge.onTurnSubmitted(claimed.turn());
            assertEquals(1, log.initCalls.get());
            assertEquals(1, log.attachCalls.get());

            // 3. Attempt 1 start calls initializeIfAbsent with attempt_gen=1
            bridge.onTurnAttemptStarted(claimed.turn(), claimed.ownership());
            assertEquals(2, log.initCalls.get());
            assertEquals(1L, log.lastAttemptGen);

            // 4. onBeforeTurnOutcomeCommit confirms flush!
            bridge.onBeforeTurnOutcomeCommit(claimed.turn(), claimed.ownership());
            assertEquals(1, log.confirmFlushedCalls.get());

            // 5. Simulate partial write / missing stream on terminal takeover -> MUST NOT initialize!
            log.streamExists = false;
            int initBefore = log.initCalls.get();
            TurnRecord completed = infra.turnStore().markTerminal(
                    "t1", claimed.ownership(), TurnStatus.COMPLETED, claimed.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "done", null, null, null);
            bridge.reconcileTerminal(completed);
            assertEquals(initBefore, log.initCalls.get(), "Terminal takeover must NEVER initialize missing stream");
        }
    }

    @Test
    void wipedExecutedTurnReturnsSnapshotsAndStreamIncompleteAcrossCursors013() {
        DurableInfrastructure infra = DurableInfrastructure.inMemory();
        AgentRuntime runtime = AgentRuntime.builder()
                .infrastructure(infra.runtime())
                .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED)
                .build();
        infra.runtime().sessionStore().create(
                SessionHeader.builder("s1").principalId("alice").tenantId("acme").build());
        infra.runtime().sessionStore().append("s1",
                new dev.openhusky.session.SessionEntry.MessageEntry("e1", null,
                        Instant.now(), Message.UserMessage.of("hi")));
        TurnRecord submitted = infra.turnStore().submit(
                ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.builder("s1", "hi").turnId("t1").build(),
                dev.openhusky.core.durable.TurnQuotas.unlimited(), null);
        var claimed = infra.turnStore().claimNextRunnable("w1", Duration.ofSeconds(30), null).orElseThrow();
        infra.turnStore().markTerminal(
                "t1", claimed.ownership(), TurnStatus.COMPLETED, claimed.turn().checkpoint(),
                RunTerminationReason.COMPLETED, "done", null, null, null);

        RecordingDurableLog log = new RecordingDurableLog();
        log.streamExists = false; // Wiped Redis!

        try (DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime)
                .turnStore(infra.turnStore()).toolExecutionJournal(infra.toolExecutionJournal())
                .workerEnabled(false).autoStart(false).build();
             AgUiRunner runner = AgUiRunner.builder(runtime).durableTurnRuntime(worker).eventStreamLog(log).build()) {

            for (long cursor : List.of(0L, 1L, 3L)) {
                List<EventStreamLog.SequencedEvent> frames = new ArrayList<>();
                runner.streamTurn("t1", ALICE, cursor, AbortSignal.none(), frames::add);
                assertEquals(3, frames.size(), "cursor=" + cursor);
                assertEquals(0L, frames.get(0).sequenceId());
                assertTrue(frames.get(0).event() instanceof AgUiEvent.StateSnapshot);
                assertEquals(0L, frames.get(1).sequenceId());
                assertTrue(frames.get(1).event() instanceof AgUiEvent.MessagesSnapshot);
                assertTrue(frames.get(2).event() instanceof AgUiEvent.RunError err
                        && "STREAM_INCOMPLETE".equals(err.code())
                        && Boolean.TRUE.equals(err.metadata().get("resyncFromSession"))
                        && "COMPLETED".equals(err.metadata().get("turnStatus"))
                        && Boolean.TRUE.equals(err.metadata().get("hasSnapshot")));
            }
        }
    }

    @Test
    void partialWriteWithoutFlushProofFailsWithStreamIncompleteInsteadOfSuccess() {
        DurableInfrastructure infra = DurableInfrastructure.inMemory();
        AgentRuntime runtime = AgentRuntime.builder().infrastructure(infra.runtime()).build();
        infra.turnStore().submit(
                ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.builder("s1", "hi").turnId("t2").build(),
                dev.openhusky.core.durable.TurnQuotas.unlimited(), null);
        var claimed = infra.turnStore().claimNextRunnable("w1", Duration.ofSeconds(30), null).orElseThrow();
        infra.turnStore().markTerminal(
                "t2", claimed.ownership(), TurnStatus.COMPLETED, claimed.turn().checkpoint(),
                RunTerminationReason.COMPLETED, "done", null, null, null);

        RecordingDurableLog log = new RecordingDurableLog();
        log.streamExists = true;
        log.attemptGen = 1L;
        log.flushedGen = 0L; // Flush NEVER confirmed!
        log.replayEvents = List.of(new EventStreamLog.SequencedEvent(
                1L, new AgUiEvent.RunStarted("s1", "t2", 1L, java.util.Map.of()),
                new EventStreamLog.StreamIdentity("s1", claimed.turn().executionIncarnation())));

        try (DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime)
                .turnStore(infra.turnStore()).toolExecutionJournal(infra.toolExecutionJournal())
                .workerEnabled(false).autoStart(false).build();
             AgUiRunner runner = AgUiRunner.builder(runtime).durableTurnRuntime(worker).eventStreamLog(log).build()) {
            List<EventStreamLog.SequencedEvent> frames = new ArrayList<>();
            runner.streamTurn("t2", ALICE, 0L, AbortSignal.none(), frames::add);
            assertTrue(frames.stream().anyMatch(f -> f.event() instanceof AgUiEvent.RunError err
                    && "STREAM_INCOMPLETE".equals(err.code())));
            assertFalse(frames.stream().anyMatch(f -> f.event() instanceof AgUiEvent.RunFinished));
        }
    }

    @Test
    void firstInspectionMissingDoesNotBypassFlushProofOrSequenceChecks() {
        DurableInfrastructure infra = DurableInfrastructure.inMemory();
        try (AgentRuntime runtime = AgentRuntime.builder().infrastructure(infra).build();
             DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime).workerEnabled(false).autoStart(false).build()) {
            for (boolean skipFrame : List.of(false, true)) {
                String id = "gap-" + skipFrame;
                var turn = infra.turnStore().submit(ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                        TurnSubmission.builder(id, "hi").turnId(id).build(),
                        dev.openhusky.core.durable.TurnQuotas.unlimited(), null);
                var log = new RecordingDurableLog();
                var identity = new EventStreamLog.StreamIdentity(id, turn.executionIncarnation());
                log.onSubscribe = () -> {
                    var claim = infra.turnStore().claimNextRunnable("worker", Duration.ofSeconds(10), null).orElseThrow();
                    infra.turnStore().markTerminal(id, claim.ownership(), TurnStatus.COMPLETED,
                            claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, null);
                    log.streamExists = true;
                    log.attemptGen = 1;
                    log.flushedGen = skipFrame ? 1 : 0;
                    log.replayEvents = List.of(new EventStreamLog.SequencedEvent(skipFrame ? 2 : 1,
                            new AgUiEvent.RunStarted(id, id, 1L, java.util.Map.of()), identity));
                };
                try (var runner = AgUiRunner.builder(runtime).durableTurnRuntime(worker).eventStreamLog(log).build()) {
                    List<EventStreamLog.SequencedEvent> frames = new ArrayList<>();
                    runner.streamTurn(id, ALICE, 0L, AbortSignal.none(), frames::add);
                    assertTrue(frames.stream().anyMatch(f -> f.event() instanceof AgUiEvent.RunError err
                            && "STREAM_INCOMPLETE".equals(err.code())));
                }
            }
        }
    }

    @Test
    void jdkHttpMapsDirectUnavailableTo503DirectMissingTo404AndDurableUnavailableToSse() throws Exception {
        DurableInfrastructure infra = DurableInfrastructure.inMemory();
        AgentRuntime runtime = AgentRuntime.builder()
                .infrastructure(infra.runtime())
                .sessionAccessPolicy(SessionAccessPolicy.UNRESTRICTED)
                .build();
        infra.turnStore().submit(
                ALICE, SessionAccessPolicy.UNRESTRICTED,
                TurnSubmission.builder("s1", "hi").turnId("t3").build(),
                dev.openhusky.core.durable.TurnQuotas.unlimited(), null);

        RecordingDurableLog log = new RecordingDurableLog();
        log.throwUnavailable = true;

        try (DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime)
                .turnStore(infra.turnStore()).toolExecutionJournal(infra.toolExecutionJournal())
                .workerEnabled(false).autoStart(false).build();
             AgUiRunner runner = AgUiRunner.builder(runtime).durableTurnRuntime(worker).eventStreamLog(log).build()) {

            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var executor = HuskyExecutors.newVirtualOrCachedExecutor("test-agui-");
            server.setExecutor(executor);
            server.createContext("/agui", AgUiJdkHttpHandler.of(runner));
            server.start();
            try {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.getAddress().getPort();

                // 1. Direct run while Redis down -> 503
                var direct503 = client.send(HttpRequest.newBuilder(
                        URI.create(base + "/agui/runs/direct-1/stream?threadId=s1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(503, direct503.statusCode());

                // 2. Durable turn while Redis down -> 200 SSE with STREAM_BACKEND_UNAVAILABLE & retryable=true
                var durableResp = client.send(HttpRequest.newBuilder(
                        URI.create(base + "/agui/turns/t3/events")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, durableResp.statusCode());
                assertTrue(durableResp.body().contains("STREAM_BACKEND_UNAVAILABLE"));
                assertTrue(durableResp.body().contains("\"retryable\":true"));
                assertEquals(0, log.metadataCallsBeforeDurableAuth.get(),
                        "Must NOT read streamMetadata before JDBC auth for Durable turn");

                // 3. Direct missing binding even under UNRESTRICTED with ?threadId=s1 -> 404
                log.throwUnavailable = false;
                log.streamExists = false;
                var direct404 = client.send(HttpRequest.newBuilder(
                        URI.create(base + "/agui/runs/unknown-direct/stream?threadId=s1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, direct404.statusCode());
            } finally {
                server.stop(0);
                HuskyExecutors.close(executor);
            }
        }
    }

    private static final class RecordingDurableLog implements EventStreamLog, DurableStreamAccess {
        Runnable onSubscribe;
        volatile boolean streamExists;
        volatile boolean throwUnavailable;
        volatile long lastAttemptGen;
        volatile long attemptGen;
        volatile long flushedGen;
        volatile List<SequencedEvent> replayEvents = List.of();
        final AtomicInteger initCalls = new AtomicInteger();
        final AtomicInteger attachCalls = new AtomicInteger();
        final AtomicInteger confirmFlushedCalls = new AtomicInteger();
        final AtomicInteger metadataCallsBeforeDurableAuth = new AtomicInteger();

        @Override public Optional<DurableStreamAccess> durableStreamAccess() { return Optional.of(this); }
        @Override public AttachOutcome attachExisting(String runId, String sessionId, String inc) {
            attachCalls.incrementAndGet();
            return streamExists ? AttachOutcome.ATTACHED : AttachOutcome.MISSING;
        }
        @Override public DurableClaimResult initializeIfAbsent(String runId, String sessionId, String inc, long g, long a) {
            initCalls.incrementAndGet();
            streamExists = true;
            lastAttemptGen = a;
            attemptGen = a;
            return DurableClaimResult.claimed(new WriterClaimResult(Math.max(1L, g), 0L, OpenSpansSnapshot.EMPTY, false));
        }
        @Override public DurableClaimResult claimExistingWriter(String runId, String sessionId, String inc, long g, Long a) {
            if (!streamExists) return DurableClaimResult.missing();
            if (a != null) attemptGen = a;
            return DurableClaimResult.claimed(new WriterClaimResult(g, 0L, OpenSpansSnapshot.EMPTY, false));
        }
        @Override public boolean confirmFlushed(String runId, String sessionId, String inc, long g, long a) {
            confirmFlushedCalls.incrementAndGet();
            flushedGen = a;
            return true;
        }
        @Override public ReplayInspection inspectReplay(String runId, StreamIdentity expected, long afterSeq, int limit) {
            if (throwUnavailable) {
                return new ReplayInspection(ReplayStatus.UNAVAILABLE, null, 0L, false, 0L, 0L, List.of(), "redis down");
            }
            if (!streamExists) {
                return new ReplayInspection(ReplayStatus.MISSING, null, 0L, false, 0L, 0L, List.of(), "");
            }
            StreamMetadata meta = new StreamMetadata(
                    expected != null ? expected.sessionId() : "s1", 1L, true,
                    replayEvents.size(), Instant.now(), expected != null ? expected.incarnation() : null);
            return new ReplayInspection(ReplayStatus.REPLAYABLE, meta, 0L, false, attemptGen, flushedGen, replayEvents, "");
        }
        @Override public Duration healthyCheckInterval() { return Duration.ofMillis(80); }
        @Override public Optional<StreamMetadata> streamMetadata(String runId) {
            if (runId.startsWith("t")) metadataCallsBeforeDurableAuth.incrementAndGet();
            if (throwUnavailable) throw new DurableInfrastructureException("redis down");
            return Optional.empty();
        }
        @Override public long append(String runId, AgUiEvent event) { return 1L; }
        @Override public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) { return List.of(); }
        @Override public void markTerminal(String runId) {}
        @Override public boolean hasCursor(String runId, long afterSequenceId) { return false; }
        @Override public boolean isTerminal(String runId) { return false; }
        @Override public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
            if (onSubscribe != null) onSubscribe.run();
            return () -> {};
        }
        @Override public AutoCloseable onTerminal(String runId, Runnable listener) { return () -> {}; }
        @Override public void registerRunThread(String runId, String threadId) {}
        @Override public Optional<String> threadIdForRun(String runId) { return Optional.empty(); }
        @Override public Optional<String> activeRunIdForThread(String threadId) { return Optional.empty(); }
    }
}
