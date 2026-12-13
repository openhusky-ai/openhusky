package dev.openhusky.agui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class AgUiStreamTailerAndOptimizationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("agui-opt-model", 64_000, 2_048);

    @Test
    void inMemoryEventStreamLogOnTerminalFiresImmediatelyWhenAlreadyTerminal() {
        InMemoryEventStreamLog log = new InMemoryEventStreamLog();
        String runId = "run-already-terminal";
        log.append(runId, new AgUiEvent.RunStarted("t1", runId, 1L, Map.of()));
        log.markTerminal(runId);

        AtomicInteger fired = new AtomicInteger();
        try (AutoCloseable sub = log.onTerminal(runId, fired::incrementAndGet)) {
            assertEquals(1, fired.get(), "onTerminal must invoke listener immediately when run is already terminal");
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test
    void idleTailWaitWokenByOnTerminalPerformsZeroIsTerminalPolls() throws Exception {
        InMemoryEventStreamLog delegate = new InMemoryEventStreamLog();
        AtomicInteger isTerminalCalls = new AtomicInteger();
        EventStreamLog countingLog = new EventStreamLog() {
            @Override public long append(String runId, AgUiEvent event) { return delegate.append(runId, event); }
            @Override public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
                return delegate.readAfter(runId, afterSequenceId, limit);
            }
            @Override public void markTerminal(String runId) { delegate.markTerminal(runId); }
            @Override public boolean hasCursor(String runId, long afterSequenceId) {
                return delegate.hasCursor(runId, afterSequenceId);
            }
            @Override public boolean isTerminal(String runId) {
                isTerminalCalls.incrementAndGet();
                return delegate.isTerminal(runId);
            }
            @Override public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
                return delegate.subscribe(runId, listener);
            }
            @Override public AutoCloseable onTerminal(String runId, Runnable listener) {
                return delegate.onTerminal(runId, listener);
            }
            @Override public void registerRunThread(String runId, String threadId) {
                delegate.registerRunThread(runId, threadId);
            }
            @Override public Optional<StreamMetadata> streamMetadata(String runId) {
                return delegate.streamMetadata(runId);
            }
            @Override public Optional<String> threadIdForRun(String runId) {
                return delegate.threadIdForRun(runId);
            }
            @Override public Optional<String> activeRunIdForThread(String threadId) {
                return delegate.activeRunIdForThread(threadId);
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .eventStreamLog(countingLog)
                    .build();
            AgUiRunStreamTailer tailer = new AgUiRunStreamTailer(runner, 32, Duration.ofSeconds(30));

            String runId = "run-idle-wake";
            runtime.sessionStore().create(SessionHeader.defaults("t-idle"));
            delegate.append(runId, new AgUiEvent.RunStarted("t-idle", runId, 1L, Map.of()));

            CountDownLatch sawFirstEvent = new CountDownLatch(1);
            List<EventStreamLog.SequencedEvent> received = new CopyOnWriteArrayList<>();
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> tailFuture = exec.submit(() -> tailer.streamRun(
                        runId, null, null, 0L, AbortSignal.none(), se -> {
                            received.add(se);
                            sawFirstEvent.countDown();
                        }));

                assertTrue(sawFirstEvent.await(3, TimeUnit.SECONDS));
                // Reset counter once tailer is parked in idle wait
                Thread.sleep(30);
                isTerminalCalls.set(0);

                // Wait 300ms (previous 100ms polling loop would have called isTerminal >= 3 times)
                Thread.sleep(300);
                assertEquals(0, isTerminalCalls.get(),
                        "Event-driven tailer must perform 0 isTerminal polls during idle wait");

                // Wake instantaneously via markTerminal
                delegate.markTerminal(runId);
                tailFuture.get(3, TimeUnit.SECONDS);
                assertEquals(0, isTerminalCalls.get(),
                        "onTerminal wakeup should exit cleanly without polling isTerminal");
                assertEquals(1, received.size());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void boundedTailBufferOverflowUnderSlowConsumerRecoversGapFreeWithoutDroppingTerminal() throws Exception {
        InMemoryEventStreamLog streamLog = new InMemoryEventStreamLog(500, Duration.ofMinutes(5));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .eventStreamLog(streamLog)
                    .build();
            // Tiny capacity = 4 to guarantee overflow under burst
            AgUiRunStreamTailer tailer = new AgUiRunStreamTailer(runner, 4, Duration.ofSeconds(30));

            String runId = "run-overflow-recovery";
            runtime.sessionStore().create(SessionHeader.defaults("t-ovf"));
            streamLog.append(runId, new AgUiEvent.RunStarted("t-ovf", runId, 1L, Map.of()));

            CountDownLatch consumerBlockedOnFirst = new CountDownLatch(1);
            CountDownLatch releaseConsumer = new CountDownLatch(1);
            List<Long> receivedSeqs = new CopyOnWriteArrayList<>();

            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> tailFuture = exec.submit(() -> tailer.streamRun(
                        runId, null, null, 0L, AbortSignal.none(), se -> {
                            receivedSeqs.add(se.sequenceId());
                            if (se.sequenceId() == 1L) {
                                consumerBlockedOnFirst.countDown();
                                try {
                                    assertTrue(releaseConsumer.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new RuntimeException(e);
                                }
                            }
                        }));

                assertTrue(consumerBlockedOnFirst.await(3, TimeUnit.SECONDS));

                // Burst 39 more events (total 40) + markTerminal while consumer is blocked (capacity=4 overflows!)
                for (int i = 2; i <= 40; i++) {
                    streamLog.append(runId, new AgUiEvent.TextMessageContent("m1", "chunk-" + i, i, Map.of()));
                }
                streamLog.markTerminal(runId);

                // Unblock slow consumer: must recover 100% gap-free and still exit on terminal!
                releaseConsumer.countDown();
                tailFuture.get(5, TimeUnit.SECONDS);

                List<Long> expected = new ArrayList<>();
                for (long i = 1; i <= 40; i++) {
                    expected.add(i);
                }
                assertEquals(expected, receivedSeqs,
                        "Slow consumer overflow recovery must deliver every event 1..40 gap-free and exit on terminal");
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void boundedTailBufferAbortWakesImmediatelyEvenWhenOverflowed() throws Exception {
        InMemoryEventStreamLog streamLog = new InMemoryEventStreamLog(500, Duration.ofMinutes(5));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .eventStreamLog(streamLog)
                    .build();
            AgUiRunStreamTailer tailer = new AgUiRunStreamTailer(runner, 2, Duration.ofSeconds(30));

            String runId = "run-overflow-abort";
            runtime.sessionStore().create(SessionHeader.defaults("t-abort"));
            streamLog.append(runId, new AgUiEvent.RunStarted("t-abort", runId, 1L, Map.of()));

            CountDownLatch consumerBlocked = new CountDownLatch(1);
            CountDownLatch releaseConsumer = new CountDownLatch(1);
            AbortSignal.Controller abortCtrl = AbortSignal.create();
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> tailFuture = exec.submit(() -> tailer.streamRun(
                        runId, null, null, 0L, abortCtrl.signal(), se -> {
                            if (se.sequenceId() == 1L) {
                                consumerBlocked.countDown();
                                try {
                                    assertTrue(releaseConsumer.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }));

                assertTrue(consumerBlocked.await(3, TimeUnit.SECONDS));
                for (int i = 2; i <= 10; i++) {
                    streamLog.append(runId, new AgUiEvent.TextMessageContent("m1", "x", i, Map.of()));
                }
                abortCtrl.abort("client disconnect");
                releaseConsumer.countDown();
                tailFuture.get(3, TimeUnit.SECONDS);
            } finally {
                exec.shutdownNow();
                abortCtrl.close();
            }
        }
    }

    @Test
    void approveWithoutThreadIdUsesApprovalIndexAndZeroSessionListCallsAndRunUsesInitialState() throws Exception {
        SpySessionStore store = new SpySessionStore(new InMemorySessionStore());
        String threadId = "t-approve-index";
        store.create(SessionHeader.defaults(threadId));
        store.appendToLeaf(threadId, p -> new SessionEntry.StatePatchEntry(
                "sp-init", p, Instant.now(), "cart", Map.of("count", 5)));

        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc1", "charge_card", "{\"amount\":10}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("charged ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool chargeTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("charge_card", "Charge",
                    MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("charged");
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .tool(chargeTool)
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime).build();
            store.resetCounts();

            // 1. Trigger suspended approval run; verify initial StateSnapshot uses RunStarted.initialState() (0 extra reads)
            List<AgUiEvent> run1Events = new CopyOnWriteArrayList<>();
            AgUiRunInput input = new AgUiRunInput(
                    threadId, "run-suspend-1", Map.of(),
                    List.of(new AgUiRunInput.InputMessage("u1", "user", "charge $10")),
                    List.of(), List.of(), Map.of());
            RunResult suspended = runner.run(input, Principal.anonymous(),
                    RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build(),
                    AbortSignal.none(), run1Events::add);

            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();
            assertTrue(run1Events.stream().anyMatch(e -> e instanceof AgUiEvent.StateSnapshot snap
                    && Map.of("count", 5).equals(snap.snapshot().get("cart"))),
                    "RunStarted must emit initial StateSnapshot from RunStarted.initialState()");
            assertEquals(0, store.activeBranchReads(), "Suspended run must perform 0 getActiveBranch reads");
            assertEquals(1, store.headReads(), "Only openSession should call loadHead (0 extra reads for StateSnapshot)");

            // 2. getThreadStatus uses single O(1) loadHead and 0 getActiveBranch
            store.resetCounts();
            ThreadStatus status = runner.getThreadStatus(threadId, Principal.anonymous());
            assertEquals(ThreadStatus.State.SUSPENDED_WAITING_APPROVAL, status.state());
            assertEquals(approvalId, status.pendingApproval().approvalId());
            assertEquals(1, store.headReads());
            assertEquals(0, store.activeBranchReads());

            // 3. POST /approve WITHOUT threadId over HTTP: must use findSessionIdByApprovalId and 0 list() calls!
            AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                    .runOptionsResolver((ex, in, p) -> RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build())
                    .build();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", handler);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            try {
                store.resetCounts();
                int port = server.getAddress().getPort();
                HttpClient client = HttpClient.newHttpClient();
                String body = "{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}";
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/approve"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());

                assertEquals(200, resp.statusCode(), "POST /approve without threadId failed: " + resp.body());
                assertTrue(resp.body().contains("charged ok") || resp.body().contains("COMPLETED"),
                        "POST /approve must actually resume suspended run; body=" + resp.body());
                assertEquals(0, store.listCalls(), "POST /approve without threadId must perform 0 store.list() scans");
                assertTrue(store.approvalLookups() >= 1, "POST /approve must use O(1) findSessionIdByApprovalId");
            } finally {
                server.stop(0);
            }
        }
    }

    private static final class SpySessionStore implements SessionStore {
        private final SessionStore delegate;
        private final AtomicInteger listCalls = new AtomicInteger();
        private final AtomicInteger approvalLookups = new AtomicInteger();
        private final AtomicInteger headReads = new AtomicInteger();
        private final AtomicInteger activeBranchReads = new AtomicInteger();

        SpySessionStore(SessionStore delegate) {
            this.delegate = delegate;
        }

        void resetCounts() {
            listCalls.set(0);
            approvalLookups.set(0);
            headReads.set(0);
            activeBranchReads.set(0);
        }

        int listCalls() { return listCalls.get(); }
        int approvalLookups() { return approvalLookups.get(); }
        int headReads() { return headReads.get(); }
        int activeBranchReads() { return activeBranchReads.get(); }

        @Override public SessionHeader create(SessionHeader header) { return delegate.create(header); }
        @Override public Optional<SessionHeader> getHeader(String sessionId) { return delegate.getHeader(sessionId); }
        @Override public SessionEntry append(String sessionId, SessionEntry entry) { return delegate.append(sessionId, entry); }
        @Override public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> f) { return delegate.appendToLeaf(sessionId, f); }
        @Override public SessionEntry appendToLeafIfMatch(String sessionId, String expectedLeafId, Function<String, SessionEntry> f) {
            return delegate.appendToLeafIfMatch(sessionId, expectedLeafId, f);
        }
        @Override public SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch, Function<String, SessionEntry> f) {
            return delegate.appendToLeafFenced(sessionId, expectedEpoch, f);
        }
        @Override public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
            return delegate.advanceFencingEpoch(sessionId, minPreviousEpoch);
        }
        @Override public Optional<String> currentLeafId(String sessionId) { return delegate.currentLeafId(sessionId); }
        @Override public void setLeaf(String sessionId, String leafEntryId) { delegate.setLeaf(sessionId, leafEntryId); }
        @Override public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
            if (leafEntryId == null) {
                activeBranchReads.incrementAndGet();
            }
            return delegate.getBranch(sessionId, leafEntryId);
        }
        @Override public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
            return delegate.loadActiveWindow(sessionId);
        }
        @Override public Optional<SessionHead> loadHead(String sessionId) {
            headReads.incrementAndGet();
            return delegate.loadHead(sessionId);
        }
        @Override public Optional<String> findSessionIdByApprovalId(String approvalId) {
            approvalLookups.incrementAndGet();
            return delegate.findSessionIdByApprovalId(approvalId);
        }
        @Override public List<SessionEntry> getAllEntries(String sessionId) { return delegate.getAllEntries(sessionId); }
        @Override public String fork(String s, String f, String t) { return delegate.fork(s, f, t); }
        @Override public String fork(String s, String f, SessionHeader t) { return delegate.fork(s, f, t); }
        @Override public List<SessionSummary> list(SessionQuery query) {
            listCalls.incrementAndGet();
            return delegate.list(query);
        }
        @Override public boolean delete(String sessionId) { return delegate.delete(sessionId); }
    }
}
