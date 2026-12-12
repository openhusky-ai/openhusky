package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Wire driver for Anthropic Messages API ({@code /v1/messages}).
 */
public final class AnthropicMessagesProvider implements LlmProvider {

    private static final String DEFAULT_PATH = "/v1/messages";
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final String BETA_FILES_API = "files-api-2025-04-14";
    private static final String BETA_CODE_EXECUTION = "code-execution-2025-05-22";
    private static final Set<String> SERVER_TOOL_BLOCK_TYPES = Set.of(
            "server_tool_use",
            "web_search_tool_result",
            "code_execution_tool_result",
            "bash_code_execution_tool_result",
            "text_editor_code_execution_tool_result",
            "mcp_tool_use",
            "mcp_tool_result"
    );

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

        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildHeaders();
        Map<String, String> effectiveExtraHeaders = mergeRequiredBetaHeaders(request);

        StreamState state = new StreamState(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, effectiveExtraHeaders,
                () -> AnthropicRequestEncoder.buildPayload(request, config, true), effectiveSignal,
                sse -> handleSseEvent(sse, state, sink));

        effectiveSignal.throwIfAborted();
        if (!state.sawMessageStop && (state.stopReason == null || state.stopReason.isBlank())) {
            throw new TransientLlmException("Anthropic stream ended before message_stop",
                    config.providerId(), 0, null, null);
        }
        if (!state.sawMessageStop && state.hasUnclosedToolUseBlock()) {
            throw new TransientLlmException("Anthropic stream ended with unclosed tool_use block before message_stop",
                    config.providerId(), 0, null, null);
        }

        List<ContentBlock> blocks = state.buildBlocks(sink);
        StopReason stopReason = mapStopReason(state.stopReason, blocks);
        TokenUsage usage = state.usage();
        sink.accept(new StreamEvent.UsageDelta(usage));

