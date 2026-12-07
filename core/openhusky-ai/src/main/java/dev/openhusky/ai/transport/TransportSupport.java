package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.ContextOverflowDetector;
import dev.openhusky.ai.error.HttpErrorClassifier;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private shared HTTP, JSON, and abort-handling utilities for wire transports.
 */
final class TransportSupport {

    private static final int PROMPT_CACHE_KEY_MAX_LENGTH = 64;
    private static final Pattern TRAILING_VERSION_PATTERN =
            Pattern.compile("/v\\d+(?:beta\\d*|alpha\\d*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEADING_VERSION_PATTERN =
            Pattern.compile("^/v\\d+(?:beta\\d*|alpha\\d*)?(?=/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TERMINAL_ENDPOINT_PATTERN =
            Pattern.compile("(?:(?:/chat/completions)|(?:/responses)|(?:/messages)|(?::streamGenerateContent)|(?::generateContent))(?:\\?.*)?$");

    private TransportSupport() {}

    static ObjectMapper mapper() {
        return ProviderConfig.sharedObjectMapper();
    }

    static boolean hasTerminalEndpoint(String url) {
        return url != null && TERMINAL_ENDPOINT_PATTERN.matcher(url).find();
    }

    static String resolveEndpointUrl(ProviderConfig config, String defaultPath) {
        String baseUrl = config.baseUrl();
        String explicitPath = config.endpointPath();
        if (explicitPath != null && !explicitPath.isEmpty()) {
            String normalized = explicitPath.startsWith("/") ? explicitPath : "/" + explicitPath;
            if (baseUrl.endsWith(normalized)) {
                return baseUrl;
            }
            return baseUrl + normalized;
        }
        if (hasTerminalEndpoint(baseUrl)) {
            return baseUrl;
        }
        String path = defaultPath.startsWith("/") ? defaultPath : "/" + defaultPath;
        if (TRAILING_VERSION_PATTERN.matcher(baseUrl).find()) {
            Matcher leading = LEADING_VERSION_PATTERN.matcher(path);
            if (leading.find()) {
                String remainder = path.substring(leading.end());
                if (!remainder.isEmpty()) {
                    path = remainder.startsWith("/") ? remainder : "/" + remainder;
                }
            }
        }
        return baseUrl + path;
    }

    static String clampPromptCacheKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        if (key.length() <= PROMPT_CACHE_KEY_MAX_LENGTH) {
            return key;
        }
        int end = Character.isHighSurrogate(key.charAt(PROMPT_CACHE_KEY_MAX_LENGTH - 1))
                ? PROMPT_CACHE_KEY_MAX_LENGTH - 1
                : PROMPT_CACHE_KEY_MAX_LENGTH;
        return key.substring(0, end);
    }

    static String imageUrl(ContentBlock.ImageBlock image) {
        if (image.url() != null && !image.url().isBlank()) {
            return image.url();
        }
        return "data:" + image.mediaType() + ";base64," + image.base64Data();
    }

    static void mergeExtraOptions(ObjectNode root, Map<String, Object> extraOptions) {
        if (extraOptions == null || extraOptions.isEmpty()) {
            return;
        }
        ObjectMapper mapper = mapper();
        for (Map.Entry<String, Object> entry : extraOptions.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            if ("model".equals(key) || "messages".equals(key) || "stream".equals(key)) {
                continue;
            }
            root.set(key, mapper.valueToTree(entry.getValue()));
        }
    }

    static Map<String, Object> assistantMetadata(String providerId, ModelSpec model) {
        return Map.of(
                "provider", providerId,
                "model", model.id(),
                "protocol", model.protocol().name()
        );
    }

    static String collectSystemPrompt(String topSystemPrompt, List<Message> messages) {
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

    static JsonNode parseJsonObjectOrEmpty(String json) {
        ObjectMapper mapper = mapper();
        if (json == null || json.isBlank()) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode parsed = mapper.readTree(json);
            return parsed != null && parsed.isObject() ? parsed : mapper.createObjectNode();
        } catch (IOException ignored) {
            return mapper.createObjectNode();
        }
    }

    static Map<String, String> bearerAuthHeaders(ProviderConfig config) {
        if (config.apiKey().isBlank()) {
            return Map.of();
        }
        return Map.of("Authorization", "Bearer " + config.apiKey());
    }

    static JsonNode parseSseJson(String providerId, String data, String protocolLabel) {
        try {
            return mapper().readTree(data);
        } catch (IOException e) {
            String prefix = (protocolLabel == null || protocolLabel.isBlank())
                    ? "Invalid SSE JSON"
                    : "Invalid " + protocolLabel + " SSE JSON";
            throw new TransientLlmException(prefix + ": " + e.getMessage(), providerId, 0, data, e);
        }
    }

    static ChatResponse finalizeChatResponse(
            String providerId,
            ModelSpec model,
            String responseModelId,
            List<ContentBlock> blocks,
            StopReason stopReason,
            TokenUsage usage,
            String rawBody
    ) {
        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, assistantMetadata(providerId, model));
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, responseModelId);
        if (ContextOverflowDetector.isSilentOverflow(response, model.contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage (" + usage.inputTokens() + " + "
                            + usage.cacheReadTokens() + " > " + model.contextWindow() + ")",
                    providerId, 400, rawBody == null ? "" : rawBody);
        }
        return response;
    }

