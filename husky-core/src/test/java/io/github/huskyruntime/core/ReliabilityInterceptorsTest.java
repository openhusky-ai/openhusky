package io.github.huskyruntime.core;

import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.interceptor.DoomLoopGuardInterceptor;
import io.github.huskyruntime.core.interceptor.OutputOffloadToolInterceptor;
import io.github.huskyruntime.core.interceptor.StepInterceptor;
import io.github.huskyruntime.core.interceptor.ToolInterceptor;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReliabilityInterceptorsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void outputOffloadSpillsToDiskPreservesImagesAndPopulatesDetails(@TempDir Path tempDir) throws Exception {
        OutputOffloadToolInterceptor offload = OutputOffloadToolInterceptor.spillingTo(tempDir, 256);

        AgentTool hugeTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("big_dump", "big", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok(List.of(
                        new ContentBlock.TextBlock("HEAD_" + "a".repeat(600) + "_TAIL"),
                        ContentBlock.ImageBlock.fromUrl("https://example.com/chart.png")
                ));
            }
        };

        ToolContext ctx = new ToolContext("../evil/session", "run-1", "call/1..", Principal.anonymous(), AbortSignal.none(), null, Map.of());
        ToolResult res = offload.intercept(new ToolInterceptor.Invocation(hugeTool, ctx, Map.of()),
                inv -> inv.tool().execute(inv.context(), inv.arguments()));

        assertEquals(2, res.content().size());
        assertInstanceOf(ContentBlock.TextBlock.class, res.content().get(0));
        assertInstanceOf(ContentBlock.ImageBlock.class, res.content().get(1));

        String text = res.plainText();
        assertTrue(text.startsWith("HEAD_"));
        assertTrue(text.endsWith("_TAIL"));
        assertTrue(text.contains("output truncated from 610 chars"));

        assertEquals(true, res.details().get("truncated"));
        assertEquals(610, res.details().get("originalChars"));
        Path offloaded = Path.of((String) res.details().get("offloadPath"));
        assertTrue(offloaded.startsWith(tempDir.toAbsolutePath().normalize()));
        assertTrue(Files.exists(offloaded));
        assertEquals("HEAD_" + "a".repeat(600) + "_TAIL", Files.readString(offloaded));
    }

    @Test
    void outputOffloadInMemoryTruncatesAndPropagatesToToolCallFinishedEvent() {
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "big_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool bigTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("big_tool", "big", MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("x".repeat(500));
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(bigTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolInterceptor(OutputOffloadToolInterceptor.inMemory(256))
                .build();

        List<AgentEvent> events = new ArrayList<>();
        RunResult result = runtime.openSession("s-offload", Principal.anonymous()).prompt("go", events::add);
        assertEquals("ok", result.finalText());

        AgentEvent.ToolCallFinished finished = events.stream()
                .filter(AgentEvent.ToolCallFinished.class::isInstance)
                .map(AgentEvent.ToolCallFinished.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(true, finished.details().get("truncated"));
        assertEquals(500, finished.details().get("originalChars"));
        assertFalse(finished.details().containsKey("offloadPath"));
    }

    @Test
    void doomLoopGuardNudgesAtThresholdAndBreaksAtMaxThreshold() {
        List<AgentEvent.DoomLoopDetected> detected = new ArrayList<>();
        DoomLoopGuardInterceptor guard = DoomLoopGuardInterceptor.builder()
                .nudgeThreshold(3)
                .breakThreshold(5)
                .onDetected(detected::add)
                .build();

        AtomicInteger providerCalls = new AtomicInteger();
        List<Message> history = new ArrayList<>();
        history.add(Message.UserMessage.of("keep trying"));

        StepInterceptor.Chain terminal = ctx -> {
            providerCalls.incrementAndGet();
            if (detected.size() == 1) {
                // On NUDGE, verify corrective UserMessage was appended to request
                Message last = ctx.request().messages().get(ctx.request().messages().size() - 1);
                assertInstanceOf(Message.UserMessage.class, last);
                assertTrue(last.plainText().contains("identical arguments"));
            }
            return new ChatResponse(new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("tc", "search", "{\"a\":1,\"b\":2}")),
                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };

        // 2 identical calls -> below nudgeThreshold=3
        addToolTurn(history, "{\"a\":1,\"b\":2}");
        addToolTurn(history, "{\"b\":2,\"a\":1}"); // different key order, same canonical JSON
        guard.intercept(new StepInterceptor.Context("s", "r", 1, ChatRequest.builder(MODEL).messages(history).build(), null), terminal);
        assertEquals(0, detected.size());
        assertEquals(1, providerCalls.get());

        // 3rd identical call -> triggers NUDGE
        addToolTurn(history, "{\"a\": 1, \"b\": 2}");
        guard.intercept(new StepInterceptor.Context("s", "r", 2, ChatRequest.builder(MODEL).messages(history).build(), null), terminal);
        assertEquals(1, detected.size());
        assertEquals("NUDGE", detected.get(0).action());
        assertEquals(3, detected.get(0).consecutiveCount());
        assertEquals(2, providerCalls.get());

        // 5th identical call -> triggers BREAK without calling LLM
        addToolTurn(history, "{\"a\":1,\"b\":2}");
        addToolTurn(history, "{\"a\":1,\"b\":2}");
        ChatResponse halted = guard.intercept(
                new StepInterceptor.Context("s", "r", 3, ChatRequest.builder(MODEL).messages(history).build(), null), terminal);
        assertEquals(StopReason.END_TURN, halted.stopReason());
        assertTrue(halted.message().plainText().contains("halted"));
        assertEquals(2, detected.size());
        assertEquals("BREAK", detected.get(1).action());
        assertEquals(5, detected.get(1).consecutiveCount());
        assertEquals(2, providerCalls.get(), "BREAK must not invoke downstream LLM");
    }

    private static void addToolTurn(List<Message> history, String argsJson) {
        String id = "c-" + history.size();
        history.add(new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock(id, "search", argsJson)),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()));
        history.add(Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(id, "search", "empty", false)));
    }
}
