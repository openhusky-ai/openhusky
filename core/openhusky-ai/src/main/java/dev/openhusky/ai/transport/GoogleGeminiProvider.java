package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.ContextOverflowDetector;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.TransientLlmException;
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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 21 wire driver for the Google Gemini Generative Language API
 * ({@code :streamGenerateContent?alt=sse} and {@code :generateContent}),
 * modeled after {@code pi-ai/src/api/google-generative-ai.ts} and {@code google-shared.ts}.
 */
public final class GoogleGeminiProvider implements LlmProvider {

    public static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com";

    private static final Pattern GEMINI_MAJOR_PATTERN = Pattern.compile("gemini(?:-live)?-(\\d+)");
    private static final Pattern GEMINI_3_THINKING_LEVEL_PATTERN = Pattern.compile("gemini-3(?:\\.\\d+)?-(?:pro|flash)");
    private static final Pattern GEMMA_4_PATTERN = Pattern.compile("gemma-?4");
    private static final Pattern ALT_SSE_QUERY_PATTERN = Pattern.compile("(?:^|[?&])alt=sse(?:&|$)");
    private static final Set<String> DISALLOWED_SCHEMA_FIELDS = Set.of(
            "$schema", "$id", "$anchor", "$dynamicAnchor", "$vocabulary", "$comment", "additionalProperties"
    );

    private final ProviderConfig config;

