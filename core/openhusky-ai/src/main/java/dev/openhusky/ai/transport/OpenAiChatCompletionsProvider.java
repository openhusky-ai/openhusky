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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Wire driver for OpenAI Chat Completions ({@code /v1/chat/completions}) and compatible gateways
 * (DeepSeek, OpenRouter, Qwen, vLLM, Ollama, LiteLLM Proxy).
 */
public final class OpenAiChatCompletionsProvider implements LlmProvider {

    private static final String DEFAULT_PATH = "/v1/chat/completions";
    static final String[] REASONING_FIELDS = {"reasoning_content", "reasoning", "reasoning_text"};

    private final ProviderConfig config;

    public OpenAiChatCompletionsProvider(ProviderConfig config) {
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

        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = TransportSupport.bearerAuthHeaders(config);

        StreamAccumulator acc = new StreamAccumulator(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(),
                () -> OpenAiChatRequestEncoder.buildPayload(request, config, true), effectiveSignal,
                sse -> handleSseEvent(sse, acc, sink));

        effectiveSignal.throwIfAborted();

        boolean hasFinishReason = acc.finishReason != null && !acc.finishReason.isBlank();
        if (!acc.sawDataChunk || (!hasFinishReason && !acc.sawDone)) {
            throw new TransientLlmException(
                    "OpenAI Chat Completions stream ended without finish_reason or [DONE]",
                    config.providerId(), 0, null, null);
        }
        if (!hasFinishReason && acc.sawDone && !acc.toolCalls.isEmpty()) {
            validateDoneOnlyToolArguments(acc);
        }

        List<ContentBlock.ToolCallBlock> finalizedTools = acc.finalizeTools(sink);
        List<ContentBlock> blocks = new ArrayList<>();
        if (!acc.thinkingBuf.isEmpty()) {
            blocks.add(ContentBlock.ThinkingBlock.signed(acc.thinkingBuf.toString(), acc.thinkingField));
        }
        if (!acc.textBuf.isEmpty()) {
            blocks.add(new ContentBlock.TextBlock(acc.textBuf.toString()));
        }
        blocks.addAll(finalizedTools);

        StopReason stopReason = acc.resolveStopReason(finalizedTools);
        TokenUsage usage = acc.usage != null ? acc.usage : TokenUsage.ZERO;
        if (acc.usage != null) {
            sink.accept(new StreamEvent.UsageDelta(usage));
        }

        ChatResponse response = TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), acc.modelId, blocks, stopReason, usage, "");
        sink.accept(new StreamEvent.Done(response));
        return response;
    }

    @Override
    public ChatResponse complete(ChatRequest request, AbortSignal signal) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = TransportSupport.bearerAuthHeaders(config);

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, request.extraHeaders(),
                () -> OpenAiChatRequestEncoder.buildPayload(request, config, false), effectiveSignal);
        if (root.has("error") && !root.get("error").isNull()) {
            JsonNode err = root.get("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    err.path("code").asText(""),
                    err.path("type").asText(""),
                    err.path("message").asText(err.toString()),
                    root.toString());
        }

        String modelId = root.path("model").asText(request.model().id());
        TokenUsage usage = root.has("usage") && root.get("usage").isObject()
                ? parseUsage(root.get("usage"))
                : TokenUsage.ZERO;

        List<ContentBlock> blocks = new ArrayList<>();
        StopReason stopReason = StopReason.END_TURN;

        JsonNode choices = root.path("choices");
        if (choices.isArray() && !choices.isEmpty()) {
            JsonNode choice = choices.get(0);
            String finishReason = choice.path("finish_reason").asText(null);
            stopReason = mapFinishReason(finishReason, false);

            JsonNode msg = choice.path("message");
            for (String field : REASONING_FIELDS) {
                JsonNode rNode = msg.get(field);
                if (rNode != null && rNode.isTextual() && !rNode.asText().isEmpty()) {
                    blocks.add(ContentBlock.ThinkingBlock.signed(rNode.asText(), field));
                    break;
                }
            }
            JsonNode contentNode = msg.get("content");
            if (contentNode != null && contentNode.isTextual() && !contentNode.asText().isEmpty()) {
                blocks.add(new ContentBlock.TextBlock(contentNode.asText()));
            }
            JsonNode toolCallsNode = msg.get("tool_calls");
            if (toolCallsNode != null && toolCallsNode.isArray()) {
                for (JsonNode tcNode : toolCallsNode) {
                    String id = tcNode.path("id").asText("call_" + blocks.size());
                    JsonNode fn = tcNode.path("function");
                    String name = fn.path("name").asText("");
                    String args = fn.path("arguments").asText("{}");
                    blocks.add(new ContentBlock.ToolCallBlock(id, name, args));
                }
            }
            if (stopReason == StopReason.END_TURN && blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance)) {
                stopReason = StopReason.TOOL_USE;
            }
        }

        return TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), modelId, blocks, stopReason, usage, root.toString());
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamAccumulator acc, Consumer<StreamEvent> sink) {
        String data = sse.data();
        if (data == null || data.isBlank()) {
            return;
        }
        if ("[DONE]".equals(data.trim())) {
            acc.sawDone = true;
            return;
        }
        JsonNode chunk = TransportSupport.parseSseJson(config.providerId(), data, "OpenAI Chat");

        if (chunk.has("error") && !chunk.get("error").isNull()) {
            JsonNode err = chunk.get("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    err.path("code").asText(""),
                    err.path("type").asText(""),
                    err.path("message").asText(err.toString()),
                    data);
        }
        acc.sawDataChunk = true;

        if (chunk.hasNonNull("model") && !chunk.get("model").asText().isEmpty()) {
            acc.modelId = chunk.get("model").asText();
        }
        if (chunk.has("usage") && chunk.get("usage").isObject()) {
            acc.usage = parseUsage(chunk.get("usage"));
        }

        JsonNode choices = chunk.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return;
        }
        JsonNode choice = choices.get(0);
        if (acc.usage == null && choice.has("usage") && choice.get("usage").isObject()) {
            acc.usage = parseUsage(choice.get("usage"));
        }

        String chunkFinishReason = null;
        if (choice.hasNonNull("finish_reason")) {
            chunkFinishReason = choice.get("finish_reason").asText();
            if (!chunkFinishReason.isBlank()) {
                acc.finishReason = chunkFinishReason;
            }
        }

        JsonNode delta = choice.get("delta");
        if (delta != null && delta.isObject()) {
            // Handle reasoning before content (LiteLLM/proxies may merge both in one delta).
            for (String field : REASONING_FIELDS) {
                JsonNode rNode = delta.get(field);
                if (rNode != null && rNode.isTextual() && !rNode.asText().isEmpty()) {
                    if (acc.thinkingField == null) {
                        acc.thinkingField = field;
                    }
                    String thinkingDelta = rNode.asText();
                    acc.thinkingBuf.append(thinkingDelta);
                    sink.accept(new StreamEvent.ThinkingDelta(thinkingDelta));
                    break;
                }
            }

            JsonNode contentNode = delta.get("content");
            if (contentNode != null && contentNode.isTextual() && !contentNode.asText().isEmpty()) {
                String textDelta = contentNode.asText();
                acc.textBuf.append(textDelta);
                sink.accept(new StreamEvent.TextDelta(textDelta));
            }

            JsonNode toolCallsNode = delta.get("tool_calls");
            if (toolCallsNode != null && toolCallsNode.isArray()) {
                for (JsonNode tcDelta : toolCallsNode) {
                    int index = tcDelta.has("index") ? tcDelta.get("index").asInt(0) : acc.nextFallbackIndex();
                    if (acc.activeToolIndex != null && acc.activeToolIndex != index) {
                        acc.endToolIfOpen(acc.activeToolIndex, sink);
                    }
                    acc.activeToolIndex = index;

                    String id = tcDelta.hasNonNull("id") ? tcDelta.get("id").asText() : null;
                    JsonNode fn = tcDelta.path("function");
                    String name = fn.hasNonNull("name") ? fn.get("name").asText() : null;
                    String argsDelta = fn.hasNonNull("arguments") ? fn.get("arguments").asText() : null;

                    ToolCallAcc toolAcc = acc.toolCalls.get(index);
                    if (toolAcc == null) {
                        toolAcc = new ToolCallAcc(index, id != null ? id : "call_" + index, name != null ? name : "");
                        acc.toolCalls.put(index, toolAcc);
                        sink.accept(new StreamEvent.ToolCallStart(index, toolAcc.id, toolAcc.name));
                    } else {
                        if (id != null && !id.isEmpty() && toolAcc.id.startsWith("call_" + index)) {
                            toolAcc.id = id;
                        }
                        if (name != null && !name.isEmpty() && toolAcc.name.isEmpty()) {
                            toolAcc.name = name;
                        }
                    }
                    if (argsDelta != null && !argsDelta.isEmpty()) {
                        toolAcc.args.append(argsDelta);
                        sink.accept(new StreamEvent.ToolCallDelta(index, toolAcc.id, argsDelta));
                    }
                }
            }
        }

        if (chunkFinishReason != null && !chunkFinishReason.isBlank()) {
            acc.endAllOpenTools(sink);
        }
    }

    private void validateDoneOnlyToolArguments(StreamAccumulator acc) {
        for (ToolCallAcc tc : acc.toolCalls.values()) {
            if (tc.args.isEmpty()) {
                continue;
            }
            String rawArgs = tc.args.toString();
            try {
                JsonNode parsed = TransportSupport.mapper().readTree(rawArgs);
                if (parsed == null || !parsed.isObject()) {
                    throw new TransientLlmException(
                            "OpenAI Chat Completions stream ended with [DONE] and non-object tool arguments for '" + tc.name + "'",
                            config.providerId(), 0, rawArgs, null);
                }
            } catch (IOException e) {
                throw new TransientLlmException(
                        "OpenAI Chat Completions stream ended with [DONE] and truncated tool arguments for '" + tc.name + "': " + e.getMessage(),
                        config.providerId(), 0, rawArgs, e);
            }
        }
    }

    private static TokenUsage parseUsage(JsonNode usageNode) {
        int promptTokens = usageNode.path("prompt_tokens").asInt(0);
        int outputTokens = usageNode.path("completion_tokens").asInt(0);
        JsonNode details = usageNode.path("prompt_tokens_details");
        int cacheRead = 0;
        if (details.hasNonNull("cached_tokens")) {
            cacheRead = details.get("cached_tokens").asInt(0);
        } else if (usageNode.hasNonNull("prompt_cache_hit_tokens")) {
            cacheRead = usageNode.get("prompt_cache_hit_tokens").asInt(0);
        } else if (usageNode.hasNonNull("cached_tokens")) {
            cacheRead = usageNode.get("cached_tokens").asInt(0);
        }
        int cacheWrite = details.hasNonNull("cache_write_tokens") ? details.get("cache_write_tokens").asInt(0) : 0;
        int inputTokens = Math.max(0, promptTokens - cacheRead - cacheWrite);
        return new TokenUsage(inputTokens, outputTokens, cacheRead, cacheWrite);
    }

    private StopReason mapFinishReason(String finishReason, boolean hasToolCalls) {
        if (finishReason == null || finishReason.isBlank() || "stop".equals(finishReason) || "end".equals(finishReason)) {
            return hasToolCalls ? StopReason.TOOL_USE : StopReason.END_TURN;
        }
        return switch (finishReason) {
            case "tool_calls", "function_call" -> StopReason.TOOL_USE;
            case "length" -> StopReason.MAX_TOKENS;
            case "content_filter" -> throw new InvalidRequestException(
                    "Provider finish_reason: content_filter", config.providerId(), 400, null, null);
            case "network_error" -> throw new TransientLlmException(
                    "Provider finish_reason: network_error", config.providerId(), 503, null, null);
            default -> hasToolCalls ? StopReason.TOOL_USE : StopReason.END_TURN;
        };
    }

    private final class StreamAccumulator {
        final StringBuilder textBuf = new StringBuilder();
        final StringBuilder thinkingBuf = new StringBuilder();
        final Map<Integer, ToolCallAcc> toolCalls = new LinkedHashMap<>();
        String thinkingField;
        String finishReason;
        String modelId;
        TokenUsage usage;
        int fallbackIndex = 0;
        Integer activeToolIndex = null;
        boolean sawDataChunk = false;
        boolean sawDone = false;

        StreamAccumulator(String defaultModelId) {
            this.modelId = defaultModelId;
        }

        int nextFallbackIndex() {
            while (toolCalls.containsKey(fallbackIndex)) {
                fallbackIndex++;
            }
            return fallbackIndex++;
        }

        void endToolIfOpen(int index, Consumer<StreamEvent> sink) {
            ToolCallAcc prev = toolCalls.get(index);
            if (prev != null && !prev.ended) {
                prev.ended = true;
                sink.accept(new StreamEvent.ToolCallEnd(prev.index, prev.toBlock()));
            }
        }

        void endAllOpenTools(Consumer<StreamEvent> sink) {
            if (toolCalls.isEmpty()) {
                return;
            }
            List<ToolCallAcc> sorted = new ArrayList<>(toolCalls.values());
            sorted.sort(Comparator.comparingInt(tc -> tc.index));
            for (ToolCallAcc tc : sorted) {
                if (!tc.ended) {
                    tc.ended = true;
                    sink.accept(new StreamEvent.ToolCallEnd(tc.index, tc.toBlock()));
                }
            }
            activeToolIndex = null;
        }

        List<ContentBlock.ToolCallBlock> finalizeTools(Consumer<StreamEvent> sink) {
            endAllOpenTools(sink);
            List<ContentBlock.ToolCallBlock> result = new ArrayList<>(toolCalls.size());
            for (ToolCallAcc tc : toolCalls.values()) {
                result.add(tc.toBlock());
            }
            return result;
        }

        StopReason resolveStopReason(List<ContentBlock.ToolCallBlock> tools) {
            return mapFinishReason(finishReason, !tools.isEmpty());
        }
    }

    private static final class ToolCallAcc {
        final int index;
        String id;
        String name;
        final StringBuilder args = new StringBuilder();
        boolean ended = false;

        ToolCallAcc(int index, String id, String name) {
            this.index = index;
            this.id = id;
            this.name = name;
        }

        ContentBlock.ToolCallBlock toBlock() {
            return new ContentBlock.ToolCallBlock(
                    id, name, args.isEmpty() ? "{}" : args.toString());
        }
    }
}