        ChatResponse response = TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), state.modelId, blocks, stopReason, usage, "",
                state.buildExtraMetadata());
        sink.accept(new StreamEvent.Done(response));
        return response;
    }

    @Override
    public ChatResponse complete(ChatRequest request, AbortSignal signal) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildHeaders();
        Map<String, String> effectiveExtraHeaders = mergeRequiredBetaHeaders(request);

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, effectiveExtraHeaders,
                () -> AnthropicRequestEncoder.buildPayload(request, config, false), effectiveSignal);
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
        Set<Map<String, Object>> citations = new LinkedHashSet<>();
        List<Map<String, Object>> serverToolResults = new ArrayList<>();
        for (JsonNode block : root.path("content")) {
            String type = block.path("type").asText("");
            switch (type) {
                case "text" -> {
                    blocks.add(new ContentBlock.TextBlock(block.path("text").asText("")));
                    extractAnthropicCitations(block.path("citations"), citations);
                }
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
                    if (SERVER_TOOL_BLOCK_TYPES.contains(type)) {
                        Map<String, Object> record = TransportSupport.jsonObjectToImmutableMap(block);
                        if (!record.isEmpty()) {
                            serverToolResults.add(record);
                        }
                    }
                }
            }
        }

        StopReason stopReason = mapStopReason(root.path("stop_reason").asText(null), blocks);
        return TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), modelId, blocks, stopReason, usage, root.toString(),
                buildExtraMetadata(citations, serverToolResults));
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
                        extractAnthropicCitations(cb.path("citations"), state.citations);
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
                        if (SERVER_TOOL_BLOCK_TYPES.contains(cbType)) {
                            BlockAcc acc = new BlockAcc(index, cbType);
                            acc.rawServerBlock = cb;
                            state.blocks.put(index, acc);
                        }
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
                            if ("tool_use".equals(acc.kind)) {
                                sink.accept(new StreamEvent.ToolCallDelta(index, acc.toolId, partial));
                            }
                        }
                    }
                    case "citations_delta" -> {
                        JsonNode citation = delta.get("citation");
                        if (citation != null && citation.isObject()) {
                            Map<String, Object> normalized = normalizeAnthropicCitation(citation);
                            if (!normalized.isEmpty()) {
                                state.citations.add(normalized);
                            }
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
                } else if (acc != null && SERVER_TOOL_BLOCK_TYPES.contains(acc.kind) && !acc.serverBlockRecorded) {
                    acc.serverBlockRecorded = true;
                    state.recordServerBlock(acc);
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
        if (config.requestAuth() == null) {
            String apiKey = config.apiKey();
            if (!apiKey.isBlank()) {
                headers.put("x-api-key", apiKey);
                if ("deepseek".equalsIgnoreCase(config.providerId())
                        || config.baseUrl().toLowerCase(Locale.ROOT).contains("deepseek")) {
                    headers.put("Authorization", "Bearer " + apiKey);
                }
            }
        }
        return headers;
    }

    private Map<String, String> mergeRequiredBetaHeaders(ChatRequest request) {
        List<String> requiredBetas = collectRequiredBetaTokens(request);
        if (requiredBetas.isEmpty()) {
            return request.extraHeaders();
        }
        Set<String> tokens = new LinkedHashSet<>();
        collectBetaHeaderValues(config.defaultHeaders(), tokens);
        collectBetaHeaderValues(request.extraHeaders(), tokens);
        tokens.addAll(requiredBetas);

        Map<String, String> merged = new LinkedHashMap<>();
        if (request.extraHeaders() != null) {
            for (Map.Entry<String, String> entry : request.extraHeaders().entrySet()) {
                if (entry.getKey() != null && !"anthropic-beta".equalsIgnoreCase(entry.getKey())) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
        }
        merged.put("anthropic-beta", String.join(",", tokens));
        return merged;
    }

    private static List<String> collectRequiredBetaTokens(ChatRequest request) {
        List<String> betas = new ArrayList<>(2);
        if (containsDocumentFileId(request.messages())) {
            betas.add(BETA_FILES_API);
        }
        if (request.serverTools() != null) {
            for (ServerTool st : request.serverTools()) {
                if (st instanceof ServerTool.CodeExecution) {
                    betas.add(BETA_CODE_EXECUTION);
                    break;
                }
            }
        }
        return betas;
    }

    private static boolean containsDocumentFileId(List<Message> messages) {
        if (messages == null) {
            return false;
        }
        for (Message msg : messages) {
            if (msg == null) {
                continue;
            }
            for (ContentBlock block : msg.content()) {
                if (block instanceof ContentBlock.DocumentBlock doc && doc.fileId() != null) {
                    return true;
                }
                if (block instanceof ContentBlock.ToolResultBlock tr) {
                    for (ContentBlock nested : tr.content()) {
                        if (nested instanceof ContentBlock.DocumentBlock doc && doc.fileId() != null) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static void collectBetaHeaderValues(Map<String, String> headers, Set<String> out) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("anthropic-beta".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                for (String part : entry.getValue().split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) {
                        out.add(trimmed);
                    }
                }
            }
        }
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

    private static void extractAnthropicCitations(JsonNode citationsNode, Set<Map<String, Object>> out) {
        if (citationsNode == null || !citationsNode.isArray()) {
            return;
        }
        for (JsonNode citation : citationsNode) {
            if (citation != null && citation.isObject()) {
                Map<String, Object> normalized = normalizeAnthropicCitation(citation);
                if (!normalized.isEmpty()) {
                    out.add(normalized);
                }
            }
        }
    }

    private static Map<String, Object> normalizeAnthropicCitation(JsonNode citation) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNonBlank(map, "type", citation.path("type").asText(null));
        putIfNonBlank(map, "url", citation.path("url").asText(null));
        String title = citation.path("title").asText(null);
        if (title == null || title.isBlank()) {
            title = citation.path("document_title").asText(null);
        }
        putIfNonBlank(map, "title", title);
        putIfNonBlank(map, "citedText", citation.path("cited_text").asText(null));
        putIfNonBlank(map, "fileId", citation.path("file_id").asText(null));
        if (citation.hasNonNull("start_char_index") && citation.get("start_char_index").isIntegralNumber()) {
            map.put("startIndex", citation.get("start_char_index").asInt());
        } else if (citation.hasNonNull("start_block_index") && citation.get("start_block_index").isIntegralNumber()) {
            map.put("startIndex", citation.get("start_block_index").asInt());
        } else if (citation.hasNonNull("start_page_number") && citation.get("start_page_number").isIntegralNumber()) {
            map.put("startIndex", citation.get("start_page_number").asInt());
        }
        if (citation.hasNonNull("end_char_index") && citation.get("end_char_index").isIntegralNumber()) {
            map.put("endIndex", citation.get("end_char_index").asInt());
        } else if (citation.hasNonNull("end_block_index") && citation.get("end_block_index").isIntegralNumber()) {
            map.put("endIndex", citation.get("end_block_index").asInt());
        } else if (citation.hasNonNull("end_page_number") && citation.get("end_page_number").isIntegralNumber()) {
            map.put("endIndex", citation.get("end_page_number").asInt());
        }
        if (citation.hasNonNull("document_index") && citation.get("document_index").isIntegralNumber()) {
            map.put("documentIndex", citation.get("document_index").asInt());
        }
        return map.isEmpty() ? Map.of() : Collections.unmodifiableMap(map);
    }

    private static void putIfNonBlank(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    private static Map<String, Object> buildExtraMetadata(
            Set<Map<String, Object>> citations,
            List<Map<String, Object>> serverToolResults
    ) {
        if (citations.isEmpty() && serverToolResults.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        if (!citations.isEmpty()) {
            extra.put(Message.AssistantMessage.META_CITATIONS, List.copyOf(citations));
        }
        if (!serverToolResults.isEmpty()) {
            extra.put(Message.AssistantMessage.META_SERVER_TOOL_RESULTS, List.copyOf(serverToolResults));
        }
        return Collections.unmodifiableMap(extra);
    }

    private static final class StreamState {
        final Map<Integer, BlockAcc> blocks = new LinkedHashMap<>();
        final Set<Map<String, Object>> citations = new LinkedHashSet<>();
        final List<Map<String, Object>> serverToolResults = new ArrayList<>();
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

        boolean hasUnclosedToolUseBlock() {
            for (BlockAcc acc : blocks.values()) {
                if ("tool_use".equals(acc.kind) && !acc.toolEnded) {
                    return true;
                }
            }
            return false;
        }

        void recordServerBlock(BlockAcc acc) {
            Map<String, Object> map = new LinkedHashMap<>(
                    TransportSupport.jsonObjectToImmutableMap(acc.rawServerBlock));
            if (map.isEmpty()) {
                map.put("type", acc.kind);
            }
            if (!acc.buffer.isEmpty()) {
                JsonNode parsed = TransportSupport.parseJsonObjectOrEmpty(acc.buffer.toString());
                if (parsed.isObject() && !parsed.isEmpty()) {
                    map.put("input", TransportSupport.jsonObjectToImmutableMap(parsed));
                }
            }
            serverToolResults.add(Collections.unmodifiableMap(map));
        }

        Map<String, Object> buildExtraMetadata() {
            for (BlockAcc acc : blocks.values()) {
                if (SERVER_TOOL_BLOCK_TYPES.contains(acc.kind) && !acc.serverBlockRecorded) {
                    acc.serverBlockRecorded = true;
                    recordServerBlock(acc);
                }
            }
            return AnthropicMessagesProvider.buildExtraMetadata(citations, serverToolResults);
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
        JsonNode rawServerBlock;
        boolean serverBlockRecorded;
        boolean toolEnded;
        ContentBlock.ToolCallBlock finalizedToolCall;

        BlockAcc(int index, String kind) {
            this.index = index;
            this.kind = kind;
        }
    }
}
