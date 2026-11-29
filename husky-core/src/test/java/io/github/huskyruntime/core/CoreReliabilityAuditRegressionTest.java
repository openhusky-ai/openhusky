package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.context.StructuredCompactor;
import io.github.huskyruntime.core.context.ToolPairSanitizer;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.interceptor.DoomLoopGuardInterceptor;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.runtime.RunTerminationReason;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.InMemorySessionStore;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionProjector;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive regression & concurrency tests covering all 15 audited P1/P2 findings.
 */
class CoreReliabilityAuditRegressionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("audit-model", 32_000, 4_096);

    // P1-1: Same sessionId cannot run concurrently across distinct AgentSession handles
    @Test
    void p1_1_crossHandleConcurrentPromptAndRewindAreMutuallyExclusive() throws Exception {
        CountDownLatch inModel = new CountDownLatch(1);
        CountDownLatch releaseModel = new CountDownLatch(1);
        InMemorySessionStore store = new InMemorySessionStore();

        LlmProvider slowProvider = (req, sig, ev) -> {
            inModel.countDown();
            try {
                assertTrue(releaseModel.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(slowProvider)
                .model(MODEL)
                .sessionStore(store)
                .build();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {

            AgentSession handleA = runtime.openSession("shared-sid", Principal.of("u1"));
            AgentSession handleB = runtime.openSession("shared-sid", Principal.of("u1"));

            Future<RunResult> runA = exec.submit(() -> handleA.prompt("hello"));
            assertTrue(inModel.await(2, TimeUnit.SECONDS));

            // Second handle targeting same sessionId must be rejected immediately for prompt, compactNow, rewindTo
            assertThrows(IllegalStateException.class, () -> handleB.prompt("concurrent"));
            assertThrows(IllegalStateException.class, handleB::compactNow);
            assertThrows(IllegalStateException.class, () -> handleB.rewindTo("any-entry"));

            releaseModel.countDown();
            assertEquals("ok", runA.get(3, TimeUnit.SECONDS).finalText());

            // Once runA finishes, handleB can execute normally
            assertEquals("ok", handleB.prompt("after").finalText());
        }
    }

    // P1-2: Parallel tool StatePatchEntry writes never orphan each other from the active branch
    @Test
    void p1_2_parallelToolStatePatchesAllRemainOnActiveBranch() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger step = new AtomicInteger();
        int toolCount = 8;

        LlmProvider provider = (req, sig, ev) -> {
            if (step.incrementAndGet() == 1) {
                List<ContentBlock> calls = new ArrayList<>();
                for (int i = 0; i < toolCount; i++) {
                    calls.add(new ContentBlock.ToolCallBlock("c-" + i, "parallel_patch", "{\"idx\":" + i + "}"));
                }
                return new ChatResponse(
                        new Message.AssistantMessage(calls, StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        CountDownLatch allStarted = new CountDownLatch(toolCount);
        AgentTool parallelPatch = tool("parallel_patch", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
            allStarted.countDown();
            try {
                allStarted.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            int idx = ((Number) args.get("idx")).intValue();
            return ToolResult.okWithState("patched-" + idx, "grid", Map.of("slot_" + idx, idx));
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tool(parallelPatch)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-parallel-patch", Principal.of("u1"));
            RunResult result = session.prompt("run all");
            assertEquals("done", result.finalText());

            Map<String, Object> gridState = session.projectedState().get("grid");
            assertNotNull(gridState);
            assertEquals(toolCount, gridState.size(), "Every parallel StatePatchEntry must stay on the active branch");
            for (int i = 0; i < toolCount; i++) {
                assertEquals(i, gridState.get("slot_" + i));
            }
        }
    }

    // P1-3: Cancellation promptly interrupts compaction & slow tools without writing post-cancel entries
    @Test
    void p1_3_abortPromptlyCancelsCompactionAndSlowToolsWithoutPostCancelWrites() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch inCompactor = new CountDownLatch(1);
        AtomicBoolean compactorSawAbort = new AtomicBoolean(false);

        ContextPipeline slowCompactionPipeline = ContextPipeline.builder()
                .compactionThresholdRatio(0.01) // force proactive compaction on tiny history
                .protectedTailMessages(2)
                .keepRecentTokens(1)
                .compactor(req -> {
                    inCompactor.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!req.signal().isAborted() && System.nanoTime() < deadline) {
                        try {
                            Thread.sleep(10);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    compactorSawAbort.set(req.signal().isAborted());
                    req.signal().throwIfAborted();
                    return new ContextPipeline.CompactionOutcome("should-not-write", List.of());
                })
                .build();

        LlmProvider okProvider = (req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("reply " + "x".repeat(200)),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(okProvider)
                .model(MODEL)
                .sessionStore(store)
                .contextPipeline(slowCompactionPipeline)
                .build();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession session = runtime.openSession("s-abort-compact", Principal.of("u1"));
            // Seed history before threshold triggers
            session.prompt("seed 1 " + "a".repeat(200));
            session.prompt("seed 2 " + "b".repeat(200));

            long start = System.nanoTime();
            Future<RunResult> future = exec.submit(() -> session.prompt("trigger compaction " + "c".repeat(200)));
            assertTrue(inCompactor.await(2, TimeUnit.SECONDS));
            session.abort("stop compaction");

            RunResult res = future.get(2, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(StopReason.ABORTED, res.stopReason());
            assertEquals(RunTerminationReason.ABORTED, res.terminationReason());
            assertTrue(compactorSawAbort.get(), "Compactor must receive AbortSignal");
            assertTrue(elapsedMs < 2_000, "Compaction cancellation should complete promptly");
            assertTrue(store.getActiveBranch("s-abort-compact").stream()
                    .noneMatch(SessionEntry.CompactionEntry.class::isInstance),
                    "Aborted compaction must not persist CompactionEntry");
        }
    }

    // P1-4: Cancelling a parallel tool batch preserves real results for already-completed tools
    @Test
    void p1_4_abortMidParallelToolBatchPreservesCompletedToolResults() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch fastDone = new CountDownLatch(1);
        CountDownLatch slowEntered = new CountDownLatch(1);

        LlmProvider provider = (req, sig, ev) -> new ChatResponse(
                new Message.AssistantMessage(List.of(
                        new ContentBlock.ToolCallBlock("tc-fast", "fast_tool", "{}"),
                        new ContentBlock.ToolCallBlock("tc-slow", "slow_tool", "{}")
                ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

        AgentTool fastTool = tool("fast_tool", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
            fastDone.countDown();
            return ToolResult.ok("REAL-SIDE-EFFECT-RESULT");
        });
        AgentTool slowTool = tool("slow_tool", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
            slowEntered.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                throw new AbortSignal.AbortedException("interrupted");
            }
            return ToolResult.ok("should-not-finish");
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tools(fastTool, slowTool)
                .toolTimeout(Duration.ofSeconds(30))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession session = runtime.openSession("s-partial-batch", Principal.of("u1"));
            long start = System.nanoTime();
            Future<RunResult> future = exec.submit(() -> session.prompt("run both"));

            assertTrue(fastDone.await(2, TimeUnit.SECONDS));
            assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
            // Give fast_tool a moment to record its completion into resultsByCallId
            Thread.sleep(40);
            session.abort("cancel slow tool");

            RunResult res = future.get(2, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(StopReason.ABORTED, res.stopReason());
            assertTrue(elapsedMs < 2_000, "Must not block waiting for slow_tool's 30s timeout");

            List<Message> projected = SessionProjector.deriveMessages(store.getActiveBranch("s-partial-batch"));
            Message.ToolMessage toolMsg = projected.stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected persisted ToolMessage for partial batch"));

            assertEquals(2, toolMsg.toolResults().size());
            ContentBlock.ToolResultBlock rFast = toolMsg.toolResults().get(0);
            ContentBlock.ToolResultBlock rSlow = toolMsg.toolResults().get(1);
            assertEquals("tc-fast", rFast.toolCallId());
            assertFalse(rFast.isError(), "Completed tool result must stay non-error");
            assertEquals("REAL-SIDE-EFFECT-RESULT", rFast.plainText());
            assertEquals("tc-slow", rSlow.toolCallId());
            assertTrue(rSlow.isError(), "Uncompleted tool must be marked aborted");
        }
    }

    // P1-5: Throwing subscriber never aborts run or suppresses events for healthy subscribers
    @Test
    void p1_5_throwingSubscriberDoesNotAbortRunOrBreakHealthySubscribers() {
        LlmProvider provider = (req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("healthy-answer"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build()) {
            AgentSession session = runtime.openSession("s-bad-sub", Principal.of("u1"));
            List<AgentEvent> healthyEvents = new CopyOnWriteArrayList<>();
            session.subscribe(event -> {
                throw new RuntimeException("bad subscriber boom on " + event.getClass().getSimpleName());
            });
            session.subscribe(healthyEvents::add);

            RunResult result = session.prompt("hello", event -> {
                throw new IllegalStateException("per-run listener boom");
            });

            assertEquals("healthy-answer", result.finalText());
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertTrue(healthyEvents.stream().anyMatch(AgentEvent.RunStarted.class::isInstance));
            assertTrue(healthyEvents.stream().anyMatch(AgentEvent.RunFinished.class::isInstance));
        }
    }

    // P1-6: Emergency compaction with huge keepRecentTokens preserves current prompt & non-null firstKeptEntryId
    @Test
    void p1_6_compactionRelaxesCutPointAndNeverDropsCurrentPromptOrFirstKeptEntryId() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicBoolean overflowOnce = new AtomicBoolean(false);
        AtomicReference<List<Message>> retriedMessages = new AtomicReference<>();

        LlmProvider provider = (req, sig, ev) -> {
            if (!req.systemPrompt().isEmpty() && req.systemPrompt().contains("summarizer")) {
                return new ChatResponse(Message.AssistantMessage.text("## Goal\nSummary of prior turns"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            if (overflowOnce.compareAndSet(true, false)) {
                throw new ContextOverflowException("too long");
            }
            retriedMessages.set(req.messages());
            return new ChatResponse(Message.AssistantMessage.text("answered current request"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .keepRecentTokens(100_000) // larger than entire history!
                .protectedTailMessages(6)
                .compactor(StructuredCompactor.usingActiveClient())
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .contextPipeline(pipeline)
                .build()) {
            AgentSession session = runtime.openSession("s-cut-relax", Principal.of("u1"));
            session.prompt("older turn 1");
            overflowOnce.set(true);

            RunResult res = session.prompt("CRITICAL CURRENT REQUEST");
            assertEquals("answered current request", res.finalText());

            List<Message> sent = retriedMessages.get();
            assertNotNull(sent);
            assertTrue(sent.stream().anyMatch(m -> m.plainText().contains("CRITICAL CURRENT REQUEST")),
                    "Current user prompt must NEVER be dropped during compaction fallback");

            SessionEntry.CompactionEntry ce = store.getActiveBranch("s-cut-relax").stream()
                    .filter(SessionEntry.CompactionEntry.class::isInstance)
                    .map(SessionEntry.CompactionEntry.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertNotNull(ce.firstKeptEntryId(), "firstKeptEntryId must never be null");
        }
    }

    // P1-7: Mid-wait policy switch fails closed and does not poison sessionApprovedTools
    @Test
    void p1_7_policySwitchWhileAwaitingApprovalFailsClosedAndPreventsCachePoisoning() throws Exception {
        CountDownLatch inApproval = new CountDownLatch(1);
        CountDownLatch releaseApproval = new CountDownLatch(1);
        AtomicInteger writeExecutions = new AtomicInteger();
        AtomicInteger approvalCalls = new AtomicInteger();
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, ev) -> {
            int n = step.incrementAndGet();
            if (n == 1 || n == 3) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("w-" + n, "write_file", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("step-" + n), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool writeTool = tool("write_file", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            writeExecutions.incrementAndGet();
            return ToolResult.ok("written");
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(writeTool)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, sig) -> {
                    int call = approvalCalls.incrementAndGet();
                    if (call == 1) {
                        inApproval.countDown();
                        try {
                            assertTrue(releaseApproval.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return ApprovalDecision.approveForSession();
                })
                .build();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession session = runtime.openSession("s-policy-race", Principal.of("u1"));
            Future<RunResult> run1 = exec.submit(() -> session.prompt("write something"));

            assertTrue(inApproval.await(2, TimeUnit.SECONDS));
            // Switch policy to readOnly while approval is pending!
            session.setPermissionPolicy(PermissionPolicy.readOnly(), "read_only");
            releaseApproval.countDown();

            run1.get(3, TimeUnit.SECONDS);
            assertEquals(0, writeExecutions.get(), "Write tool MUST NOT execute after policy switched to readOnly");

            // Switch back to requireApprovalForWrites -> must prompt for approval again (stale APPROVE_SESSION must not stick)
            session.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites(), "approval_required");
            session.prompt("try again");
            assertEquals(2, approvalCalls.get(), "Stale APPROVE_SESSION must not bypass approval after policy change");
            assertEquals(1, writeExecutions.get());
        }
    }

    // P1-8: Atomic ModelBinding switch & protocol mismatch guard
    @Test
    void p1_8_atomicModelSwitchAndProtocolMismatchValidation() {
        ModelSpec openaiModel = new ModelSpec("gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        ModelSpec openaiModel2 = new ModelSpec("gpt-4o-mini", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        ModelSpec anthropicModel = new ModelSpec("claude-sonnet-4", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES, 200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

        LlmClient clientA = LlmClient.of((req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("A:" + req.model().id()), StopReason.END_TURN, TokenUsage.ZERO, req.model().id()));
        LlmClient clientB = LlmClient.of((req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("B:" + req.model().id()), StopReason.END_TURN, TokenUsage.ZERO, req.model().id()));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(clientA)
                .model(openaiModel)
                .build()) {
            AgentSession session = runtime.openSession("s-model-bind", Principal.of("u1"));

            // Same-protocol single-arg setModel works
            session.setModel(openaiModel2);
            assertEquals("gpt-4o-mini", session.activeModel().id());

            // Cross-protocol single-arg setModel MUST fail fast instead of mismatching client
            assertThrows(IllegalArgumentException.class, () -> session.setModel(anthropicModel));

            // Atomic 3-arg setModel updates model + client + reasoningEffort together with 1 ModelChangeEntry
            int beforeChanges = (int) session.history().stream().filter(SessionEntry.ModelChangeEntry.class::isInstance).count();
            session.setModel(anthropicModel, clientB, ReasoningEffort.HIGH);
            int afterChanges = (int) session.history().stream().filter(SessionEntry.ModelChangeEntry.class::isInstance).count();
            assertEquals(beforeChanges + 1, afterChanges);
            assertEquals("claude-sonnet-4", session.activeModel().id());
            assertEquals(ReasoningEffort.HIGH, session.activeReasoningEffort());
            assertEquals("B:claude-sonnet-4", session.prompt("hi").finalText());
        }
    }

    // P1-9: Default AgentRuntime (no explicit ContextPipeline) recovers from ContextOverflowException out of the box
    @Test
    void p1_9_defaultEmbeddedRuntimeHasOverflowRecoveryOutOfTheBox() {
        AtomicBoolean overflowOnce = new AtomicBoolean(false);
        LlmProvider provider = (req, sig, ev) -> {
            if (!req.systemPrompt().isEmpty() && req.systemPrompt().contains("summarizer")) {
                return new ChatResponse(Message.AssistantMessage.text("## Goal\nDefault auto summary"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            if (overflowOnce.compareAndSet(true, false)) {
                throw new ContextOverflowException("context exceeded");
            }
            return new ChatResponse(Message.AssistantMessage.text("recovered-by-default"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build()) {
            AgentSession session = runtime.openSession("s-default-overflow", Principal.of("u1"));
            session.prompt("turn 1");
            overflowOnce.set(true);
            RunResult result = session.prompt("turn 2");
            assertEquals("recovered-by-default", result.finalText());
            assertTrue(session.history().stream().anyMatch(SessionEntry.CompactionEntry.class::isInstance));
        }
    }

    // P2-1: Control queues (steer & followUp) are cleared on aborted runs and never leak to next prompt
    @Test
    void p2_1_staleSteerAndFollowUpDoNotLeakAcrossRuns() throws Exception {
        CountDownLatch inStep = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger();
        List<String> promptsSeen = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, ev) -> {
            int n = callCount.incrementAndGet();
            promptsSeen.add(req.messages().getLast().plainText());
            if (n == 1) {
                inStep.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!sig.isAborted() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                sig.throwIfAborted();
            }
            return new ChatResponse(Message.AssistantMessage.text("clean-" + n), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build();
             ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession session = runtime.openSession("s-queue-clean", Principal.of("u1"));
            Future<RunResult> run1 = exec.submit(() -> session.prompt("first"));
            assertTrue(inStep.await(2, TimeUnit.SECONDS));

            session.steer("STALE-STEER");
            session.followUp("STALE-FOLLOWUP");
            session.abort("cancel run1");
            assertEquals(StopReason.ABORTED, run1.get(2, TimeUnit.SECONDS).stopReason());

            RunResult run2 = session.prompt("second clean prompt");
            assertEquals("clean-2", run2.finalText());
            assertEquals(1, run2.turnsExecuted(), "Stale followUp must not execute in next run");
            assertFalse(promptsSeen.stream().anyMatch(p -> p.contains("STALE-")),
                    "Stale steer/followUp must not leak into next run: " + promptsSeen);
        }
    }

    // P2-2 & P2-3: Explicit RunTerminationReason + TokenUsage budget includes cacheRead/cacheWrite
    @Test
    void p2_2_and_p2_3_terminationReasonDistinguishesBudgetsAndCountsCachedTokens() {
        // Provider returns small uncached input (10) + large cacheRead (900) + output (100) => total 1010 tokens
        LlmProvider toolLoopProvider = (req, sig, ev) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-" + req.messages().size(), "noop", "{}")),
                        StopReason.TOOL_USE, new TokenUsage(10, 100, 900, 0), Map.of()),
                StopReason.TOOL_USE, new TokenUsage(10, 100, 900, 0), MODEL.id());

        AgentTool noop = tool("noop", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> ToolResult.ok("ok"));

        // Token budget = 500 -> step 1 uses 1010 total tokens (including 900 cached) -> step 2 stops with TOKEN_BUDGET_EXHAUSTED
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(toolLoopProvider)
                .model(MODEL)
                .tool(noop)
                .permissionPolicy(PermissionPolicy.allowAll())
                .maxTotalTokensPerRun(500)
                .maxStepsPerTurn(10)
                .build()) {
            RunResult res = runtime.openSession().prompt("go");
            assertEquals(RunTerminationReason.TOKEN_BUDGET_EXHAUSTED, res.terminationReason());
            assertEquals(1, res.stepsExecuted());
            assertEquals(1010, res.totalUsage().totalTokens());
            assertEquals(910, res.totalUsage().totalInputTokens());
        }

        // Max steps = 2 (no token budget) -> stops with MAX_STEPS
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(toolLoopProvider)
                .model(MODEL)
                .tool(noop)
                .permissionPolicy(PermissionPolicy.allowAll())
                .maxStepsPerTurn(2)
                .build()) {
            RunResult res = runtime.openSession().prompt("go");
            assertEquals(RunTerminationReason.MAX_STEPS, res.terminationReason());
            assertEquals(2, res.stepsExecuted());
        }

        // Pre-aborted run -> finalMessageOptional is empty & terminationReason is ABORTED
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(toolLoopProvider)
                .model(MODEL)
                .build();
             AbortSignal.Controller preAborted = AbortSignal.create()) {
            preAborted.abort("already aborted");
            RunResult res = runtime.openSession().promptWithParentSignal(
                    Message.UserMessage.of("never runs"), preAborted.signal(), Map.of(), null);
            assertEquals(RunTerminationReason.ABORTED, res.terminationReason());
            assertTrue(res.finalMessageOptional().isEmpty());
            assertEquals("", res.finalText());
        }
    }

    // P2-4 & P2-5: Core approvalTimeout rejects hung custom handler; AgentRuntime.close() shuts down owned executor
    @Test
    void p2_4_and_p2_5_approvalTimeoutProtectsHungHandlerAndRuntimeCloseManagesExecutor() {
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, ev) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "write_op", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("after-timeout"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool writeOp = tool("write_op", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("done"));

        ExecutorService ownedExec;
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(writeOp)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalTimeout(Duration.ofMillis(80))
                .approvalHandler((req, sig) -> {
                    try {
                        Thread.sleep(10_000);
                    } catch (InterruptedException e) {
                        return ApprovalDecision.reject("interrupted");
                    }
                    return ApprovalDecision.approveOnce();
                })
                .build()) {
            ownedExec = runtime.toolExecutor();
            assertFalse(ownedExec.isShutdown());

            List<AgentEvent> events = new ArrayList<>();
            RunResult res = runtime.openSession().prompt("run write", events::add);
            assertEquals("after-timeout", res.finalText());
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalResolved ar
                    && !ar.approved() && ar.reason() != null && ar.reason().contains("timed out")));
        }
        assertTrue(ownedExec.isShutdown(), "Owned toolExecutor must be shut down on AgentRuntime.close()");

        // Externally supplied executor must NOT be shut down by AgentRuntime.close()
        ExecutorService external = Executors.newVirtualThreadPerTaskExecutor();
        try {
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .toolExecutor(external)
                    .build()) {
                assertSame(external, runtime.toolExecutor());
            }
            assertFalse(external.isShutdown(), "External toolExecutor must remain open after AgentRuntime.close()");
        } finally {
            external.shutdownNow();
        }
    }

    // P2-6: Sanitizer diagnostic report + alternating A->B->A->B doom-loop detection + live event emission
    @Test
    void p2_6_sanitizerDiagnosticsAndAlternatingDoomLoopEmitsAgentEventAutomatically() {
        List<Message> broken = List.of(
                Message.UserMessage.of("hi"),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("orphan-1", "t", "bad", false)),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "t1", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())
        );
        ToolPairSanitizer.SanitizeReport report = ToolPairSanitizer.sanitizeWithReport(broken);
        assertTrue(report.repaired());
        assertEquals(1, report.droppedOrphanToolMessages());
        assertEquals(1, report.droppedOrphanToolResults());
        assertEquals(1, report.synthesizedMissingToolResults());

        // End-to-end alternating A -> B -> A -> B -> A -> B loop with DoomLoopGuardInterceptor.defaults() (onDetected=null)
        AtomicInteger callSeq = new AtomicInteger();
        LlmProvider alternatingProvider = (req, sig, ev) -> {
            int n = callSeq.incrementAndGet();
            String toolName = (n % 2 == 1) ? "tool_a" : "tool_b";
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c-" + n, toolName, "{\"x\":1}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool toolA = tool("tool_a", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> ToolResult.ok("a"));
        AgentTool toolB = tool("tool_b", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> ToolResult.ok("b"));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(alternatingProvider)
                .model(MODEL)
                .tools(toolA, toolB)
                .permissionPolicy(PermissionPolicy.allowAll())
                .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                .maxStepsPerTurn(20)
                .build()) {
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = runtime.openSession("s-alt-loop", Principal.of("u1")).prompt("loop", events::add);

            assertEquals(StopReason.END_TURN, result.stopReason());
            assertTrue(result.finalText().contains("2-step tool cycle"), "Expected alternating cycle break message: " + result.finalText());

            List<AgentEvent.DoomLoopDetected> doomEvents = events.stream()
                    .filter(AgentEvent.DoomLoopDetected.class::isInstance)
                    .map(AgentEvent.DoomLoopDetected.class::cast)
                    .toList();
            assertTrue(doomEvents.stream().anyMatch(e -> "NUDGE".equals(e.action())),
                    "DoomLoopGuardInterceptor.defaults() must emit NUDGE to AgentSession subscribers");
            assertTrue(doomEvents.stream().anyMatch(e -> "BREAK".equals(e.action())),
                    "DoomLoopGuardInterceptor.defaults() must emit BREAK to AgentSession subscribers");
        }
    }

    private static AgentTool tool(String name,
                                  ToolExecutionMode mode,
                                  boolean readOnly,
                                  java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec(name, name, schema);
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return mode; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
