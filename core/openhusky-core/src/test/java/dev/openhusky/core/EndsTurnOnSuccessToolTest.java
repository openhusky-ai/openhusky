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
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.StructuredRunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class EndsTurnOnSuccessToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-presentation-model", 32_000, 4_096);

    record SummaryDto(String verdict) {}

    static class AnnotatedPresentationTools {
        @Tool(description = "Regular lookup tool")
        public String searchCatalog(String query) {
            return query;
        }

        @Tool(
                name = "present_cards",
                description = "Display product cards",
                mode = ToolExecutionMode.PARALLEL_SAFE,
                readOnly = true,
                endsTurnOnSuccess = true
        )
        public ToolResult presentCards(List<String> ids) {
            return ToolResult.okWithDetails("Presented " + ids.size() + " cards", Map.of("_ui", Map.of("component", "product_cards", "ids", ids)));
        }
    }

    @Test
    void annotatedToolScannerWiresEndsTurnOnSuccessFlag() {
        List<AgentTool> tools = AnnotatedToolScanner.scan(new AnnotatedPresentationTools());
        AgentTool search = tools.stream().filter(t -> "search_catalog".equals(t.spec().name())).findFirst().orElseThrow();
        AgentTool present = tools.stream().filter(t -> "present_cards".equals(t.spec().name())).findFirst().orElseThrow();

        assertFalse(search.endsTurnOnSuccess());
        assertTrue(present.endsTurnOnSuccess());
        assertTrue(present.readOnly());
        assertEquals(ToolExecutionMode.PARALLEL_SAFE, present.executionMode());
    }

    @Test
    void parallelPresentationBatchClosesTurnWithoutExtraLlmCallAndPreservesHistoryForNextTurn() {
        AtomicInteger llmCalls = new AtomicInteger();
        List<Message> turn2SeenMessages = new ArrayList<>();

        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                onEvent.accept(new StreamEvent.TextDelta("Here are my top picks:"));
                var assistant = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.TextBlock("Here are my top picks:"),
                                new ContentBlock.ToolCallBlock("c-prod", "present_products", "{\"ids\":[\"SKU-1\"]}"),
                                new ContentBlock.ToolCallBlock("c-sug", "present_suggestions", "{\"chips\":[\"Add first\"]}")
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(50, 20, 0, 0),
                        Map.of()
                );
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            turn2SeenMessages.addAll(req.messages());
            onEvent.accept(new StreamEvent.TextDelta("Added SKU-1."));
            var assistant = Message.AssistantMessage.text("Added SKU-1.");
            return new ChatResponse(assistant, StopReason.END_TURN, new TokenUsage(80, 10, 0, 0), TEST_MODEL.id());
        };

        AgentTool presentProducts = presentationTool("present_products", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) ->
                ToolResult.okWithDetails(
                        "Presented 1 product",
                        Map.of("_ui", Map.of("component", "product_cards", "sku", "SKU-1"))
                ));
        AgentTool presentSuggestions = presentationTool("present_suggestions", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) ->
                ToolResult.okWithDetails(
                        "Presented 1 suggestion",
                        Map.of("_ui", Map.of("component", "suggestions", "chips", List.of("Add first")))
                ));

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(presentProducts, presentSuggestions)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-present-ok", Principal.of("buyer-1"));
        List<AgentEvent> events = new ArrayList<>();
        RunResult turn1 = session.prompt("Show running shoes", events::add);

        assertEquals(1, llmCalls.get(), "Expected zero extra LLM round-trip after clean presentation batch");
        assertEquals(1, turn1.stepsExecuted());
        assertEquals(StopReason.END_TURN, turn1.stopReason());
        assertEquals(RunTerminationReason.COMPLETED, turn1.terminationReason());

        // Verify ToolMessage + toolDetails were persisted to SessionStore
        List<SessionEntry> branch = runtime.sessionStore().getActiveBranch("s-present-ok");
        Message.ToolMessage toolMsg = branch.stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.ToolMessage.class::isInstance)
                .map(Message.ToolMessage.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected persisted ToolMessage"));
        assertEquals(2, toolMsg.toolResults().size());
        Map<?, ?> persistedDetails = assertInstanceOf(Map.class, toolMsg.metadata().get("toolDetails"));
        assertTrue(persistedDetails.containsKey("c-prod"));
        assertTrue(persistedDetails.containsKey("c-sug"));

        // Verify next turn receives valid paired AssistantMessage(tool_calls) + ToolMessage(tool_results)
        RunResult turn2 = session.prompt("Add the first one");
        assertEquals(2, llmCalls.get());
        assertEquals(StopReason.END_TURN, turn2.stopReason());
        assertEquals(4, turn2SeenMessages.size()); // user1, assistant1(tool_calls), tool1, user2
        assertInstanceOf(Message.UserMessage.class, turn2SeenMessages.get(0));
        assertInstanceOf(Message.AssistantMessage.class, turn2SeenMessages.get(1));
        assertInstanceOf(Message.ToolMessage.class, turn2SeenMessages.get(2));
        assertInstanceOf(Message.UserMessage.class, turn2SeenMessages.get(3));
    }

    @Test
    void mixedBatchWithNonTerminalToolDoesNotEndEarly() {
        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c-cart", "add_to_cart", "{}"),
                                new ContentBlock.ToolCallBlock("c-prod", "present_products", "{}")
                        ),
                        StopReason.TOOL_USE, new TokenUsage(40, 15, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Cart updated."), StopReason.END_TURN,
                    new TokenUsage(50, 10, 0, 0), TEST_MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(
                        regularTool("add_to_cart", (ctx, args) -> ToolResult.ok("added")),
                        presentationTool("present_products", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> ToolResult.ok("shown"))
                )
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunResult result = runtime.openSession("s-mixed", Principal.of("buyer-1")).prompt("Add and show");
        assertEquals(2, llmCalls.get());
        assertEquals(2, result.stepsExecuted());
        assertEquals("Cart updated.", result.finalText());
    }

    @Test
    void presentationToolErrorDoesNotEndEarlyAndAllowsModelRecovery() {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();

        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-1", "present_products", "{\"ids\":[\"HALLUCINATED\"]}")),
                        StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            var assistant = new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("c-2", "present_products", "{\"ids\":[\"REAL-1\"]}")),
                    StopReason.TOOL_USE, new TokenUsage(40, 10, 0, 0), Map.of());
            return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
        };

        AgentTool presentTool = presentationTool("present_products", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            if (attempts.incrementAndGet() == 1) {
                return ToolResult.error("PresentationRefused: unknown SKU HALLUCINATED");
            }
            return ToolResult.okWithDetails("Presented REAL-1", Map.of("_ui", Map.of("component", "product_cards")));
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(presentTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunResult result = runtime.openSession("s-error-recover", Principal.of("buyer-1")).prompt("Show shoes");
        assertEquals(2, llmCalls.get(), "Step 1 errored so model must recover in step 2, then close cleanly");
        assertEquals(2, result.stepsExecuted());
        assertEquals(StopReason.END_TURN, result.stopReason());
        assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
    }

    @Test
    void steeringDuringPresentationToolContinuesToNextStep() {
        AtomicInteger llmCalls = new AtomicInteger();
        final AgentSession[] sessionHolder = new AgentSession[1];

        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-1", "present_products", "{}")),
                        StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            boolean sawSteer = req.messages().stream()
                    .anyMatch(m -> m instanceof Message.UserMessage um && um.plainText().contains("Only under 300"));
            assertTrue(sawSteer);
            return new ChatResponse(Message.AssistantMessage.text("Filtered under 300"), StopReason.END_TURN,
                    new TokenUsage(40, 10, 0, 0), TEST_MODEL.id());
        };

        AgentTool presentTool = presentationTool("present_products", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            sessionHolder[0].steer("Only under 300");
            return ToolResult.ok("Presented initial picks");
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(presentTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-steer-present", Principal.of("buyer-1"));
        sessionHolder[0] = session;
        RunResult result = session.prompt("Show shoes");

        assertEquals(2, llmCalls.get());
        assertEquals("Filtered under 300", result.finalText());
    }

    @Test
    void runStructuredDoesNotSkipStructuredFinalizationAfterPresentationTool() {
        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-1", "present_products", "{}")),
                        StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("{\"verdict\":\"great\"}"), StopReason.END_TURN,
                    new TokenUsage(40, 10, 0, 0), TEST_MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(presentationTool("present_products", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> ToolResult.ok("shown")))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        StructuredRunResult<SummaryDto> result = runtime.openSession("s-structured", Principal.of("buyer-1"))
                .promptStructured("Show and summarize", SummaryDto.class);

        assertEquals(2, llmCalls.get());
        assertEquals("great", result.value().verdict());
    }

    @Test
    void queuedFollowUpStillExecutesAfterPresentationTurnEndsEarly() {
        AtomicInteger llmCalls = new AtomicInteger();
        final AgentSession[] sessionHolder = new AgentSession[1];

        LlmProvider scripted = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-1", "present_products", "{}")),
                        StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Follow-up answered"), StopReason.END_TURN,
                    new TokenUsage(40, 10, 0, 0), TEST_MODEL.id());
        };

        AgentTool presentTool = presentationTool("present_products", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            sessionHolder[0].followUp("Now tell me the warranty");
            return ToolResult.ok("Presented shoes");
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(TEST_MODEL)
                .tools(presentTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-followup", Principal.of("buyer-1"));
        sessionHolder[0] = session;
        RunResult result = session.prompt("Show shoes");

        assertEquals(2, llmCalls.get());
        assertEquals(2, result.turnsExecuted());
        assertEquals("Follow-up answered", result.finalText());
    }

    @Test
    void resumeApprovalClosesTurnEarlyWhenAllOriginalToolsEndTurnOnSuccessAndContinuesForMixedBatch() {
        // Case 1: Pure endsTurnOnSuccess tool requiring approval -> resume ends turn without extra LLM call
        AtomicInteger pureCalls = new AtomicInteger();
        LlmProvider pureProvider = (req, sig, onEvent) -> {
            pureCalls.incrementAndGet();
            var assistant = new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("c-ap1", "present_quote", "{}")),
                    StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
            return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
        };

        AgentRuntime pureRuntime = AgentRuntime.builder()
                .provider(pureProvider)
                .model(TEST_MODEL)
                .tools(presentationTool("present_quote", ToolExecutionMode.SEQUENTIAL, (ctx, args) ->
                        ToolResult.okWithDetails("Presented quote", Map.of("_ui", Map.of("component", "quote_card")))))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("present_quote").build())
                .build();

        AgentSession pureSession = pureRuntime.openSession("s-resume-pure", Principal.of("buyer-1"));
        RunOptions suspendOpts = RunOptions.builder().approvalMode(ApprovalMode.SUSPEND).build();
        RunResult suspended = pureSession.prompt("Show quote", suspendOpts, null);
        assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
        assertTrue(suspended.pendingApproval().isPresent());

        RunResult resumedPure = pureSession.resumeApproval(
                suspended.pendingApproval().orElseThrow().approvalId(), ApprovalDecision.approveOnce(), suspendOpts, null);
        assertEquals(1, pureCalls.get(), "Approved pure presentation tool should not trigger another LLM call");
        assertEquals(StopReason.END_TURN, resumedPure.stopReason());
        assertEquals(RunTerminationReason.COMPLETED, resumedPure.terminationReason());

        // Case 2: Mixed batch [create_order (approval, non-terminal), present_quote (terminal)] -> continues to LLM
        AtomicInteger mixedCalls = new AtomicInteger();
        LlmProvider mixedProvider = (req, sig, onEvent) -> {
            int n = mixedCalls.incrementAndGet();
            if (n == 1) {
                var assistant = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c-ord", "create_order", "{}"),
                                new ContentBlock.ToolCallBlock("c-qt", "present_quote", "{}")
                        ),
                        StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
                return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), TEST_MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Order confirmed."), StopReason.END_TURN,
                    new TokenUsage(40, 10, 0, 0), TEST_MODEL.id());
        };

        AgentRuntime mixedRuntime = AgentRuntime.builder()
                .provider(mixedProvider)
                .model(TEST_MODEL)
                .tools(
                        regularTool("create_order", (ctx, args) -> ToolResult.ok("order-1")),
                        presentationTool("present_quote", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> ToolResult.ok("shown"))
                )
                .permissionPolicy(PermissionPolicy.failClosed()
                        .requireApproval("create_order")
                        .allow("present_quote")
                        .build())
                .build();

        AgentSession mixedSession = mixedRuntime.openSession("s-resume-mixed", Principal.of("buyer-1"));
        RunResult mixedSuspended = mixedSession.prompt("Order and show quote", suspendOpts, null);
        assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, mixedSuspended.terminationReason());

        RunResult resumedMixed = mixedSession.resumeApproval(
                mixedSuspended.pendingApproval().orElseThrow().approvalId(), ApprovalDecision.approveOnce(), suspendOpts, null);
        assertEquals(2, mixedCalls.get(), "Mixed batch must still invoke LLM after resuming approval");
        assertEquals("Order confirmed.", resumedMixed.finalText());
    }

    private static AgentTool regularTool(String name, BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ToolSpec spec = new ToolSpec(name, "test tool " + name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    private static AgentTool presentationTool(String name,
                                              ToolExecutionMode mode,
                                              BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ToolSpec spec = new ToolSpec(name, "presentation tool " + name, MAPPER.createObjectNode().put("type", "object"));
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
            public boolean readOnly() {
                return true;
            }

            @Override
            public boolean endsTurnOnSuccess() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
