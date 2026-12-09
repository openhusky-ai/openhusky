package dev.openhusky.core;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.type.TypeReference;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.StructuredOutputException;
import dev.openhusky.core.runtime.StructuredOutputOptions;
import dev.openhusky.core.runtime.StructuredRunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StructuredOutputTest {

    record TicketItem(String title, int points) {}

    record SprintSummary(
            String sprint,
            int totalPoints,
            Optional<String> note,
            Optional<List<TicketItem>> highlights
    ) {}

    static class MathTools {
        @Tool(name = "sum_points", description = "Sum points")
        public String sumPoints(@ToolParam(description = "Points list") List<Integer> points) {
            int sum = points.stream().mapToInt(Integer::intValue).sum();
            return Integer.toString(sum);
        }
    }

    @Test
    void happyPathTypedRecordAndCodeFenceStripping() {
        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        LlmProvider provider = (req, sig, onEvent) -> {
            assertInstanceOf(ResponseFormat.JsonSchema.class, req.responseFormat());
            String fenced = """
                    ```json
                    {
                      "sprint": "S-42",
                      "totalPoints": 13,
                      "note": null,
                      "highlights": [{"title": "Auth", "points": 8}]
                    }
                    ```
                    """;
            return new ChatResponse(
                    new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(fenced)),
                            StopReason.END_TURN, new TokenUsage(10, 20, 0, 0), Map.of()),
                    StopReason.END_TURN, new TokenUsage(10, 20, 0, 0), model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(model).build();
        StructuredRunResult<SprintSummary> res = runtime.openSession("so-1", Principal.anonymous())
                .promptStructured("Summarize sprint", SprintSummary.class);

        assertEquals("S-42", res.value().sprint());
        assertEquals(13, res.value().totalPoints());
        assertEquals(Optional.empty(), res.value().note());
        assertTrue(res.value().highlights().isPresent());
        assertEquals(1, res.value().highlights().get().size());
        assertEquals("Auth", res.value().highlights().get().get(0).title());
        assertEquals(30, res.totalUsage().totalTokens());
        assertEquals(1, res.stepsExecuted());
    }

    @Test
    void supportsMultiStepToolCallingThenTypedOutput() {
        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        AtomicInteger step = new AtomicInteger();
        List<ChatRequest> seenRequests = new ArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            seenRequests.add(req);
            if (step.incrementAndGet() == 1) {
                assertFalse(req.tools().isEmpty());
                assertInstanceOf(ResponseFormat.JsonSchema.class, req.responseFormat());
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "sum_points", "{\"points\":[5,8]}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, model.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("{\"sprint\":\"S-1\",\"totalPoints\":13,\"note\":\"ok\",\"highlights\":null}"),
                    StopReason.END_TURN, TokenUsage.ZERO, model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(model)
                .toolsFrom(new MathTools())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        StructuredRunResult<SprintSummary> res = runtime.openSession("so-tools", Principal.anonymous())
                .promptStructured("Compute sprint", SprintSummary.class);

        assertEquals(2, step.get());
        assertEquals(13, res.value().totalPoints());
        assertEquals(Optional.of("ok"), res.value().note());
        assertEquals(Optional.empty(), res.value().highlights());
        assertEquals(2, seenRequests.size());
    }

    @Test
    void selfCorrectsMissingRequiredFieldAndClearsToolsOnRetry() {
        ModelSpec model = ModelSpec.custom("gemini-2.5-pro", 128_000, 4_096);
        AtomicInteger step = new AtomicInteger();
        List<ChatRequest> requests = new ArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            requests.add(req);
            int n = step.incrementAndGet();
            if (n == 1) {
                // Missing required 'totalPoints', 'note', 'highlights'
                return new ChatResponse(
                        Message.AssistantMessage.text("{\"sprint\":\"S-2\"}"),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), model.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("{\"sprint\":\"S-2\",\"totalPoints\":21,\"note\":null,\"highlights\":[]}"),
                    StopReason.END_TURN, new TokenUsage(15, 10, 0, 0), model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(model)
                .toolsFrom(new MathTools())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        StructuredRunResult<SprintSummary> res = runtime.openSession("so-retry", Principal.anonymous())
                .promptStructured("Summarize", SprintSummary.class);

        assertEquals(2, res.stepsExecuted());
        assertEquals(21, res.value().totalPoints());
        assertFalse(requests.get(0).tools().isEmpty());
        assertTrue(requests.get(1).tools().isEmpty(), "Retry must suppress tools to force constrained decoding");
        assertTrue(requests.get(1).messages().stream()
                .filter(Message.UserMessage.class::isInstance)
                .anyMatch(m -> Boolean.TRUE.equals(m.metadata().get("structuredOutputRetry"))));
    }

    @Test
    void deserializesOptionalWithMissingKeysInNonStrictModeAndWrapsListTypeReference() {
        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        AtomicInteger call = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (call.incrementAndGet() == 1) {
                // Non-strict: omit Optional fields completely -> must bind to Optional.empty()
                return new ChatResponse(
                        Message.AssistantMessage.text("{\"sprint\":\"S-3\",\"totalPoints\":5}"),
                        StopReason.END_TURN, TokenUsage.ZERO, model.id());
            }
            // Root List<TicketItem> wrapped in {"result": [...]}
            ResponseFormat.JsonSchema rf = assertInstanceOf(ResponseFormat.JsonSchema.class, req.responseFormat());
            assertEquals("object", rf.schemaNode().path("type").asText());
            assertEquals("array", rf.schemaNode().path("properties").path("result").path("type").asText());
            return new ChatResponse(
                    Message.AssistantMessage.text("{\"result\":[{\"title\":\"T1\",\"points\":3},{\"title\":\"T2\",\"points\":5}]}"),
                    StopReason.END_TURN, TokenUsage.ZERO, model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(model).build();
        AgentSession session = runtime.openSession("so-opt", Principal.anonymous());

        StructuredRunResult<SprintSummary> r1 = session.promptStructured(
                "Go", SprintSummary.class, StructuredOutputOptions.builder().strict(false).build());
        assertEquals(Optional.empty(), r1.value().note());
        assertEquals(Optional.empty(), r1.value().highlights());

        StructuredRunResult<List<TicketItem>> r2 = session.promptStructured(
                "List items", new TypeReference<List<TicketItem>>() {});
        assertEquals(2, r2.value().size());
        assertEquals("T1", r2.value().get(0).title());
        assertEquals(5, r2.value().get(1).points());
    }

    @Test
    void throwsStructuredOutputExceptionWhenRetriesExhausted() {
        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            calls.incrementAndGet();
            return new ChatResponse(
                    Message.AssistantMessage.text("not json at all"),
                    StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(model).build();
        StructuredOutputException ex = assertThrows(StructuredOutputException.class, () ->
                runtime.openSession("so-fail", Principal.anonymous()).promptStructured(
                        "Go",
                        SprintSummary.class,
                        StructuredOutputOptions.builder().maxValidationRetries(1).build()));

        assertEquals(2, calls.get());
        assertEquals("not json at all", ex.rawText());
        assertNotNull(ex.runResult());
        assertEquals(2, ex.runResult().stepsExecuted());
    }

    @Test
    void respectsAbortAndTokenBudgetDuringValidationRetries() {
        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();

        // 1. Abort during first step response -> aborts before retry
        LlmProvider abortingProvider = (req, sig, onEvent) -> {
            sessionRef.get().abort("user cancelled");
            return new ChatResponse(
                    Message.AssistantMessage.text("{}"),
                    StopReason.END_TURN, new TokenUsage(10, 10, 0, 0), model.id());
        };
        AgentRuntime abortRuntime = AgentRuntime.builder().provider(abortingProvider).model(model).build();
        AgentSession abortSession = abortRuntime.openSession("so-abort", Principal.anonymous());
        sessionRef.set(abortSession);

        StructuredOutputException abortEx = assertThrows(StructuredOutputException.class, () ->
                abortSession.promptStructured("Go", SprintSummary.class));
        assertEquals(RunTerminationReason.ABORTED, abortEx.runResult().terminationReason());

        // 2. Token budget exhausted after initial invalid output -> no further retry
        AtomicInteger budgetCalls = new AtomicInteger();
        LlmProvider budgetProvider = (req, sig, onEvent) -> {
            budgetCalls.incrementAndGet();
            return new ChatResponse(
                    Message.AssistantMessage.text("{}"),
                    StopReason.END_TURN, new TokenUsage(60, 50, 0, 0), model.id());
        };
        AgentRuntime budgetRuntime = AgentRuntime.builder()
                .provider(budgetProvider)
                .model(model)
                .maxTotalTokensPerRun(100)
                .build();

        StructuredOutputException budgetEx = assertThrows(StructuredOutputException.class, () ->
                budgetRuntime.openSession("so-budget", Principal.anonymous())
                        .promptStructured("Go", SprintSummary.class));
        assertEquals(1, budgetCalls.get());
        assertEquals(RunTerminationReason.TOKEN_BUDGET_EXHAUSTED, budgetEx.runResult().terminationReason());
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "action")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ApproveOrder.class, name = "approve"),
            @JsonSubTypes.Type(value = RejectOrder.class, name = "reject")
    })
    sealed interface OrderDecision permits ApproveOrder, RejectOrder {}

    record ApproveOrder(
            @ToolParam(pattern = "^ORD-[0-9]+$", notBlank = true) String orderId,
            @ToolParam(minimum = 1, maximum = 100) int priority
    ) implements OrderDecision {}

    record RejectOrder(
            @ToolParam(minLength = 5, notBlank = true) String reason
    ) implements OrderDecision {}

    @Test
    void roundTripsPolymorphicSealedStructuredOutputAndSelfCorrectsExtendedConstraintsInStrictMode() {
        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            ResponseFormat.JsonSchema rf = assertInstanceOf(ResponseFormat.JsonSchema.class, req.responseFormat());
            // Sealed interface root must be wrapped in {"result": {"anyOf": [...]}}
            assertEquals("object", rf.schemaNode().path("type").asText());
            assertTrue(rf.schemaNode().path("properties").path("result").has("anyOf"));
            // Strict wire schema must NOT contain pattern/minimum/minLength keywords
            var approveProps = rf.schemaNode().path("properties").path("result").path("anyOf").get(0).path("properties");
            assertTrue(approveProps.path("orderId").path("pattern").isMissingNode());
            assertTrue(approveProps.path("priority").path("minimum").isMissingNode());

            int n = step.incrementAndGet();
            if (n == 1) {
                // Fails client-side pattern + minimum constraint validation even though wire schema stripped them!
                return new ChatResponse(
                        Message.AssistantMessage.text("{\"result\":{\"action\":\"approve\",\"orderId\":\"BAD\",\"priority\":0}}"),
                        StopReason.END_TURN, TokenUsage.ZERO, model.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("{\"result\":{\"action\":\"approve\",\"orderId\":\"ORD-42\",\"priority\":5}}"),
                    StopReason.END_TURN, TokenUsage.ZERO, model.id());
        };

        AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(model).build();
        StructuredRunResult<OrderDecision> res = runtime.openSession("so-sealed", Principal.anonymous())
                .promptStructured("Decide order", OrderDecision.class);

        assertEquals(2, step.get(), "Client-side validation must catch pattern/minimum violation and trigger retry");
        ApproveOrder decision = assertInstanceOf(ApproveOrder.class, res.value());
        assertEquals("ORD-42", decision.orderId());
        assertEquals(5, decision.priority());
    }
}
