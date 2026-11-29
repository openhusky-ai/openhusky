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
import java.util.Iterator;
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
    private static final int DEFAULT_MAX_TOKENS = 8192;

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

        ObjectNode payload = buildPayload(request, true);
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
        String eventName = sse.event();
        String data = sse.data();
        if (data == null || data.isBlank()) {
            return;
        }
        if ("ping".equals(eventName)) {
            return;
        }

        JsonNode event;
        try {
            event = TransportSupport.mapper().readTree(data);
        } catch (IOException e) {
            throw new TransientLlmException("Invalid Anthropic SSE JSON: " + e.getMessage(),
                    config.providerId(), 0, data, e);
        }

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

    private ObjectNode buildPayload(ChatRequest request, boolean streaming) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();

        int maxTokens = request.maxOutputTokens() != null
                ? request.maxOutputTokens()
                : (model.maxOutputTokens() > 0 ? model.maxOutputTokens() : DEFAULT_MAX_TOKENS);
        boolean thinkingEnabled = request.reasoningEffort() != ReasoningEffort.NONE && model.capabilities().thinking();
        int thinkingBudget = 0;
        if (thinkingEnabled) {
            thinkingBudget = thinkingBudgetFor(request.reasoningEffort());
            if (maxTokens <= thinkingBudget) {
                if (request.maxOutputTokens() == null) {
                    maxTokens = thinkingBudget + 2048;
                } else {
                    thinkingBudget = Math.max(1024, maxTokens - 1024);
                }
            }
        }

        root.put("model", model.id());
        root.put("max_tokens", maxTokens);
        root.put("stream", streaming);

        if (thinkingEnabled) {
            ObjectNode thinkingNode = root.putObject("thinking");
            thinkingNode.put("type", "enabled");
            thinkingNode.put("budget_tokens", thinkingBudget);
            // Temperature is incompatible with extended thinking in Anthropic API.
        } else if (request.temperature() != null) {
            root.put("temperature", request.temperature());
        }

        ObjectNode cacheControl = buildCacheControl(request.cacheRetention(), model.capabilities().promptCaching());

        List<Message> transformed = MessageTransformer.transform(request.messages(), model);
        String systemText = collectSystemPrompt(request.systemPrompt(), transformed);

        ObjectNode outputConfig = null;
        ResponseFormat rf = request.responseFormat();
        if (rf instanceof ResponseFormat.JsonObject) {
            systemText = TransportSupport.appendSystemInstruction(systemText, TransportSupport.jsonObjectInstruction());
        } else if (rf instanceof ResponseFormat.JsonSchema js) {
            if (supportsNativeJsonSchema(model.id(), config)) {
                outputConfig = mapper.createObjectNode();
                ObjectNode fmt = outputConfig.putObject("format");
                fmt.put("type", "json_schema");
                fmt.set("schema", ensureAnthropicStrictSchema(js.schemaNode(), false));
            } else {
                systemText = TransportSupport.appendSystemInstruction(systemText, TransportSupport.jsonSchemaInstruction(js));
            }
        }

        if (!systemText.isEmpty()) {
            ArrayNode sysArr = root.putArray("system");
            ObjectNode sysBlock = sysArr.addObject();
            sysBlock.put("type", "text");
            sysBlock.put("text", UnicodeSanitizer.sanitizeSurrogates(systemText));
            if (cacheControl != null) {
                sysBlock.set("cache_control", cacheControl.deepCopy());
            }
        }

        ArrayNode messagesArray = root.putArray("messages");
        appendConvertedMessages(messagesArray, transformed, model);
        if (cacheControl != null && !messagesArray.isEmpty()) {
            int targetIdx = messagesArray.size() >= 2 ? messagesArray.size() - 2 : 0;
            applyCacheControlToMessage(messagesArray, targetIdx, cacheControl);
        }

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArray = root.putArray("tools");
            for (int i = 0; i < request.tools().size(); i++) {
                ToolSpec tool = request.tools().get(i);
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("name", tool.name());
                toolObj.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                toolObj.set("input_schema", ensureObjectSchema(tool.inputSchema()));
                if (cacheControl != null && i == request.tools().size() - 1) {
                    toolObj.set("cache_control", cacheControl.deepCopy());
                }
            }
        }

        if (outputConfig != null) {
            root.set("output_config", outputConfig);
        }

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    static boolean supportsNativeJsonSchema(String modelId, ProviderConfig config) {
        String provider = config.providerId().toLowerCase(Locale.ROOT);
        String baseUrl = config.baseUrl().toLowerCase(Locale.ROOT);
        if (provider.contains("deepseek") || baseUrl.contains("deepseek")) {
            return false;
        }
        if (modelId == null) {
            return true;
        }
        String lower = modelId.toLowerCase(Locale.ROOT);
        if ((lower.startsWith("claude-3-") || lower.startsWith("claude-3."))
                && !lower.startsWith("claude-3-7-")
                && !lower.startsWith("claude-3.7-")) {
            return false;
        }
        return true;
    }

    private static JsonNode ensureAnthropicStrictSchema(JsonNode schema, boolean insidePropertiesMap) {
        ObjectMapper mapper = TransportSupport.mapper();
        if (schema == null || schema.isNull()) {
            return mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        }
        if (schema.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : schema) {
                arr.add(ensureAnthropicStrictSchema(item, false));
            }
            return arr;
        }
        if (!schema.isObject()) {
            return schema;
        }
        ObjectNode out = mapper.createObjectNode();
        boolean isObjectSchema = false;
        Iterator<Map.Entry<String, JsonNode>> fields = schema.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (!insidePropertiesMap && "type".equals(key) && "object".equals(val.asText())) {
                isObjectSchema = true;
            }
            boolean childIsPropertiesMap = !insidePropertiesMap && "properties".equals(key);
            out.set(key, ensureAnthropicStrictSchema(val, childIsPropertiesMap));
        }
        if (!insidePropertiesMap && (isObjectSchema || out.has("properties"))) {
            out.put("additionalProperties", false);
        }
        return out;
    }

    private static String collectSystemPrompt(String topSystemPrompt, List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        if (topSystemPrompt != null && !topSystemPrompt.isBlank()) {
            sb.append(topSystemPrompt);
        }
        for (Message msg : messages) {
            if (msg instanceof Message.SystemMessage sm) {
                String text = sm.plainText();
                if (!text.isBlank()) {
                    if (!sb.isEmpty()) {
                        sb.append("\n\n");
                    }
                    sb.append(text);
                }
            }
        }
        return sb.toString();
    }

    private void appendConvertedMessages(ArrayNode out, List<Message> messages, ModelSpec model) {
        ObjectMapper mapper = TransportSupport.mapper();
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            switch (msg) {
                case Message.SystemMessage ignored -> {
                    // Folded into top-level system blocks above.
                }
                case Message.UserMessage um -> {
                    ArrayNode content = mapper.createArrayNode();
                    for (ContentBlock block : um.content()) {
                        if (block instanceof ContentBlock.TextBlock tb && !tb.text().isBlank()) {
                            content.addObject().put("type", "text")
                                    .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                        } else if (block instanceof ContentBlock.ImageBlock ib) {
                            content.add(buildImageBlock(ib));
                        }
                    }
                    if (!content.isEmpty()) {
                        ObjectNode userNode = out.addObject();
                        userNode.put("role", "user");
                        userNode.set("content", content);
                    }
                }
                case Message.AssistantMessage am -> {
                    ArrayNode content = mapper.createArrayNode();
                    for (ContentBlock block : am.content()) {
                        if (block instanceof ContentBlock.ThinkingBlock th) {
                            if (th.redacted() && th.signature() != null) {
                                ObjectNode r = content.addObject();
                                r.put("type", "redacted_thinking");
                                r.put("data", th.signature());
                            } else if (th.signature() != null && !th.signature().isBlank()) {
                                ObjectNode t = content.addObject();
                                t.put("type", "thinking");
                                t.put("thinking", UnicodeSanitizer.sanitizeSurrogates(th.thinking()));
                                t.put("signature", th.signature());
                            }
                        } else if (block instanceof ContentBlock.TextBlock tb && !tb.text().isBlank()) {
                            content.addObject().put("type", "text")
                                    .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                        } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                            ObjectNode tu = content.addObject();
                            tu.put("type", "tool_use");
                            tu.put("id", tc.id());
                            tu.put("name", tc.name());
                            tu.set("input", parseToolInput(UnicodeSanitizer.sanitizeSurrogates(tc.argumentsJson())));
                        }
                    }
                    if (!content.isEmpty()) {
                        ObjectNode asstNode = out.addObject();
                        asstNode.put("role", "assistant");
                        asstNode.set("content", content);
                    }
                }
                case Message.ToolMessage tm -> {
                    ArrayNode content = mapper.createArrayNode();
                    List<ObjectNode> errorImages = new ArrayList<>();
                    int j = i;
                    while (j < messages.size() && messages.get(j) instanceof Message.ToolMessage nextTm) {
                        for (ContentBlock.ToolResultBlock tr : nextTm.toolResults()) {
                            ObjectNode resultBlock = content.addObject();
                            resultBlock.put("type", "tool_result");
                            resultBlock.put("tool_use_id", tr.toolCallId());
                            if (tr.isError()) {
                                resultBlock.put("is_error", true);
                            }

                            boolean hasImages = tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                            if (hasImages && tr.isError() && model.capabilities().vision()) {
                                // Anthropic rejects images inside is_error=true tool_result; place them after tool_results.
                                String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
                                String withNote = text.isBlank()
                                        ? "(image attached after the tool results)"
                                        : text + "\n(image attached after the tool results)";
                                resultBlock.put("content", withNote);
                                errorImages.add(mapper.createObjectNode()
                                        .put("type", "text")
                                        .put("text", "Images from the error result of tool call "
                                                + tr.toolCallId() + " (" + tr.toolName() + "):"));
                                for (ContentBlock b : tr.content()) {
                                    if (b instanceof ContentBlock.ImageBlock ib) {
                                        errorImages.add(buildImageBlock(ib));
                                    }
                                }
                            } else if (hasImages && model.capabilities().vision()) {
                                ArrayNode trContent = resultBlock.putArray("content");
                                boolean addedText = false;
                                for (ContentBlock b : tr.content()) {
                                    if (b instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                                        trContent.addObject().put("type", "text")
                                                .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                                        addedText = true;
                                    } else if (b instanceof ContentBlock.ImageBlock ib) {
                                        trContent.add(buildImageBlock(ib));
                                    }
                                }
                                if (!addedText) {
                                    trContent.insertObject(0).put("type", "text").put("text", "(see attached image)");
                                }
                            } else {
                                String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
                                resultBlock.put("content", !text.isBlank() ? text : "(no tool output)");
                            }
                        }
                        j++;
                    }
                    i = j - 1;
                    for (ObjectNode extra : errorImages) {
                        content.add(extra);
                    }
                    if (!content.isEmpty()) {
                        ObjectNode userNode = out.addObject();
                        userNode.put("role", "user");
                        userNode.set("content", content);
                    }
                }
            }
        }
    }

    private static void applyCacheControlToMessage(ArrayNode messages, int startIdx, ObjectNode cacheControl) {
        for (int idx = startIdx; idx >= 0; idx--) {
            JsonNode msg = messages.get(idx);
            JsonNode content = msg.get("content");
            if (content instanceof ArrayNode arr && !arr.isEmpty()) {
                for (int b = arr.size() - 1; b >= 0; b--) {
                    JsonNode block = arr.get(b);
                    if (block instanceof ObjectNode obj) {
                        String type = obj.path("type").asText("");
                        if (!"thinking".equals(type) && !"redacted_thinking".equals(type)) {
                            obj.set("cache_control", cacheControl.deepCopy());
                            return;
                        }
                    }
                }
            }
        }
    }

    private static ObjectNode buildCacheControl(CacheRetention retention, boolean promptCachingSupported) {
        if (!promptCachingSupported || retention == null || retention == CacheRetention.NONE) {
            return null;
        }
        ObjectNode node = TransportSupport.mapper().createObjectNode();
        node.put("type", "ephemeral");
        if (retention == CacheRetention.LONG) {
            node.put("ttl", "1h");
        }
        return node;
    }

    private static ObjectNode buildImageBlock(ContentBlock.ImageBlock ib) {
        ObjectNode img = TransportSupport.mapper().createObjectNode();
        img.put("type", "image");
        ObjectNode source = img.putObject("source");
        if (ib.url() != null && !ib.url().isBlank()) {
            source.put("type", "url");
            source.put("url", ib.url());
        } else {
            source.put("type", "base64");
            source.put("media_type", ib.mediaType());
            source.put("data", ib.base64Data());
        }
        return img;
    }

    private static ObjectNode ensureObjectSchema(JsonNode schema) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode out = mapper.createObjectNode();
        out.put("type", "object");
        if (schema != null && schema.isObject()) {
            if (schema.has("properties")) {
                out.set("properties", schema.get("properties"));
            } else {
                out.putObject("properties");
            }
            if (schema.has("required")) {
                out.set("required", schema.get("required"));
            }
            if (schema.has("additionalProperties")) {
                out.set("additionalProperties", schema.get("additionalProperties"));
            }
        } else {
            out.putObject("properties");
        }
        return out;
    }

    private static JsonNode parseToolInput(String json) {
        if (json == null || json.isBlank()) {
            return TransportSupport.mapper().createObjectNode();
        }
        try {
            JsonNode parsed = TransportSupport.mapper().readTree(json);
            return parsed.isObject() ? parsed : TransportSupport.mapper().createObjectNode();
        } catch (IOException e) {
            return TransportSupport.mapper().createObjectNode();
        }
    }

    private static int thinkingBudgetFor(ReasoningEffort effort) {
        return switch (effort) {
            case NONE -> 0;
            case MINIMAL -> 1024;
            case LOW -> 2048;
            case MEDIUM -> 8192;
            case HIGH -> 16384;
            case XHIGH -> 32768;
        };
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
