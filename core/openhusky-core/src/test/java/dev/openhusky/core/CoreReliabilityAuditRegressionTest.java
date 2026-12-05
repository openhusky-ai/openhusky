package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.StructuredCompactor;
import dev.openhusky.core.context.ToolPairSanitizer;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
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

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(slowProvider)
                .model(MODEL)
                .sessionStore(store)
                .build()) {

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
        } finally {
            HuskyExecutors.close(exec);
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

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(okProvider)
                .model(MODEL)
                .sessionStore(store)
                .contextPipeline(slowCompactionPipeline)
                .build()) {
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
        } finally {
            HuskyExecutors.close(exec);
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

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tools(fastTool, slowTool)
                .toolTimeout(Duration.ofSeconds(30))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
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
        } finally {
            HuskyExecutors.close(exec);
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

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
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
                .build()) {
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
        } finally {
            HuskyExecutors.close(exec);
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
            promptsSeen.add(req.messages().get(req.messages().size() - 1).plainText());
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

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .build()) {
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
        } finally {
            HuskyExecutors.close(exec);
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
        ExecutorService external = HuskyExecutors.newVirtualOrCachedExecutor();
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
            assertEquals(RunTerminationReason.NO_PROGRESS, result.terminationReason());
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

    // Finding 1 (P1): Abort synchronously inside ToolCallFinished subscriber must preserve completed result & state patch
    // and never leak late StatePatchEntry / StateDelta / ToolCallFinished after RunFinished.
    @Test
    void audit2_finding1_abortInsideToolCallFinishedPreservesRealResultAndBlocksPostRunFinishedLeaks() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch allowSlowReturn = new CountDownLatch(1);
        CountDownLatch slowReturned = new CountDownLatch(1);

        LlmProvider provider = (req, sig, ev) -> new ChatResponse(
                new Message.AssistantMessage(List.of(
                        new ContentBlock.ToolCallBlock("tc-fast", "fast_state_tool", "{}"),
                        new ContentBlock.ToolCallBlock("tc-slow", "slow_ignoring_tool", "{}")
                ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

        AgentTool fastTool = tool("fast_state_tool", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
            try {
                assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.okWithState("FAST-REAL-OUTCOME", "audit", Map.of("fast_key", "saved"));
        });
        // Simulates a late worker that ignores interrupts and finishes after RunFinished
        AgentTool slowIgnoringTool = tool("slow_ignoring_tool", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
            slowEntered.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (allowSlowReturn.getCount() > 0 && System.nanoTime() < deadline) {
                try {
                    allowSlowReturn.await(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    // Intentionally ignore interrupt to prove BatchResultLedger suppresses post-close writes/events
                }
            }
            try {
                return ToolResult.okWithState("LATE-SHOULD-NOT-LEAK", "audit", Map.of("late_key", "leaked"));
            } finally {
                slowReturned.countDown();
            }
        });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tools(fastTool, slowIgnoringTool)
                .toolTimeout(Duration.ofSeconds(30))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-f1-callback-abort", Principal.of("u1"));
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            AtomicBoolean runFinishedSeen = new AtomicBoolean(false);
            List<AgentEvent> postFinishEvents = new CopyOnWriteArrayList<>();

            session.subscribe(event -> {
                events.add(event);
                if (runFinishedSeen.get()) {
                    postFinishEvents.add(event);
                }
                if (event instanceof AgentEvent.ToolCallFinished tcf && "tc-fast".equals(tcf.toolCallId())) {
                    // Synchronously abort inside ToolCallFinished callback!
                    session.abort("stop in callback");
                } else if (event instanceof AgentEvent.RunFinished) {
                    runFinishedSeen.set(true);
                }
            });

            RunResult result = session.prompt("run parallel");
            assertEquals(StopReason.ABORTED, result.stopReason());
            assertEquals(RunTerminationReason.ABORTED, result.terminationReason());

            // Now let the late slow worker return and give it time to attempt ledger commit
            allowSlowReturn.countDown();
            assertTrue(slowReturned.await(3, TimeUnit.SECONDS));
            Thread.sleep(60);

            assertTrue(postFinishEvents.isEmpty(),
                    "No StateDelta or ToolCallFinished may leak after RunFinished, saw: " + postFinishEvents);

            List<SessionEntry> branch = store.getActiveBranch("s-f1-callback-abort");
            List<Message> projected = SessionProjector.deriveMessages(branch);
            Message.ToolMessage toolMsg = projected.stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected persisted ToolMessage"));

            assertEquals(2, toolMsg.toolResults().size());
            ContentBlock.ToolResultBlock rFast = toolMsg.toolResults().get(0);
            ContentBlock.ToolResultBlock rSlow = toolMsg.toolResults().get(1);
            assertEquals("tc-fast", rFast.toolCallId());
            assertFalse(rFast.isError(), "Fast completed tool result must NOT be overwritten as aborted");
            assertEquals("FAST-REAL-OUTCOME", rFast.plainText());
            assertEquals("tc-slow", rSlow.toolCallId());
            assertTrue(rSlow.isError(), "Uncompleted slow tool must be marked aborted");

            Map<String, Object> auditState = session.projectedState().get("audit");
            assertNotNull(auditState);
            assertEquals("saved", auditState.get("fast_key"));
            assertNull(auditState.get("late_key"), "Late worker StatePatchEntry must NEVER be written after batch close");
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tcf && "tc-fast".equals(tcf.toolCallId())));
        }
    }

    // Finding 2 (P1): Bounded 1-thread & 2-thread toolExecutor with parallel tools + positive toolTimeout & approvalTimeout
    @Test
    void audit2_finding2_boundedToolExecutorsNeverDeadlockOrSpuriouslyTimeoutAndIsolateApproval() {
        // Case A: Single-thread toolExecutor with 2 PARALLEL_SAFE calls + positive toolTimeout (previously deadlocked!)
        ExecutorService singleExec = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger step = new AtomicInteger();
            AtomicInteger executions = new AtomicInteger();
            LlmProvider provider = (req, sig, ev) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(List.of(
                                    new ContentBlock.ToolCallBlock("s1", "par_work", "{\"id\":1}"),
                                    new ContentBlock.ToolCallBlock("s2", "par_work", "{\"id\":2}")
                            ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("single-pool-ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };
            AgentTool parWork = tool("par_work", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                executions.incrementAndGet();
                try {
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AbortSignal.AbortedException("interrupted");
                }
                return ToolResult.ok("done-" + args.get("id"));
            });

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tool(parWork)
                    .toolExecutor(singleExec)
                    .toolTimeout(Duration.ofSeconds(2))
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                RunResult res = runtime.openSession("s-bounded-1", Principal.of("u1")).prompt("run 2 on 1-thread");
                assertEquals("single-pool-ok", res.finalText());
                assertEquals(2, executions.get(), "Both parallel tools must execute cleanly on a 1-thread executor");
            }
        } finally {
            singleExec.shutdownNow();
        }

        // Case B: 2-thread fixed pool with 4 PARALLEL_SAFE calls + positive toolTimeout
        ExecutorService twoThreadExec = Executors.newFixedThreadPool(2);
        try {
            AtomicInteger step = new AtomicInteger();
            AtomicInteger executions = new AtomicInteger();
            LlmProvider provider = (req, sig, ev) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(List.of(
                                    new ContentBlock.ToolCallBlock("p1", "par_work", "{\"id\":1}"),
                                    new ContentBlock.ToolCallBlock("p2", "par_work", "{\"id\":2}"),
                                    new ContentBlock.ToolCallBlock("p3", "par_work", "{\"id\":3}"),
                                    new ContentBlock.ToolCallBlock("p4", "par_work", "{\"id\":4}")
                            ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("two-pool-ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };
            AgentTool parWork = tool("par_work", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                executions.incrementAndGet();
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AbortSignal.AbortedException("interrupted");
                }
                return ToolResult.ok("done-" + args.get("id"));
            });

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tool(parWork)
                    .toolExecutor(twoThreadExec)
                    .toolTimeout(Duration.ofSeconds(2))
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                AgentSession session = runtime.openSession("s-bounded-2", Principal.of("u1"));
                RunResult res = session.prompt("run 4 on 2-thread");
                assertEquals("two-pool-ok", res.finalText());
                assertEquals(4, executions.get(), "All 4 parallel tools must execute cleanly on a 2-thread executor");
                Message.ToolMessage tm = SessionProjector.deriveMessages(session.history()).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertEquals(4, tm.toolResults().size());
                assertTrue(tm.toolResults().stream().noneMatch(ContentBlock.ToolResultBlock::isError),
                        "No parallel tool should spuriously time out");
            }
        } finally {
            twoThreadExec.shutdownNow();
        }

        // Case C: approvalTimeout works on a 1-thread toolExecutor without consuming/deadlocking the pool
        ExecutorService singleApprovalExec = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger step = new AtomicInteger();
            AtomicBoolean approvalRanOnVirtualThread = new AtomicBoolean(false);
            AtomicReference<String> approvalThreadName = new AtomicReference<>("");
            LlmProvider provider = (req, sig, ev) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("w1", "write_op", "{}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("approval-ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };
            AtomicInteger writeExecs = new AtomicInteger();
            AgentTool writeOp = tool("write_op", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
                writeExecs.incrementAndGet();
                return ToolResult.ok("written");
            });

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tool(writeOp)
                    .toolExecutor(singleApprovalExec)
                    .toolTimeout(Duration.ofSeconds(2))
                    .approvalTimeout(Duration.ofSeconds(2))
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalHandler((req, sig) -> {
                        Thread current = Thread.currentThread();
                        approvalThreadName.set(current.getName());
                        approvalRanOnVirtualThread.set(HuskyExecutors.isVirtual(current));
                        return ApprovalDecision.approveOnce();
                    })
                    .build()) {
                RunResult res = runtime.openSession("s-bounded-approval", Principal.of("u1")).prompt("approve write");
                assertEquals("approval-ok", res.finalText());
                assertEquals(1, writeExecs.get());
                assertTrue(approvalThreadName.get().startsWith("openhusky-approval-"),
                        "Timed approval must run on an isolated approval thread, not toolExecutor: " + approvalThreadName.get());
                assertEquals(HuskyExecutors.isVirtualThreadsSupported(), approvalRanOnVirtualThread.get(),
                        "Timed approval must use virtual thread on JDK 21+");
            }
        } finally {
            singleApprovalExec.shutdownNow();
        }
    }

    // Finding 3 (Conditional P1): Policy downgrade right before tool.execute() fails closed (both after ApprovalResolved & inside ToolInterceptor)
    @Test
    void audit2_finding3_policyDowngradeBeforeToolExecuteFailsClosed() {
        // Subcase A: Policy switches to readOnly inside ApprovalResolved subscriber (after approval granted, before tool.execute)
        {
            AtomicInteger step = new AtomicInteger();
            AtomicInteger writeExecutions = new AtomicInteger();
            LlmProvider provider = (req, sig, ev) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("w-a", "write_file", "{}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("blocked-a"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };
            AgentTool writeTool = tool("write_file", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
                writeExecutions.incrementAndGet();
                return ToolResult.ok("MUST-NOT-RUN");
            });

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tool(writeTool)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                    .build()) {
                AgentSession session = runtime.openSession("s-f3-approval-sub", Principal.of("u1"));
                session.subscribe(event -> {
                    if (event instanceof AgentEvent.ApprovalResolved ar && ar.approved()) {
                        session.setPermissionPolicy(PermissionPolicy.readOnly(), "read_only");
                    }
                });

                RunResult res = session.prompt("write now");
                assertEquals("blocked-a", res.finalText());
                assertEquals(0, writeExecutions.get(), "Write tool must NOT execute after policy switched inside ApprovalResolved");

                Message.ToolMessage tm = SessionProjector.deriveMessages(session.history()).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
                ContentBlock.ToolResultBlock rb = tm.toolResults().get(0);
                assertTrue(rb.isError());
                assertTrue(rb.plainText().contains("Permission policy changed before tool execution"),
                        "Expected policy-changed error, got: " + rb.plainText());
            }
        }

        // Subcase B: Policy switches to readOnly inside a ToolInterceptor right before next.proceed(inv)
        {
            AtomicInteger step = new AtomicInteger();
            AtomicInteger writeExecutions = new AtomicInteger();
            AtomicReference<AgentSession> sessionRef = new AtomicReference<>();
            LlmProvider provider = (req, sig, ev) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("w-b", "write_file", "{}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("blocked-b"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };
            AgentTool writeTool = tool("write_file", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
                writeExecutions.incrementAndGet();
                return ToolResult.ok("MUST-NOT-RUN");
            });
            ToolInterceptor downgradingInterceptor = (inv, next) -> {
                sessionRef.get().setPermissionPolicy(PermissionPolicy.readOnly(), "read_only");
                return next.proceed(inv);
            };

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tool(writeTool)
                    .toolInterceptor(downgradingInterceptor)
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                AgentSession session = runtime.openSession("s-f3-interceptor", Principal.of("u1"));
                sessionRef.set(session);

                RunResult res = session.prompt("write via interceptor");
                assertEquals("blocked-b", res.finalText());
                assertEquals(0, writeExecutions.get(), "Write tool must NOT execute after policy switched inside ToolInterceptor");

                Message.ToolMessage tm = SessionProjector.deriveMessages(session.history()).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
                ContentBlock.ToolResultBlock rb = tm.toolResults().get(0);
                assertTrue(rb.isError());
                assertTrue(rb.plainText().contains("Permission policy changed before tool execution"),
                        "Expected policy-changed error, got: " + rb.plainText());
            }
        }
    }

    // Bonus 1 (P1): Abort during untimed approval & untimed tool on real JsonlSessionStore clears Thread.interrupted()
    @Test
    void audit2_bonus1_abortDuringUntimedApprovalAndToolWithJsonlStoreDoesNotThrowClosedByInterrupt(@TempDir Path tempDir) throws Exception {
        // Case A: Untimed approval (approvalTimeout == null) with real JsonlSessionStore
        {
            JsonlSessionStore store = JsonlSessionStore.open(tempDir.resolve("approval-abort"));
            CountDownLatch inApproval = new CountDownLatch(1);
            List<AgentEvent> events = new CopyOnWriteArrayList<>();

            LlmProvider provider = (req, sig, ev) -> new ChatResponse(
                    new Message.AssistantMessage(List.of(
                            new ContentBlock.ToolCallBlock("c1", "read_step", "{}"),
                            new ContentBlock.ToolCallBlock("c2", "write_step", "{}")
                    ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

            AgentTool readStep = tool("read_step", ToolExecutionMode.SEQUENTIAL, true,
                    (ctx, args) -> ToolResult.ok("TOOL1-REAL-RESULT"));
            AgentTool writeStep = tool("write_step", ToolExecutionMode.SEQUENTIAL, false,
                    (ctx, args) -> ToolResult.ok("SHOULD-NOT-RUN"));

            ExecutorService aborter = HuskyExecutors.newVirtualOrCachedExecutor();
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .sessionStore(store)
                    .tools(readStep, writeStep)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalTimeout(null) // untimed approval path!
                    .approvalHandler((req, sig) -> {
                        inApproval.countDown();
                        try {
                            Thread.sleep(10_000);
                        } catch (InterruptedException e) {
                            // Standard Java idiom that re-sets Thread.currentThread().interrupt()!
                            Thread.currentThread().interrupt();
                            throw new AbortSignal.AbortedException("interrupted during approval");
                        }
                        return ApprovalDecision.approveOnce();
                    })
                    .build()) {
                AgentSession session = runtime.openSession("s-jsonl-approval-abort", Principal.of("u1"));
                Future<?> abortTask = aborter.submit(() -> {
                    try {
                        assertTrue(inApproval.await(2, TimeUnit.SECONDS));
                        session.abort("cancel untimed approval");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });

                RunResult res = session.prompt("run read then write", events::add);
                assertFalse(Thread.currentThread().isInterrupted(),
                        "Self-inflicted abort interrupt flag must be cleared before returning from session.prompt");
                abortTask.get(2, TimeUnit.SECONDS);

                assertEquals(StopReason.ABORTED, res.stopReason());
                assertEquals(RunTerminationReason.ABORTED, res.terminationReason());
                assertTrue(events.stream().noneMatch(AgentEvent.RunError.class::isInstance),
                        "Must NOT emit RunError / ClosedByInterruptException on disk store");

                List<Message> persisted = SessionProjector.deriveMessages(store.getActiveBranch("s-jsonl-approval-abort"));
                Message.ToolMessage tm = persisted.stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("Expected persisted ToolMessage on disk"));
                assertEquals(2, tm.toolResults().size());
                assertFalse(tm.toolResults().get(0).isError());
                assertEquals("TOOL1-REAL-RESULT", tm.toolResults().get(0).plainText());
                assertTrue(tm.toolResults().get(1).isError());
            } finally {
                HuskyExecutors.close(aborter);
            }
        }

        // Case B: Untimed tool (toolTimeout == null) with real JsonlSessionStore
        {
            JsonlSessionStore store = JsonlSessionStore.open(tempDir.resolve("tool-abort"));
            CountDownLatch inTool2 = new CountDownLatch(1);
            List<AgentEvent> events = new CopyOnWriteArrayList<>();

            LlmProvider provider = (req, sig, ev) -> new ChatResponse(
                    new Message.AssistantMessage(List.of(
                            new ContentBlock.ToolCallBlock("u1", "tool_one", "{}"),
                            new ContentBlock.ToolCallBlock("u2", "tool_two", "{}")
                    ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

            AgentTool toolOne = tool("tool_one", ToolExecutionMode.SEQUENTIAL, true,
                    (ctx, args) -> ToolResult.ok("TOOL1-DISK-OK"));
            AgentTool toolTwo = tool("tool_two", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                inTool2.countDown();
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AbortSignal.AbortedException("interrupted during tool");
                }
                return ToolResult.ok("SHOULD-NOT-FINISH");
            });

            ExecutorService aborter = HuskyExecutors.newVirtualOrCachedExecutor();
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .sessionStore(store)
                    .tools(toolOne, toolTwo)
                    .toolTimeout(null) // untimed tool path!
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                AgentSession session = runtime.openSession("s-jsonl-tool-abort", Principal.of("u1"));
                Future<?> abortTask = aborter.submit(() -> {
                    try {
                        assertTrue(inTool2.await(2, TimeUnit.SECONDS));
                        session.abort("cancel untimed tool");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });

                RunResult res = session.prompt("run two untimed tools", events::add);
                assertFalse(Thread.currentThread().isInterrupted(),
                        "Self-inflicted abort interrupt flag must be cleared before returning from session.prompt");
                abortTask.get(2, TimeUnit.SECONDS);

                assertEquals(StopReason.ABORTED, res.stopReason());
                assertEquals(RunTerminationReason.ABORTED, res.terminationReason());
                assertTrue(events.stream().noneMatch(AgentEvent.RunError.class::isInstance),
                        "Must NOT emit RunError / ClosedByInterruptException on disk store");

                List<Message> persisted = SessionProjector.deriveMessages(store.getActiveBranch("s-jsonl-tool-abort"));
                Message.ToolMessage tm = persisted.stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("Expected persisted ToolMessage on disk"));
                assertEquals(2, tm.toolResults().size());
                assertFalse(tm.toolResults().get(0).isError());
                assertEquals("TOOL1-DISK-OK", tm.toolResults().get(0).plainText());
                assertTrue(tm.toolResults().get(1).isError());
            } finally {
                HuskyExecutors.close(aborter);
            }
        }
    }

    // Bonus 3 (P2): Post-abort steering is NOT appended & emergency compaction refreshes active branch after proactive compaction
    @Test
    void audit2_bonus3_postAbortSteeringNotAppendedAndEmergencyCompactionRefreshesBranch() {
        // Case A: Abort right after batch must NOT emit SteeringApplied or append steering UserMessage
        {
            LlmProvider provider = (req, sig, ev) -> new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c1", "echo_tool", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            AgentTool echoTool = tool("echo_tool", ToolExecutionMode.SEQUENTIAL, true,
                    (ctx, args) -> ToolResult.ok("ECHO-DONE"));

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tool(echoTool)
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                AgentSession session = runtime.openSession("s-bonus3-steer", Principal.of("u1"));
                List<AgentEvent> events = new CopyOnWriteArrayList<>();
                session.subscribe(event -> {
                    events.add(event);
                    if (event instanceof AgentEvent.ToolCallFinished) {
                        session.steer("SHOULD-NOT-BE-APPENDED");
                        session.abort("stop right after tool");
                    }
                });

                RunResult res = session.prompt("run tool");
                assertEquals(StopReason.ABORTED, res.stopReason());
                assertTrue(events.stream().noneMatch(AgentEvent.SteeringApplied.class::isInstance),
                        "SteeringApplied must NOT be emitted after abort");

                List<Message> messages = SessionProjector.deriveMessages(session.history());
                assertTrue(messages.stream().noneMatch(m -> m.plainText().contains("SHOULD-NOT-BE-APPENDED")),
                        "Steering UserMessage must NOT be appended after abort");
                Message.ToolMessage tm = messages.stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertFalse(tm.toolResults().get(0).isError());
                assertEquals("ECHO-DONE", tm.toolResults().get(0).plainText());
            }
        }

        // Case B: Proactive compaction followed by ContextOverflowException refreshes active branch for EMERGENCY compaction
        {
            InMemorySessionStore store = new InMemorySessionStore();
            AtomicBoolean overflowOnce = new AtomicBoolean(false);
            AtomicInteger compactCalls = new AtomicInteger();
            AtomicReference<String> secondCompactionPrevSummary = new AtomicReference<>();

            ContextPipeline pipeline = ContextPipeline.builder()
                    .compactionThresholdRatio(0.01) // force proactive compaction on tiny history
                    .protectedTailMessages(2)
                    .keepRecentTokens(1)
                    .compactor(req -> {
                        int n = compactCalls.incrementAndGet();
                        if (n == 2) {
                            secondCompactionPrevSummary.set(req.previousSummary());
                        }
                        return new ContextPipeline.CompactionOutcome("SUMMARY-V" + n, List.of());
                    })
                    .build();

            LlmProvider provider = (req, sig, ev) -> {
                if (overflowOnce.compareAndSet(true, false)) {
                    throw new ContextOverflowException("still too long after proactive");
                }
                return new ChatResponse(Message.AssistantMessage.text("ok-" + "y".repeat(200)),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .sessionStore(store)
                    .contextPipeline(pipeline)
                    .build()) {
                AgentSession session = runtime.openSession("s-bonus3-emergency", Principal.of("u1"));
                session.prompt("turn 1 " + "a".repeat(200));
                session.prompt("turn 2 " + "b".repeat(200));
                // Reset call counter and force both proactive + emergency compaction on turn 3
                compactCalls.set(0);
                overflowOnce.set(true);

                RunResult res = session.prompt("turn 3 " + "c".repeat(200));
                assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
                assertEquals(2, compactCalls.get(), "Expected proactive compaction followed by emergency compaction");
                assertEquals("SUMMARY-V1", secondCompactionPrevSummary.get(),
                        "Emergency compaction must read the refreshed active branch including proactive CompactionEntry");
            }
        }
    }

    // T27-1: Dispatch-time timeout watchdog prevents queued PARALLEL_SAFE tool from hanging behind hung tool on 1-thread pool
    @Test
    void t27_dispatchTimeTimeoutPreventsQueuedParallelToolHangOnSingleThreadPool() {
        ExecutorService singleExec = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger step = new AtomicInteger();
            LlmProvider provider = (req, sig, ev) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(List.of(
                                    new ContentBlock.ToolCallBlock("ta", "hung_tool", "{}"),
                                    new ContentBlock.ToolCallBlock("tb", "queued_tool", "{}")
                            ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("recovered"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            };

            CountDownLatch releaseHung = new CountDownLatch(1);
            AgentTool hungTool = tool("hung_tool", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    try {
                        if (releaseHung.await(50, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    } catch (InterruptedException ignored) {
                        // Simulate a non-interruptible blocking I/O call holding the single worker thread
                        // so queued_tool deterministically remains queued past its dispatch-time timeout.
                    }
                }
                return ToolResult.ok("should-timeout");
            });
            AgentTool queuedTool = tool("queued_tool", ToolExecutionMode.PARALLEL_SAFE, true,
                    (ctx, args) -> ToolResult.ok("should-also-timeout-in-queue"));

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .tools(hungTool, queuedTool)
                    .toolExecutor(singleExec)
                    .toolTimeout(Duration.ofMillis(150))
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                AgentSession session = runtime.openSession("s-t27-queue-timeout", Principal.of("u1"));
                long startNanos = System.nanoTime();
                RunResult result = session.prompt("run both");
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertEquals("recovered", result.finalText());
                assertTrue(elapsedMs < 2_000, "Both hung and queued tools must time out promptly; took " + elapsedMs + "ms");

                Message.ToolMessage tm = SessionProjector.deriveMessages(session.history()).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertEquals(2, tm.toolResults().size());
                assertTrue(tm.toolResults().get(0).isError());
                assertTrue(tm.toolResults().get(0).plainText().contains("timed out"));
                assertTrue(tm.toolResults().get(1).isError());
                assertTrue(tm.toolResults().get(1).plainText().contains("timed out"));
            } finally {
                releaseHung.countDown();
            }
        } finally {
            singleExec.shutdownNow();
        }
    }

    // T27-2: Shut-down / rejecting ExecutorService records error results, closes ledger, and persists matching ToolMessage
    @Test
    void t27_rejectedExecutionPersistsErrorToolMessageAndClosesLedgerCleanly() {
        ExecutorService shutdownExec = Executors.newSingleThreadExecutor();
        shutdownExec.shutdownNow();

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, ev) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(
                                new ContentBlock.ToolCallBlock("r1", "fast_a", "{}"),
                                new ContentBlock.ToolCallBlock("r2", "fast_b", "{}")
                        ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("handled-rejection"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool fastA = tool("fast_a", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> ToolResult.ok("a"));
        AgentTool fastB = tool("fast_b", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> ToolResult.ok("b"));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(fastA, fastB)
                .toolExecutor(shutdownExec)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-t27-rejected", Principal.of("u1"));
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = session.prompt("run on closed executor", events::add);

            assertEquals("handled-rejection", result.finalText());
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());

            Message.ToolMessage tm = SessionProjector.deriveMessages(session.history()).stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(2, tm.toolResults().size());
            assertTrue(tm.toolResults().stream().allMatch(r -> r.isError() && r.plainText().contains("rejected by executor")));

            int runFinishedIdx = -1;
            for (int i = 0; i < events.size(); i++) {
                if (events.get(i) instanceof AgentEvent.RunFinished) {
                    runFinishedIdx = i;
                    break;
                }
            }
            assertTrue(runFinishedIdx > 0);
            assertEquals(events.size() - 1, runFinishedIdx, "No events may leak after RunFinished");
        }
    }

    // T28: Slow subscriber blocking Tool A's ToolCallFinished never blocks Tool B from committing and emitting ToolCallFinished
    @Test
    void t28_slowSubscriberOnToolADoesNotBlockToolBFromEmitting() throws Exception {
        CountDownLatch toolASubscriberEntered = new CountDownLatch(1);
        CountDownLatch toolBFinishedObserved = new CountDownLatch(1);
        CountDownLatch releaseToolASubscriber = new CountDownLatch(1);

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, ev) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(
                                new ContentBlock.ToolCallBlock("c-a", "tool_a", "{}"),
                                new ContentBlock.ToolCallBlock("c-b", "tool_b", "{}")
                        ), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("both-ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool toolA = tool("tool_a", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> ToolResult.ok("res-a"));
        AgentTool toolB = tool("tool_b", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
            try {
                assertTrue(toolASubscriberEntered.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("res-b");
        });

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(toolA, toolB)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-t28-emit-lock", Principal.of("u1"));
            session.subscribe(event -> {
                if (event instanceof AgentEvent.ToolCallFinished tcf) {
                    if ("c-a".equals(tcf.toolCallId())) {
                        toolASubscriberEntered.countDown();
                        try {
                            assertTrue(releaseToolASubscriber.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else if ("c-b".equals(tcf.toolCallId())) {
                        toolBFinishedObserved.countDown();
                    }
                }
            });

            Future<RunResult> future = exec.submit(() -> session.prompt("run parallel"));
            assertTrue(toolASubscriberEntered.await(3, TimeUnit.SECONDS));
            assertTrue(toolBFinishedObserved.await(3, TimeUnit.SECONDS),
                    "Tool B must commit and deliver ToolCallFinished while Tool A's subscriber is still blocked");

            releaseToolASubscriber.countDown();
            RunResult result = future.get(3, TimeUnit.SECONDS);
            assertEquals("both-ok", result.finalText());
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());

            Message.ToolMessage tm = SessionProjector.deriveMessages(session.history()).stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(2, tm.toolResults().size());
            assertEquals("res-a", tm.toolResults().get(0).plainText());
            assertEquals("res-b", tm.toolResults().get(1).plainText());
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    // T29a: Single-arg AgentSession.setModel(ModelSpec) rejects cross-provider switches even on the same protocol
    @Test
    void t29a_singleArgSetModelValidatesProviderAndProtocol() {
        ModelSpec deepseekChat = new ModelSpec(
                "deepseek-chat", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                64_000, 8_192, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        ModelSpec deepseekReasoner = new ModelSpec(
                "deepseek-reasoner", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                64_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        ModelSpec openaiGpt4o = new ModelSpec(
                "gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

        LlmProvider provider = (req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(deepseekChat)
                .build()) {
            AgentSession session = runtime.openSession("s-t29a", Principal.of("u1"));

            // Cross-provider switch on same protocol must fail closed.
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> session.setModel(openaiGpt4o));
            assertTrue(ex.getMessage().contains("deepseek"));
            assertTrue(ex.getMessage().contains("openai"));
            assertEquals("deepseek-chat", session.activeModel().id());

            // Same-provider + same-protocol switch succeeds.
            session.setModel(deepseekReasoner);
            assertEquals("deepseek-reasoner", session.activeModel().id());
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
