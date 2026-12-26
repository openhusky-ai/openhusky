package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.NativeToolDiscovery;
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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Wire driver for OpenAI Responses API ({@code /v1/responses}).
 */
public final class OpenAiResponsesProvider implements LlmProvider {

    private static final String DEFAULT_PATH = "/v1/responses";
    private static final Set<String> SERVER_TOOL_ITEM_TYPES = Set.of(
            "web_search_call",
            "code_interpreter_call",
            "file_search_call",
            "tool_search_output",
            "mcp_call",
            "image_generation_call"
    );

    private final ProviderConfig config;

    public OpenAiResponsesProvider(ProviderConfig config) {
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

        NativeToolDiscovery nativeMeta = request.nativeToolDiscovery();
        boolean nativeClientDiscovery = nativeMeta != null
                && nativeMeta.appliesTo(request.model(), ModelSpec.Protocol.OPENAI_RESPONSES);
        String searchToolName = nativeClientDiscovery ? nativeMeta.searchTool().name() : null;
        StreamState state = new StreamState(request.model().id(), nativeClientDiscovery, searchToolName, config.providerId());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(),
                () -> OpenAiResponsesRequestEncoder.buildPayload(request, config, true), effectiveSignal,
                sse -> handleSseEvent(sse, state, sink));

        effectiveSignal.throwIfAborted();
        if (!state.sawTerminalEvent) {
            throw new TransientLlmException("OpenAI Responses stream ended before a terminal response event",
                    config.providerId(), 0, null, null);
        }

