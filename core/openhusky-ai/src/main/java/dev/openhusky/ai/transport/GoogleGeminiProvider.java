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
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Pure JDK 21 wire driver for the Google Gemini Generative Language API
 * ({@code :streamGenerateContent?alt=sse} and {@code :generateContent}).
 */
public final class GoogleGeminiProvider implements LlmProvider {

    public static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com";

    private static final Pattern ALT_SSE_QUERY_PATTERN = Pattern.compile("(?:^|[?&])alt=sse(?:&|$)");
    private static final Pattern VERTEX_PUBLISHER_PREFIX_PATTERN =
            Pattern.compile("/publishers/[^/]+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MODELS_SUFFIX_PATTERN =
            Pattern.compile("/models$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GEMINI_ACTION_PATTERN =
            Pattern.compile(":(?:streamGenerateContent|generateContent)(?:\\?.*)?$");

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

        String endpointUrl = resolveGeminiEndpoint(request.model(), true);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        StreamState state = new StreamState(request.model().id());

        TransportSupport.executeSse(config, endpointUrl, protocolHeaders, request.extraHeaders(),
                () -> GeminiRequestEncoder.buildPayload(request, config), effectiveSignal,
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
        if (state.finishReason == null || state.finishReason.isBlank()) {
            throw new TransientLlmException("Gemini stream ended without finishReason",
                    config.providerId(), 0, null, null);
        }

        boolean hasToolCalls = blocks.stream().anyMatch(ContentBlock.ToolCallBlock.class::isInstance);
        StopReason stopReason = mapFinishReason(state.finishReason, hasToolCalls);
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

        String endpointUrl = resolveGeminiEndpoint(request.model(), false);
        Map<String, String> protocolHeaders = buildAuthHeaders();

        JsonNode root = TransportSupport.executeJson(
                config, endpointUrl, protocolHeaders, request.extraHeaders(),
                () -> GeminiRequestEncoder.buildPayload(request, config), effectiveSignal);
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

        return TransportSupport.finalizeChatResponse(
                config.providerId(), request.model(), state.modelId, blocks, stopReason, usage, root.toString(),
                state.buildExtraMetadata());
    }

    String resolveGeminiEndpoint(ModelSpec model, boolean streaming) {
        String encodedModel = URLEncoder.encode(model.id(), StandardCharsets.UTF_8).replace("+", "%20");
        String actionName = streaming ? "streamGenerateContent" : "generateContent";
        String actionSuffix = streaming ? ":streamGenerateContent?alt=sse" : ":generateContent";
        String baseUrl = config.baseUrl();
        String explicitPath = config.endpointPath();

        // 1. Explicit endpointPath (supports {model} and {action} templates, Vertex AI publisher/models paths)
        if (explicitPath != null && !explicitPath.isEmpty()) {
            String path = explicitPath.startsWith("/") ? explicitPath : "/" + explicitPath;
            path = path.replace("{model}", encodedModel).replace("{action}", actionName);
            String url = baseUrl.endsWith(path) ? baseUrl : baseUrl + path;
            if (!GEMINI_ACTION_PATTERN.matcher(url).find()) {
                if (VERTEX_PUBLISHER_PREFIX_PATTERN.matcher(url).find()) {
                    url = url + "/models/" + encodedModel + actionSuffix;
                } else if (MODELS_SUFFIX_PATTERN.matcher(url).find()) {
                    url = url + "/" + encodedModel + actionSuffix;
                } else {
                    url = url + actionSuffix;
                }
            }
            if (streaming && url.contains(":streamGenerateContent")
                    && !ALT_SSE_QUERY_PATTERN.matcher(url).find()) {
                url = url.contains("?") ? url + "&alt=sse" : url + "?alt=sse";
            }
            return url;
        }

        // 2. Terminal endpoint directly in baseUrl
        if (TransportSupport.hasTerminalEndpoint(baseUrl)) {
            String resolved = baseUrl;
            if (streaming && !ALT_SSE_QUERY_PATTERN.matcher(resolved).find()) {
                resolved = resolved.contains("?") ? resolved + "&alt=sse" : resolved + "?alt=sse";
            }
            return resolved;
        }

        // 3. Vertex / Publisher / Models prefix in baseUrl
        if (VERTEX_PUBLISHER_PREFIX_PATTERN.matcher(baseUrl).find()) {
            return baseUrl + "/models/" + encodedModel + actionSuffix;
        }
        if (MODELS_SUFFIX_PATTERN.matcher(baseUrl).find()) {
            return baseUrl + "/" + encodedModel + actionSuffix;
        }

        // 4. Default AI Studio fallback
        return TransportSupport.resolveEndpointUrl(config, "/v1beta/models/" + encodedModel + actionSuffix);
    }

    private Map<String, String> buildAuthHeaders() {
        if (config.requestAuth() != null || config.apiKey().isBlank()) {
            return Map.of();
        }
        return Map.of("x-goog-api-key", config.apiKey());
    }

    private void handleSseEvent(SseReader.SseEvent sse, StreamState state, Consumer<StreamEvent> sink) {
        String data = sse.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return;
        }
        JsonNode chunk = TransportSupport.parseSseJson(config.providerId(), data, "Gemini");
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

                if (part.has("executableCode") && part.get("executableCode").isObject()) {
                    Map<String, Object> record = new LinkedHashMap<>();
                    record.put("type", "executableCode");
                    record.putAll(TransportSupport.jsonObjectToImmutableMap(part.get("executableCode")));
                    state.serverToolResults.add(Collections.unmodifiableMap(record));
                }
                if (part.has("codeExecutionResult") && part.get("codeExecutionResult").isObject()) {
                    Map<String, Object> record = new LinkedHashMap<>();
                    record.put("type", "codeExecutionResult");
                    record.putAll(TransportSupport.jsonObjectToImmutableMap(part.get("codeExecutionResult")));
                    state.serverToolResults.add(Collections.unmodifiableMap(record));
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

        JsonNode groundingMeta = candidate.get("groundingMetadata");
        if (groundingMeta != null && groundingMeta.isObject() && !groundingMeta.isEmpty()) {
            state.groundingMetadata = groundingMeta;
        }
        JsonNode urlContextMeta = candidate.get("urlContextMetadata");
        if (urlContextMeta != null && urlContextMeta.isObject() && !urlContextMeta.isEmpty()) {
            state.urlContextMetadata = urlContextMeta;
        }

        if (candidate.hasNonNull("finishReason")) {
            String reason = candidate.get("finishReason").asText("");
            if (!reason.isEmpty()) {
                state.finishReason = reason;
            }
        }
    }

    static boolean usesGoogleThinkingLevel(String modelId) {
        return GeminiRequestEncoder.usesGoogleThinkingLevel(modelId);
    }

    static boolean requiresToolCallId(String modelId) {
        return GeminiRequestEncoder.requiresToolCallId(modelId);
    }

    static String thinkingLevelFor(String modelId, ReasoningEffort effort) {
        return GeminiRequestEncoder.thinkingLevelFor(modelId, effort);
    }

    static int thinkingBudgetFor(String modelId, ReasoningEffort effort) {
        return GeminiRequestEncoder.thinkingBudgetFor(modelId, effort);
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
        final List<Map<String, Object>> serverToolResults = new ArrayList<>();
        final StringBuilder activeBuf = new StringBuilder();
        JsonNode groundingMetadata;
        JsonNode urlContextMetadata;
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

        Map<String, Object> buildExtraMetadata() {
            Map<String, Object> extra = new LinkedHashMap<>();
            if (groundingMetadata != null || urlContextMetadata != null) {
                Map<String, Object> combinedGrounding = new LinkedHashMap<>();
                if (groundingMetadata != null) {
                    combinedGrounding.putAll(TransportSupport.jsonObjectToImmutableMap(groundingMetadata));
                }
                if (urlContextMetadata != null) {
                    combinedGrounding.put("urlContextMetadata",
                            TransportSupport.jsonObjectToImmutableMap(urlContextMetadata));
                }
                if (!combinedGrounding.isEmpty()) {
                    extra.put(Message.AssistantMessage.META_GROUNDING_METADATA,
                            Collections.unmodifiableMap(combinedGrounding));
                }
            }

            if (groundingMetadata != null) {
                JsonNode chunks = groundingMetadata.path("groundingChunks");
                if (chunks.isArray()) {
                    Set<Map<String, Object>> citations = new LinkedHashSet<>();
                    for (JsonNode chunk : chunks) {
                        JsonNode web = chunk.path("web");
                        if (web.isObject()) {
                            String uri = web.path("uri").asText(null);
                            String title = web.path("title").asText(null);
                            if ((uri != null && !uri.isBlank()) || (title != null && !title.isBlank())) {
                                Map<String, Object> cit = new LinkedHashMap<>();
                                cit.put("type", "grounding_chunk");
                                if (uri != null && !uri.isBlank()) {
                                    cit.put("url", uri);
                                }
                                if (title != null && !title.isBlank()) {
                                    cit.put("title", title);
                                }
                                citations.add(Collections.unmodifiableMap(cit));
                            }
                        }
                    }
                    if (!citations.isEmpty()) {
                        extra.put(Message.AssistantMessage.META_CITATIONS, List.copyOf(citations));
                    }
                }
            }

            if (!serverToolResults.isEmpty()) {
                extra.put(Message.AssistantMessage.META_SERVER_TOOL_RESULTS, List.copyOf(serverToolResults));
            }
            return extra.isEmpty() ? Map.of() : Collections.unmodifiableMap(extra);
        }
    }
}
