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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Wire driver for OpenAI Chat Completions ({@code /v1/chat/completions}) and compatible gateways
 * (DeepSeek, OpenRouter, Qwen, vLLM, Ollama, LiteLLM Proxy).
 */
public final class OpenAiChatCompletionsProvider implements LlmProvider {

    private static final String DEFAULT_PATH = "/v1/chat/completions";
    private static final String[] REASONING_FIELDS = {"reasoning_content", "reasoning", "reasoning_text"};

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

        ObjectNode payload = buildPayload(request, true);
        String endpointUrl = TransportSupport.resolveEndpointUrl(config, DEFAULT_PATH);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        StreamAccumulator acc = new StreamAccumulator(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal,
                sse -> handleSseEvent(sse, acc, sink));

        effectiveSignal.throwIfAborted();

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

        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, TransportSupport.assistantMetadata(config.providerId(), request.model()));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, acc.modelId);
        if (ContextOverflowDetector.isSilentOverflow(response, request.model().contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage (" + usage.inputTokens() + " + "
                            + usage.cacheReadTokens() + " > " + request.model().contextWindow() + ")",
                    config.providerId(), 400, "");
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

        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, TransportSupport.assistantMetadata(config.providerId(), request.model()));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, modelId);
        if (ContextOverflowDetector.isSilentOverflow(response, request.model().contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage", config.providerId(), 400, root.toString());
        }
        return response;
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamAccumulator acc, Consumer<StreamEvent> sink) {
        String data = sse.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return;
        }
        JsonNode chunk;
        try {
            chunk = TransportSupport.mapper().readTree(data);
        } catch (IOException e) {
            throw new TransientLlmException("Invalid SSE JSON chunk: " + e.getMessage(),
                    config.providerId(), 0, data, e);
        }

        if (chunk.has("error") && !chunk.get("error").isNull()) {
            JsonNode err = chunk.get("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    err.path("code").asText(""),
                    err.path("type").asText(""),
                    err.path("message").asText(err.toString()),
                    data);
        }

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
            // Handle reasoning before content (per pi-ai: LiteLLM/proxies may merge both in one delta).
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
        OpenAiCompat compat = config.effectiveOpenAiCompat();

        root.put("model", model.id());
        root.put("stream", streaming);
        if (streaming && config.includeStreamUsage() && compat.supportsStreamUsage()) {
            root.putObject("stream_options").put("include_usage", true);
        }

        if (request.temperature() != null) {
            root.put("temperature", request.temperature());
        }
        if (request.maxOutputTokens() != null) {
            String maxTokensField = compat.maxTokensField() == OpenAiCompat.MaxTokensField.MAX_TOKENS
                    ? "max_tokens"
                    : "max_completion_tokens";
            root.put(maxTokensField, request.maxOutputTokens());
        }
        applyThinkingOptions(root, request.reasoningEffort(), compat);
        if (compat.supportsPromptCacheKey() && request.cacheRetention() != CacheRetention.NONE) {
            String clampedKey = TransportSupport.clampPromptCacheKey(request.cacheKey());
            if (clampedKey != null) {
                root.put("prompt_cache_key", clampedKey);
            }
        }

        List<Message> transformed = MessageTransformer.transform(request.messages(), model);
        ObjectNode responseFormatNode = resolveResponseFormat(
                request.responseFormat(), compat, !request.tools().isEmpty());
        String effectiveSystemPrompt = resolveEffectiveSystemPrompt(
                request.responseFormat(), compat, transformed, request.systemPrompt());

        String instructionRole = (compat.supportsDeveloperRole() && model.capabilities().thinking())
                ? "developer"
                : "system";
        ArrayNode messagesArray = root.putArray("messages");
        if (!effectiveSystemPrompt.isBlank()) {
            ObjectNode sys = messagesArray.addObject();
            sys.put("role", instructionRole);
            sys.put("content", UnicodeSanitizer.sanitizeSurrogates(effectiveSystemPrompt));
        }

        appendConvertedMessages(messagesArray, transformed, model, compat, instructionRole);

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArray = root.putArray("tools");
            for (ToolSpec tool : request.tools()) {
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("type", "function");
                ObjectNode fn = toolObj.putObject("function");
                fn.put("name", tool.name());
                fn.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                fn.set("parameters", tool.inputSchema());
            }
        }
        if (responseFormatNode != null) {
            root.set("response_format", responseFormatNode);
        }

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private static ObjectNode resolveResponseFormat(
            ResponseFormat responseFormat,
            OpenAiCompat compat,
            boolean hasTools
    ) {
        if (responseFormat == null || responseFormat instanceof ResponseFormat.Text) {
            return null;
        }
        ObjectMapper mapper = TransportSupport.mapper();
        OpenAiCompat.StructuredOutputMode mode = compat.structuredOutputMode();
        if (responseFormat instanceof ResponseFormat.JsonObject) {
            if (mode == OpenAiCompat.StructuredOutputMode.PROMPT_ONLY) {
                return null;
            }
            return mapper.createObjectNode().put("type", "json_object");
        } else if (responseFormat instanceof ResponseFormat.JsonSchema js) {
            return switch (mode) {
                case JSON_SCHEMA -> {
                    ObjectNode rf = mapper.createObjectNode();
                    rf.put("type", "json_schema");
                    ObjectNode jsNode = rf.putObject("json_schema");
                    jsNode.put("name", TransportSupport.sanitizeSchemaName(js.name()));
                    if (!js.description().isEmpty()) {
                        jsNode.put("description", UnicodeSanitizer.sanitizeSurrogates(js.description()));
                    }
                    jsNode.set("schema", js.schemaNode());
                    jsNode.put("strict", js.strict());
                    yield rf;
                }
                case JSON_OBJECT_ONLY -> hasTools ? null : mapper.createObjectNode().put("type", "json_object");
                case PROMPT_ONLY -> null;
            };
        } else {
            throw new IllegalStateException("Unhandled ResponseFormat: " + responseFormat);
        }
    }

    private static String resolveEffectiveSystemPrompt(
            ResponseFormat responseFormat,
            OpenAiCompat compat,
            List<Message> transformed,
            String systemPrompt
    ) {
        if (responseFormat == null || responseFormat instanceof ResponseFormat.Text) {
            return systemPrompt;
        }
        OpenAiCompat.StructuredOutputMode mode = compat.structuredOutputMode();
        if (responseFormat instanceof ResponseFormat.JsonObject) {
            if (mode == OpenAiCompat.StructuredOutputMode.PROMPT_ONLY) {
                return TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonObjectInstruction());
            }
            if (mode == OpenAiCompat.StructuredOutputMode.JSON_OBJECT_ONLY
                    && !containsJsonKeyword(systemPrompt)
                    && !systemMessagesContainJson(transformed)) {
                return TransportSupport.appendSystemInstruction(systemPrompt, "Respond with a valid JSON object.");
            }
            return systemPrompt;
        } else if (responseFormat instanceof ResponseFormat.JsonSchema js) {
            if (mode == OpenAiCompat.StructuredOutputMode.JSON_SCHEMA) {
                return systemPrompt;
            }
            return TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonSchemaInstruction(js));
        } else {
            throw new IllegalStateException("Unhandled ResponseFormat: " + responseFormat);
        }
    }

    private static boolean containsJsonKeyword(String text) {
        return text != null && text.toLowerCase(Locale.ROOT).contains("json");
    }

    private static boolean systemMessagesContainJson(List<Message> messages) {
        for (Message msg : messages) {
            if (msg instanceof Message.SystemMessage sm && containsJsonKeyword(sm.plainText())) {
                return true;
            }
        }
        return false;
    }

    private static void applyThinkingOptions(ObjectNode root, ReasoningEffort effort, OpenAiCompat compat) {
        switch (compat.thinkingFormat()) {
            case OPENAI_REASONING_EFFORT, DEEPSEEK_REASONING -> {
                if (effort != ReasoningEffort.NONE) {
                    root.put("reasoning_effort", effort.name().toLowerCase(Locale.ROOT));
                }
            }
            case QWEN_ENABLE_THINKING -> {
                if (effort != ReasoningEffort.NONE) {
                    root.put("enable_thinking", true);
                    root.put("thinking_budget", qwenThinkingBudgetFor(effort));
                }
            }
            case ZHIPU_THINKING -> root.putObject("thinking")
                    .put("type", effort != ReasoningEffort.NONE ? "enabled" : "disabled");
            case NONE -> {
                // Provider does not accept thinking/reasoning parameters.
            }
        }
    }

    private static int qwenThinkingBudgetFor(ReasoningEffort effort) {
        return switch (effort) {
            case NONE -> 0;
            case MINIMAL -> 1024;
            case LOW -> 2048;
            case MEDIUM -> 8192;
            case HIGH -> 16384;
            case XHIGH -> 32768;
        };
    }

    private void appendConvertedMessages(
            ArrayNode out,
            List<Message> messages,
            ModelSpec model,
            OpenAiCompat compat,
            String instructionRole
    ) {
        ObjectMapper mapper = TransportSupport.mapper();
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof Message.SystemMessage sm) {
                String text = UnicodeSanitizer.sanitizeSurrogates(sm.plainText());
                if (!text.isEmpty()) {
                    ObjectNode node = out.addObject();
                    node.put("role", instructionRole);
                    node.put("content", text);
                }
            } else if (msg instanceof Message.UserMessage um) {
                    boolean hasImages = um.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                    if (!hasImages) {
                        ObjectNode node = out.addObject();
                        node.put("role", "user");
                        node.put("content", UnicodeSanitizer.sanitizeSurrogates(um.plainText()));
                    } else {
                        ObjectNode node = out.addObject();
                        node.put("role", "user");
                        ArrayNode parts = node.putArray("content");
                        for (ContentBlock block : um.content()) {
                            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                                ObjectNode part = parts.addObject();
                                part.put("type", "text");
                                part.put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                            } else if (block instanceof ContentBlock.ImageBlock ib) {
                                ObjectNode part = parts.addObject();
                                part.put("type", "image_url");
                                part.putObject("image_url").put("url", TransportSupport.imageUrl(ib));
                            }
                        }
                    }
            } else if (msg instanceof Message.AssistantMessage am) {
                    ObjectNode node = out.addObject();
                    node.put("role", "assistant");

                    StringBuilder text = new StringBuilder();
                    StringBuilder thinking = new StringBuilder();
                    String reasoningField = null;
                    List<ContentBlock.ToolCallBlock> toolCalls = new ArrayList<>();

                    for (ContentBlock block : am.content()) {
                        if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                            text.append(tb.text());
                        } else if (block instanceof ContentBlock.ThinkingBlock th && !th.thinking().isEmpty()) {
                            if (!thinking.isEmpty()) {
                                thinking.append('\n');
                            }
                            thinking.append(th.thinking());
                            if (reasoningField == null && isReasoningFieldName(th.signature())) {
                                reasoningField = th.signature();
                            }
                        } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                            toolCalls.add(tc);
                        }
                    }

                    if (!text.isEmpty()) {
                        node.put("content", UnicodeSanitizer.sanitizeSurrogates(text.toString()));
                    } else if (toolCalls.isEmpty()) {
                        node.put("content", "");
                    } else {
                        node.putNull("content");
                    }

                    if (!thinking.isEmpty()) {
                        String field = reasoningField != null ? reasoningField : "reasoning_content";
                        node.put(field, UnicodeSanitizer.sanitizeSurrogates(thinking.toString()));
                    } else if (compat.requiresThinkingReplayOnToolTurn()
                            && model.capabilities().thinking()
                            && !toolCalls.isEmpty()) {
                        node.put("reasoning_content", "");
                    }

                    if (!toolCalls.isEmpty()) {
                        ArrayNode tcArray = node.putArray("tool_calls");
                        for (ContentBlock.ToolCallBlock tc : toolCalls) {
                            ObjectNode tcObj = tcArray.addObject();
                            tcObj.put("id", tc.id());
                            tcObj.put("type", "function");
                            ObjectNode fn = tcObj.putObject("function");
                            fn.put("name", tc.name());
                            fn.put("arguments", UnicodeSanitizer.sanitizeSurrogates(tc.argumentsJson()));
                        }
                    }
            } else if (msg instanceof Message.ToolMessage) {
                    List<ContentBlock.ImageBlock> deferredImages = new ArrayList<>();
                    int j = i;
                    while (j < messages.size() && messages.get(j) instanceof Message.ToolMessage nextTm) {
                        for (ContentBlock.ToolResultBlock tr : nextTm.toolResults()) {
                            String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
                            boolean hasImgs = tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                            String wireText = !text.isBlank() ? text : (hasImgs ? "(see attached image)" : "(no tool output)");

                            ObjectNode toolNode = out.addObject();
                            toolNode.put("role", "tool");
                            toolNode.put("tool_call_id", tr.toolCallId());
                            if (compat.requiresToolResultName() && !tr.toolName().isBlank()) {
                                toolNode.put("name", tr.toolName());
                            }
                            toolNode.put("content", wireText);

                            if (hasImgs && model.capabilities().vision()) {
                                for (ContentBlock b : tr.content()) {
                                    if (b instanceof ContentBlock.ImageBlock ib) {
                                        deferredImages.add(ib);
                                    }
                                }
                            }
                        }
                        j++;
                    }
                    i = j - 1;
                    if (!deferredImages.isEmpty()) {
                        ObjectNode imgUser = mapper.createObjectNode();
                        imgUser.put("role", "user");
                        ArrayNode parts = imgUser.putArray("content");
                        parts.addObject().put("type", "text").put("text", "Attached image(s) from tool result:");
                        for (ContentBlock.ImageBlock ib : deferredImages) {
                            ObjectNode part = parts.addObject();
                            part.put("type", "image_url");
                            part.putObject("image_url").put("url", TransportSupport.imageUrl(ib));
                        }
                        out.add(imgUser);
                    }
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
        }
    }

    private static boolean isReasoningFieldName(String signature) {
        if (signature == null) {
            return false;
        }
        for (String field : REASONING_FIELDS) {
            if (field.equals(signature)) {
                return true;
            }
        }
        return false;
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
