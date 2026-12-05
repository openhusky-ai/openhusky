package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.ContextOverflowDetector;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transform.MessageTransformer;
import dev.openhusky.ai.util.UnicodeSanitizer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Wire driver for OpenAI Responses API ({@code /v1/responses}) modeled after {@code pi-ai/src/api/openai-responses.ts}.
 */
public final class OpenAiResponsesProvider implements LlmProvider {

    private static final String DEFAULT_PATH = "/v1/responses";
    private static final int MIN_OUTPUT_TOKENS = 16;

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

        ObjectNode payload = buildPayload(request, true);
        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        StreamState state = new StreamState(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal,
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

        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, TransportSupport.assistantMetadata(config.providerId(), request.model()));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, state.modelId);
        if (ContextOverflowDetector.isSilentOverflow(response, request.model().contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage", config.providerId(), 400, "");
        }
        sink.accept(new StreamEvent.Done(response));
        return response;
    }

    @Override
    public ChatResponse complete(ChatRequest request, AbortSignal signal) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        ObjectNode payload = buildPayload(request, false);
        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal);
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

        List<ContentBlock> blocks = new ArrayList<>();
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
                        StringBuilder sb = new StringBuilder();
                        for (JsonNode c : item.path("content")) {
                            String ct = c.path("type").asText("");
                            if ("output_text".equals(ct)) {
                                sb.append(c.path("text").asText(""));
                            } else if ("refusal".equals(ct)) {
                                sb.append(c.path("refusal").asText(""));
                            }
                        }
                        if (!sb.isEmpty()) {
                            blocks.add(new ContentBlock.TextBlock(sb.toString()));
                        }
                    }
                    case "function_call" -> {
                        String id = combineToolCallId(item.path("call_id").asText(""), item.path("id").asText(""));
                        String name = item.path("name").asText("");
                        String args = item.path("arguments").asText("{}");
                        blocks.add(new ContentBlock.ToolCallBlock(id, name, args));
                    }
                    default -> {
                    }
                }
            }
        }

        boolean hasToolCalls = blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        StopReason stopReason = mapResponseStatus(status, incompleteReason, hasToolCalls);
        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, TransportSupport.assistantMetadata(config.providerId(), request.model()));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, modelId);
        if (ContextOverflowDetector.isSilentOverflow(response, request.model().contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage", config.providerId(), 400, root.toString());
        }
        return response;
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamState state, Consumer<StreamEvent> sink) {
        String data = sse.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return;
        }
        JsonNode event;
        try {
            event = TransportSupport.mapper().readTree(data);
        } catch (IOException e) {
            throw new TransientLlmException("Invalid Responses SSE JSON: " + e.getMessage(),
                    config.providerId(), 0, data, e);
        }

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
                        StringBuilder sb = new StringBuilder();
                        for (JsonNode c : item.path("content")) {
                            String ct = c.path("type").asText("");
                            if ("output_text".equals(ct)) {
                                sb.append(c.path("text").asText(""));
                            } else if ("refusal".equals(ct)) {
                                sb.append(c.path("refusal").asText(""));
                            }
                        }
                        if (!sb.isEmpty()) {
                            slot.buffer.setLength(0);
                            slot.buffer.append(sb);
                        }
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
                // Backfill encrypted reasoning signatures from terminal output if omitted on output_item.done.
                if (resp.has("output") && resp.get("output").isArray()) {
                    state.backfillReasoning(resp.get("output"));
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

    private Map<String, String> buildAuthHeaders() {
        if (config.apiKey().isBlank()) {
            return Map.of();
        }
        return Map.of("Authorization", "Bearer " + config.apiKey());
    }

    private ObjectNode buildPayload(ChatRequest request, boolean streaming) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();

        root.put("model", model.id());
        root.put("stream", streaming);
        root.put("store", false);

        if (!request.systemPrompt().isBlank()) {
            root.put("instructions", UnicodeSanitizer.sanitizeSurrogates(request.systemPrompt()));
        }
        if (request.temperature() != null) {
            root.put("temperature", request.temperature());
        }
        if (request.maxOutputTokens() != null) {
            root.put("max_output_tokens", Math.max(MIN_OUTPUT_TOKENS, request.maxOutputTokens()));
        }
        if (request.reasoningEffort() != ReasoningEffort.NONE) {
            ObjectNode reasoning = root.putObject("reasoning");
            reasoning.put("effort", request.reasoningEffort().name().toLowerCase(Locale.ROOT));
            reasoning.put("summary", "auto");
            if (model.capabilities().thinking()) {
                root.putArray("include").add("reasoning.encrypted_content");
            }
        }
        if (request.cacheRetention() != CacheRetention.NONE) {
            String clampedKey = TransportSupport.clampPromptCacheKey(request.cacheKey());
            if (clampedKey != null) {
                root.put("prompt_cache_key", clampedKey);
            }
        }

        ArrayNode inputArray = root.putArray("input");
        List<Message> transformed = MessageTransformer.transform(request.messages(), model);
        appendConvertedInput(inputArray, transformed, model);

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArray = root.putArray("tools");
            for (ToolSpec tool : request.tools()) {
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("type", "function");
                toolObj.put("name", tool.name());
                toolObj.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                toolObj.set("parameters", tool.inputSchema());
            }
        }

        applyResponseFormat(root, request.responseFormat());

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private static void applyResponseFormat(ObjectNode root, ResponseFormat responseFormat) {
        if (responseFormat == null || responseFormat instanceof ResponseFormat.Text) {
            return;
        }
        ObjectNode format = root.putObject("text").putObject("format");
        if (responseFormat instanceof ResponseFormat.JsonObject) {
            format.put("type", "json_object");
        } else if (responseFormat instanceof ResponseFormat.JsonSchema js) {
            format.put("type", "json_schema");
            format.put("name", TransportSupport.sanitizeSchemaName(js.name()));
            if (!js.description().isEmpty()) {
                format.put("description", UnicodeSanitizer.sanitizeSurrogates(js.description()));
            }
            format.set("schema", js.schemaNode());
            format.put("strict", js.strict());
        } else {
            throw new IllegalStateException("Unhandled ResponseFormat: " + responseFormat);
        }
    }

    private void appendConvertedInput(ArrayNode out, List<Message> messages, ModelSpec model) {
        ObjectMapper mapper = TransportSupport.mapper();
        String instructionRole = model.capabilities().thinking() ? "developer" : "system";
        int msgCounter = 0;

        for (Message msg : messages) {
            if (msg instanceof Message.SystemMessage sm) {
                String text = UnicodeSanitizer.sanitizeSurrogates(sm.plainText());
                if (!text.isEmpty()) {
                    out.addObject().put("role", instructionRole).put("content", text);
                }
            } else if (msg instanceof Message.UserMessage um) {
                    ObjectNode userItem = out.addObject();
                    userItem.put("role", "user");
                    ArrayNode content = userItem.putArray("content");
                    for (ContentBlock block : um.content()) {
                        if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                            content.addObject().put("type", "input_text")
                                    .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                        } else if (block instanceof ContentBlock.ImageBlock ib) {
                            content.addObject()
                                    .put("type", "input_image")
                                    .put("detail", "auto")
                                    .put("image_url", TransportSupport.imageUrl(ib));
                        }
                    }
                    if (content.isEmpty()) {
                        out.remove(out.size() - 1);
                    }
            } else if (msg instanceof Message.AssistantMessage am) {
                    int textIdx = 0;
                    for (ContentBlock block : am.content()) {
                        if (block instanceof ContentBlock.ThinkingBlock th) {
                            if (th.signature() != null && th.signature().trim().startsWith("{")) {
                                try {
                                    out.add(mapper.readTree(th.signature()));
                                } catch (IOException ignored) {
                                    // Skip malformed stored reasoning item.
                                }
                            }
                        } else if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                            ObjectNode msgItem = out.addObject();
                            msgItem.put("type", "message");
                            msgItem.put("role", "assistant");
                            msgItem.put("status", "completed");
                            msgItem.put("id", "msg_" + msgCounter + "_" + (textIdx++));
                            ArrayNode content = msgItem.putArray("content");
                            ObjectNode textPart = content.addObject();
                            textPart.put("type", "output_text");
                            textPart.put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                            textPart.putArray("annotations");
                        } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                            String[] parts = splitToolCallId(tc.id());
                            ObjectNode fnCall = out.addObject();
                            fnCall.put("type", "function_call");
                            fnCall.put("call_id", parts[0]);
                            if (parts[1] != null && parts[1].startsWith("fc_")) {
                                fnCall.put("id", parts[1]);
                            }
                            fnCall.put("name", tc.name());
                            fnCall.put("arguments", UnicodeSanitizer.sanitizeSurrogates(tc.argumentsJson()));
                            fnCall.put("status", "completed");
                        }
                    }
            } else if (msg instanceof Message.ToolMessage tm) {
                    for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                        String callId = splitToolCallId(tr.toolCallId())[0];
                        ObjectNode outItem = out.addObject();
                        outItem.put("type", "function_call_output");
                        outItem.put("call_id", callId);

                        boolean hasImgs = tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                        String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
                        if (!hasImgs || !model.capabilities().vision()) {
                            String strOut = !text.isBlank() ? text : (hasImgs ? "(see attached image)" : "(no tool output)");
                            outItem.put("output", strOut);
                        } else {
                            ArrayNode arr = outItem.putArray("output");
                            if (!text.isBlank()) {
                                arr.addObject().put("type", "input_text").put("text", text);
                            }
                            for (ContentBlock b : tr.content()) {
                                if (b instanceof ContentBlock.ImageBlock ib) {
                                    arr.addObject()
                                            .put("type", "input_image")
                                            .put("detail", "auto")
                                            .put("image_url", TransportSupport.imageUrl(ib));
                                }
                            }
                        }
                    }
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
            msgCounter++;
        }
    }

    private static String combineToolCallId(String callId, String itemId) {
        if (itemId == null || itemId.isBlank() || itemId.equals(callId)) {
            return callId;
        }
        return callId + "|" + itemId;
    }

    private static String[] splitToolCallId(String id) {
        int sep = id.indexOf('|');
        if (sep < 0) {
            return new String[]{id, null};
        }
        return new String[]{id.substring(0, sep), id.substring(sep + 1)};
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
        final Map<Integer, Slot> slots = new LinkedHashMap<>();
        String modelId;
        TokenUsage usage;
        String status = "completed";
        String incompleteReason;
        boolean sawTerminalEvent = false;
        int nextIdx = 0;

        StreamState(String defaultModelId) {
            this.modelId = defaultModelId;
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
                slots.put(index, slot);
                sink.accept(new StreamEvent.ToolCallStart(index, combinedId, name));
                String initArgs = item.path("arguments").asText("");
                if (!initArgs.isEmpty()) {
                    slot.buffer.append(initArgs);
                    sink.accept(new StreamEvent.ToolCallDelta(index, combinedId, initArgs));
                }
                return slot;
            }
            return null;
        }

        Slot ensureSlot(int index, String kind) {
            return slots.computeIfAbsent(index, k -> new Slot(kind, null, null));
        }

        void backfillReasoning(JsonNode outputArray) {
            for (JsonNode item : outputArray) {
                if (!"reasoning".equals(item.path("type").asText(""))) {
                    continue;
                }
                String itemId = item.path("id").asText(null);
                if (itemId == null) {
                    continue;
                }
                for (Slot slot : slots.values()) {
                    if ("reasoning".equals(slot.kind) && itemId.equals(slot.itemId) && item.hasNonNull("encrypted_content")) {
                        slot.signature = item.toString();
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
                            ContentBlock.ToolCallBlock block = new ContentBlock.ToolCallBlock(
                                    slot.toolCallId, slot.toolName, slot.buffer.isEmpty() ? "{}" : slot.buffer.toString());
                            sink.accept(new StreamEvent.ToolCallEnd(idx, block));
                            blocks.add(block);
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
        final String toolCallId;
        final String toolName;
        final StringBuilder buffer = new StringBuilder();
        String itemId;
        String signature;
        boolean toolEnded;
        ContentBlock.ToolCallBlock finalizedToolCall;

        Slot(String kind, String toolCallId, String toolName) {
            this.kind = kind;
            this.toolCallId = toolCallId;
            this.toolName = toolName;
        }
    }
}
