package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.CacheRetention;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.context.ToolPairSanitizer;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AgentRuntimeCoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void steeringSkipsRemainingSequentialToolsAndRedirectsNextStep() {
        AtomicInteger callCount = new AtomicInteger();
        List<String> executedTools = new ArrayList<>();

        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = callCount.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c1", "step_one", "{}"),
                                new ContentBlock.ToolCallBlock("c2", "step_two", "{}")
                        ),
                        StopReason.TOOL_USE, new TokenUsage(100, 20, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            // Verify steering message arrived and c2 got a synthesized skipped ToolResultBlock
            boolean sawSteering = req.messages().stream()
                    .anyMatch(m -> m instanceof Message.UserMessage um && um.plainText().contains("Switch to Asics"));
            assertTrue(sawSteering, "Expected steering message in next model request");
            String reply = "Got it — switched to Asics!";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            var assistant = Message.AssistantMessage.text(reply);
            return new ChatResponse(assistant, StopReason.END_TURN, new TokenUsage(120, 15, 0, 0), TEST_MODEL.id());
        };

        final AgentSession[] sessionHolder = new AgentSession[1];
        AgentTool stepOne = simpleTool("step_one", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            executedTools.add("step_one");
            // User steers while step_one is executing!
            sessionHolder[0].steer("Switch to Asics");
            return ToolResult.ok("nike-result");
        });
        AgentTool stepTwo = simpleTool("step_two", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            executedTools.add("step_two");
            return ToolResult.ok("should-not-run");
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(stepOne, stepTwo)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-steer", Principal.of("user-1"));
        sessionHolder[0] = session;

        List<AgentEvent> events = new ArrayList<>();
        RunResult result = session.prompt("Find Nike shoes", events::add);

        assertEquals("Got it — switched to Asics!", result.finalText());
        assertEquals(List.of("step_one"), executedTools, "step_two must be skipped after steering");
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.SteeringApplied sa && sa.skippedToolsCount() == 1));
    }

    @Test
    void failClosedPermissionAndApprovalGateProtectsSensitiveTools() {
        AtomicInteger callCount = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            if (callCount.incrementAndGet() == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("ord-1", "create_order", "{\"sku\":\"SKU-9\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            var assistant = Message.AssistantMessage.text("Order cancelled as requested.");
            return new ChatResponse(assistant, StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AtomicInteger orderCalls = new AtomicInteger();
        AgentTool createOrder = simpleTool("create_order", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            orderCalls.incrementAndGet();
            return ToolResult.ok("ORDER-CREATED");
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tool(createOrder)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("create_order").build())
                .approvalHandler((req, sig) -> ApprovalDecision.reject("Price too high"))
                .build();

        List<AgentEvent> events = new ArrayList<>();
        RunResult result = runtime.openSession("s-approval", Principal.of("u1"))
                .prompt("Buy SKU-9", events::add);

        assertEquals(0, orderCalls.get(), "Rejected tool must never execute");
        assertEquals("Order cancelled as requested.", result.finalText());
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalRequested));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalResolved ar && !ar.approved()));
    }

    @Test
    void toolPairSanitizerSynthesizesMissingResultsAndDropsOrphans() {
        List<Message> broken = List.of(
                Message.UserMessage.of("hi"),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("orphan-1", "t", "bad", false)),
                new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c1", "t1", "{}"),
                                new ContentBlock.ToolCallBlock("c2", "t2", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("c1", "t1", "ok", false)),
                Message.UserMessage.of("next")
        );

        List<Message> sanitized = ToolPairSanitizer.sanitize(broken);
        // Expected: User("hi"), Assistant(c1,c2), Tool(c1), Synthesized Tool(c2), User("next")
        assertEquals(5, sanitized.size());
        assertTrue(sanitized.get(3) instanceof Message.ToolMessage tm
                && tm.toolResults().size() == 1
                && "c2".equals(tm.toolResults().get(0).toolCallId())
                && tm.toolResults().get(0).isError());
    }

    @Test
    void contextOverflowTriggersAutoCompactionAndSingleRetry() {
        java.util.concurrent.atomic.AtomicBoolean shouldOverflowOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
        LlmProvider overflowing = (req, sig, onEvent) -> {
            if (shouldOverflowOnce.compareAndSet(true, false)) {
                throw new ContextOverflowException("prompt too long");
            }
            return new ChatResponse(Message.AssistantMessage.text("Recovered after compaction"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .compactionThresholdRatio(0.95)
                .maxOldToolResultChars(1000)
                .protectedTailMessages(2)
                .compactor(req -> new ContextPipeline.CompactionOutcome("Compacted summary",
                        List.of(Message.UserMessage.of("Summary + latest"))))
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(overflowing)
                .model(TEST_MODEL)
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("s-overflow", Principal.of("u1"));
        // Seed enough history (> protectedTailMessages=2) so compaction can run
        session.prompt("Turn 1");
        shouldOverflowOnce.set(true);

        List<AgentEvent> events = new ArrayList<>();
        RunResult result = session.prompt("Turn 2", events::add);

        assertEquals("Recovered after compaction", result.finalText());
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.CompactionApplied));
    }

    @Test
    void agentSessionRewindToAndProjectedStateWorkEndToEnd() {
        AtomicInteger call = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = call.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "add_cart", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Added item " + n),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AgentTool addCart = simpleTool("add_cart", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.okWithState("ok", "cart", Map.of("items", 1)));

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tool(addCart)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-rewind-core", Principal.of("buyer"));
        session.prompt("Add shoe");
        assertEquals(Map.of("items", 1), session.projectedState().get("cart"));

        List<SessionEntry> initialHistory = session.history();
        String checkpointEntryId = initialHistory.get(initialHistory.size() - 1).id();

        session.prompt("Follow-up turn");
        assertTrue(session.history().size() > initialHistory.size());

        session.rewindTo(checkpointEntryId);
        assertEquals(initialHistory.size(), session.history().size());
        assertEquals(Map.of("items", 1), session.projectedState().get("cart"));
    }

    @Test
    void multimodalPromptAndLiveModelSwitchingWithStreamingDeltas() {
        AtomicReference<ChatRequest> capturedReq = new AtomicReference<>();
        LlmProvider primary = (req, sig, onEvent) -> {
            capturedReq.set(req);
            onEvent.accept(new StreamEvent.ToolCallStart(0, "tc-1", "echo"));
            onEvent.accept(new StreamEvent.ToolCallDelta(0, "tc-1", "{\"msg\":"));
            onEvent.accept(new StreamEvent.ToolCallDelta(0, "tc-1", "\"hi\"}"));
            return new ChatResponse(Message.AssistantMessage.text("image-seen"),
                    StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };

        ModelSpec upgradedModel = ModelSpec.custom("model-v2", 64_000, 8_192);
        AtomicReference<ChatRequest> upgradedReq = new AtomicReference<>();
        LlmClient upgradedClient = LlmClient.of((req, sig, onEvent) -> {
            upgradedReq.set(req);
            return new ChatResponse(Message.AssistantMessage.text("v2-reply"),
                    StopReason.END_TURN, TokenUsage.ZERO, upgradedModel.id());
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(primary)
                .model(TEST_MODEL)
                .reasoningEffort(ReasoningEffort.LOW)
                .cacheRetention(CacheRetention.LONG)
                .cacheKey("tenant-cache-1")
                .systemPromptSupplier(ctx -> "Session=" + ctx.sessionId() + ",Model=" + ctx.model().id())
                .build();

        AgentSession session = runtime.openSession("s-multi", Principal.of("u-multi"));
        List<AgentEvent> events = new ArrayList<>();
        session.subscribe(events::add);

        var multimodal = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("Describe this"),
                ContentBlock.ImageBlock.fromUrl("https://example.com/a.png")
        ), Map.of());

        RunResult r1 = session.prompt(multimodal);
        assertEquals("image-seen", r1.finalText());
        assertEquals(2, capturedReq.get().messages().get(0).content().size());
        assertEquals(ReasoningEffort.LOW, capturedReq.get().reasoningEffort());
        assertEquals(CacheRetention.LONG, capturedReq.get().cacheRetention());
        assertEquals("tenant-cache-1", capturedReq.get().cacheKey());
        assertEquals("Session=s-multi,Model=test-model", capturedReq.get().systemPrompt());

        List<AgentEvent.ToolCallDelta> deltas = events.stream()
                .filter(AgentEvent.ToolCallDelta.class::isInstance)
                .map(AgentEvent.ToolCallDelta.class::cast)
                .toList();
        assertEquals(3, deltas.size());
        assertEquals("echo", deltas.get(1).toolName());
        assertEquals("{\"msg\":", deltas.get(1).argumentsDelta());

        // Live switch model + reasoning effort
        session.setModel(upgradedModel, upgradedClient);
        session.setReasoningEffort(ReasoningEffort.HIGH);

        assertEquals(upgradedModel, session.activeModel());
        assertEquals(ReasoningEffort.HIGH, session.activeReasoningEffort());
        assertTrue(events.stream().filter(AgentEvent.ModelChanged.class::isInstance).count() == 2);
        assertTrue(session.history().stream().anyMatch(e -> e instanceof SessionEntry.ModelChangeEntry mc
                && "model-v2".equals(mc.modelId()) && "HIGH".equals(mc.reasoningEffort())));

        RunResult r2 = session.prompt("Next");
        assertEquals("v2-reply", r2.finalText());
        assertEquals("model-v2", upgradedReq.get().model().id());
        assertEquals(ReasoningEffort.HIGH, upgradedReq.get().reasoningEffort());
        assertEquals("Session=s-multi,Model=model-v2", upgradedReq.get().systemPrompt());
    }

    @Test
    void malformedJsonArgsReturnErrorForSelfCorrectionAndNullStateDeltaDeletesKey() {
        AtomicInteger step = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();

        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = step.incrementAndGet();
            if (n == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("bad-1", "mutate", "{not-json")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            if (n == 2) {
                // Verify invalid JSON error was returned to model; now send non-object JSON
                boolean sawInvalidErr = req.messages().stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .flatMap(tm -> tm.toolResults().stream())
                        .anyMatch(tr -> tr.plainText().contains("Invalid JSON arguments"));
                assertTrue(sawInvalidErr);
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("bad-2", "mutate", "[1,2,3]")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            if (n == 3) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("ok-1", "mutate", "{\"op\":\"set\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            if (n == 4) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("ok-2", "mutate", "{\"op\":\"delete\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Self-corrected"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AgentTool mutate = simpleTool("mutate", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            toolExecutions.incrementAndGet();
            if ("set".equals(args.get("op"))) {
                return ToolResult.okWithState("set", "cart", Map.of("coupon", "SAVE10", "item", "shoe"));
            }
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> projected = (Map<String, Map<String, Object>>) ctx.attributes().get("projectedState");
            assertEquals("SAVE10", projected.get("cart").get("coupon"));
            Map<String, Object> deletePatch = new LinkedHashMap<>();
            deletePatch.put("coupon", null);
            return ToolResult.okWithState("deleted", "cart", deletePatch);
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tool(mutate)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-json-state", Principal.anonymous());
        RunResult result = session.prompt("Update cart");
        assertEquals("Self-corrected", result.finalText());
        assertEquals(2, toolExecutions.get(), "Malformed JSON calls must not invoke tool");
        assertEquals(Map.of("item", "shoe"), session.projectedState().get("cart"));
        assertFalse(session.projectedState().get("cart").containsKey("coupon"));
    }

    @Test
    void toolTimeoutAbortsLinkedSignalAndSingleActiveRunGuardRejectsConcurrentPrompt() throws Exception {
        AtomicBoolean linkedSignalAborted = new AtomicBoolean(false);
        CountDownLatch slowStarted = new CountDownLatch(1);

        AgentTool slowTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("slow_op", "slow", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public Duration timeout() { return Duration.ofMillis(60); }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                slowStarted.countDown();
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                linkedSignalAborted.set(context.abortSignal().isAborted());
                return ToolResult.ok("late");
            }
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "slow_op", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, TEST_MODEL.id());
            }
            boolean sawTimeout = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> tr.plainText().contains("timed out"));
            assertTrue(sawTimeout);
            return new ChatResponse(Message.AssistantMessage.text("Handled timeout"),
                    StopReason.END_TURN, TokenUsage.ZERO, TEST_MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-timeout", Principal.anonymous());
        AtomicReference<Throwable> concurrentErr = new AtomicReference<>();

        Thread concurrentCaller = Thread.ofVirtual().start(() -> {
            try {
                if (slowStarted.await(2, TimeUnit.SECONDS)) {
                    session.prompt("concurrent");
                }
            } catch (Throwable t) {
                concurrentErr.set(t);
            }
        });

        RunResult result = session.prompt("Run slow op");
        concurrentCaller.join(2000);

        assertEquals("Handled timeout", result.finalText());
        assertInstanceOf(IllegalStateException.class, concurrentErr.get());
        // Wait briefly for interrupted virtual thread to record signal state
        long deadline = System.currentTimeMillis() + 500;
        while (!linkedSignalAborted.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(linkedSignalAborted.get(), "Timed-out tool's linked AbortSignal must be aborted");
    }

    @Test
    void budgetGuardsAndToBuilderWorkCorrectly() {
        AtomicInteger calls = new AtomicInteger();
        LlmProvider greedyProvider = (req, sig, onEvent) -> {
            int n = calls.incrementAndGet();
            return new ChatResponse(new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("c-" + n, "ping", "{}")),
                    StopReason.TOOL_USE, new TokenUsage(60, 40, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(60, 40, 0, 0), TEST_MODEL.id());
        };

        AgentRuntime base = AgentRuntime.builder()
                .provider(greedyProvider)
                .model(TEST_MODEL)
                .systemPrompt("base")
                .tool(simpleTool("ping", ToolExecutionMode.SEQUENTIAL, (c, a) -> ToolResult.ok("pong")))
                .permissionPolicy(PermissionPolicy.allowAll())
                .maxTotalTokensPerRun(150)
                .build();

        RunResult tokenLimited = base.openSession("s-tok", Principal.anonymous()).prompt("loop");
        assertEquals(StopReason.MAX_TOKENS, tokenLimited.stopReason());
        assertEquals(2, tokenLimited.stepsExecuted(), "Should stop before step 3 once totalTokens=200 >= 150");

        // Verify toBuilder preserves settings and allows overriding maxRunDuration
        AgentRuntime durationLimited = base.toBuilder()
                .maxTotalTokensPerRun(0)
                .maxRunDuration(Duration.ofMillis(30))
                .tool(simpleTool("ping", ToolExecutionMode.SEQUENTIAL, (c, a) -> {
                    try { Thread.sleep(40); } catch (InterruptedException ignored) {}
                    return ToolResult.ok("pong");
                }))
                .build();

        assertEquals("base", durationLimited.systemPrompt());
        RunResult timeLimited = durationLimited.openSession("s-dur", Principal.anonymous()).prompt("loop");
        assertEquals(StopReason.MAX_TOKENS, timeLimited.stopReason());
    }

    private static AgentTool simpleTool(String name, ToolExecutionMode mode,
                                        java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ToolSpec spec = new ToolSpec(name, name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return mode; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
