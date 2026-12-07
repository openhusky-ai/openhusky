package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Wire driver for Anthropic Messages API ({@code /v1/messages}) modeled after
 * {@code pi-ai/src/api/anthropic-messages.ts}.
 */
public final class AnthropicMessagesProvider implements LlmProvider {

    private static final String DEFAULT_PATH = "/v1/messages";
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final ProviderConfig config;

    public AnthropicMessagesProvider(ProviderConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    @Override
    public String id() {
        return config.providerId();
    }

    @Override
    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        Consumer<StreamEvent> sink = onEvent == null ? ignored -> {} : onEvent;

        ObjectNode payload = AnthropicRequestEncoder.buildPayload(request, config, true);
        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildHeaders();

        StreamState state = new StreamState(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal,
                sse -> handleSseEvent(sse, state, sink));

        effectiveSignal.throwIfAborted();
        if (state.sawMessageStart && !state.sawMessageStop && state.stopReason == null) {
            throw new TransientLlmException("Anthropic stream ended before message_stop",
                    config.providerId(), 0, null, null);
        }

        List<ContentBlock> blocks = state.buildBlocks(sink);
        StopReason stopReason = mapStopReason(state.stopReason, blocks);
        TokenUsage usage = state.usage();
        sink.accept(new StreamEvent.UsageDelta(usage));

        ChatResponse response = TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), state.modelId, blocks, stopReason, usage, "");
        sink.accept(new StreamEvent.Done(response));
        return response;
    }

    @Override
    public ChatResponse complete(ChatRequest request, AbortSignal signal) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        ObjectNode payload = AnthropicRequestEncoder.buildPayload(request, config, false);
        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildHeaders();

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal);
        if ("error".equals(root.path("type").asText("")) || (root.has("error") && !root.get("error").isNull())) {
            JsonNode err = root.path("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    "",
                    err.path("type").asText(""),
                    err.path("message").asText(root.toString()),
                    root.toString());
        }

        String modelId = root.path("model").asText(request.model().id());
        JsonNode usageNode = root.path("usage");
        TokenUsage usage = new TokenUsage(
                usageNode.path("input_tokens").asInt(0),
                usageNode.path("output_tokens").asInt(0),
                usageNode.path("cache_read_input_tokens").asInt(0),
                usageNode.path("cache_creation_input_tokens").asInt(0)
        );

        List<ContentBlock> blocks = new ArrayList<>();
        for (JsonNode block : root.path("content")) {
            String type = block.path("type").asText("");
            switch (type) {
                case "text" -> blocks.add(new ContentBlock.TextBlock(block.path("text").asText("")));
                case "thinking" -> blocks.add(ContentBlock.ThinkingBlock.signed(
                        block.path("thinking").asText(""),
                        block.path("signature").asText(null)));
                case "redacted_thinking" -> blocks.add(new ContentBlock.ThinkingBlock(
                        "[Reasoning redacted]",
                        block.path("data").asText(null),
                        true));
                case "tool_use" -> blocks.add(new ContentBlock.ToolCallBlock(
                        block.path("id").asText(""),
                        block.path("name").asText(""),
                        block.path("input").toString()));
                default -> {
                }
            }
        }

        StopReason stopReason = mapStopReason(root.path("stop_reason").asText(null), blocks);
        return TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), modelId, blocks, stopReason, usage, root.toString());
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamState state, Consumer<StreamEvent> sink) {
        String eventName = sse.event();
        String data = sse.data();
        if (data == null || data.isBlank() || "ping".equals(eventName)) {
            return;
        }

        JsonNode event = TransportSupport.parseSseJson(config.providerId(), data, "Anthropic");
        String type = event.path("type").asText(eventName != null ? eventName : "");
        if ("error".equals(type) || "error".equals(eventName)) {
            JsonNode err = event.path("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    "",
                    err.path("type").asText(""),
                    err.path("message").asText(data),
                    data);
        }

        switch (type) {
            case "message_start" -> {
                state.sawMessageStart = true;
                JsonNode message = event.path("message");
                if (message.hasNonNull("model") && !message.get("model").asText().isEmpty()) {
                    state.modelId = message.get("model").asText();
                }
                JsonNode usage = message.path("usage");
                if (usage.isObject()) {
                    state.inputTokens = usage.path("input_tokens").asInt(state.inputTokens);
                    state.outputTokens = usage.path("output_tokens").asInt(state.outputTokens);
                    state.cacheReadTokens = usage.path("cache_read_input_tokens").asInt(state.cacheReadTokens);
                    state.cacheWriteTokens = usage.path("cache_creation_input_tokens").asInt(state.cacheWriteTokens);
                }
            }
            case "content_block_start" -> {
                int index = event.path("index").asInt(state.nextFallbackIndex());
                JsonNode cb = event.path("content_block");
                String cbType = cb.path("type").asText("");
                switch (cbType) {
                    case "text" -> {
                        BlockAcc acc = new BlockAcc(index, "text");
                        String initial = cb.path("text").asText("");
                        if (!initial.isEmpty()) {
                            acc.buffer.append(initial);
                            sink.accept(new StreamEvent.TextDelta(initial));
                        }
                        state.blocks.put(index, acc);
                    }
                    case "thinking" -> {
                        BlockAcc acc = new BlockAcc(index, "thinking");
                        String initial = cb.path("thinking").asText("");
                        String sig = cb.path("signature").asText("");
                        if (!initial.isEmpty()) {
                            acc.buffer.append(initial);
                            sink.accept(new StreamEvent.ThinkingDelta(initial));
                        }
                        if (!sig.isEmpty()) {
                            acc.signature.append(sig);
                        }
                        state.blocks.put(index, acc);
                    }
                    case "redacted_thinking" -> {
                        BlockAcc acc = new BlockAcc(index, "redacted_thinking");
                        acc.buffer.append("[Reasoning redacted]");
                        acc.signature.append(cb.path("data").asText(""));
                        state.blocks.put(index, acc);
                    }
                    case "tool_use" -> {
                        BlockAcc acc = new BlockAcc(index, "tool_use");
                        acc.toolId = cb.path("id").asText("tool_" + index);
                        acc.toolName = cb.path("name").asText("");
                        JsonNode input = cb.get("input");
                        if (input != null && input.isObject() && !input.isEmpty()) {
                            acc.initialInputJson = input.toString();
                        }
                        state.blocks.put(index, acc);
                        sink.accept(new StreamEvent.ToolCallStart(index, acc.toolId, acc.toolName));
                    }
                    default -> {
                    }
                }
            }
            case "content_block_delta" -> {
                int index = event.path("index").asInt(0);
                BlockAcc acc = state.blocks.get(index);
                if (acc == null) {
                    return;
                }
                JsonNode delta = event.path("delta");
                String deltaType = delta.path("type").asText("");
                switch (deltaType) {
                    case "text_delta" -> {
                        String text = delta.path("text").asText("");
                        if (!text.isEmpty()) {
                            acc.buffer.append(text);
                            sink.accept(new StreamEvent.TextDelta(text));
                        }
                    }
                    case "thinking_delta" -> {
                        String thinking = delta.path("thinking").asText("");
                        if (!thinking.isEmpty()) {
                            acc.buffer.append(thinking);
                            sink.accept(new StreamEvent.ThinkingDelta(thinking));
                        }
                    }
                    case "signature_delta" -> {
                        String sig = delta.path("signature").asText("");
                        if (!sig.isEmpty()) {
                            acc.signature.append(sig);
                        }
                    }
                    case "input_json_delta" -> {
                        String partial = delta.path("partial_json").asText("");
                        if (!partial.isEmpty()) {
                            acc.buffer.append(partial);
                            sink.accept(new StreamEvent.ToolCallDelta(index, acc.toolId, partial));
                        }
                    }
                    default -> {
                    }
                }
            }
            case "content_block_stop" -> {
                int index = event.path("index").asInt(0);
                BlockAcc acc = state.blocks.get(index);
                if (acc != null && "tool_use".equals(acc.kind) && !acc.toolEnded) {
                    String argsJson = !acc.buffer.isEmpty()
                            ? acc.buffer.toString()
                            : (acc.initialInputJson != null ? acc.initialInputJson : "{}");
                    ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock(acc.toolId, acc.toolName, argsJson);
                    acc.finalizedToolCall = tc;
                    acc.toolEnded = true;
                    sink.accept(new StreamEvent.ToolCallEnd(index, tc));
                }
            }
            case "message_delta" -> {
                JsonNode delta = event.path("delta");
                if (delta.hasNonNull("stop_reason")) {
                    state.stopReason = delta.get("stop_reason").asText();
                }
                JsonNode usage = event.path("usage");
                if (usage.isObject()) {
                    if (usage.hasNonNull("input_tokens")) {
                        state.inputTokens = usage.get("input_tokens").asInt();
                    }
                    if (usage.hasNonNull("output_tokens")) {
                        state.outputTokens = usage.get("output_tokens").asInt();
                    }
                    if (usage.hasNonNull("cache_read_input_tokens")) {
                        state.cacheReadTokens = usage.get("cache_read_input_tokens").asInt();
                    }
                    if (usage.hasNonNull("cache_creation_input_tokens")) {
                        state.cacheWriteTokens = usage.get("cache_creation_input_tokens").asInt();
                    }
                }
            }
            case "message_stop" -> state.sawMessageStop = true;
            default -> {
            }
        }
    }

    private Map<String, String> buildHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("anthropic-version", ANTHROPIC_VERSION);
        String apiKey = config.apiKey();
        if (!apiKey.isBlank()) {
            headers.put("x-api-key", apiKey);
            if ("deepseek".equalsIgnoreCase(config.providerId())
                    || config.baseUrl().toLowerCase(Locale.ROOT).contains("deepseek")) {
                headers.put("Authorization", "Bearer " + apiKey);
            }
        }
        return headers;
    }

    static boolean supportsNativeJsonSchema(String modelId, ProviderConfig config) {
        return AnthropicRequestEncoder.supportsNativeJsonSchema(modelId, config);
    }

    private StopReason mapStopReason(String stopReason, List<ContentBlock> blocks) {
        if (stopReason == null || stopReason.isBlank()) {
            return blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance)
                    ? StopReason.TOOL_USE
                    : StopReason.END_TURN;
        }
        return switch (stopReason) {
            case "end_turn", "stop_sequence", "pause_turn" -> StopReason.END_TURN;
            case "tool_use" -> StopReason.TOOL_USE;
            case "max_tokens" -> StopReason.MAX_TOKENS;
            case "refusal", "sensitive" -> throw new InvalidRequestException(
                    "Anthropic stopped with reason: " + stopReason, config.providerId(), 400, null, null);
            default -> StopReason.END_TURN;
        };
    }

    private static final class StreamState {
        final Map<Integer, BlockAcc> blocks = new LinkedHashMap<>();
        String modelId;
        String stopReason;
        int inputTokens;
        int outputTokens;
        int cacheReadTokens;
        int cacheWriteTokens;
        boolean sawMessageStart;
        boolean sawMessageStop;
        int fallbackIdx = 0;

        StreamState(String defaultModelId) {
            this.modelId = defaultModelId;
        }

        int nextFallbackIndex() {
            while (blocks.containsKey(fallbackIdx)) {
                fallbackIdx++;
            }
            return fallbackIdx++;
        }

        TokenUsage usage() {
            return new TokenUsage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens);
        }

        List<ContentBlock> buildBlocks(Consumer<StreamEvent> sink) {
            List<ContentBlock> result = new ArrayList<>(blocks.size());
            for (Map.Entry<Integer, BlockAcc> entry : blocks.entrySet()) {
                int idx = entry.getKey();
                BlockAcc acc = entry.getValue();
                switch (acc.kind) {
                    case "text" -> result.add(new ContentBlock.TextBlock(acc.buffer.toString()));
                    case "thinking" -> result.add(ContentBlock.ThinkingBlock.signed(
                            acc.buffer.toString(), acc.signature.isEmpty() ? null : acc.signature.toString()));
                    case "redacted_thinking" -> result.add(new ContentBlock.ThinkingBlock(
                            acc.buffer.toString(), acc.signature.toString(), true));
                    case "tool_use" -> {
                        if (acc.finalizedToolCall != null) {
                            result.add(acc.finalizedToolCall);
                        } else {
                            String argsJson = !acc.buffer.isEmpty()
                                    ? acc.buffer.toString()
                                    : (acc.initialInputJson != null ? acc.initialInputJson : "{}");
                            ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock(acc.toolId, acc.toolName, argsJson);
                            sink.accept(new StreamEvent.ToolCallEnd(idx, tc));
                            result.add(tc);
                        }
                    }
                    default -> {
                    }
                }
            }
            return result;
        }
    }

    private static final class BlockAcc {
        final int index;
        final String kind;
        final StringBuilder buffer = new StringBuilder();
        final StringBuilder signature = new StringBuilder();
        String toolId;
        String toolName;
        String initialInputJson;
        boolean toolEnded;
        ContentBlock.ToolCallBlock finalizedToolCall;

        BlockAcc(int index, String kind) {
            this.index = index;
            this.kind = kind;
        }
    }
}
