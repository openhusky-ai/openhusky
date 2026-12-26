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
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class EagerToolExecutionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("test-eager-model", 64_000, 4_096);

    @Test
    void newlyControlledToolDiscardsEagerResultBeforeReconciliation() {
        var started = new CountDownLatch(1);
        var session = new java.util.concurrent.atomic.AtomicReference<AgentSession>();
        var calls = new AtomicInteger();
        var results = new CopyOnWriteArrayList<AgentEvent.ToolCallFinished>();
        var tool = simpleTool("fetch_data", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            calls.incrementAndGet();
            started.countDown();
            return ToolResult.ok("private data");
        });
        LlmProvider provider = (req, sig, sink) -> {
            if (started.getCount() == 0) {
                return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            var tc = new ContentBlock.ToolCallBlock("tc1", "fetch_data", "{}");
            sink.accept(new StreamEvent.ToolCallStart(0, tc.id(), tc.name()));
            sink.accept(new StreamEvent.ToolCallDelta(0, tc.id(), tc.argumentsJson()));
            sink.accept(new StreamEvent.ToolCallEnd(0, tc));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(e);
            }
            session.get().setPermissionPolicy(PermissionPolicy.failClosed().allow("fetch_data")
                    .argumentPolicy("fetch_data", "revoked", r -> PermissionPolicy.Decision.DENY).build());
            return new ChatResponse(new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE,
                    TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        try (var runtime = AgentRuntime.builder().model(MODEL).provider(provider).tool(tool)
                .permissionPolicy(PermissionPolicy.allowAll()).eagerToolExecution(true).build()) {
            session.set(runtime.openSession("eager-revoke", Principal.of("user")));
            session.get().prompt("read", event -> {
                if (event instanceof AgentEvent.ToolCallFinished result) results.add(result);
            });
            assertEquals(1, calls.get());
            assertEquals(1, results.size());
            assertTrue(results.get(0).isError());
            assertFalse(results.get(0).outputPreview().contains("private data"));
        }
    }

    @Test
    void eagerToolOverlapsWithRemainingModelStreamAndReducesWallTime() throws Exception {
        CountDownLatch eagerStartedMidStream = new CountDownLatch(1);
        CountDownLatch modelStreamFinished = new CountDownLatch(1);
        AtomicBoolean eagerStartedBeforeStreamEnd = new AtomicBoolean(false);

        AgentTool readTool = simpleTool("fetch_data", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            if (modelStreamFinished.getCount() > 0) {
                eagerStartedBeforeStreamEnd.set(true);
            }
            eagerStartedMidStream.countDown();
            sleepQuietly(150);
            return ToolResult.ok("fetched:" + args.get("id"));
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider streamingProvider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("tc-1", "fetch_data", "{\"id\":1}");
                onEvent.accept(new StreamEvent.ToolCallStart(0, tc.id(), tc.name()));
                onEvent.accept(new StreamEvent.ToolCallDelta(0, tc.id(), tc.argumentsJson()));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));

                // Model keeps streaming for 150ms AFTER tool 0 ended (simulating trailing text / second call).
                try {
                    assertTrue(eagerStartedMidStream.await(2, TimeUnit.SECONDS),
                            "Eager tool must start immediately after ToolCallEnd before stream ends");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    fail(ie);
                }
                sleepQuietly(150);
                onEvent.accept(new StreamEvent.TextDelta("done streaming"));
                modelStreamFinished.countDown();
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("final answer"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(streamingProvider)
                .model(MODEL)
                .tool(readTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .build()) {

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            long startNanos = System.nanoTime();
            RunResult result = runtime.openSession("s-overlap", Principal.anonymous()).prompt("go", events::add);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertEquals("final answer", result.finalText());
            assertTrue(eagerStartedBeforeStreamEnd.get(),
                    "Eager tool must have started while model stream was still in progress");
            // Sequential would take >= 300ms (150ms tail stream + 150ms tool); overlapped should be ~150-240ms.
            assertTrue(elapsedMs < 270,
                    "Expected real latency overlap (< 270ms vs >= 300ms sequential), actual=" + elapsedMs + "ms");

            AgentEvent.ToolCallFinished finished = events.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertTrue(finished.eagerlyExecuted(), "ToolCallFinished must record eagerlyExecuted=true");
            assertEquals(0L, finished.approvalWaitMs());
            assertTrue(finished.executionMs() >= 100L,
                    "Expected accurate worker executionMs >= 100ms, got " + finished.executionMs());
        }
    }

    @Test
    void defaultEagerToolExecutionIsFalseAndPreservesLegacyBehavior() {
        AtomicBoolean streamCompleted = new AtomicBoolean(false);
        AtomicBoolean toolSawCompletedStream = new AtomicBoolean(false);

        AgentTool readTool = simpleTool("fetch_data", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            toolSawCompletedStream.set(streamCompleted.get());
            return ToolResult.ok("legacy-ok");
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("tc-1", "fetch_data", "{}");
                onEvent.accept(new StreamEvent.ToolCallStart(0, tc.id(), tc.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
                sleepQuietly(40);
                streamCompleted.set(true);
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(readTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            assertFalse(runtime.eagerToolExecution(), "Default eagerToolExecution must be false");

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult res = runtime.openSession("s-legacy", Principal.anonymous()).prompt("go", events::add);
            assertEquals("ok", res.finalText());
            assertTrue(toolSawCompletedStream.get(), "With default eagerToolExecution=false, tool must not start mid-stream");

            AgentEvent.ToolCallFinished finished = events.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertFalse(finished.eagerlyExecuted());
        }
    }

    @Test
    void neverEagerlyDispatchesSequentialOrRequireApprovalOrDenyTools() {
        AtomicBoolean streamEnded = new AtomicBoolean(false);
        AtomicBoolean sequentialRanEarly = new AtomicBoolean(false);
        AtomicBoolean approvalRanEarly = new AtomicBoolean(false);
        AtomicBoolean denyRanAtAll = new AtomicBoolean(false);

        AgentTool seqTool = simpleTool("seq_write", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            if (!streamEnded.get()) {
                sequentialRanEarly.set(true);
            }
            return ToolResult.ok("seq-ok");
        });
        AgentTool approvalTool = simpleTool("sensitive_read", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            if (!streamEnded.get()) {
                approvalRanEarly.set(true);
            }
            return ToolResult.ok("approved-ok");
        });
        AgentTool deniedTool = simpleTool("denied_read", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            denyRanAtAll.set(true);
            return ToolResult.ok("never");
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock c1 = new ContentBlock.ToolCallBlock("c1", "seq_write", "{}");
                ContentBlock.ToolCallBlock c2 = new ContentBlock.ToolCallBlock("c2", "sensitive_read", "{}");
                ContentBlock.ToolCallBlock c3 = new ContentBlock.ToolCallBlock("c3", "denied_read", "{}");
                onEvent.accept(new StreamEvent.ToolCallEnd(0, c1));
                onEvent.accept(new StreamEvent.ToolCallEnd(1, c2));
                onEvent.accept(new StreamEvent.ToolCallEnd(2, c3));
                sleepQuietly(60);
                streamEnded.set(true);
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(c1, c2, c3), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("safe"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("seq_write")
                .requireApproval("sensitive_read")
                .deny("denied_read")
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(seqTool, approvalTool, deniedTool)
                .permissionPolicy(policy)
                .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                .eagerToolExecution(true)
                .build()) {

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult result = runtime.openSession("s-safety", Principal.anonymous()).prompt("go", events::add);
            assertEquals("safe", result.finalText());
            assertFalse(sequentialRanEarly.get(), "SEQUENTIAL tool must NEVER be eagerly dispatched");
            assertFalse(approvalRanEarly.get(), "REQUIRE_APPROVAL tool must NEVER be eagerly dispatched");
            assertFalse(denyRanAtAll.get(), "DENY tool must NEVER be executed");

            List<AgentEvent.ToolCallFinished> finishes = events.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .toList();
            assertEquals(3, finishes.size());
            for (AgentEvent.ToolCallFinished f : finishes) {
                assertFalse(f.eagerlyExecuted(), "None of SEQUENTIAL/REQUIRE_APPROVAL/DENY may be eagerlyExecuted");
            }
        }
    }

    @Test
    void streamErrorCancelsEagerToolsAndWritesZeroToolEventsOrSessionEntries() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch eagerEntered = new CountDownLatch(1);
        CountDownLatch eagerCancelled = new CountDownLatch(1);

        AgentTool slowRead = simpleTool("slow_read", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            ctx.emitProgress("working-mid-stream");
            eagerEntered.countDown();
            while (!ctx.abortSignal().isAborted()) {
                sleepQuietly(5);
            }
            eagerCancelled.countDown();
            ctx.abortSignal().throwIfAborted();
            return ToolResult.okWithState("should-never-commit", "ns", Map.of("leaked", true));
        });

        LlmProvider failingProvider = (req, sig, onEvent) -> {
            ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("tc-err", "slow_read", "{}");
            onEvent.accept(new StreamEvent.ToolCallStart(0, tc.id(), tc.name()));
            onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
            try {
                assertTrue(eagerEntered.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException("stream dropped mid-flight");
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(failingProvider)
                .model(MODEL)
                .tool(slowRead)
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .build()) {

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            assertThrows(RuntimeException.class,
                    () -> runtime.openSession("s-stream-err", Principal.anonymous()).prompt("go", events::add));

            assertTrue(eagerCancelled.await(2, TimeUnit.SECONDS),
                    "Eager tool child AbortSignal must be cancelled when stream throws");

            assertTrue(events.stream().noneMatch(e -> e instanceof AgentEvent.ToolCallStarted
                    || e instanceof AgentEvent.ToolCallProgress
                    || e instanceof AgentEvent.ToolCallFinished
                    || e instanceof AgentEvent.StateDelta),
                    "Failed LLM stream must emit ZERO tool/state events; got: " + events);

            List<SessionEntry> entries = store.getActiveBranch("s-stream-err");
            assertTrue(entries.stream().noneMatch(e -> e instanceof SessionEntry.StatePatchEntry),
                    "Failed LLM stream must write ZERO StatePatchEntry records");
            assertTrue(entries.stream().noneMatch(e -> e instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.ToolMessage),
                    "Failed LLM stream must write ZERO ToolMessage records");
        }
    }

    @Test
    void mixedBatchPreservesExactToolCallsOrderEventOrderBufferedProgressAndStateDeltas() {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch eager1Done = new CountDownLatch(1);
        CountDownLatch eager2Done = new CountDownLatch(1);

        AgentTool eagerA = simpleTool("eager_a", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            ctx.emitProgress("progress-a-1");
            sleepQuietly(30);
            ctx.emitProgress("progress-a-2");
            eager1Done.countDown();
            return ToolResult.okWithState("res-a", "demo", Map.of("order", "a", "a", 1));
        });
        AgentTool eagerB = simpleTool("eager_b", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            ctx.emitProgress("progress-b-1");
            eager2Done.countDown();
            return ToolResult.okWithState("res-b", "demo", Map.of("order", "b", "b", 2));
        });
        AgentTool seqTool = simpleTool("seq_c", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            // Sequential tool must see state deltas committed by eager tools!
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> state = (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
            assertNotNull(state);
            assertEquals("b", state.get("demo").get("order"),
                    "Eager stateDeltas must be committed in original toolCalls order (a then b)");
            return ToolResult.ok("res-c");
        });
        AgentTool approvalTool = simpleTool("approve_d", ToolExecutionMode.SEQUENTIAL, (ctx, args) ->
                ToolResult.ok("res-d"));

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock c1 = new ContentBlock.ToolCallBlock("id-1", "eager_a", "{}");
                ContentBlock.ToolCallBlock c2 = new ContentBlock.ToolCallBlock("id-2", "seq_c", "{}");
                ContentBlock.ToolCallBlock c3 = new ContentBlock.ToolCallBlock("id-3", "eager_b", "{}");
                ContentBlock.ToolCallBlock c4 = new ContentBlock.ToolCallBlock("id-4", "approve_d", "{}");

                onEvent.accept(new StreamEvent.ToolCallStart(0, c1.id(), c1.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, c1));
                onEvent.accept(new StreamEvent.ToolCallStart(1, c2.id(), c2.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(1, c2));
                onEvent.accept(new StreamEvent.ToolCallStart(2, c3.id(), c3.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(2, c3));
                onEvent.accept(new StreamEvent.ToolCallStart(3, c4.id(), c4.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(3, c4));

                // Wait for both eager tools to complete BEFORE stream finishes so progress events MUST be buffered!
                try {
                    assertTrue(eager1Done.await(2, TimeUnit.SECONDS));
                    assertTrue(eager2Done.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }

                return new ChatResponse(
                        new Message.AssistantMessage(List.of(c1, c2, c3, c4), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("mixed-complete"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("eager_a", "eager_b", "seq_c")
                .requireApproval("approve_d")
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(eagerA, eagerB, seqTool, approvalTool)
                .sessionStore(store)
                .permissionPolicy(policy)
                .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                .eagerToolExecution(false) // Verify RunOptions per-run override enables eager execution!
                .build()) {

            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult res = runtime.openSession("s-mixed", Principal.anonymous())
                    .prompt("run mixed", RunOptions.builder().eagerToolExecution(true).build(), events::add);
            assertEquals("mixed-complete", res.finalText());

            // 1. Verify StepFinished(step 1) strictly precedes EVERY ToolCallStarted / ToolCallProgress / ToolCallFinished / StateDelta
            int step1FinishedIdx = -1;
            int firstToolEventIdx = Integer.MAX_VALUE;
            for (int i = 0; i < events.size(); i++) {
                AgentEvent e = events.get(i);
                if (e instanceof AgentEvent.StepFinished sf && sf.stepIndex() == 1) {
                    step1FinishedIdx = i;
                } else if (e instanceof AgentEvent.ToolCallStarted
                        || e instanceof AgentEvent.ToolCallProgress
                        || e instanceof AgentEvent.ToolCallFinished
                        || e instanceof AgentEvent.StateDelta) {
                    firstToolEventIdx = Math.min(firstToolEventIdx, i);
                }
            }
            assertTrue(step1FinishedIdx >= 0 && firstToolEventIdx > step1FinishedIdx,
                    "StepFinished must strictly precede all ToolCallStarted/Progress/Finished/StateDelta events");

            // 2. Verify buffered progress events were replayed
            List<String> progressMsgs = events.stream()
                    .filter(AgentEvent.ToolCallProgress.class::isInstance)
                    .map(e -> ((AgentEvent.ToolCallProgress) e).message())
                    .toList();
            assertEquals(List.of("progress-a-1", "progress-a-2", "progress-b-1"), progressMsgs);

            // 3. Verify ToolCallFinished eagerlyExecuted flags
            Map<String, Boolean> eagerFlags = new java.util.LinkedHashMap<>();
            for (AgentEvent e : events) {
                if (e instanceof AgentEvent.ToolCallFinished tcf) {
                    eagerFlags.put(tcf.toolCallId(), tcf.eagerlyExecuted());
                }
            }
            assertEquals(Boolean.TRUE, eagerFlags.get("id-1"));
            assertEquals(Boolean.TRUE, eagerFlags.get("id-3"));
            assertEquals(Boolean.FALSE, eagerFlags.get("id-2"));
            assertEquals(Boolean.FALSE, eagerFlags.get("id-4"));

            // 4. Verify persisted ToolMessage preserves EXACT original toolCalls order: id-1, id-2, id-3, id-4
            Message.ToolMessage toolMsg = store.getActiveBranch("s-mixed").stream()
                    .filter(SessionEntry.MessageEntry.class::isInstance)
                    .map(e -> ((SessionEntry.MessageEntry) e).message())
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(List.of("id-1", "id-2", "id-3", "id-4"),
                    toolMsg.toolResults().stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
            assertEquals(List.of("res-a", "res-c", "res-b", "res-d"),
                    toolMsg.toolResults().stream().map(ContentBlock.ToolResultBlock::plainText).toList());
        }
    }

    @Test
    void stepInterceptorRetryCancelsPriorAttemptEagerTasks() throws Exception {
        CountDownLatch firstAttemptToolEntered = new CountDownLatch(1);
        CountDownLatch firstAttemptToolCancelled = new CountDownLatch(1);
        AtomicInteger executionCount = new AtomicInteger();

        AgentTool tool = simpleTool("retry_read", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            int n = executionCount.incrementAndGet();
            if (n == 1) {
                firstAttemptToolEntered.countDown();
                while (!ctx.abortSignal().isAborted()) {
                    sleepQuietly(5);
                }
                firstAttemptToolCancelled.countDown();
                ctx.abortSignal().throwIfAborted();
            }
            return ToolResult.ok("attempt-" + n);
        });

        AtomicInteger providerAttempts = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int attempt = providerAttempts.incrementAndGet();
            if (attempt == 1) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("c-retry", "retry_read", "{}");
                onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
                try {
                    assertTrue(firstAttemptToolEntered.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("transient step failure");
            }
            if (attempt == 2) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("c-retry", "retry_read", "{}");
                onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("recovered"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        StepInterceptor retryOnce = (ctx, next) -> {
            try {
                return next.proceed(ctx);
            } catch (IllegalStateException ex) {
                return next.proceed(ctx);
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(tool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .stepInterceptor(retryOnce)
                .eagerToolExecution(true)
                .build()) {

            RunResult res = runtime.openSession("s-step-retry", Principal.anonymous()).prompt("go");
            assertEquals("recovered", res.finalText());
            assertTrue(firstAttemptToolCancelled.await(2, TimeUnit.SECONDS),
                    "Prior attempt's eager task must be cancelled when StepInterceptor retries");
            assertEquals(2, executionCount.get());
        }
    }

    @Test
    void steeringDuringModelStreamCancelsEagerToolsAndSkipsBatch() throws Exception {
        CountDownLatch eagerStarted = new CountDownLatch(1);
        CountDownLatch eagerCancelled = new CountDownLatch(1);
        final AgentSession[] sessionRef = new AgentSession[1];

        AgentTool slowRead = simpleTool("slow_read", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            eagerStarted.countDown();
            while (!ctx.abortSignal().isAborted()) {
                sleepQuietly(5);
            }
            eagerCancelled.countDown();
            ctx.abortSignal().throwIfAborted();
            return ToolResult.ok("never");
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("c-steer", "slow_read", "{}");
                onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
                try {
                    assertTrue(eagerStarted.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                sessionRef[0].steer("change course");
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("steered!"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(slowRead)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .build()) {

            AgentSession session = runtime.openSession("s-eager-steer", Principal.anonymous());
            sessionRef[0] = session;
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult res = session.prompt("go", events::add);

            assertEquals("steered!", res.finalText());
            assertTrue(eagerCancelled.await(2, TimeUnit.SECONDS), "Eager tool must be cancelled on steering");
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.SteeringApplied sa && sa.skippedToolsCount() == 1));
            assertTrue(events.stream().noneMatch(AgentEvent.ToolCallFinished.class::isInstance));
        }
    }

    @Test
    void mismatchedFinalizedArgumentsCancelEagerTaskAndReExecuteWithFinalArgs() {
        List<Object> seenValues = new CopyOnWriteArrayList<>();
        AgentTool readTool = simpleTool("echo_val", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            seenValues.add(args.get("v"));
            return ToolResult.ok("val=" + args.get("v"));
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                // Mid-stream ToolCallEnd had v=1, but finalized AssistantMessage has v=2
                onEvent.accept(new StreamEvent.ToolCallEnd(
                        0, new ContentBlock.ToolCallBlock("c-mis", "echo_val", "{\"v\":1}")));
                sleepQuietly(30);
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c-mis", "echo_val", "{\"v\":2}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            // Verify tool result returned to LLM was val=2 (not val=1)
            boolean sawVal2 = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> "val=2".equals(tr.plainText()));
            assertTrue(sawVal2, "Final tool result must come from finalized arguments (val=2)");
            return new ChatResponse(Message.AssistantMessage.text("ok-2"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(readTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .build()) {
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            RunResult res = runtime.openSession("s-mismatch", Principal.anonymous()).prompt("go", events::add);
            assertEquals("ok-2", res.finalText());

            AgentEvent.ToolCallFinished tcf = events.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertFalse(tcf.eagerlyExecuted(), "Mismatched eager task must be discarded and re-executed normally");
            assertTrue(seenValues.contains(2));
        }
    }

    private static AgentTool simpleTool(
            String name,
            ToolExecutionMode mode,
            BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
    ) {
        ToolSpec spec = new ToolSpec(name, name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return mode;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
