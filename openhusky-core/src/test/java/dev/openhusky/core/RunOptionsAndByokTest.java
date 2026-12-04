package dev.openhusky.core;

import com.fasterxml.jackson.core.type.TypeReference;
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
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.StructuredRunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RunOptionsAndByokTest {

    private static final ModelSpec MODEL_A = ModelSpec.custom("model-a", 128_000, 4_096);
    private static final ModelSpec MODEL_B = new ModelSpec(
            "model-b", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

    private static ToolSpec emptySpec(String name, String description) {
        return new ToolSpec(name, description,
                ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
    }

    public record Answer(String city, int count) {}

    @Test
    void byokRuntimeSupportsNullDefaultClientAndModelWithPerRunOptions() {
        InMemorySessionStore store = new InMemorySessionStore();
        List<EventContext> receivedContexts = new CopyOnWriteArrayList<>();
        List<AgentEvent> receivedEvents = new CopyOnWriteArrayList<>();
        AtomicReference<ChatRequest> capturedReq = new AtomicReference<>();
        AtomicReference<ToolContext> capturedToolCtx = new AtomicReference<>();

        AgentTool pingTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return emptySpec("inspect_ctx", "Inspect context");
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                capturedToolCtx.set(context);
                return ToolResult.okWithState("ok", "default", Map.of("persistedKey", "persistedVal"));
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .sessionStore(store)
                .systemPrompt("runtime-prompt")
                .systemPromptSupplier(ctx -> "runtime-supplier:" + ctx.model().id())
                .tool(pingTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eventListener((ctx, ev) -> {
                    receivedContexts.add(ctx);
                    receivedEvents.add(ev);
                })
                .build();

        // toBuilder must handle null client/model cleanly
        AgentRuntime rebuilt = runtime.toBuilder().build();
        assertNull(rebuilt.llmClient());
        assertNull(rebuilt.modelSpec());

        AgentSession session = runtime.openSession("byok-s1", Principal.of("u1", "t1"));

        // Fail fast before writing any SessionEntry when unbound
        assertThrows(IllegalStateException.class, () -> session.prompt("hello"));
        assertThrows(IllegalStateException.class, session::compactNow);
        assertTrue(store.getHeader("byok-s1").isEmpty(), "Unbound failure must not create session header");
        assertTrue(session.history().isEmpty(), "Unbound failure must not write session entries");

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            capturedReq.set(req);
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "inspect_ctx", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL_B.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("Done!"),
                    StopReason.END_TURN, new TokenUsage(20, 10, 0, 0), MODEL_B.id());
        };

        RunOptions opts = RunOptions.builder()
                .llmClient(LlmClient.of(provider))
                .model(MODEL_B)
                .reasoningEffort(ReasoningEffort.HIGH)
                .temperature(0.2)
                .maxOutputTokens(512)
                .systemPrompt("run-static-prompt")
                .toolAttribute("tenantTier", "enterprise")
                .toolAttribute("projectedState", "tampered")
                .build();

        RunResult result = session.prompt("Check context", opts, null);
        assertEquals("Done!", result.finalText());
        assertTrue(result.durationMs() >= 0L);

        // Must NOT mutate session's persistent model binding or write ModelChangeEntry
        assertNull(session.activeModel());
        assertTrue(session.history().stream().noneMatch(SessionEntry.ModelChangeEntry.class::isInstance));

        // Verify RunOptions overrides took effect
        ChatRequest lastReq = capturedReq.get();
        assertEquals(MODEL_B, lastReq.model());
        assertEquals(ReasoningEffort.HIGH, lastReq.reasoningEffort());
        assertEquals(0.2, lastReq.temperature());
        assertEquals(512, lastReq.maxOutputTokens());
        assertEquals("run-static-prompt", lastReq.systemPrompt());

        // Verify toolAttributes merged and internal projectedState was NOT overwritten
        ToolContext tc = capturedToolCtx.get();
        assertNotNull(tc);
        assertEquals("enterprise", tc.attribute("tenantTier", String.class).orElseThrow());
        assertInstanceOf(Map.class, tc.attributes().get("projectedState"));

        // Every in-run event must have received non-null resolved ModelSpec in EventContext
        assertFalse(receivedContexts.isEmpty());
        assertTrue(receivedContexts.stream().allMatch(ctx -> MODEL_B.equals(ctx.model())));
        assertTrue(receivedEvents.stream().anyMatch(e -> e instanceof AgentEvent.RunFinished rf && rf.durationMs() >= 0L));

        // Verify systemPromptSupplier precedence over systemPrompt
        RunOptions supplierOpts = opts.toBuilder()
                .systemPromptSupplier(ctx -> "run-supplier:" + ctx.model().id())
                .build();
        session.prompt("Check supplier", supplierOpts, null);
        assertEquals("run-supplier:model-b", capturedReq.get().systemPrompt());

        // Verify promptStructured with RunOptions on unbound runtime
        LlmProvider jsonProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("{\"city\":\"Tokyo\",\"count\":3}"),
                StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), MODEL_A.id());
        StructuredRunResult<Answer> structured = session.promptStructured(
                "Return JSON",
                Answer.class,
                RunOptions.builder().llmClient(LlmClient.of(jsonProvider)).model(MODEL_A).build());
        assertEquals(new Answer("Tokyo", 3), structured.value());
        assertTrue(structured.durationMs() >= 0L);

        StructuredRunResult<List<Answer>> listStructured = session.promptStructured(
                "Return list",
                new TypeReference<List<Answer>>() {},
                RunOptions.builder()
                        .llmClient(LlmClient.of((req, sig, onEvent) -> new ChatResponse(
                                Message.AssistantMessage.text("{\"result\":[{\"city\":\"NYC\",\"count\":1}]}"),
                                StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id())))
                        .model(MODEL_A)
                        .build());
        assertEquals(1, listStructured.value().size());
    }

    @Test
    void perRunPermissionPolicyIsolatesApproveSessionAcrossRuns() {
        AtomicInteger approvalsRequested = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();

        AgentTool writeTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return emptySpec("deploy", "Deploy service");
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                toolExecutions.incrementAndGet();
                return ToolResult.ok("deployed");
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.ToolMessage) {
                return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c-" + approvalsRequested.get(), "deploy", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
        };

        PermissionPolicy requireDeploy = PermissionPolicy.failClosed().requireApproval("deploy").build();
        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL_A)
                .tool(writeTool)
                .permissionPolicy(requireDeploy)
                .approvalHandler((req, sig) -> {
                    approvalsRequested.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .build();

        AgentSession session = runtime.openSession("iso-1", Principal.anonymous());

        // Run 1 with per-run policy A -> requests approval once, gets APPROVE_SESSION
        PermissionPolicy perRunPolicyA = PermissionPolicy.failClosed().requireApproval("deploy").build();
        session.prompt("go 1", RunOptions.builder().permissionPolicy(perRunPolicyA).build(), null);
        assertEquals(1, approvalsRequested.get());

        // Run 2 with per-run policy B -> MUST NOT reuse Run 1's APPROVE_SESSION
        PermissionPolicy perRunPolicyB = PermissionPolicy.failClosed().requireApproval("deploy").build();
        session.prompt("go 2", RunOptions.builder().permissionPolicy(perRunPolicyB).build(), null);
        assertEquals(2, approvalsRequested.get());

        // Run 3 with runtime default policy -> MUST NOT reuse Run 1/2's APPROVE_SESSION
        session.prompt("go 3");
        assertEquals(3, approvalsRequested.get());
        assertEquals(3, toolExecutions.get());
    }

    @Test
    void hitlModifiedArgumentsApproveExecutesModifiedFailClosedOnInvalidAndPersistsMetadata() {
        assertThrows(IllegalArgumentException.class,
                () -> new ApprovalDecision(ApprovalDecision.Kind.REJECT, "no", "{}"));
        assertThrows(IllegalArgumentException.class,
                () -> new ApprovalDecision(ApprovalDecision.Kind.APPROVE_SESSION, null, "{\"a\":1}"));
        assertThrows(IllegalArgumentException.class,
                () -> ApprovalDecision.approveOnceWithModifiedArgs("   "));

        AtomicReference<Map<String, Object>> executedArgs = new AtomicReference<>();
        AtomicInteger executionCount = new AtomicInteger();

        AgentTool sqlTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return emptySpec("run_sql", "Run SQL");
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                executionCount.incrementAndGet();
                executedArgs.set(arguments);
                return ToolResult.okWithDetails("rows=5", Map.of("rowCount", 5));
            }
        };

        List<Message> seenMessagesOnStep2 = new ArrayList<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.ToolMessage) {
                seenMessagesOnStep2.clear();
                seenMessagesOnStep2.addAll(req.messages());
                return new ChatResponse(Message.AssistantMessage.text("final"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("call-mod-1", "run_sql", "{\"limit\":1000}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
        };

        // 1. Valid modified arguments
        AtomicReference<ApprovalDecision> nextDecision = new AtomicReference<>(
                ApprovalDecision.approveOnceWithModifiedArgs(Map.of("limit", 10)));
        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL_A)
                .tool(sqlTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("run_sql").build())
                .approvalHandler((req, sig) -> nextDecision.get())
                .build();

        List<AgentEvent> events = new ArrayList<>();
        AgentSession session = runtime.openSession("mod-ok", Principal.anonymous());
        RunResult okResult = session.prompt("query", events::add);
        assertEquals("final", okResult.finalText());
        assertEquals(1, executionCount.get());
        assertEquals(10, ((Number) executedArgs.get().get("limit")).intValue());

        AgentEvent.ApprovalResolved resolved = events.stream()
                .filter(AgentEvent.ApprovalResolved.class::isInstance)
                .map(AgentEvent.ApprovalResolved.class::cast)
                .findFirst().orElseThrow();
        assertTrue(resolved.approved());
        assertTrue(resolved.modified());
        assertEquals("{\"limit\":10}", resolved.effectiveArgumentsJson());

        // Assistant ToolCallBlock in history keeps original args (immutable audit log)
        List<SessionEntry> history = session.history();
        Message.AssistantMessage persistedAssistant = history.stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.AssistantMessage.class::isInstance)
                .map(Message.AssistantMessage.class::cast)
                .findFirst().orElseThrow();
        assertEquals("{\"limit\":1000}", persistedAssistant.toolCalls().get(0).argumentsJson());

        // LLM step 2 receives note about modified args
        Message.ToolMessage step2ToolMsg = seenMessagesOnStep2.stream()
                .filter(Message.ToolMessage.class::isInstance)
                .map(Message.ToolMessage.class::cast)
                .findFirst().orElseThrow();
        String toolText = step2ToolMsg.toolResults().get(0).plainText();
        assertTrue(toolText.startsWith("[Approved with user-modified arguments: {\"limit\":10}]"));
        assertTrue(toolText.contains("rows=5"));

        // Persisted ToolMessage carries both toolDetails and approvalModifications in metadata
        Message.ToolMessage persistedToolMsg = history.stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.ToolMessage.class::isInstance)
                .map(Message.ToolMessage.class::cast)
                .findFirst().orElseThrow();
        assertEquals(Map.of("call-mod-1", "{\"limit\":10}"),
                persistedToolMsg.metadata().get("approvalModifications"));
        assertEquals(Map.of("call-mod-1", Map.of("rowCount", 5)),
                persistedToolMsg.metadata().get("toolDetails"));

        // 2. Invalid modified JSON arguments -> FAIL CLOSED (tool NOT executed)
        nextDecision.set(ApprovalDecision.approveOnceWithModifiedArgs("[1, 2, 3]"));
        List<AgentEvent> failEvents = new ArrayList<>();
        AgentSession failSession = runtime.openSession("mod-bad", Principal.anonymous());
        failSession.prompt("query", failEvents::add);
        assertEquals(1, executionCount.get(), "Tool must NOT execute on invalid modified JSON");
        AgentEvent.ApprovalResolved badResolved = failEvents.stream()
                .filter(AgentEvent.ApprovalResolved.class::isInstance)
                .map(AgentEvent.ApprovalResolved.class::cast)
                .findFirst().orElseThrow();
        assertFalse(badResolved.approved());
        assertFalse(badResolved.modified());
        assertNull(badResolved.effectiveArgumentsJson());

        AgentEvent.ToolCallFinished badFinish = failEvents.stream()
                .filter(AgentEvent.ToolCallFinished.class::isInstance)
                .map(AgentEvent.ToolCallFinished.class::cast)
                .findFirst().orElseThrow();
        assertTrue(badFinish.isError());
        assertTrue(badFinish.outputPreview().contains("Invalid modified JSON arguments"));
    }

    @Test
    void contextPipelineMaxRecentTurnsWindowsInMemoryWhilePreservingFullStore() {
        List<List<Message>> capturedBranches = new ArrayList<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            capturedBranches.add(req.messages());
            return new ChatResponse(
                    Message.AssistantMessage.text("reply-" + capturedBranches.size()),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL_A)
                .contextPipeline(ContextPipeline.builder().maxRecentTurns(2).build())
                .build();

        AgentSession session = runtime.openSession("window-1", Principal.anonymous());
        session.prompt("turn 1");
        session.prompt("turn 2");
        session.prompt("turn 3");
        session.prompt("turn 4");

        // On turn 4, pipeline has maxRecentTurns=2 -> model only sees turn 3 and turn 4
        List<Message> turn4Messages = capturedBranches.get(3);
        List<String> userTexts = turn4Messages.stream()
                .filter(Message.UserMessage.class::isInstance)
                .map(Message::plainText)
                .toList();
        assertEquals(List.of("turn 3", "turn 4"), userTexts);

        // Full SessionStore history still preserves all 4 turns (8 messages)
        long storedUserCount = session.history().stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.UserMessage.class::isInstance)
                .count();
        assertEquals(4, storedUserCount);

        // RunOptions.maxRecentTurns(1) overrides pipeline's maxRecentTurns(2)
        session.prompt("turn 5", RunOptions.builder().maxRecentTurns(1).build(), null);
        List<String> turn5UserTexts = capturedBranches.get(4).stream()
                .filter(Message.UserMessage.class::isInstance)
                .map(Message::plainText)
                .toList();
        assertEquals(List.of("turn 5"), turn5UserTexts);
    }

    @Test
    void abortedToolBatchPersistsToolDetailsForAlreadyCompletedTools() throws Exception {
        CountDownLatch slowStarted = new CountDownLatch(1);
        AgentTool fastTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return emptySpec("fast", "Fast tool");
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.SEQUENTIAL;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.okWithDetails("fast-ok", Map.of("artifactId", "art-99"));
            }
        };
        AgentTool slowTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return emptySpec("slow", "Slow tool");
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.SEQUENTIAL;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                slowStarted.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                throw new AbortSignal.AbortedException("aborted");
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c-fast", "fast", "{}"),
                                new ContentBlock.ToolCallBlock("c-slow", "slow", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL_A)
                .tool(fastTool)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("abort-details", Principal.anonymous());
        Thread t = new Thread(() -> session.prompt("run tools", RunOptions.builder().toolTimeout(Duration.ofSeconds(10)).build(), null));
        t.start();
        assertTrue(slowStarted.await(5, TimeUnit.SECONDS));
        session.abort("stop now");
        t.join(5_000);

        Message.ToolMessage persistedToolMsg = session.history().stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.ToolMessage.class::isInstance)
                .map(Message.ToolMessage.class::cast)
                .findFirst().orElseThrow();
        assertEquals(Map.of("c-fast", Map.of("artifactId", "art-99")),
                persistedToolMsg.metadata().get("toolDetails"));
    }
}