    public GoogleGeminiProvider(ProviderConfig config) {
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

        ObjectNode payload = buildPayload(request);
        String endpointUrl = resolveGeminiEndpoint(request.model(), true);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        StreamState state = new StreamState(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal,
                sse -> handleSseEvent(sse, state, sink));

        effectiveSignal.throwIfAborted();

        List<ContentBlock> blocks = state.finalizeBlocks();
        if (state.promptBlockError != null && blocks.isEmpty()) {
            throw new InvalidRequestException(state.promptBlockError, config.providerId(), 400, null, null);
        }
        if (state.receivedChunks == 0) {
            throw new TransientLlmException("Gemini stream ended without receiving any chunks",
                    config.providerId(), 0, null, null);
        }

        boolean hasToolCalls = blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        StopReason stopReason = mapFinishReason(state.finishReason, hasToolCalls);
        TokenUsage usage = state.usage != null ? state.usage : TokenUsage.ZERO;
        if (state.usage != null) {
            sink.accept(new StreamEvent.UsageDelta(usage));
        }

        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, TransportSupport.assistantMetadata(config.providerId(), request.model()));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, state.modelId);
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

        ObjectNode payload = buildPayload(request);
        String endpointUrl = resolveGeminiEndpoint(request.model(), false);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, request.extraHeaders(), payload, effectiveSignal);
        if (root.has("error") && !root.get("error").isNull()) {
            JsonNode err = root.get("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    err.path("status").asText(err.path("code").asText("")),
                    "",
                    err.path("message").asText(err.toString()),
                    root.toString());
        }

        StreamState state = new StreamState(request.model().id());
        processResponseChunk(root, state, ignored -> {});

        List<ContentBlock> blocks = state.finalizeBlocks();
        if (state.promptBlockError != null && blocks.isEmpty()) {
            throw new InvalidRequestException(state.promptBlockError, config.providerId(), 400, root.toString(), null);
        }

        boolean hasToolCalls = blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        StopReason stopReason = mapFinishReason(state.finishReason, hasToolCalls);
        TokenUsage usage = state.usage != null ? state.usage : TokenUsage.ZERO;

        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, TransportSupport.assistantMetadata(config.providerId(), request.model()));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, state.modelId);
        if (ContextOverflowDetector.isSilentOverflow(response, request.model().contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage", config.providerId(), 400, root.toString());
        }
        return response;
    }

    private String resolveGeminiEndpoint(ModelSpec model, boolean streaming) {
        String encodedModel = URLEncoder.encode(model.id(), StandardCharsets.UTF_8).replace("+", "%20");
        String defaultPath = "/v1beta/models/" + encodedModel
                + (streaming ? ":streamGenerateContent?alt=sse" : ":generateContent");
        String resolved = TransportSupport.resolveEndpointUrl(config, defaultPath);
        if (streaming
                && config.endpointPath().isEmpty()
                && TransportSupport.hasTerminalEndpoint(config.baseUrl())
                && !ALT_SSE_QUERY_PATTERN.matcher(resolved).find()) {
            resolved = resolved.contains("?") ? resolved + "&alt=sse" : resolved + "?alt=sse";
        }
        return resolved;
    }

    private Map<String, String> buildAuthHeaders() {
        if (config.apiKey().isBlank()) {
            return Map.of();
        }
        return Map.of("x-goog-api-key", config.apiKey());
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamState state, Consumer<StreamEvent> sink) {
        String data = sse.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return;
        }
        JsonNode chunk;
        try {
            chunk = TransportSupport.mapper().readTree(data);
        } catch (IOException e) {
            throw new TransientLlmException("Invalid Gemini SSE JSON chunk: " + e.getMessage(),
                    config.providerId(), 0, data, e);
        }
        if (chunk.has("error") && !chunk.get("error").isNull()) {
            JsonNode err = chunk.get("error");
            throw TransportSupport.classifyStreamError(
                    config.providerId(),
                    err.path("status").asText(err.path("code").asText("")),
                    "",
                    err.path("message").asText(err.toString()),
                    data);
        }
        processResponseChunk(chunk, state, sink);
    }

    private void processResponseChunk(JsonNode chunk, StreamState state, Consumer<StreamEvent> sink) {
        state.receivedChunks++;

        JsonNode promptFeedback = chunk.path("promptFeedback");
        if (promptFeedback.isObject() && promptFeedback.hasNonNull("blockReason")) {
            String reason = promptFeedback.path("blockReason").asText("");
            if (!reason.isEmpty() && state.promptBlockError == null) {
                String msg = promptFeedback.path("blockReasonMessage").asText("");
                state.promptBlockError = "Google prompt blocked: " + reason + (msg.isEmpty() ? "" : ". " + msg);
            }
        }

        if (chunk.has("usageMetadata") && chunk.get("usageMetadata").isObject()) {
            state.usage = parseUsage(chunk.get("usageMetadata"));
        }

        JsonNode candidates = chunk.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            return;
        }
        JsonNode candidate = candidates.get(0);
        JsonNode parts = candidate.path("content").path("parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                String thoughtSig = part.hasNonNull("thoughtSignature") ? part.get("thoughtSignature").asText(null) : null;
                if (thoughtSig != null && thoughtSig.isEmpty()) {
                    thoughtSig = null;
                }

                if (part.has("text") && !part.get("text").isNull()) {
                    String text = part.get("text").asText("");
                    boolean isThought = part.path("thought").asBoolean(false);
                    if (isThought) {
                        state.appendThinking(text, thoughtSig, sink);
                    } else {
                        state.appendText(text, thoughtSig, sink);
                    }
                } else if (thoughtSig != null && !(part.has("functionCall") && part.get("functionCall").isObject())) {
                    state.recordThoughtSignature(thoughtSig);
                }

                if (part.has("functionCall") && part.get("functionCall").isObject()) {
                    state.flushCurrentTextOrThinking();
                    JsonNode fc = part.get("functionCall");
                    String name = fc.path("name").asText("");
                    String providedId = fc.hasNonNull("id") ? fc.get("id").asText("") : "";
                    String callId = (!providedId.isEmpty() && state.seenToolCallIds.add(providedId))
                            ? providedId
                            : state.nextSyntheticCallId();
                    JsonNode argsNode = fc.get("args");
                    String argsJson = (argsNode != null && !argsNode.isNull()) ? argsNode.toString() : "{}";

                    int contentIndex = state.completedBlocks.size();
                    sink.accept(new StreamEvent.ToolCallStart(contentIndex, callId, name));
                    sink.accept(new StreamEvent.ToolCallDelta(contentIndex, callId, argsJson));
                    ContentBlock.ToolCallBlock block = ContentBlock.ToolCallBlock.signed(callId, name, argsJson, thoughtSig);
                    state.completedBlocks.add(block);
                    sink.accept(new StreamEvent.ToolCallEnd(contentIndex, block));
                }
            }
        }

        if (candidate.hasNonNull("finishReason")) {
            String reason = candidate.get("finishReason").asText("");
            if (!reason.isEmpty()) {
                state.finishReason = reason;
            }
        }
    }

    private ObjectNode buildPayload(ChatRequest request) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();

        List<Message> transformed = MessageTransformer.transform(request.messages(), model);
        String systemPrompt = collectSystemPrompt(request.systemPrompt(), transformed);

        boolean hasTools = !request.tools().isEmpty();
        ObjectNode genConfig = mapper.createObjectNode();
        if (request.temperature() != null) {
            genConfig.put("temperature", request.temperature());
        }
        if (request.maxOutputTokens() != null) {
            genConfig.put("maxOutputTokens", request.maxOutputTokens());
        }
        if (request.reasoningEffort() != ReasoningEffort.NONE && model.capabilities().thinking()) {
            ObjectNode thinkingConfig = genConfig.putObject("thinkingConfig");
            thinkingConfig.put("includeThoughts", true);
            if (usesGoogleThinkingLevel(model.id())) {
                thinkingConfig.put("thinkingLevel", thinkingLevelFor(model.id(), request.reasoningEffort()));
            } else {
                thinkingConfig.put("thinkingBudget", thinkingBudgetFor(model.id(), request.reasoningEffort()));
            }
        }

        ResponseFormat rf = request.responseFormat();
        if (rf instanceof ResponseFormat.JsonObject) {
            if (hasTools) {
                // Gemini returns HTTP 400 when tools and responseMimeType="application/json" are sent together.
                systemPrompt = TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonObjectInstruction());
            } else {
                genConfig.put("responseMimeType", "application/json");
            }
        } else if (rf instanceof ResponseFormat.JsonSchema js) {
            if (hasTools) {
                systemPrompt = TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonSchemaInstruction(js));
            } else {
                genConfig.put("responseMimeType", "application/json");
                genConfig.set("responseSchema", sanitizeSchema(js.schemaNode(), false));
            }
        }

        if (!systemPrompt.isEmpty()) {
            ObjectNode sysInst = root.putObject("systemInstruction");
            sysInst.putArray("parts").addObject().put("text", UnicodeSanitizer.sanitizeSurrogates(systemPrompt));
        }

        ArrayNode contents = root.putArray("contents");
        appendConvertedContents(contents, transformed, model);

        if (hasTools) {
            ArrayNode toolsArr = root.putArray("tools");
            ObjectNode toolEntry = toolsArr.addObject();
            ArrayNode decls = toolEntry.putArray("functionDeclarations");
            for (ToolSpec tool : request.tools()) {
                ObjectNode fn = decls.addObject();
                fn.put("name", tool.name());
                fn.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                fn.set("parameters", sanitizeSchema(tool.inputSchema(), false));
            }
        }

        if (!genConfig.isEmpty()) {
            root.set("generationConfig", genConfig);
        }

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private void appendConvertedContents(ArrayNode contents, List<Message> messages, ModelSpec model) {
        ObjectMapper mapper = TransportSupport.mapper();
        boolean includeToolCallId = requiresToolCallId(model.id());

        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof Message.SystemMessage) {
                // Folded into top-level systemInstruction.
            } else if (msg instanceof Message.UserMessage um) {
                    ArrayNode parts = mapper.createArrayNode();
                    for (ContentBlock block : um.content()) {
                        if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                            parts.addObject().put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                        } else if (block instanceof ContentBlock.ImageBlock ib) {
                            parts.add(buildImagePart(ib));
                        }
                    }
                    if (!parts.isEmpty()) {
                        ObjectNode userNode = contents.addObject();
                        userNode.put("role", "user");
                        userNode.set("parts", parts);
                    }
            } else if (msg instanceof Message.AssistantMessage am) {
                    ArrayNode parts = mapper.createArrayNode();
                    for (ContentBlock block : am.content()) {
                        if (block instanceof ContentBlock.ThinkingBlock th) {
                            String sanitized = UnicodeSanitizer.sanitizeSurrogates(th.thinking());
                            boolean hasSig = th.signature() != null && !th.signature().isBlank();
                            if (sanitized.isBlank() && !hasSig) {
                                continue;
                            }
                            ObjectNode part = parts.addObject();
                            if (!sanitized.isBlank()) {
                                part.put("thought", true);
                            }
                            part.put("text", sanitized);
                            if (hasSig) {
                                part.put("thoughtSignature", th.signature());
                            }
                        } else if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                            parts.addObject().put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                        } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                            ObjectNode part = parts.addObject();
                            ObjectNode fnCall = part.putObject("functionCall");
                            fnCall.put("name", tc.name());
                            fnCall.set("args", parseArgsObject(tc.argumentsJson()));
                            if (includeToolCallId) {
                                fnCall.put("id", tc.id());
                            }
                            if (tc.thoughtSignature() != null && !tc.thoughtSignature().isBlank()) {
                                part.put("thoughtSignature", tc.thoughtSignature());
                            }
                        }
                    }
                    if (!parts.isEmpty()) {
                        ObjectNode modelNode = contents.addObject();
                        modelNode.put("role", "model");
                        modelNode.set("parts", parts);
                    }
            } else if (msg instanceof Message.ToolMessage) {
                    ArrayNode parts = mapper.createArrayNode();
                    int j = i;
                    while (j < messages.size() && messages.get(j) instanceof Message.ToolMessage nextTm) {
                        for (ContentBlock.ToolResultBlock tr : nextTm.toolResults()) {
                            boolean hasImgs = model.capabilities().vision()
                                    && tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                            String rawText = tr.plainText();
                            String wireText = !rawText.isBlank()
                                    ? UnicodeSanitizer.sanitizeSurrogates(rawText)
                                    : (hasImgs ? "(see attached image)" : "");

                            ObjectNode part = parts.addObject();
                            ObjectNode fnResp = part.putObject("functionResponse");
                            fnResp.put("name", tr.toolName());
                            if (includeToolCallId) {
                                fnResp.put("id", tr.toolCallId());
                            }
                            ObjectNode respObj = fnResp.putObject("response");
                            respObj.put(tr.isError() ? "error" : "output", wireText);

                            if (hasImgs) {
                                for (ContentBlock b : tr.content()) {
                                    if (b instanceof ContentBlock.ImageBlock ib) {
                                        parts.add(buildImagePart(ib));
                                    }
                                }
                            }
                        }
                        j++;
                    }
                    i = j - 1;
                    if (!parts.isEmpty()) {
                        ObjectNode userNode = contents.addObject();
                        userNode.put("role", "user");
                        userNode.set("parts", parts);
                    }
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
        }
    }

    private static ObjectNode buildImagePart(ContentBlock.ImageBlock ib) {
        ObjectNode part = TransportSupport.mapper().createObjectNode();
        if (ib.base64Data() != null && !ib.base64Data().isBlank()) {
            ObjectNode inline = part.putObject("inlineData");
            inline.put("mimeType", ib.mediaType());
            inline.put("data", ib.base64Data());
            return part;
        }
        String url = ib.url();
        if (url != null && url.startsWith("data:")) {
            int comma = url.indexOf(',');
            int semi = url.indexOf(';');
            if (comma > 5 && semi > 5 && semi < comma) {
                String mime = url.substring(5, semi);
                String data = url.substring(comma + 1);
                ObjectNode inline = part.putObject("inlineData");
                inline.put("mimeType", mime);
                inline.put("data", data);
                return part;
            }
        }
        part.putObject("fileData").put("fileUri", url != null ? url : "");
        return part;
    }

    private static JsonNode sanitizeSchema(JsonNode schema, boolean insidePropertiesMap) {
        ObjectMapper mapper = TransportSupport.mapper();
        if (schema == null || schema.isNull()) {
            return mapper.createObjectNode().put("type", "object");
        }
        if (schema.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : schema) {
                arr.add(sanitizeSchema(item, false));
            }
            return arr;
        }
        if (!schema.isObject()) {
            return schema;
        }
        if (!insidePropertiesMap && schema.has("anyOf") && schema.get("anyOf").isArray()) {
            JsonNode flattened = tryFlattenNullableAnyOf(schema, mapper);
            if (flattened != null) {
                return flattened;
            }
        }
        ObjectNode out = mapper.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> fields = schema.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!insidePropertiesMap && DISALLOWED_SCHEMA_FIELDS.contains(key)) {
                continue;
            }
            if (!insidePropertiesMap && "type".equals(key) && entry.getValue().isArray()) {
                applySanitizedTypeArray(out, entry.getValue(), mapper);
                continue;
            }
            boolean childIsPropertiesMap = !insidePropertiesMap && "properties".equals(key);
            out.set(key, sanitizeSchema(entry.getValue(), childIsPropertiesMap));
        }
        return out;
    }

    private static JsonNode tryFlattenNullableAnyOf(JsonNode schema, ObjectMapper mapper) {
        JsonNode anyOf = schema.get("anyOf");
        if (anyOf.size() != 2) {
            return null;
        }
        JsonNode first = anyOf.get(0);
        JsonNode second = anyOf.get(1);
        JsonNode nonNull = null;
        if (isNullTypeSchema(first) && !isNullTypeSchema(second)) {
            nonNull = second;
        } else if (isNullTypeSchema(second) && !isNullTypeSchema(first)) {
            nonNull = first;
        }
        if (nonNull == null) {
            return null;
        }
        JsonNode sanitizedInner = sanitizeSchema(nonNull, false);
        ObjectNode out = mapper.createObjectNode();
        if (sanitizedInner.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> innerFields = sanitizedInner.fields();
            while (innerFields.hasNext()) {
                Map.Entry<String, JsonNode> e = innerFields.next();
                out.set(e.getKey(), e.getValue());
            }
        }
        Iterator<Map.Entry<String, JsonNode>> outerFields = schema.fields();
        while (outerFields.hasNext()) {
            Map.Entry<String, JsonNode> e = outerFields.next();
            String key = e.getKey();
            if ("anyOf".equals(key) || DISALLOWED_SCHEMA_FIELDS.contains(key)) {
                continue;
            }
            out.set(key, sanitizeSchema(e.getValue(), "properties".equals(key)));
        }
        out.put("nullable", true);
        return out;
    }

    private static boolean isNullTypeSchema(JsonNode node) {
        return node != null && node.isObject() && "null".equals(node.path("type").asText())
                && !node.has("properties") && !node.has("items");
    }

    private static void applySanitizedTypeArray(ObjectNode out, JsonNode typeArray, ObjectMapper mapper) {
        List<String> nonNullTypes = new ArrayList<>();
        boolean hasNull = false;
        for (JsonNode item : typeArray) {
            if (item.isTextual()) {
                String t = item.asText();
                if ("null".equals(t)) {
                    hasNull = true;
                } else {
                    nonNullTypes.add(t);
                }
            }
        }
        if (nonNullTypes.size() == 1) {
            out.put("type", nonNullTypes.get(0));
            if (hasNull) {
                out.put("nullable", true);
            }
            return;
        }
        if (!nonNullTypes.isEmpty()) {
            ArrayNode arr = mapper.createArrayNode();
            nonNullTypes.forEach(arr::add);
            out.set("type", arr);
            if (hasNull) {
                out.put("nullable", true);
            }
        }
    }

    private static JsonNode parseArgsObject(String json) {
        if (json == null || json.isBlank()) {
            return TransportSupport.mapper().createObjectNode();
        }
        try {
            JsonNode parsed = TransportSupport.mapper().readTree(json);
            return parsed.isObject() ? parsed : TransportSupport.mapper().createObjectNode();
        } catch (IOException ignored) {
            return TransportSupport.mapper().createObjectNode();
        }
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

    static boolean usesGoogleThinkingLevel(String modelId) {
        if (modelId == null) {
            return false;
        }
        String id = modelId.toLowerCase(Locale.ROOT);
        Integer major = getGeminiMajorVersion(id);
        return GEMINI_3_THINKING_LEVEL_PATTERN.matcher(id).find()
                || (major != null && major >= 4)
                || "gemini-flash-latest".equals(id)
                || "gemini-flash-lite-latest".equals(id)
                || GEMMA_4_PATTERN.matcher(id).find();
    }

    static boolean requiresToolCallId(String modelId) {
        if (modelId == null) {
            return false;
        }
        Integer major = getGeminiMajorVersion(modelId.toLowerCase(Locale.ROOT));
        return modelId.startsWith("claude-")
                || modelId.startsWith("gpt-oss-")
                || (major != null && major >= 3);
    }

    private static Integer getGeminiMajorVersion(String lowerModelId) {
        Matcher m = GEMINI_MAJOR_PATTERN.matcher(lowerModelId);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String thinkingLevelFor(String modelId, ReasoningEffort effort) {
        String lower = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        Integer major = getGeminiMajorVersion(lower);
        boolean supportsMinimal = (major == null || major < 4)
                && !lower.contains("pro")
                && !lower.contains("3.8");
        return switch (effort) {
            case NONE, LOW -> "LOW";
            case MINIMAL -> supportsMinimal ? "MINIMAL" : "LOW";
            case MEDIUM -> "MEDIUM";
            case HIGH, XHIGH -> "HIGH";
        };
    }

    static int thinkingBudgetFor(String modelId, ReasoningEffort effort) {
        String lower = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        ReasoningEffort effective = effort == ReasoningEffort.XHIGH ? ReasoningEffort.HIGH : effort;
        if (lower.contains("2.5-pro")) {
            return switch (effective) {
                case NONE -> 0;
                case MINIMAL -> 128;
                case LOW -> 2048;
                case MEDIUM -> 8192;
                case HIGH, XHIGH -> 32768;
            };
        }
        if (lower.contains("2.5-flash-lite")) {
            return switch (effective) {
                case NONE -> 0;
                case MINIMAL -> 512;
                case LOW -> 2048;
                case MEDIUM -> 8192;
                case HIGH, XHIGH -> 24576;
            };
        }
        if (lower.contains("2.5-flash")) {
            return switch (effective) {
                case NONE -> 0;
                case MINIMAL -> 128;
                case LOW -> 2048;
                case MEDIUM -> 8192;
                case HIGH, XHIGH -> 24576;
            };
        }
        return -1;
    }

    private static TokenUsage parseUsage(JsonNode usageMeta) {
        int promptTokens = usageMeta.path("promptTokenCount").asInt(0);
        int cachedTokens = usageMeta.path("cachedContentTokenCount").asInt(0);
        int candidatesTokens = usageMeta.path("candidatesTokenCount").asInt(0);
        int thoughtsTokens = usageMeta.path("thoughtsTokenCount").asInt(0);
        int inputTokens = Math.max(0, promptTokens - cachedTokens);
        int outputTokens = candidatesTokens + thoughtsTokens;
        return new TokenUsage(inputTokens, outputTokens, cachedTokens, 0);
    }

    private StopReason mapFinishReason(String finishReason, boolean hasToolCalls) {
        if (finishReason == null || finishReason.isBlank() || "STOP".equals(finishReason)) {
            return hasToolCalls ? StopReason.TOOL_USE : StopReason.END_TURN;
        }
        return switch (finishReason) {
            case "MAX_TOKENS", "CONTINUATION" -> StopReason.MAX_TOKENS;
            case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII",
                    "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION", "IMAGE_OTHER",
                    "LANGUAGE", "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL", "TOO_MANY_TOOL_CALLS",
                    "NO_IMAGE", "MISSING_THOUGHT_SIGNATURE", "MALFORMED_RESPONSE",
                    "ESCALATION", "PUP_LIMITED_DISABLED", "MODEL_ARMOR",
                    "OTHER", "FINISH_REASON_UNSPECIFIED" -> throw new InvalidRequestException(
                    "Gemini stopped with finishReason: " + finishReason, config.providerId(), 400, null, null);
            default -> throw new InvalidRequestException(
                    "Gemini stopped with finishReason: " + finishReason, config.providerId(), 400, null, null);
        };
    }

    private static final class StreamState {
        final String modelId;
        final List<ContentBlock> completedBlocks = new ArrayList<>();
        final Set<String> seenToolCallIds = new HashSet<>();
        final StringBuilder activeBuf = new StringBuilder();
        String activeKind; // "thinking" | "text" | null
        String activeSignature;
        String finishReason;
        String promptBlockError;
        TokenUsage usage;
        int receivedChunks = 0;
        int syntheticCallIndex = 0;

        StreamState(String modelId) {
            this.modelId = modelId;
        }

        String nextSyntheticCallId() {
            String candidate;
            do {
                candidate = "call_" + (syntheticCallIndex++);
            } while (!seenToolCallIds.add(candidate));
            return candidate;
        }

        void appendThinking(String delta, String signature, Consumer<StreamEvent> sink) {
            if (!"thinking".equals(activeKind)) {
                flushCurrentTextOrThinking();
                activeKind = "thinking";
            }
            activeBuf.append(delta);
            if (signature != null && !signature.isEmpty()) {
                activeSignature = signature;
            }
            if (!delta.isEmpty()) {
                sink.accept(new StreamEvent.ThinkingDelta(delta));
            }
        }

        void appendText(String delta, String thoughtSignature, Consumer<StreamEvent> sink) {
            if (!delta.isEmpty()) {
                if (!"text".equals(activeKind)) {
                    flushCurrentTextOrThinking();
                    activeKind = "text";
                }
                activeBuf.append(delta);
                sink.accept(new StreamEvent.TextDelta(delta));
            }
            if (thoughtSignature != null && !thoughtSignature.isEmpty()) {
                recordThoughtSignature(thoughtSignature);
            }
        }

        void recordThoughtSignature(String signature) {
            if (signature == null || signature.isEmpty()) {
                return;
            }
            if ("thinking".equals(activeKind) && (activeSignature == null || activeSignature.isBlank())) {
                activeSignature = signature;
                return;
            }
            for (int i = completedBlocks.size() - 1; i >= 0; i--) {
                if (completedBlocks.get(i) instanceof ContentBlock.ThinkingBlock tb
                        && (tb.signature() == null || tb.signature().isBlank())) {
                    completedBlocks.set(i, ContentBlock.ThinkingBlock.signed(tb.thinking(), signature));
                    return;
                }
            }
            flushCurrentTextOrThinking();
            completedBlocks.add(ContentBlock.ThinkingBlock.signed("", signature));
        }

        void flushCurrentTextOrThinking() {
            if (activeKind == null) {
                return;
            }
            if ("thinking".equals(activeKind)) {
                if (!activeBuf.isEmpty() || (activeSignature != null && !activeSignature.isBlank())) {
                    completedBlocks.add(ContentBlock.ThinkingBlock.signed(activeBuf.toString(), activeSignature));
                }
            } else if ("text".equals(activeKind)) {
                if (!activeBuf.isEmpty()) {
                    completedBlocks.add(new ContentBlock.TextBlock(activeBuf.toString()));
                }
            }
            activeBuf.setLength(0);
            activeKind = null;
            activeSignature = null;
        }

        List<ContentBlock> finalizeBlocks() {
            flushCurrentTextOrThinking();
            return completedBlocks;
        }
    }
}
