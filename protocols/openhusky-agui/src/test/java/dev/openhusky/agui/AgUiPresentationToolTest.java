package dev.openhusky.agui;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgUiPresentationToolTest {

    private static final ModelSpec MODEL = ModelSpec.custom("agui-presentation-model", 128_000, 4_096);

    @Test
    void presentationToolEndsTurnWithValidAgUiBracketingMetadataToolNameAndReplayProjection() {
        AtomicInteger llmCalls = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            llmCalls.incrementAndGet();
            onEvent.accept(new StreamEvent.TextDelta("Recommended shoes:"));
            onEvent.accept(new StreamEvent.ToolCallStart(1, "call-ui-1", "present_products"));
            onEvent.accept(new StreamEvent.ToolCallDelta(1, "call-ui-1", "{\"ids\":[\"SKU-1\"]}"));
            ContentBlock.ToolCallBlock call = new ContentBlock.ToolCallBlock("call-ui-1", "present_products", "{\"ids\":[\"SKU-1\"]}");
            onEvent.accept(new StreamEvent.ToolCallEnd(1, call));
            var assistant = new Message.AssistantMessage(
                    List.of(new ContentBlock.TextBlock("Recommended shoes:"), call),
                    StopReason.TOOL_USE,
                    new TokenUsage(60, 25, 0, 0),
                    Map.of()
            );
            return new ChatResponse(assistant, StopReason.TOOL_USE, assistant.usage(), MODEL.id());
        };

        Map<String, Object> uiPayload = Map.of(
                "_ui", Map.of(
                        "component", "product_cards",
                        "items", List.of(Map.of("sku", "SKU-1", "title", "Asics GT-1000 12", "price", 469))
                )
        );

        AgentTool presentProducts = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("present_products", "Render product cards", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL_SAFE;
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
                return ToolResult.okWithDetails("Presented 1 product", uiPayload);
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(presentProducts)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgUiRunner runner = AgUiRunner.builder(runtime).build();
        AgUiRunInput input = new AgUiRunInput(
                "thread-ui-1",
                "run-ui-1",
                Map.of(),
                List.of(new AgUiRunInput.InputMessage("u1", "user", "Recommend running shoes")),
                List.of(),
                List.of(),
                Map.of()
        );

        List<AgUiEvent> emitted = new ArrayList<>();
        RunResult runResult = runner.run(input, AbortSignal.none(), emitted::add);

        assertEquals(1, llmCalls.get());
        assertEquals(1, runResult.stepsExecuted());
        assertEquals(StopReason.END_TURN, runResult.stopReason());
        assertEquals(RunTerminationReason.COMPLETED, runResult.terminationReason());

        List<AgUiEventType> types = emitted.stream().map(AgUiEvent::type).toList();
        assertEquals(List.of(
                AgUiEventType.RUN_STARTED,
                AgUiEventType.STEP_STARTED,
                AgUiEventType.TEXT_MESSAGE_START,
                AgUiEventType.TEXT_MESSAGE_CONTENT,
                AgUiEventType.TEXT_MESSAGE_END,
                AgUiEventType.TOOL_CALL_START,
                AgUiEventType.TOOL_CALL_ARGS,
                AgUiEventType.TOOL_CALL_END,
                AgUiEventType.TOOL_CALL_RESULT,
                AgUiEventType.STEP_FINISHED,
                AgUiEventType.RUN_FINISHED
        ), types);

        AgUiEvent.ToolCallResult toolResultEvent = (AgUiEvent.ToolCallResult) emitted.get(8);
        assertEquals("call-ui-1", toolResultEvent.toolCallId());
        assertEquals("present_products", toolResultEvent.metadata().get("toolName"));
        assertEquals(false, toolResultEvent.metadata().get("isError"));
        assertEquals(uiPayload, toolResultEvent.metadata().get("details"));

        AgUiEvent.RunFinished runFinished = (AgUiEvent.RunFinished) emitted.get(10);
        assertEquals("success", runFinished.outcome());
        assertEquals("COMPLETED", runFinished.metadata().get("terminationReason"));

        // Verify reload projection via AgUiSessionProjector restores toolName and details
        AgUiEvent.MessagesSnapshot snapshot = AgUiSessionProjector.toMessagesSnapshot(
                runtime.sessionStore().getActiveBranch("thread-ui-1"));
        assertEquals(3, snapshot.messages().size()); // user, assistant, tool
        Map<String, Object> toolMsg = snapshot.messages().get(2);
        assertEquals("tool", toolMsg.get("role"));
        assertEquals("call-ui-1", toolMsg.get("toolCallId"));
        assertEquals("present_products", toolMsg.get("toolName"));
        assertEquals(uiPayload, toolMsg.get("details"));
    }
}