        List<ContentBlock> blocks = state.buildContentBlocks(sink);
        boolean hasToolCalls = blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        StopReason stopReason = mapResponseStatus(state.status, state.incompleteReason, hasToolCalls);
        TokenUsage usage = state.usage != null ? state.usage : TokenUsage.ZERO;
        if (state.usage != null) {
            sink.accept(new StreamEvent.UsageDelta(usage));
        }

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
        Map<String, String> protocolHeaders = TransportSupport.bearerAuthHeaders(config);

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, request.extraHeaders(),
                () -> OpenAiResponsesRequestEncoder.buildPayload(request, config, false), effectiveSignal);
        if (root.has("error") && !root.get("error").isNull()) {
            JsonNode err = root.get("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    err.path("code").asText(""),
                    err.path("type").asText(""),
                    err.path("message").asText(err.toString()),
                    root.toString());
        }

        String status = root.path("status").asText("completed");
        String incompleteReason = root.path("incomplete_details").path("reason").asText(null);
        if ("failed".equals(status)) {
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    root.path("error").path("code").asText(""),
                    "",
                    root.path("error").path("message").asText("Response failed"),
                    root.toString());
        }

        String modelId = root.path("model").asText(request.model().id());
        TokenUsage usage = root.has("usage") && root.get("usage").isObject()
                ? parseUsage(root.get("usage"))
                : TokenUsage.ZERO;

        NativeToolDiscovery nativeMeta = request.nativeToolDiscovery();
        boolean nativeClientDiscovery = nativeMeta != null
                && nativeMeta.appliesTo(request.model(), ModelSpec.Protocol.OPENAI_RESPONSES);
        String searchToolName = nativeClientDiscovery ? nativeMeta.searchTool().name() : null;

        List<ContentBlock> blocks = new ArrayList<>();
        Set<Map<String, Object>> citations = new LinkedHashSet<>();
        List<Map<String, Object>> serverToolResults = new ArrayList<>();
        JsonNode outputArray = root.path("output");
        if (outputArray.isArray()) {
            for (JsonNode item : outputArray) {
                String type = item.path("type").asText("");
                switch (type) {
                    case "reasoning" -> {
                        String text = extractReasoningText(item);
                        blocks.add(ContentBlock.ThinkingBlock.signed(text, item.toString()));
                    }
                    case "message" -> {
                        String text = extractMessageText(item);
                        if (!text.isEmpty()) {
                            blocks.add(new ContentBlock.TextBlock(text));
                        }
                        extractMessageAnnotations(item, citations);
                    }
                    case "function_call" -> {
                        String id = combineToolCallId(item.path("call_id").asText(""), item.path("id").asText(""));
                        String name = item.path("name").asText("");
                        String args = item.path("arguments").asText("{}");
                        blocks.add(new ContentBlock.ToolCallBlock(id, name, args));
                    }
                    case "tool_search_call" -> {
                        String execution = item.path("execution").asText("");
                        if ("client".equals(execution)) {
                            if (!nativeClientDiscovery) {
                                throw new InvalidRequestException(
                                        "Received unexpected client tool_search_call when native discovery is disabled",
                                        config.providerId(), 400, null, null);
                            }
                            String callId = item.path("call_id").asText("");
                            if (callId == null || callId.isBlank()) {
                                throw new InvalidRequestException(
                                        "Client tool_search_call is missing non-blank call_id",
                                        config.providerId(), 400, null, null);
                            }
                            JsonNode argsNode = item.get("arguments");
                            if (argsNode == null || !argsNode.isObject()) {
                                throw new InvalidRequestException(
                                        "Client tool_search_call arguments must be a JSON object",
                                        config.providerId(), 400, null, null);
                            }
                            blocks.add(new ContentBlock.ToolCallBlock(callId, searchToolName, argsNode.toString()));
                        } else {
                            Map<String, Object> record = TransportSupport.jsonObjectToImmutableMap(item);
                            if (!record.isEmpty()) {
                                serverToolResults.add(record);
                            }
                        }
                    }
                    default -> {
                        if (SERVER_TOOL_ITEM_TYPES.contains(type)) {
                            Map<String, Object> record = TransportSupport.jsonObjectToImmutableMap(item);
                            if (!record.isEmpty()) {
                                serverToolResults.add(record);
                            }
                        }
                    }
                }
            }
        }

        boolean hasToolCalls = blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        StopReason stopReason = mapResponseStatus(status, incompleteReason, hasToolCalls);
        return TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), modelId, blocks, stopReason, usage, root.toString(),
                buildExtraMetadata(citations, serverToolResults));
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamState state, Consumer<StreamEvent> sink) {
        String data = sse.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return;
        }
        JsonNode event = TransportSupport.parseSseJson(config.providerId(), data, "Responses");

        String type = event.path("type").asText(sse.event() != null ? sse.event() : "");
        switch (type) {
            case "response.created" -> {
                JsonNode resp = event.path("response");
                if (resp.hasNonNull("model") && !resp.get("model").asText().isEmpty()) {
                    state.modelId = resp.get("model").asText();
                }
            }
            case "response.output_item.added" -> {
                int outputIndex = event.path("output_index").asInt(state.nextSlotIndex());
                JsonNode item = event.path("item");
                state.createSlot(outputIndex, item, sink);
            }
            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                int outputIndex = event.path("output_index").asInt(0);
                Slot slot = state.ensureSlot(outputIndex, "reasoning");
                String delta = event.path("delta").asText("");
                if (!delta.isEmpty()) {
                    slot.buffer.append(delta);
                    sink.accept(new StreamEvent.ThinkingDelta(delta));
                }
            }
            case "response.reasoning_summary_part.done" -> {
                int outputIndex = event.path("output_index").asInt(0);
                Slot slot = state.slots.get(outputIndex);
                if (slot != null && "reasoning".equals(slot.kind) && !slot.buffer.isEmpty()) {
                    slot.buffer.append("\n\n");
                    sink.accept(new StreamEvent.ThinkingDelta("\n\n"));
                }
            }
            case "response.output_text.delta", "response.refusal.delta" -> {
                int outputIndex = event.path("output_index").asInt(0);
                Slot slot = state.ensureSlot(outputIndex, "message");
                String delta = event.path("delta").asText("");
                if (!delta.isEmpty()) {
                    slot.buffer.append(delta);
                    sink.accept(new StreamEvent.TextDelta(delta));
                }
            }
            case "response.output_text.annotation.added" -> {
                JsonNode annotation = event.get("annotation");
                if (annotation != null && annotation.isObject()) {
                    Map<String, Object> normalized = normalizeOpenAiAnnotation(annotation);
                    if (!normalized.isEmpty()) {
                        state.citations.add(normalized);
                    }
                }
            }
            case "response.function_call_arguments.delta" -> {
                int outputIndex = event.path("output_index").asInt(0);
                Slot slot = state.slots.get(outputIndex);
                if (slot != null && "function_call".equals(slot.kind)) {
                    String delta = event.path("delta").asText("");
                    if (!delta.isEmpty()) {
                        slot.buffer.append(delta);
                        sink.accept(new StreamEvent.ToolCallDelta(outputIndex, slot.toolCallId, delta));
                    }
                }
            }
            case "response.function_call_arguments.done" -> {
                int outputIndex = event.path("output_index").asInt(0);
                Slot slot = state.slots.get(outputIndex);
                if (slot != null && "function_call".equals(slot.kind) && event.hasNonNull("arguments")) {
                    slot.buffer.setLength(0);
                    slot.buffer.append(event.get("arguments").asText());
                }
            }
            case "response.output_item.done" -> {
                int outputIndex = event.path("output_index").asInt(0);
                JsonNode item = event.path("item");
                String itemType = item.path("type").asText("");
                if (SERVER_TOOL_ITEM_TYPES.contains(itemType)) {
                    state.recordServerToolResult(item);
                    return;
                }
                if ("tool_search_call".equals(itemType)) {
                    state.handleToolSearchItemDone(outputIndex, item, sink);
                    return;
                }
                Slot slot = state.slots.get(outputIndex);
                if (slot == null) {
                    slot = state.createSlot(outputIndex, item, sink);
                }
                if (slot != null) {
                    if ("reasoning".equals(itemType)) {
                        String extracted = extractReasoningText(item);
                        if (!extracted.isEmpty()) {
                            slot.buffer.setLength(0);
                            slot.buffer.append(extracted);
                        }
                        slot.signature = item.toString();
                    } else if ("message".equals(itemType)) {
                        String text = extractMessageText(item);
                        if (!text.isEmpty()) {
                            slot.buffer.setLength(0);
                            slot.buffer.append(text);
                        }
                        extractMessageAnnotations(item, state.citations);
                    } else if ("function_call".equals(itemType)) {
                        if (item.hasNonNull("arguments") && !item.get("arguments").asText().isEmpty()) {
                            slot.buffer.setLength(0);
                            slot.buffer.append(item.get("arguments").asText());
                        }
                        if (!slot.toolEnded) {
                            ContentBlock.ToolCallBlock block = new ContentBlock.ToolCallBlock(
                                    slot.toolCallId, slot.toolName, slot.buffer.isEmpty() ? "{}" : slot.buffer.toString());
                            slot.finalizedToolCall = block;
                            slot.toolEnded = true;
                            sink.accept(new StreamEvent.ToolCallEnd(outputIndex, block));
                        }
                    }
                }
            }
            case "response.completed", "response.incomplete" -> {
                state.sawTerminalEvent = true;
                JsonNode resp = event.path("response");
                if (resp.hasNonNull("model") && !resp.get("model").asText().isEmpty()) {
                    state.modelId = resp.get("model").asText();
                }
                if (resp.has("usage") && resp.get("usage").isObject()) {
                    state.usage = parseUsage(resp.get("usage"));
                }
                state.status = resp.path("status").asText("completed");
                if (resp.has("incomplete_details") && resp.get("incomplete_details").isObject()) {
                    state.incompleteReason = resp.get("incomplete_details").path("reason").asText(null);
                }
                // Backfill encrypted reasoning signatures, annotations, and server tool results from terminal output.
                if (resp.has("output") && resp.get("output").isArray()) {
                    state.backfillFromOutput(resp.get("output"), sink);
                }
            }
            case "response.failed" -> {
                state.sawTerminalEvent = true;
                JsonNode resp = event.path("response");
                JsonNode err = resp.path("error");
                String code = err.path("code").asText("");
                String msg = err.path("message").asText("");
                if (msg.isEmpty() && resp.has("incomplete_details")) {
                    msg = "incomplete: " + resp.path("incomplete_details").path("reason").asText("unknown");
                }
                throw TransportSupport.classifyStreamError(config.providerId(), code, "", msg, data);
            }
            case "error" -> {
                String code = event.path("code").asText(event.path("error").path("code").asText(""));
                String errType = event.path("error").path("type").asText("");
                String msg = event.path("message").asText(event.path("error").path("message").asText("Unknown error"));
                throw TransportSupport.classifyStreamError(config.providerId(), code, errType, msg, data);
            }
            default -> {
                // Ignore non-actionable lifecycle events (e.g., response.in_progress, content_part.added).
            }
        }
    }

    private static String combineToolCallId(String callId, String itemId) {
        if (itemId == null || itemId.isBlank() || itemId.equals(callId)) {
            return callId;
        }
        return callId + "|" + itemId;
    }

    private static String extractMessageText(JsonNode item) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode c : item.path("content")) {
            String ct = c.path("type").asText("");
            if ("output_text".equals(ct)) {
                sb.append(c.path("text").asText(""));
            } else if ("refusal".equals(ct)) {
                sb.append(c.path("refusal").asText(""));
            }
        }
        return sb.toString();
    }

    private static String extractReasoningText(JsonNode item) {
        StringBuilder sb = new StringBuilder();
        JsonNode summary = item.path("summary");
        if (summary.isArray()) {
            for (JsonNode s : summary) {
                String t = s.path("text").asText("");
                if (!t.isEmpty()) {
                    if (!sb.isEmpty()) {
                        sb.append("\n\n");
                    }
                    sb.append(t);
                }
            }
        }
        if (sb.isEmpty()) {
            JsonNode content = item.path("content");
            if (content.isArray()) {
                for (JsonNode c : content) {
                    String t = c.path("text").asText("");
                    if (!t.isEmpty()) {
                        if (!sb.isEmpty()) {
                            sb.append("\n\n");
                        }
                        sb.append(t);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static void extractMessageAnnotations(JsonNode item, Set<Map<String, Object>> out) {
        JsonNode content = item.path("content");
        if (!content.isArray()) {
            return;
        }
        for (JsonNode part : content) {
            if (!"output_text".equals(part.path("type").asText(""))) {
                continue;
            }
            JsonNode annotations = part.path("annotations");
            if (annotations.isArray()) {
                for (JsonNode ann : annotations) {
                    if (ann.isObject()) {
                        Map<String, Object> normalized = normalizeOpenAiAnnotation(ann);
                        if (!normalized.isEmpty()) {
                            out.add(normalized);
                        }
                    }
                }
            }
        }
    }

    private static Map<String, Object> normalizeOpenAiAnnotation(JsonNode ann) {
        Map<String, Object> map = new LinkedHashMap<>();
        String type = ann.path("type").asText(null);
        if (type != null && !type.isBlank()) {
            map.put("type", type);
        }
        putIfNonBlank(map, "url", ann.path("url").asText(null));
        putIfNonBlank(map, "title", ann.path("title").asText(null));
        putIfNonBlank(map, "fileId", ann.path("file_id").asText(null));
        putIfNonBlank(map, "filename", ann.path("filename").asText(null));
        if (ann.hasNonNull("start_index") && ann.get("start_index").isIntegralNumber()) {
            map.put("startIndex", ann.get("start_index").asInt());
        } else if (ann.hasNonNull("index") && ann.get("index").isIntegralNumber()) {
            map.put("startIndex", ann.get("index").asInt());
        }
        if (ann.hasNonNull("end_index") && ann.get("end_index").isIntegralNumber()) {
            map.put("endIndex", ann.get("end_index").asInt());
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

    private static TokenUsage parseUsage(JsonNode usageNode) {
        int rawInput = usageNode.path("input_tokens").asInt(0);
        int outputTokens = usageNode.path("output_tokens").asInt(0);
        JsonNode details = usageNode.path("input_tokens_details");
        int cacheRead = details.path("cached_tokens").asInt(0);
        int cacheWrite = details.path("cache_write_tokens").asInt(0);
        int inputTokens = Math.max(0, rawInput - cacheRead - cacheWrite);
        return new TokenUsage(inputTokens, outputTokens, cacheRead, cacheWrite);
    }

    private StopReason mapResponseStatus(String status, String incompleteReason, boolean hasToolCalls) {
        if (status == null || "completed".equals(status) || "in_progress".equals(status) || "queued".equals(status)) {
            return hasToolCalls ? StopReason.TOOL_USE : StopReason.END_TURN;
        }
        if ("incomplete".equals(status)) {
            if ("max_output_tokens".equals(incompleteReason)) {
                return StopReason.MAX_TOKENS;
            }
            throw new InvalidRequestException(
                    "Response incomplete: " + (incompleteReason != null ? incompleteReason : "unknown"),
                    config.providerId(), 400, null, null);
        }
        if ("failed".equals(status) || "cancelled".equals(status)) {
            throw new TransientLlmException("Response ended with status: " + status,
                    config.providerId(), 503, null, null);
        }
        return hasToolCalls ? StopReason.TOOL_USE : StopReason.END_TURN;
    }

    private static final class StreamState {
        final Map<Integer, Slot> slots = new TreeMap<>();
        final Set<Map<String, Object>> citations = new LinkedHashSet<>();
        final Map<String, Map<String, Object>> serverToolResultsByKey = new LinkedHashMap<>();
        final boolean nativeClientDiscovery;
        final String searchToolName;
        final String providerId;
        int anonServerToolSeq = 0;
        String modelId;
        TokenUsage usage;
        String status = "completed";
        String incompleteReason;
        boolean sawTerminalEvent = false;
        int nextIdx = 0;

        StreamState(String defaultModelId, boolean nativeClientDiscovery, String searchToolName, String providerId) {
            this.modelId = defaultModelId;
            this.nativeClientDiscovery = nativeClientDiscovery;
            this.searchToolName = searchToolName;
            this.providerId = providerId;
        }

        void recordServerToolResult(JsonNode item) {
            Map<String, Object> record = TransportSupport.jsonObjectToImmutableMap(item);
            if (record.isEmpty()) {
                return;
            }
            String id = item.path("id").asText("");
            String key = !id.isBlank() ? id : ("anon_" + (anonServerToolSeq++));
            serverToolResultsByKey.put(key, record);
        }

        Map<String, Object> buildExtraMetadata() {
            return OpenAiResponsesProvider.buildExtraMetadata(
                    citations, new ArrayList<>(serverToolResultsByKey.values()));
        }

        int nextSlotIndex() {
            while (slots.containsKey(nextIdx)) {
                nextIdx++;
            }
            return nextIdx++;
        }

        Slot createSlot(int index, JsonNode item, Consumer<StreamEvent> sink) {
            String itemType = item.path("type").asText("");
            if ("reasoning".equals(itemType)) {
                Slot slot = new Slot("reasoning", null, null);
                slot.itemId = item.path("id").asText(null);
                slots.put(index, slot);
                return slot;
            }
            if ("message".equals(itemType)) {
                Slot slot = new Slot("message", null, null);
                slots.put(index, slot);
                return slot;
            }
            if ("function_call".equals(itemType)) {
                String callId = item.path("call_id").asText("");
                String itemId = item.path("id").asText("");
                String combinedId = combineToolCallId(callId, itemId);
                String name = item.path("name").asText("");
                Slot slot = new Slot("function_call", combinedId, name);
                slot.toolStarted = true;
                slots.put(index, slot);
                sink.accept(new StreamEvent.ToolCallStart(index, combinedId, name));
                String initArgs = item.path("arguments").asText("");
                if (!initArgs.isEmpty()) {
                    slot.buffer.append(initArgs);
                    sink.accept(new StreamEvent.ToolCallDelta(index, combinedId, initArgs));
                }
                return slot;
            }
            if ("tool_search_call".equals(itemType)) {
                String execution = item.path("execution").asText("");
                if ("client".equals(execution) && !nativeClientDiscovery) {
                    throw new InvalidRequestException(
                            "Received unexpected client tool_search_call when native discovery is disabled",
                            providerId, 400, null, null);
                }
                if (!execution.isEmpty() && !"client".equals(execution)) {
                    // Hosted/server search; record on done/completed, never convert to local ToolCallBlock.
                    return null;
                }
                String callId = item.path("call_id").asText("");
                String itemId = item.path("id").asText(null);
                Slot slot = new Slot("tool_search_call", callId.isBlank() ? null : callId, searchToolName);
                slot.itemId = (itemId != null && !itemId.isBlank()) ? itemId : null;
                slot.execution = execution;
                slot.rawItem = item;
                if (item.has("arguments")) {
                    slot.rawArgsNode = item.get("arguments");
                }
                slots.put(index, slot);
                if ("client".equals(execution) && slot.toolCallId != null && !slot.toolStarted) {
                    slot.toolStarted = true;
                    sink.accept(new StreamEvent.ToolCallStart(index, slot.toolCallId, searchToolName));
                }
                return slot;
            }
            return null;
        }

        void handleToolSearchItemDone(int outputIndex, JsonNode item, Consumer<StreamEvent> sink) {
            Slot slot = slots.get(outputIndex);
            String exec = item.path("execution").asText(slot != null && slot.execution != null ? slot.execution : "");
            if ("client".equals(exec)) {
                if (!nativeClientDiscovery) {
                    throw new InvalidRequestException(
                            "Received unexpected client tool_search_call when native discovery is disabled",
                            providerId, 400, null, null);
                }
                if (slot == null) {
                    slot = new Slot("tool_search_call", null, searchToolName);
                    slots.put(outputIndex, slot);
                }
                mergeToolSearchItem(slot, item);
                if (slot.toolCallId != null && !slot.toolCallId.isBlank()
                        && slot.rawArgsNode != null && slot.rawArgsNode.isObject()) {
                    if (!slot.toolStarted) {
                        slot.toolStarted = true;
                        sink.accept(new StreamEvent.ToolCallStart(outputIndex, slot.toolCallId, searchToolName));
                    }
                    if (!slot.toolEnded) {
                        ContentBlock.ToolCallBlock block = new ContentBlock.ToolCallBlock(
                                slot.toolCallId, searchToolName, slot.rawArgsNode.toString());
                        slot.finalizedToolCall = block;
                        slot.toolEnded = true;
                        sink.accept(new StreamEvent.ToolCallEnd(outputIndex, block));
                    }
                }
            } else if (!exec.isEmpty()) {
                if (slot != null && "tool_search_call".equals(slot.kind) && !slot.toolStarted) {
                    slots.remove(outputIndex);
                }
                recordServerToolResult(item);
            } else {
                if (slot == null) {
                    slot = new Slot("tool_search_call", null, searchToolName);
                    slots.put(outputIndex, slot);
                }
                mergeToolSearchItem(slot, item);
            }
        }

        private void mergeToolSearchItem(Slot slot, JsonNode item) {
            slot.rawItem = item;
            String exec = item.path("execution").asText("");
            if (!exec.isEmpty()) {
                slot.execution = exec;
            }
            String itemId = item.path("id").asText("");
            if (!itemId.isBlank()) {
                slot.itemId = itemId;
            }
            String callId = item.path("call_id").asText("");
            if (!callId.isBlank()) {
                slot.toolCallId = callId;
            }
            if (item.has("arguments")) {
                slot.rawArgsNode = item.get("arguments");
            }
        }

        Slot ensureSlot(int index, String kind) {
            return slots.computeIfAbsent(index, k -> new Slot(kind, null, null));
        }

        private Integer findMatchingToolSearchSlotIndex(String itemId, String callId) {
            for (Map.Entry<Integer, Slot> entry : slots.entrySet()) {
                Slot s = entry.getValue();
                if (!"tool_search_call".equals(s.kind)) {
                    continue;
                }
                if (itemId != null && !itemId.isBlank() && itemId.equals(s.itemId)) {
                    return entry.getKey();
                }
                if (callId != null && !callId.isBlank() && callId.equals(s.toolCallId)) {
                    return entry.getKey();
                }
            }
            return null;
        }

        void backfillFromOutput(JsonNode outputArray, Consumer<StreamEvent> sink) {
            for (int i = 0; i < outputArray.size(); i++) {
                JsonNode item = outputArray.get(i);
                String type = item.path("type").asText("");
                if ("reasoning".equals(type)) {
                    String itemId = item.path("id").asText(null);
                    if (itemId == null) {
                        continue;
                    }
                    for (Slot slot : slots.values()) {
                        if ("reasoning".equals(slot.kind) && itemId.equals(slot.itemId) && item.hasNonNull("encrypted_content")) {
                            slot.signature = item.toString();
                        }
                    }
                } else if ("message".equals(type)) {
                    extractMessageAnnotations(item, citations);
                    Slot message = ensureSlot(i, "message");
                    if ("message".equals(message.kind) && message.buffer.isEmpty()) {
                        String text = extractMessageText(item);
                        if (!text.isEmpty()) {
                            message.buffer.append(text);
                            sink.accept(new StreamEvent.TextDelta(text));
                        }
                    }
                } else if ("tool_search_call".equals(type)) {
                    String exec = item.path("execution").asText("");
                    String itemId = item.path("id").asText("");
                    String callId = item.path("call_id").asText("");
                    Integer matchedIdx = findMatchingToolSearchSlotIndex(itemId, callId);
                    if ("client".equals(exec)) {
                        if (!nativeClientDiscovery) {
                            throw new InvalidRequestException(
                                    "Received unexpected client tool_search_call when native discovery is disabled",
                                    providerId, 400, null, null);
                        }
                        Slot slot;
                        if (matchedIdx != null) {
                            slot = slots.get(matchedIdx);
                        } else {
                            int targetIdx = !slots.containsKey(i) ? i : nextSlotIndex();
                            slot = new Slot("tool_search_call", null, searchToolName);
                            slots.put(targetIdx, slot);
                        }
                        mergeToolSearchItem(slot, item);
                    } else {
                        if (matchedIdx != null) {
                            Slot existing = slots.get(matchedIdx);
                            if (existing != null && !existing.toolStarted) {
                                slots.remove(matchedIdx);
                            }
                        }
                        if (itemId.isBlank() || !serverToolResultsByKey.containsKey(itemId)) {
                            recordServerToolResult(item);
                        }
                    }
                } else if ("function_call".equals(type)) {
                    String itemId = item.path("id").asText("");
                    String callId = item.path("call_id").asText("");
                    String combinedId = combineToolCallId(callId, itemId);
                    Slot matched = null;
                    for (Slot s : slots.values()) {
                        // 网关可能到终包才补充 item ID，按稳定的 call_id 避免重复派发。
                        if (!"function_call".equals(s.kind)) {
                            continue;
                        }
                        if (combinedId.equals(s.toolCallId) || (!callId.isBlank()
                                && (callId.equals(s.toolCallId) || s.toolCallId.startsWith(callId + "|")))) {
                            matched = s;
                            break;
                        }
                    }
                    if (matched == null) {
                        int targetIdx = !slots.containsKey(i) ? i : nextSlotIndex();
                        matched = new Slot("function_call", combinedId, item.path("name").asText(""));
                        matched.itemId = itemId.isBlank() ? null : itemId;
                        slots.put(targetIdx, matched);
                    }
                    if (item.hasNonNull("arguments") && !item.get("arguments").asText().isEmpty()) {
                        matched.buffer.setLength(0);
                        matched.buffer.append(item.get("arguments").asText());
                    }
                } else if (SERVER_TOOL_ITEM_TYPES.contains(type)) {
                    String id = item.path("id").asText("");
                    if (id.isBlank() || !serverToolResultsByKey.containsKey(id)) {
                        recordServerToolResult(item);
                    }
                }
            }
        }

        List<ContentBlock> buildContentBlocks(Consumer<StreamEvent> sink) {
            List<ContentBlock> blocks = new ArrayList<>();
            for (Map.Entry<Integer, Slot> entry : slots.entrySet()) {
                int idx = entry.getKey();
                Slot slot = entry.getValue();
                switch (slot.kind) {
                    case "reasoning" -> {
                        if (!slot.buffer.isEmpty() || (slot.signature != null && !slot.signature.isBlank())) {
                            blocks.add(ContentBlock.ThinkingBlock.signed(slot.buffer.toString(), slot.signature));
                        }
                    }
                    case "message" -> {
                        if (!slot.buffer.isEmpty()) {
                            blocks.add(new ContentBlock.TextBlock(slot.buffer.toString()));
                        }
                    }
                    case "function_call" -> {
                        if (slot.finalizedToolCall != null) {
                            blocks.add(slot.finalizedToolCall);
                        } else {
                            if (!slot.toolStarted) {
                                slot.toolStarted = true;
                                sink.accept(new StreamEvent.ToolCallStart(idx, slot.toolCallId, slot.toolName));
                            }
                            ContentBlock.ToolCallBlock block = new ContentBlock.ToolCallBlock(
                                    slot.toolCallId, slot.toolName, slot.buffer.isEmpty() ? "{}" : slot.buffer.toString());
                            slot.finalizedToolCall = block;
                            if (!slot.toolEnded) {
                                slot.toolEnded = true;
                                sink.accept(new StreamEvent.ToolCallEnd(idx, block));
                            }
                            blocks.add(block);
                        }
                    }
                    case "tool_search_call" -> {
                        if ("client".equals(slot.execution)) {
                            if (!nativeClientDiscovery) {
                                throw new InvalidRequestException(
                                        "Received unexpected client tool_search_call when native discovery is disabled",
                                        providerId, 400, null, null);
                            }
                            if (slot.finalizedToolCall != null) {
                                blocks.add(slot.finalizedToolCall);
                            } else {
                                if (slot.toolCallId == null || slot.toolCallId.isBlank()) {
                                    throw new InvalidRequestException(
                                            "Client tool_search_call is missing non-blank call_id",
                                            providerId, 400, null, null);
                                }
                                if (slot.rawArgsNode == null || !slot.rawArgsNode.isObject()) {
                                    throw new InvalidRequestException(
                                            "Client tool_search_call arguments must be a JSON object",
                                            providerId, 400, null, null);
                                }
                                if (!slot.toolStarted) {
                                    slot.toolStarted = true;
                                    sink.accept(new StreamEvent.ToolCallStart(idx, slot.toolCallId, searchToolName));
                                }
                                ContentBlock.ToolCallBlock block = new ContentBlock.ToolCallBlock(
                                        slot.toolCallId, searchToolName, slot.rawArgsNode.toString());
                                slot.finalizedToolCall = block;
                                if (!slot.toolEnded) {
                                    slot.toolEnded = true;
                                    sink.accept(new StreamEvent.ToolCallEnd(idx, block));
                                }
                                blocks.add(block);
                            }
                        } else if (slot.rawItem != null) {
                            String itemId = slot.itemId != null ? slot.itemId : "";
                            if (itemId.isBlank() || !serverToolResultsByKey.containsKey(itemId)) {
                                recordServerToolResult(slot.rawItem);
                            }
                        }
                    }
                    default -> {
                    }
                }
            }
            return blocks;
        }
    }

    private static final class Slot {
        final String kind;
        String toolCallId;
        final String toolName;
        final StringBuilder buffer = new StringBuilder();
        String itemId;
        String execution;
        String signature;
        JsonNode rawItem;
        JsonNode rawArgsNode;
        boolean toolStarted;
        boolean toolEnded;
        ContentBlock.ToolCallBlock finalizedToolCall;

        Slot(String kind, String toolCallId, String toolName) {
            this.kind = kind;
            this.toolCallId = toolCallId;
            this.toolName = toolName;
        }
    }
}
