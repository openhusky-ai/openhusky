package io.github.huskyruntime.ai.transform;

import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MessageTransformerTest {

    private static final ModelSpec CLAUDE_SONNET = new ModelSpec(
            "claude-sonnet-4-20250514", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 64_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

    private static final ModelSpec GPT_4O = new ModelSpec(
            "gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000, 16_384, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    @Test
    void preservesThinkingSignatureForSameModelAndProvider() {
        var assistant = new Message.AssistantMessage(
                List.of(
                        ContentBlock.ThinkingBlock.signed("step by step", "sig_abc_123"),
                        new ContentBlock.TextBlock("Final answer")
                ),
                StopReason.END_TURN,
                TokenUsage.ZERO,
                Map.of(
                        MessageTransformer.META_PROVIDER, "anthropic",
                        MessageTransformer.META_MODEL, "claude-sonnet-4-20250514",
                        MessageTransformer.META_PROTOCOL, ModelSpec.Protocol.ANTHROPIC_MESSAGES.name()
                )
        );
        List<Message> input = List.of(Message.UserMessage.of("hi"), assistant);

        List<Message> transformed = MessageTransformer.transform(input, CLAUDE_SONNET);
        assertEquals(2, transformed.size());
        Message.AssistantMessage out = (Message.AssistantMessage) transformed.get(1);
        assertEquals(2, out.content().size());
        assertInstanceOf(ContentBlock.ThinkingBlock.class, out.content().get(0));
        ContentBlock.ThinkingBlock tb = (ContentBlock.ThinkingBlock) out.content().get(0);
        assertEquals("step by step", tb.thinking());
        assertEquals("sig_abc_123", tb.signature());
    }

    @Test
    void stripsIncompatibleThinkingBlocksWhenSwitchingProvidersAndDropsEmptyAssistant() {
        var thinkingAndTool = new Message.AssistantMessage(
                List.of(
                        ContentBlock.ThinkingBlock.signed("secret reasoning", "sig_xyz"),
                        new ContentBlock.TextBlock("Let me check"),
                        new ContentBlock.ToolCallBlock("tc_1", "search", "{\"q\":\"shoes\"}")
                ),
                StopReason.TOOL_USE,
                TokenUsage.ZERO,
                Map.of(
                        MessageTransformer.META_PROVIDER, "anthropic",
                        MessageTransformer.META_MODEL, "claude-sonnet-4-20250514"
                )
        );
        var thinkingOnly = new Message.AssistantMessage(
                List.of(ContentBlock.ThinkingBlock.signed("only thinking", "sig_only")),
                StopReason.END_TURN,
                TokenUsage.ZERO,
                Map.of(
                        MessageTransformer.META_PROVIDER, "anthropic",
                        MessageTransformer.META_MODEL, "claude-sonnet-4-20250514"
                )
        );

        List<Message> input = List.of(
                Message.UserMessage.of("find shoes"),
                thinkingAndTool,
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("tc_1", "search", "found", false)),
                thinkingOnly
        );

        List<Message> transformed = MessageTransformer.transform(input, GPT_4O);
        // thinkingOnly becomes empty after stripping thinking and must be omitted
        assertEquals(3, transformed.size());
        Message.AssistantMessage outAssistant = (Message.AssistantMessage) transformed.get(1);
        assertEquals(2, outAssistant.content().size());
        assertInstanceOf(ContentBlock.TextBlock.class, outAssistant.content().get(0));
        assertInstanceOf(ContentBlock.ToolCallBlock.class, outAssistant.content().get(1));
    }

    @Test
    void normalizesInvalidToolCallIdsForAnthropicAndSyncsToolResults() {
        String rawId = "call_1|fc_2/bad+chars=" + "x".repeat(80);
        var assistant = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock(rawId, "weather", "{\"city\":\"Tokyo\"}")),
                StopReason.TOOL_USE,
                TokenUsage.ZERO,
                Map.of(MessageTransformer.META_PROVIDER, "openai", MessageTransformer.META_MODEL, "gpt-5")
        );
        var toolMsg = Message.ToolMessage.of(
                ContentBlock.ToolResultBlock.text(rawId, "weather", "24C sunny", false)
        );
        var erroredAssistant = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("partial broken")),
                StopReason.ERROR,
                TokenUsage.ZERO,
                Map.of()
        );
        var danglingCall = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("call_dangling|fc_9", "ping", "{}")),
                StopReason.TOOL_USE,
                TokenUsage.ZERO,
                Map.of()
        );

        List<Message> input = List.of(
                Message.UserMessage.of("weather?"),
                assistant,
                toolMsg,
                erroredAssistant,
                danglingCall
        );

        List<Message> transformed = MessageTransformer.transform(input, CLAUDE_SONNET);
        // Expected: User, Assistant(normalized), ToolResult(synced), Assistant(dangling normalized), Synthetic ToolResult(synced)
        assertEquals(5, transformed.size());

        String normalizedId1 = ((Message.AssistantMessage) transformed.get(1)).toolCalls().get(0).id();
        String syncedResultId1 = ((Message.ToolMessage) transformed.get(2)).toolResults().get(0).toolCallId();
        assertTrue(normalizedId1.matches("^[a-zA-Z0-9_-]{1,64}$"), "Invalid normalized id: " + normalizedId1);
        assertEquals(normalizedId1, syncedResultId1);

        String normalizedId2 = ((Message.AssistantMessage) transformed.get(3)).toolCalls().get(0).id();
        ContentBlock.ToolResultBlock syntheticResult = ((Message.ToolMessage) transformed.get(4)).toolResults().get(0);
        assertTrue(normalizedId2.matches("^[a-zA-Z0-9_-]{1,64}$"));
        assertEquals(normalizedId2, syntheticResult.toolCallId());
        assertTrue(syntheticResult.isError());
    }
}