    static String sanitizeSchemaName(String name) {
        if (name == null || name.isBlank()) {
            return "response";
        }
        StringBuilder sb = new StringBuilder(Math.min(name.length(), 64));
        for (int i = 0; i < name.length() && sb.length() < 64; i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String sanitized = sb.toString();
        return sanitized.isBlank() ? "response" : sanitized;
    }

    static String appendSystemInstruction(String existing, String instruction) {
        if (instruction == null || instruction.isBlank()) {
            return existing == null ? "" : existing;
        }
        if (existing == null || existing.isBlank()) {
            return instruction;
        }
        return existing + "\n\n" + instruction;
    }

    static String jsonObjectInstruction() {
        return "Respond ONLY with a valid JSON object. Do not include markdown fences or commentary.";
    }

    static String jsonSchemaInstruction(ResponseFormat.JsonSchema schema) {
        StringBuilder sb = new StringBuilder("Respond ONLY with valid JSON");
        if (!schema.description().isEmpty()) {
            sb.append(" (").append(schema.description()).append(')');
        }
        sb.append(" matching this JSON Schema (no markdown fences or commentary):\n");
        sb.append(schema.schemaJson());
        return sb.toString();
    }

    static void executeSse(
            ProviderConfig config,
            String endpointUrl,
            Map<String, String> protocolHeaders,
            Map<String, String> extraHeaders,
            ObjectNode payload,
            AbortSignal signal,
            Consumer<SseReader.SseEvent> eventConsumer
    ) {
        executeRequest(config, endpointUrl, "text/event-stream", protocolHeaders, extraHeaders, payload, signal,
                body -> SseReader.read(body, signal, eventConsumer));
    }

    static JsonNode executeJson(
            ProviderConfig config,
            String endpointUrl,
            Map<String, String> protocolHeaders,
            Map<String, String> extraHeaders,
            ObjectNode payload,
            AbortSignal signal
    ) {
        final JsonNode[] holder = new JsonNode[1];
        executeRequest(config, endpointUrl, "application/json", protocolHeaders, extraHeaders, payload, signal,
                body -> {
                    byte[] raw = body.readAllBytes();
                    signal.throwIfAborted();
                    holder[0] = mapper().readTree(raw);
                });
        return holder[0];
    }

    @FunctionalInterface
    private interface BodyConsumer {
        void accept(InputStream body) throws IOException;
    }

    private static void executeRequest(
            ProviderConfig config,
            String endpointUrl,
            String acceptHeader,
            Map<String, String> protocolHeaders,
            Map<String, String> extraHeaders,
            ObjectNode payload,
            AbortSignal signal,
            BodyConsumer bodyConsumer
    ) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        byte[] requestBytes;
        try {
            requestBytes = mapper().writeValueAsBytes(payload);
        } catch (IOException e) {
            throw new InvalidRequestException("Failed to serialize request JSON: " + e.getMessage(),
                    config.providerId(), 0, null, e);
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(endpointUrl))
                .timeout(config.readTimeout())
                .POST(HttpRequest.BodyPublishers.ofByteArray(requestBytes));

        Map<String, String> mergedHeaders = mergeHeaders(acceptHeader, protocolHeaders, config.defaultHeaders(), extraHeaders);
        for (Map.Entry<String, String> entry : mergedHeaders.entrySet()) {
            reqBuilder.header(entry.getKey(), entry.getValue());
        }

        HttpClient client = config.effectiveHttpClient();
        AtomicReference<InputStream> streamRef = new AtomicReference<>();
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());

        AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
            future.cancel(true);
            closeQuietly(streamRef.get());
        });

        try {
            HttpResponse<InputStream> response;
            try {
                response = future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                throw new AbortSignal.AbortedException("Interrupted");
            } catch (CancellationException e) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                throw new TransientLlmException("Request cancelled", config.providerId(), 0, null, e);
            } catch (ExecutionException e) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof HttpTimeoutException) {
                    throw new TransientLlmException("HTTP timeout: " + cause.getMessage(),
                            config.providerId(), 408, null, cause);
                }
                if (cause instanceof IOException) {
                    throw new TransientLlmException("HTTP I/O error: " + cause.getMessage(),
                            config.providerId(), 0, null, cause);
                }
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new TransientLlmException("HTTP request failed: " + cause.getMessage(),
                        config.providerId(), 0, null, cause);
            }

            InputStream body = response.body();
            streamRef.set(body);
            if (effectiveSignal.isAborted()) {
                closeQuietly(body);
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }

            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                String errorBody = "";
                if (body != null) {
                    try (InputStream errIn = body) {
                        errorBody = new String(errIn.readAllBytes(), StandardCharsets.UTF_8);
                    } catch (IOException ignored) {
                        // Best-effort read of error body.
                    }
                }
                throw HttpErrorClassifier.classifyHeaders(config.providerId(), status, errorBody, response.headers());
            }

            if (body == null) {
                throw new TransientLlmException("Empty response body", config.providerId(), status, null, null);
            }

            try (InputStream in = body) {
                bodyConsumer.accept(in);
            } catch (AbortSignal.AbortedException aborted) {
                throw aborted;
            } catch (IOException ioEx) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                throw new TransientLlmException("Stream read failed: " + ioEx.getMessage(),
                        config.providerId(), status, null, ioEx);
            }
        } finally {
            closeQuietly(abortReg);
        }
    }

    static LlmException classifyStreamError(String providerId, String code, String type, String message, String rawJson) {
        String combined = (code != null && !code.isEmpty() ? code + ": " : "")
                + (type != null && !type.isEmpty() ? type + ": " : "")
                + (message != null ? message : "");
        if (ContextOverflowDetector.isOverflowMessage(combined) || ContextOverflowDetector.isOverflowMessage(rawJson)) {
            return new ContextOverflowException(combined.isBlank() ? rawJson : combined, providerId, 400, rawJson);
        }
        String lower = (combined + " " + (rawJson != null ? rawJson : "")).toLowerCase();
        if (lower.contains("rate_limit") || lower.contains("rate limit") || lower.contains("too many requests")) {
            return new RateLimitException(combined.isBlank() ? rawJson : combined, providerId, rawJson, null, null);
        }
        if (lower.contains("authentication") || lower.contains("invalid_api_key") || lower.contains("unauthorized")) {
            return new AuthException(combined.isBlank() ? rawJson : combined, providerId, 401, rawJson, null);
        }
        if (lower.contains("overloaded") || lower.contains("api_error") || lower.contains("server_error")
                || lower.contains("internal_error") || lower.contains("temporarily unavailable")) {
            return new TransientLlmException(combined.isBlank() ? rawJson : combined, providerId, 503, rawJson, null);
        }
        return new InvalidRequestException(combined.isBlank() ? rawJson : combined, providerId, 400, rawJson, null);
    }

    private static Map<String, String> mergeHeaders(
            String acceptHeader,
            Map<String, String> protocolHeaders,
            Map<String, String> defaultHeaders,
            Map<String, String> extraHeaders
    ) {
        // Maintain case-insensitive deduplication while preserving latest key casing.
        Map<String, String> keysByLower = new LinkedHashMap<>();
        Map<String, String> valuesByLower = new LinkedHashMap<>();

        putHeader(keysByLower, valuesByLower, "Content-Type", "application/json");
        putHeader(keysByLower, valuesByLower, "Accept", acceptHeader);
        putAllHeaders(keysByLower, valuesByLower, protocolHeaders);
        putAllHeaders(keysByLower, valuesByLower, defaultHeaders);
        putAllHeaders(keysByLower, valuesByLower, extraHeaders);

        Map<String, String> result = new LinkedHashMap<>(valuesByLower.size());
        for (Map.Entry<String, String> entry : keysByLower.entrySet()) {
            result.put(entry.getValue(), valuesByLower.get(entry.getKey()));
        }
        return result;
    }

    private static void putAllHeaders(
            Map<String, String> keysByLower,
            Map<String, String> valuesByLower,
            Map<String, String> source
    ) {
        if (source == null || source.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                putHeader(keysByLower, valuesByLower, entry.getKey(), entry.getValue());
            }
        }
    }

    private static void putHeader(
            Map<String, String> keysByLower,
            Map<String, String> valuesByLower,
            String key,
            String value
    ) {
        String lower = key.toLowerCase();
        keysByLower.put(lower, key);
        valuesByLower.put(lower, value);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }
}
