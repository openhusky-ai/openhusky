package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
import dev.openhusky.session.StaleSessionWriteException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class StepProjectionSnapshotTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 128_000, 4_096);

    @Test
    void singleStepWithParallelSequentialAndApprovalToolsReadsActiveBranchOnce() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        PermissionPolicy policy = PermissionPolicy.requireApprovalForWrites();
        String sessionId = "s-single-read-step";
        store.create(SessionHeader.defaults(sessionId));
        store.appendToLeaf(sessionId, parent -> new SessionEntry.ApprovalGrantEntry(
                UUID.randomUUID().toString(), parent, Instant.now(),
                "pre_approved_write", policy.fingerprint(), false));

        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "par_a", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "par_b", "{}"),
                                        new ContentBlock.ToolCallBlock("c3", "seq_read", "{}"),
                                        new ContentBlock.ToolCallBlock("c4", "pre_approved_write", "{}"),
                                        new ContentBlock.ToolCallBlock("c5", "write_one", "{}"),
                                        new ContentBlock.ToolCallBlock("c6", "write_two", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("all done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicReference<Object> seqSeenFromParA = new AtomicReference<>();
        AtomicInteger approvalPrompts = new AtomicInteger();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(policy)
                .approvalHandler((req, sig) -> {
                    approvalPrompts.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .tool(tool("par_a", ToolExecutionMode.PARALLEL_SAFE, true,
                        (ctx, args) -> ToolResult.okWithState("a", "work", Map.of("fromParA", "yes"))))
                .tool(tool("par_b", ToolExecutionMode.PARALLEL_SAFE, true,
                        (ctx, args) -> ToolResult.ok("b")))
                .tool(tool("seq_read", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> state =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    seqSeenFromParA.set(state.getOrDefault("work", Map.of()).get("fromParA"));
                    return ToolResult.ok("read");
                }))
                .tool(tool("pre_approved_write", ToolExecutionMode.SEQUENTIAL, false,
                        (ctx, args) -> ToolResult.ok("pre-approved")))
                .tool(tool("write_one", ToolExecutionMode.SEQUENTIAL, false,
                        (ctx, args) -> ToolResult.ok("w1")))
                .tool(tool("write_two", ToolExecutionMode.SEQUENTIAL, false,
                        (ctx, args) -> ToolResult.ok("w2")))
                .build()) {

            AgentSession session = runtime.openSession(sessionId, Principal.anonymous());
            store.resetBranchReads();

            RunResult result = session.prompt("run all tools");
            assertEquals("all done", result.finalText());
            assertEquals("yes", seqSeenFromParA.get(),
                    "Sequential tool must observe parallel tool stateDelta without extra DB read");
            assertEquals(2, approvalPrompts.get(),
                    "pre_approved_write should skip prompt while write_one & write_two prompt");
            // Single-run RunWindowState loads active window once (0 getActiveBranch reads)
            assertEquals(0, store.activeBranchReads(),
                    "Expected 0 getActiveBranch reads with RunWindowState");
            assertEquals(1, store.activeWindowReads(),
                    "Expected exactly 1 loadActiveWindow read for the entire multi-step run");
        }
    }

    @Test
    void eagerParallelSequentialStateDeltaCopyOnWriteAndImmutability() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        ContentBlock.ToolCallBlock eagerCall = new ContentBlock.ToolCallBlock("c-eager", "eager_writer", "{}");
        ContentBlock.ToolCallBlock par1Call = new ContentBlock.ToolCallBlock("c-par1", "par_1", "{}");
        ContentBlock.ToolCallBlock par2Call = new ContentBlock.ToolCallBlock("c-par2", "par_2", "{}");
        ContentBlock.ToolCallBlock seq1Call = new ContentBlock.ToolCallBlock("c-seq1", "seq_delete", "{}");
        ContentBlock.ToolCallBlock seq2Call = new ContentBlock.ToolCallBlock("c-seq2", "seq_verify", "{}");

        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                onEvent.accept(new StreamEvent.ToolCallEnd(0, eagerCall));
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(eagerCall, par1Call, par2Call, seq1Call, seq2Call),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("cow verified"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicReference<Map<String, Map<String, Object>>> par1SnapshotRef = new AtomicReference<>();
        AtomicReference<Object> par2SawEager = new AtomicReference<>();
        AtomicReference<Map<String, Object>> seq1SawCart = new AtomicReference<>();
        AtomicReference<Map<String, Map<String, Object>>> seq2SawState = new AtomicReference<>();
        List<AgentEvent.StateDelta> deltaEvents = new CopyOnWriteArrayList<>();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .tool(tool("eager_writer", ToolExecutionMode.PARALLEL_SAFE, true,
                        (ctx, args) -> ToolResult.okWithState("eager", "   ", Map.of("eagerKey", "v1"))))
                .tool(tool("par_1", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    par1SnapshotRef.set(st);
                    return ToolResult.okWithState("p1", "cart", Map.of("item", "shoe", "coupon", "SAVE10"));
                }))
                .tool(tool("par_2", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    par2SawEager.set(st.getOrDefault("default", Map.of()).get("eagerKey"));
                    return ToolResult.ok("p2");
                }))
                .tool(tool("seq_delete", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    seq1SawCart.set(st.get("cart"));
                    Map<String, Object> clearAll = new LinkedHashMap<>();
                    clearAll.put("item", null);
                    clearAll.put("coupon", null);
                    return ToolResult.okWithState("deleted", "cart", clearAll);
                }))
                .tool(tool("seq_verify", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    seq2SawState.set(st);
                    return ToolResult.ok("verified");
                }))
                .build()) {

            AgentSession session = runtime.openSession("s-cow", Principal.anonymous());
            store.resetBranchReads();

            RunResult result = session.prompt("go", event -> {
                if (event instanceof AgentEvent.StateDelta sd) {
                    deltaEvents.add(sd);
                }
            });

            assertEquals("cow verified", result.finalText());
            assertEquals("v1", par2SawEager.get(), "Parallel batch must see eager tool's normalized default namespace state");
            assertEquals(Map.of("item", "shoe", "coupon", "SAVE10"), seq1SawCart.get());
            assertTrue(seq2SawState.get().containsKey("cart"),
                    "Deleting all keys in namespace must retain empty namespace map like SessionProjector");
            assertEquals(Map.of(), seq2SawState.get().get("cart"));
            assertFalse(par1SnapshotRef.get().containsKey("cart"),
                    "Earlier tool's projectedState snapshot must remain immutable under CoW");
            assertEquals("default", deltaEvents.get(0).namespace(),
                    "Blank namespace must be normalized to 'default' in StateDelta event");
            assertEquals(session.projectedState(), seq2SawState.get(),
                    "In-memory CoW state must exactly match SessionProjector.project(branch).state()");
            assertEquals(0, store.activeBranchReads(),
                    "Run and projectedState() must use 0 getActiveBranch reads");
            assertEquals(1, store.activeWindowReads(),
                    "Run itself should load active window only once");
            assertEquals(1, store.headReads(),
                    "Trailing session.projectedState() should use O(1) loadHead");
        }
    }

    @Test
    void crossPodPolicyRevocationIsNotBypassedOnReusedSessionHandleAndWildcardGrantWorks() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (calls.incrementAndGet() % 2 == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-" + calls.get(), "write_doc", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("ok-" + calls.get()),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicInteger promptsA = new AtomicInteger();
        AtomicInteger promptsB = new AtomicInteger();
        AgentTool writeDoc = tool("write_doc", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("written"));

        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a")
                .provider(provider)
                .model(MODEL)
                .tool(writeDoc)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, sig) -> {
                    promptsA.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
             AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b")
                .provider(provider)
                .model(MODEL)
                .tool(writeDoc)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, sig) -> {
                    promptsB.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build()) {

            Principal user = Principal.of("u1", "acme");
            AgentSession sessionA = podA.openSession("s-cross-pod-revoke", user);
            AgentSession sessionB = podB.openSession("s-cross-pod-revoke", user);

            // Turn 1 on Pod A: APPROVE_SESSION persisted
            sessionA.prompt("t1");
            assertEquals(1, promptsA.get());

            // Turn 2 on Pod B (reused handle): honors persisted grant with 0 extra DB reads and 0 prompts
            store.resetBranchReads();
            sessionB.prompt("t2");
            assertEquals(0, promptsB.get());
            assertEquals(0, store.activeBranchReads());
            assertEquals(1, store.activeWindowReads());

            // Pod A revokes session approvals via setPermissionPolicy -> appends cleared=true
            sessionA.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());

            // Turn 3 on SAME sessionB handle: MUST prompt again (snapshot did NOT pollute local cache)
            sessionB.prompt("t3");
            assertEquals(1, promptsB.get(),
                    "Reused AgentSession handle on Pod B must NOT bypass cross-pod policy revocation");

            // Wildcard "*" persisted grant works via StepProjectionSnapshot with 0 extra DB reads
            store.appendToLeaf("s-cross-pod-revoke", parent -> new SessionEntry.ApprovalGrantEntry(
                    UUID.randomUUID().toString(), parent, Instant.now(),
                    "*", PermissionPolicy.requireApprovalForWrites().fingerprint(), false));
            store.resetBranchReads();
            sessionB.prompt("t4");
            assertEquals(1, promptsB.get(), "Wildcard '*' grant must approve without prompting");
            assertEquals(0, store.activeBranchReads());
            assertEquals(1, store.activeWindowReads());
        }
    }

    @Test
    void concurrentSetPermissionPolicyDuringSnapshotWindowCannotBypassRevocation() throws Exception {
        CountDownLatch enteredClearAppend = new CountDownLatch(1);
        CountDownLatch allowClearAppendToFinish = new CountDownLatch(1);
        AtomicBoolean interceptNextClear = new AtomicBoolean(false);

        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore()) {
            @Override
            public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory) {
                if (interceptNextClear.compareAndSet(true, false)) {
                    // Pause BEFORE acquiring InMemorySessionStore's per-session lock so prompt() can read branch concurrently.
                    enteredClearAppend.countDown();
                    try {
                        assertTrue(allowClearAppendToFinish.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                }
                return super.appendToLeaf(sessionId, entryFactory);
            }
        };

        PermissionPolicy policy = PermissionPolicy.requireApprovalForWrites();
        String sessionId = "s-policy-race";
        store.create(SessionHeader.defaults(sessionId));
        store.appendToLeaf(sessionId, parent -> new SessionEntry.ApprovalGrantEntry(
                UUID.randomUUID().toString(), parent, Instant.now(),
                "write_doc", policy.fingerprint(), false));

        CountDownLatch clearFinished = new CountDownLatch(1);
        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                // ModelStepExecutor has already snapshotted branch & policyGen; now let setPermissionPolicy finish!
                allowClearAppendToFinish.countDown();
                try {
                    assertTrue(clearFinished.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "write_doc", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicInteger prompts = new AtomicInteger();
        ExecutorService bg = Executors.newSingleThreadExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(policy)
                .approvalHandler((req, sig) -> {
                    prompts.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .tool(tool("write_doc", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("ok")))
                .build()) {

            AgentSession session = runtime.openSession(sessionId, Principal.anonymous());
            interceptNextClear.set(true);

            Future<?> policySwitch = bg.submit(() -> {
                session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());
                clearFinished.countDown();
            });
            assertTrue(enteredClearAppend.await(5, TimeUnit.SECONDS),
                    "setPermissionPolicy should pause right before persisting cleared=true");

            RunResult result = session.prompt("try write");
            policySwitch.get(5, TimeUnit.SECONDS);

            assertEquals("done", result.finalText());
            assertEquals(1, prompts.get(),
                    "Snapshot captured between policyGen bump and cleared=true persist MUST NOT bypass revocation");
        } finally {
            bg.shutdownNow();
        }
    }

    @Test
    void concurrentModelChangeDuringFullCompactionDoesNotDivergeHeadAndActiveWindow() {
        InMemorySessionStore store = new InMemorySessionStore();
        String sid = "s-concurrent-full-compact";
        store.create(SessionHeader.defaults(sid));
        store.appendToLeaf(sid, parent -> new SessionEntry.ModelChangeEntry(
                "e1", parent, Instant.now(), "test", "model-v1", "initial"));
        store.appendToLeaf(sid, parent -> new SessionEntry.MessageEntry(
                "e2", parent, Instant.now(), Message.UserMessage.of("hello")));

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        AtomicBoolean switchedModelDuringPrepare = new AtomicBoolean(false);
        ContextStrategy strategy = req -> {
            if (switchedModelDuringPrepare.compareAndSet(false, true)) {
                // Simulate concurrent control-plane setModel landing while full compaction summarizes
                store.appendToLeaf(sid, parent -> new SessionEntry.ModelChangeEntry(
                        "e-concurrent-m2", parent, Instant.now(), "test", "model-v2", "switch"));
            }
            return new ContextPipeline.PreparedContext(
                    List.of(Message.UserMessage.of("summary")),
                    true,
                    "Full summary",
                    null, // full compaction (firstKeptEntryId == null)
                    1,
                    1,
                    100,
                    Map.of());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .contextStrategy(strategy)
                .build()) {
            AgentSession session = runtime.openSession(sid, Principal.anonymous());
            assertTrue(session.compactNow());

            SessionHead head = store.loadHead(sid).orElseThrow();
            ActiveSessionWindow window = store.loadActiveWindow(sid).orElseThrow();
            SessionProjection windowProj = SessionProjector.project(window.entries());
            SessionProjection fullProj = SessionProjector.project(store.getActiveBranch(sid));

            assertEquals("model-v2", head.snapshot().activeModel().modelId());
            assertNotNull(windowProj.activeModel());
            assertEquals("model-v2", windowProj.activeModel().modelId());
            assertNotNull(fullProj.activeModel());
            assertEquals("model-v2", fullProj.activeModel().modelId());

            SessionEntry.CompactionEntry persistedCompaction = store.getActiveBranch(sid).stream()
                    .filter(SessionEntry.CompactionEntry.class::isInstance)
                    .map(SessionEntry.CompactionEntry.class::cast)
                    .reduce((first, second) -> second)
                    .orElseThrow();
            assertNotNull(persistedCompaction.baseSnapshot());
            assertNotNull(persistedCompaction.baseSnapshot().activeModel());
            assertEquals("model-v2", persistedCompaction.baseSnapshot().activeModel().modelId());
        }
    }

    @Test
    void fullCompactionFencingEpochLossImmediatelyRethrowsWithoutRetry() {
        AtomicInteger fencedAppendAttempts = new AtomicInteger();
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore()) {
            @Override
            public SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch,
                                                   Function<String, SessionEntry> entryFactory) {
                fencedAppendAttempts.incrementAndGet();
                return super.appendToLeafFenced(sessionId, expectedEpoch, entryFactory);
            }
        };
        String sid = "s-full-compact-fence-loss";
        store.create(SessionHeader.defaults(sid));
        store.appendToLeaf(sid, parent -> new SessionEntry.MessageEntry(
                "e1", parent, Instant.now(), Message.UserMessage.of("hello")));

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        ContextStrategy strategy = req -> {
            // Simulate a newer pod advancing fencing epoch far ahead while compaction runs
            store.appendToLeafFenced(sid, 999L, parent -> new SessionEntry.ModelChangeEntry(
                    "e-newer-pod", parent, Instant.now(), "test", "model-newer", "takeover"));
            return new ContextPipeline.PreparedContext(
                    List.of(Message.UserMessage.of("summary")),
                    true,
                    "Full summary",
                    null,
                    1,
                    1,
                    100,
                    Map.of());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .contextStrategy(strategy)
                .build()) {
            AgentSession session = runtime.openSession(sid, Principal.anonymous());
            store.resetBranchReads();
            fencedAppendAttempts.set(0);

            StaleSessionWriteException ex = assertThrows(StaleSessionWriteException.class, session::compactNow);
            assertNotNull(ex.expectedEpoch(), "Fencing-epoch loss must preserve expectedEpoch");
            // 1 append from strategy (epoch=999) + 1 fenced compaction attempt that immediately failed without retry
            assertEquals(2, fencedAppendAttempts.get(),
                    "Full compaction MUST NOT retry when StaleSessionWriteException carries expectedEpoch");
            assertEquals(0, store.headReads(),
                    "Fencing-epoch loss must immediately rethrow without calling loadHead()");
        }
    }

    @Test
    void resumeApprovalReusesSingleBranchReadAndPropagatesStateAndApprovals() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        PermissionPolicy policy = PermissionPolicy.requireApprovalForWrites();

        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "write_step", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "read_step", "{}"),
                                        new ContentBlock.ToolCallBlock("c3", "write_step", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("resumed ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicReference<Object> readSawResumedState = new AtomicReference<>();
        AtomicReference<Object> secondWriteSawReadState = new AtomicReference<>();
        AtomicInteger writeExecs = new AtomicInteger();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(policy)
                .tool(tool("write_step", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
                    int n = writeExecs.incrementAndGet();
                    if (n == 1) {
                        return ToolResult.okWithState("w1", "resumeNs", Map.of("fromResumed", "v1"));
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    secondWriteSawReadState.set(st.getOrDefault("resumeNs", Map.of()).get("fromRead"));
                    return ToolResult.ok("w2");
                }))
                .tool(tool("read_step", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    readSawResumedState.set(st.getOrDefault("resumeNs", Map.of()).get("fromResumed"));
                    return ToolResult.okWithState("r1", "resumeNs", Map.of("fromRead", "v2"));
                }))
                .build()) {

            AgentSession session = runtime.openSession("s-resume-opt", Principal.anonymous());
            RunResult suspended = session.prompt("start",
                    RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build(), null);
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            store.resetBranchReads();
            RunResult resumed = session.resumeApproval(
                    approvalId,
                    ApprovalDecision.approveForSession(),
                    RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build(),
                    null);

            assertEquals("resumed ok", resumed.finalText());
            assertEquals("v1", readSawResumedState.get());
            assertEquals("v2", secondWriteSawReadState.get());
            assertEquals(2, writeExecs.get());
            // 1 loadActiveWindow shared across resumeApproval + remaining tools + step 2 model
            assertEquals(0, store.activeBranchReads(),
                    "resumeApproval should use 0 getActiveBranch reads");
            assertEquals(1, store.activeWindowReads(),
                    "resumeApproval should load active window only once for the entire resumed run");
        }
    }

    @Test
    void failedStatePatchWriteDoesNotPolluteInMemoryProjectedStateForSubsequentTools() {
        AtomicBoolean failStatePatch = new AtomicBoolean(true);
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore()) {
            @Override
            public SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch,
                                                   Function<String, SessionEntry> entryFactory) {
                return super.appendToLeafFenced(sessionId, expectedEpoch, parent -> {
                    SessionEntry entry = entryFactory.apply(parent);
                    if (entry instanceof SessionEntry.StatePatchEntry && failStatePatch.get()) {
                        throw new StaleSessionWriteException(sessionId, null, expectedEpoch, "simulated stale fence");
                    }
                    return entry;
                });
            }
        };

        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "mutator", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "reader", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicReference<Map<String, Map<String, Object>>> readerSawState = new AtomicReference<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(tool("mutator", ToolExecutionMode.SEQUENTIAL, true,
                        (ctx, args) -> ToolResult.okWithState("mut", "ns", Map.of("k", "v"))))
                .tool(tool("reader", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Map<String, Object>> st =
                            (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
                    readerSawState.set(st);
                    return ToolResult.ok("read");
                }))
                .build()) {

            AgentSession session = runtime.openSession("s-stale-state", Principal.anonymous());
            RunResult result = session.prompt("mutate");
            assertEquals("done", result.finalText());
            assertEquals(Map.of(), readerSawState.get(),
                    "Failed StatePatchEntry persistence must not pollute in-memory projectedState");
            assertEquals(Map.of(), session.projectedState());
        }
    }

    @Test
    void overlappingConcurrentSetPermissionPoliciesStillInvalidateStaleSnapshotAndPreserveLatestPolicy() throws Exception {
        CountDownLatch t1PausedBeforeAppend = new CountDownLatch(1);
        CountDownLatch allowT1Append = new CountDownLatch(1);
        CountDownLatch t1AppendCommitted = new CountDownLatch(1);
        CountDownLatch allowT1PostCommit = new CountDownLatch(1);
        CountDownLatch t1Finished = new CountDownLatch(1);

        CountDownLatch t2PausedBeforeRead = new CountDownLatch(1);
        CountDownLatch allowT2Read = new CountDownLatch(1);
        CountDownLatch t2Finished = new CountDownLatch(1);

        AtomicBoolean interceptT1Append = new AtomicBoolean(false);
        AtomicBoolean interceptT2Read = new AtomicBoolean(false);
        AtomicReference<Thread> t2ThreadRef = new AtomicReference<>();

        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore()) {
            @Override
            public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory) {
                if (interceptT1Append.compareAndSet(true, false)) {
                    t1PausedBeforeAppend.countDown();
                    try {
                        assertTrue(allowT1Append.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    SessionEntry appended = super.appendToLeaf(sessionId, entryFactory);
                    t1AppendCommitted.countDown();
                    try {
                        assertTrue(allowT1PostCommit.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return appended;
                }
                return super.appendToLeaf(sessionId, entryFactory);
            }

            @Override
            public Optional<SessionHead> loadHead(String sessionId) {
                if (Thread.currentThread() == t2ThreadRef.get()
                        && interceptT2Read.compareAndSet(true, false)) {
                    t2PausedBeforeRead.countDown();
                    try {
                        assertTrue(allowT2Read.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                }
                return super.loadHead(sessionId);
            }
        };

        PermissionPolicy initialPolicy = PermissionPolicy.failClosed()
                .requireApproval("write_doc")
                .allow("extra_tool")
                .build();
        PermissionPolicy policyT1 = PermissionPolicy.failClosed()
                .requireApproval("write_doc")
                .allow("extra_tool")
                .build();
        // Distinct latest policy for T2: still requires approval for write_doc, denies extra_tool
        PermissionPolicy policyT2 = PermissionPolicy.failClosed()
                .requireApproval("write_doc")
                .deny("extra_tool")
                .build();

        String sessionId = "s-dual-policy-race";
        store.create(SessionHeader.defaults(sessionId));
        store.appendToLeaf(sessionId, parent -> new SessionEntry.ApprovalGrantEntry(
                UUID.randomUUID().toString(), parent, Instant.now(),
                "write_doc", policyT2.fingerprint(), false));

        AtomicInteger stepCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (stepCalls.incrementAndGet() == 1) {
                // ModelStepExecutor already captured policyGen=T2 and stale DB grant before T1 committed cleared=true.
                // 1) Let T1 commit cleared=true, then pause T1 before its post-commit generation bump.
                allowT1Append.countDown();
                try {
                    assertTrue(t1AppendCommitted.await(5, TimeUnit.SECONDS));
                    // 2) Let T2 read DB (sees cleared=true -> empty grants -> skips append and returns!).
                    allowT2Read.countDown();
                    assertTrue(t2Finished.await(5, TimeUnit.SECONDS));
                    // 3) Now let T1 run its post-commit updateAndGet generation bump and finish.
                    allowT1PostCommit.countDown();
                    assertTrue(t1Finished.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "write_doc", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicInteger prompts = new AtomicInteger();
        ExecutorService bg = Executors.newFixedThreadPool(2);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(initialPolicy)
                .approvalHandler((req, sig) -> {
                    prompts.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .tool(tool("write_doc", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("ok")))
                .build()) {

            AgentSession session = runtime.openSession(sessionId, Principal.anonymous());
            interceptT1Append.set(true);
            interceptT2Read.set(true);

            Future<?> f1 = bg.submit(() -> {
                session.setPermissionPolicy(policyT1, "t1");
                t1Finished.countDown();
            });
            assertTrue(t1PausedBeforeAppend.await(5, TimeUnit.SECONDS),
                    "T1 should pause right before persisting cleared=true");

            Future<?> f2 = bg.submit(() -> {
                t2ThreadRef.set(Thread.currentThread());
                session.setPermissionPolicy(policyT2, "t2");
                t2Finished.countDown();
            });
            assertTrue(t2PausedBeforeRead.await(5, TimeUnit.SECONDS),
                    "T2 should have updated policyState to policyT2 and paused before reading branch");

            RunResult result = session.prompt("try write under overlapping policy switches");
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);

            assertEquals("done", result.finalText());
            assertEquals(1, prompts.get(),
                    "Overlapping setPermissionPolicy calls MUST still invalidate stale StepProjectionSnapshot");
            assertEquals(policyT2.fingerprint(), session.activePermissionPolicy().fingerprint(),
                    "T1's post-commit generation bump must preserve T2's newer PermissionPolicy");
        } finally {
            bg.shutdownNow();
        }
    }

    @Test
    void originatingPodReusedHandleHonorsCrossPodRevocationAndSameStepSessionGrantUsesZeroExtraReads() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // Step 1 on Pod A: TWO sequential write_doc calls in the same step
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "write_doc", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "write_doc", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            if (n % 2 == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-" + n, "write_doc", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("ok-" + n),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicInteger promptsA = new AtomicInteger();
        AgentTool writeDoc = tool("write_doc", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("written"));

        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a")
                .provider(provider)
                .model(MODEL)
                .tool(writeDoc)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, sig) -> {
                    promptsA.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
             AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b")
                .provider(provider)
                .model(MODEL)
                .tool(writeDoc)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build()) {

            Principal user = Principal.of("u1", "acme");
            AgentSession sessionA = podA.openSession("s-origin-pod-revoke", user);
            AgentSession sessionB = podB.openSession("s-origin-pod-revoke", user);

            // Turn 1 on Pod A: c1 prompts & grants APPROVE_SESSION; c2 in same step skips prompt with 0 extra DB reads
            store.resetBranchReads();
            assertEquals("ok-2", sessionA.prompt("t1").finalText());
            assertEquals(1, promptsA.get(), "Second write_doc in same step must reuse step-scoped APPROVE_SESSION");
            assertEquals(0, store.activeBranchReads());
            assertEquals(1, store.activeWindowReads(),
                    "Turn 1 should load active window only once across recovery + step1 + step2");

            // Turn 2 on SAME sessionA handle: uses fresh DB StepProjectionSnapshot with 0 prompts & 0 extra reads
            store.resetBranchReads();
            assertEquals("ok-4", sessionA.prompt("t2").finalText());
            assertEquals(1, promptsA.get(), "Persisted APPROVE_SESSION should apply on Turn 2");
            assertEquals(0, store.activeBranchReads());
            assertEquals(1, store.activeWindowReads());

            // Pod B revokes session approvals via setPermissionPolicy -> appends cleared=true
            sessionB.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());

            // Turn 3 back on SAME originating sessionA handle: MUST NOT bypass Pod B's revocation!
            assertEquals("ok-6", sessionA.prompt("t3").finalText());
            assertEquals(2, promptsA.get(),
                    "Originating Pod A reused handle must observe Pod B's cross-pod revocation on next turn");

            // Also verify suspended resumeApproval(APPROVE_SESSION) on Pod A honors subsequent Pod B revocation
            sessionB.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());
            RunResult suspended = sessionA.prompt("t4-suspend",
                    RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build(), null);
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();
            assertEquals("ok-8", sessionA.resumeApproval(
                    approvalId,
                    ApprovalDecision.approveForSession(),
                    RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build(),
                    null).finalText());

            sessionB.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());
            assertEquals("ok-10", sessionA.prompt("t5-after-resume-revoke").finalText());
            assertEquals(3, promptsA.get(),
                    "Originating Pod A handle must honor Pod B's revocation after resumeApproval(APPROVE_SESSION)");
        }
    }

    @Test
    void perRunOverrideApproveSessionAppliesAcrossStepsWithinSameRunWithoutLeaking() {
        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = calls.incrementAndGet();
            if (n == 1 || n == 2 || n == 4) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c-" + n, "write_doc", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("done-" + n),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicInteger prompts = new AtomicInteger();
        AgentTool writeDoc = tool("write_doc", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("written"));
        PermissionPolicy perRunPolicy = PermissionPolicy.failClosed().requireApproval("write_doc").build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(writeDoc)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, sig) -> {
                    prompts.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .build()) {

            AgentSession session = runtime.openSession("s-per-run-multistep", Principal.anonymous());
            // Run 1 with per-run policy override: Step 1 prompts -> APPROVE_SESSION; Step 2 in SAME run skips prompt
            assertEquals("done-3", session.prompt(
                    "run1", RunOptions.builder().permissionPolicy(perRunPolicy).build(), null).finalText());
            assertEquals(1, prompts.get(),
                    "perRunOverride APPROVE_SESSION must still apply across steps within the same run");

            // Run 2 with default session policy: MUST prompt again (perRunOverride must not persist or leak)
            assertEquals("done-5", session.prompt("run2").finalText());
            assertEquals(2, prompts.get(),
                    "perRunOverride APPROVE_SESSION must not leak to subsequent runs");
        }
    }

    @Test
    void openSessionAndMultiStepToolRunUsesOneLoadHeadOneActiveWindowZeroGetActiveBranch() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        String sid = "s-single-head-window";
        Instant t0 = Instant.parse("2026-12-08T11:00:00Z");
        store.create(SessionHeader.defaults(sid));
        store.appendToLeaf(sid, p -> new SessionEntry.StatePatchEntry("sp1", p, t0, "cart", Map.of("item", "hat")));
        store.appendToLeaf(sid, p -> new SessionEntry.ModelChangeEntry("mc1", p, t0.plusSeconds(1), "custom", MODEL.id(), "NONE"));

        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = calls.incrementAndGet();
            if (n <= 2) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c-" + n, "step_tool", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("three-steps-done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicReference<Map<String, Map<String, Object>>> runStartedState = new AtomicReference<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(tool("step_tool", ToolExecutionMode.SEQUENTIAL, true,
                        (ctx, args) -> ToolResult.okWithState("ok", "cart", Map.of("step", calls.get()))))
                .build()) {

            store.resetBranchReads();
            AgentSession session = runtime.openSession(sid, Principal.anonymous());
            RunResult result = session.prompt("multi-step", event -> {
                if (event instanceof AgentEvent.RunStarted rs) {
                    runStartedState.set(rs.initialState());
                }
            });

            assertEquals("three-steps-done", result.finalText());
            assertEquals(Map.of("cart", Map.of("item", "hat")), runStartedState.get());
            assertEquals(1, store.headReads(), "openSession must perform exactly 1 O(1) loadHead");
            assertEquals(1, store.activeWindowReads(), "Multi-step run must perform exactly 1 loadActiveWindow");
            assertEquals(0, store.activeBranchReads(), "openSession + multi-step run must perform 0 getActiveBranch");
        }
    }

    @Test
    void midRunConcurrentSetModelAndSetPermissionPolicyTriggerCleanWindowReload() {
        CountingSessionStore store = new CountingSessionStore(new InMemorySessionStore());
        String sid = "s-midrun-reload";
        store.create(SessionHeader.defaults(sid));

        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        ModelSpec model2 = ModelSpec.custom("test-model-v2", 128_000, 4_096);
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // Trigger mid-run external mutations on the session handle
                sessionRef.get().setModel(model2);
                sessionRef.get().setPermissionPolicy(PermissionPolicy.allowAll(), "relaxed");
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "echo_tool", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            assertEquals(model2.id(), req.model().id(), "Step 2 should use updated model2");
            return new ChatResponse(
                    Message.AssistantMessage.text("reloaded-ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, model2.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(tool("echo_tool", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> ToolResult.ok("echo")))
                .build()) {

            AgentSession session = runtime.openSession(sid, Principal.anonymous());
            sessionRef.set(session);
            store.resetBranchReads();

            RunResult result = session.prompt("trigger reload");
            assertEquals("reloaded-ok", result.finalText());
            assertEquals(0, store.activeBranchReads(), "Reload must use loadActiveWindow, not getActiveBranch");
            assertTrue(store.activeWindowReads() >= 2,
                    "Mid-run setModel/setPermissionPolicy must trigger a clean RunWindowState reload (actual="
                            + store.activeWindowReads() + ")");
        }
    }

    private static AgentTool tool(String name,
                                  ToolExecutionMode mode,
                                  boolean readOnly,
                                  BiFunction<ToolContext, Map<String, Object>, ToolResult> handler) {
        ToolSpec spec = new ToolSpec(name, name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return mode; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return handler.apply(context, arguments);
            }
        };
    }

    private static class CountingSessionStore implements SessionStore {
        private final SessionStore delegate;
        private final AtomicInteger branchReads = new AtomicInteger();
        private final AtomicInteger activeWindowReads = new AtomicInteger();
        private final AtomicInteger headReads = new AtomicInteger();

        CountingSessionStore(SessionStore delegate) {
            this.delegate = delegate;
        }

        int activeBranchReads() {
            return branchReads.get();
        }

        int activeWindowReads() {
            return activeWindowReads.get();
        }

        int headReads() {
            return headReads.get();
        }

        void resetBranchReads() {
            branchReads.set(0);
            activeWindowReads.set(0);
            headReads.set(0);
        }

        @Override public SessionHeader create(SessionHeader header) { return delegate.create(header); }
        @Override public Optional<SessionHeader> getHeader(String sessionId) { return delegate.getHeader(sessionId); }
        @Override public SessionEntry append(String sessionId, SessionEntry entry) { return delegate.append(sessionId, entry); }
        @Override public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory) {
            return delegate.appendToLeaf(sessionId, entryFactory);
        }
        @Override public SessionEntry appendToLeafIfMatch(String sessionId, String expectedLeafId, Function<String, SessionEntry> entryFactory) {
            return delegate.appendToLeafIfMatch(sessionId, expectedLeafId, entryFactory);
        }
        @Override public SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch, Function<String, SessionEntry> entryFactory) {
            return delegate.appendToLeafFenced(sessionId, expectedEpoch, entryFactory);
        }
        @Override public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
            return delegate.advanceFencingEpoch(sessionId, minPreviousEpoch);
        }
        @Override public Optional<String> currentLeafId(String sessionId) { return delegate.currentLeafId(sessionId); }
        @Override public void setLeaf(String sessionId, String leafEntryId) { delegate.setLeaf(sessionId, leafEntryId); }
        @Override public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
            if (leafEntryId == null) {
                branchReads.incrementAndGet();
            }
            return delegate.getBranch(sessionId, leafEntryId);
        }
        @Override public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
            activeWindowReads.incrementAndGet();
            return delegate.loadActiveWindow(sessionId);
        }
        @Override public Optional<SessionHead> loadHead(String sessionId) {
            headReads.incrementAndGet();
            return delegate.loadHead(sessionId);
        }
        @Override public Optional<String> findSessionIdByApprovalId(String approvalId) {
            return delegate.findSessionIdByApprovalId(approvalId);
        }
        @Override public List<SessionEntry> getAllEntries(String sessionId) { return delegate.getAllEntries(sessionId); }
        @Override public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
            return delegate.fork(sourceSessionId, fromEntryId, targetSessionId);
        }
        @Override public String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader) {
            return delegate.fork(sourceSessionId, fromEntryId, targetHeader);
        }
        @Override public List<SessionSummary> list(SessionQuery query) { return delegate.list(query); }
        @Override public boolean delete(String sessionId) { return delegate.delete(sessionId); }
    }
}
