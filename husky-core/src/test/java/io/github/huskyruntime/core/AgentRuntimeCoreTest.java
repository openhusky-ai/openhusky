package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
                .approvalHandler(req -> ApprovalDecision.reject("Price too high"))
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

        ContextPipeline pipeline = new ContextPipeline(0.95, 1000, 2, (msgs, model, tokens) ->
                new ContextPipeline.CompactionOutcome("Compacted summary",
                        List.of(Message.UserMessage.of("Summary + latest"))));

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
