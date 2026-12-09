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
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.ai.util.UnicodeSanitizer;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private shared HTTP, JSON, and abort-handling utilities for wire transports.
 */
final class TransportSupport {

    private static final int PROMPT_CACHE_KEY_MAX_LENGTH = 64;
    static final int MAX_ERROR_BODY_BYTES = 64 * 1024;
    private static final Duration MAX_ERROR_BODY_READ_TIMEOUT = Duration.ofSeconds(15);
    private static final int ERROR_BODY_BUFFER_SIZE = 4096;
    private static final Pattern TRAILING_VERSION_PATTERN =
            Pattern.compile("/v\\d+(?:beta\\d*|alpha\\d*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEADING_VERSION_PATTERN =
            Pattern.compile("^/v\\d+(?:beta\\d*|alpha\\d*)?(?=/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TERMINAL_ENDPOINT_PATTERN =
            Pattern.compile("(?:(?:/chat/completions)|(?:/responses)|(?:/messages)|(?::streamGenerateContent)|(?::generateContent))(?:\\?.*)?$");

    private static final ScheduledThreadPoolExecutor STREAM_WATCHDOG_SCHEDULER = createWatchdogScheduler();
    private static final ExecutorService STREAM_CLOSE_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-llm-stream-close-");

    private static ScheduledThreadPoolExecutor createWatchdogScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-llm-stream-watchdog");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    static int pendingStreamWatchdogCount() {
        return STREAM_WATCHDOG_SCHEDULER.getQueue().size();
    }

    private enum StreamTimeoutReason {
        IDLE,
        TOTAL
    }

    /**
     * Lock-free activity tracker wrapping an HTTP response stream. Updates {@code lastActivityNanos}
     * via {@link AtomicLong#lazySet(long)} whenever bytes arrive — zero per-chunk timer scheduling
     * and zero per-chunk allocations.
     */
    private static final class ActivityTrackingInputStream extends FilterInputStream {
        private final AtomicLong lastActivityNanos;

        ActivityTrackingInputStream(InputStream in, AtomicLong lastActivityNanos) {
            super(in);
            this.lastActivityNanos = lastActivityNanos;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                lastActivityNanos.lazySet(System.nanoTime());
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                lastActivityNanos.lazySet(System.nanoTime());
            }
            return n;
        }
    }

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

    static String defaultDocumentFilename(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return "document";
        }
        String lower = mediaType.trim().toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi > 0) {
            lower = lower.substring(0, semi).trim();
        }
        return switch (lower) {
            case "application/pdf" -> "document.pdf";
            case "text/plain" -> "document.txt";
            case "text/markdown" -> "document.md";
            case "text/csv" -> "document.csv";
            case "text/html" -> "document.html";
            default -> "document";
        };
    }

    static String effectiveDocumentFilename(ContentBlock.DocumentBlock doc) {
        if (doc.filename() != null && !doc.filename().isBlank()) {
            return UnicodeSanitizer.sanitizeSurrogates(doc.filename());
        }
        return defaultDocumentFilename(doc.mediaType());
    }

    static String inferDocumentMediaType(String uriOrFilename) {
        if (uriOrFilename == null || uriOrFilename.isBlank()) {
            return null;
        }
        String clean = uriOrFilename.trim();
        int q = clean.indexOf('?');
        if (q >= 0) {
            clean = clean.substring(0, q);
        }
        int hash = clean.indexOf('#');
        if (hash >= 0) {
            clean = clean.substring(0, hash);
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lower.endsWith(".txt")) {
            return "text/plain";
        }
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return "text/markdown";
        }
        if (lower.endsWith(".csv")) {
            return "text/csv";
        }
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return "text/html";
        }
        if (lower.endsWith(".json")) {
            return "application/json";
        }
        if (lower.endsWith(".xml")) {
            return "application/xml";
        }
        return null;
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
        if (config.requestAuth() != null || config.apiKey().isBlank()) {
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
        return finalizeChatResponse(
                providerId, model, responseModelId, blocks, stopReason, usage, rawBody, Map.of());
    }

    static ChatResponse finalizeChatResponse(
            String providerId,
            ModelSpec model,
            String responseModelId,
            List<ContentBlock> blocks,
            StopReason stopReason,
            TokenUsage usage,
            String rawBody,
            Map<String, Object> extraMetadata
    ) {
        Map<String, Object> metadata;
        if (extraMetadata == null || extraMetadata.isEmpty()) {
            metadata = assistantMetadata(providerId, model);
        } else {
            Map<String, Object> merged = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : extraMetadata.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
            // Always preserve core routing metadata so MessageTransformer invariants remain intact.
            merged.putAll(assistantMetadata(providerId, model));
            metadata = Collections.unmodifiableMap(merged);
        }
        Message.AssistantMessage assistant = new Message.AssistantMessage(
                blocks, stopReason, usage, metadata);
        ChatResponse response = new ChatResponse(assistant, stopReason, usage, responseModelId);
        if (ContextOverflowDetector.isSilentOverflow(response, model.contextWindow())) {
            throw new ContextOverflowException(
                    "Context overflow detected via token usage (" + usage.inputTokens() + " + "
                            + usage.cacheReadTokens() + " > " + model.contextWindow() + ")",
                    providerId, 400, rawBody == null ? "" : rawBody);
        }
        return response;
    }

    static Object jsonNodeToImmutableJava(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                Object converted = jsonNodeToImmutableJava(entry.getValue());
                if (converted != null) {
                    map.put(entry.getKey(), converted);
                }
            }
            return Collections.unmodifiableMap(map);
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>(node.size());
            for (JsonNode elem : node) {
                Object converted = jsonNodeToImmutableJava(elem);
                if (converted != null) {
                    list.add(converted);
                }
            }
            return List.copyOf(list);
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            if (node.canConvertToInt()) {
                return node.asInt();
            }
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        return node.asText();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> jsonObjectToImmutableMap(JsonNode node) {
        Object converted = jsonNodeToImmutableJava(node);
        if (converted instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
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
            Supplier<ObjectNode> payloadSupplier,
            AbortSignal signal,
            Consumer<SseReader.SseEvent> eventConsumer
    ) {
        executeRequest(config, endpointUrl, "text/event-stream", protocolHeaders, extraHeaders, payloadSupplier, signal,
                body -> SseReader.read(body, signal, eventConsumer));
    }

    static JsonNode executeJson(
            ProviderConfig config,
            String endpointUrl,
            Map<String, String> protocolHeaders,
            Map<String, String> extraHeaders,
            Supplier<ObjectNode> payloadSupplier,
            AbortSignal signal
    ) {
        final JsonNode[] holder = new JsonNode[1];
        executeRequest(config, endpointUrl, "application/json", protocolHeaders, extraHeaders, payloadSupplier, signal,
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

    /**
     * Isolates JSON AST construction, UTF-8 serialization, and request dispatch inside a short
     * stack frame so multi-MB {@link ObjectNode} and {@code byte[]} payloads become eligible for
     * Young GC as soon as the HTTP request has been dispatched, before response streaming runs.
     */
    private static CompletableFuture<HttpResponse<InputStream>> dispatchRequest(
            ProviderConfig config,
            String endpointUrl,
            String acceptHeader,
            Map<String, String> protocolHeaders,
            Map<String, String> extraHeaders,
            Supplier<ObjectNode> payloadSupplier
    ) {
        ObjectNode payload = payloadSupplier.get();
        byte[] requestBytes;
        try {
            requestBytes = mapper().writeValueAsBytes(payload);
        } catch (IOException e) {
            throw new InvalidRequestException("Failed to serialize request JSON: " + e.getMessage(),
                    config.providerId(), 0, null, e);
        }

        URI uri = URI.create(endpointUrl);
        Map<String, String> authHeaders = resolveRequestAuthHeaders(config, uri, requestBytes);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(config.readTimeout())
                .POST(HttpRequest.BodyPublishers.ofByteArray(requestBytes));

        Map<String, String> mergedHeaders = mergeHeaders(
                acceptHeader, protocolHeaders, config.defaultHeaders(), authHeaders, extraHeaders);
        for (Map.Entry<String, String> entry : mergedHeaders.entrySet()) {
            reqBuilder.header(entry.getKey(), entry.getValue());
        }

        HttpClient client = config.effectiveHttpClient();
        return client.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private static Map<String, String> resolveRequestAuthHeaders(
            ProviderConfig config,
            URI uri,
            byte[] requestBytes
    ) {
        RequestAuth requestAuth = config.requestAuth();
        if (requestAuth == null) {
            return Map.of();
        }
        try {
            Map<String, String> headers = requestAuth.headers(
                    new RequestAuth.RequestContext(config.providerId(), "POST", uri, requestBytes));
            return (headers == null || headers.isEmpty()) ? Map.of() : headers;
        } catch (AbortSignal.AbortedException | LlmException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AuthException(
                    "RequestAuth failed for provider '" + config.providerId() + "': " + ex.getClass().getSimpleName(),
                    config.providerId(), 401, null, ex);
        }
    }

    private static void executeRequest(
            ProviderConfig config,
            String endpointUrl,
            String acceptHeader,
            Map<String, String> protocolHeaders,
            Map<String, String> extraHeaders,
            Supplier<ObjectNode> payloadSupplier,
            AbortSignal signal,
            BodyConsumer bodyConsumer
    ) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        AtomicReference<InputStream> streamRef = new AtomicReference<>();
        AtomicReference<CompletableFuture<HttpResponse<InputStream>>> futureRef = new AtomicReference<>(
                dispatchRequest(config, endpointUrl, acceptHeader, protocolHeaders, extraHeaders, payloadSupplier));
        // Drop reference to payloadSupplier (and any captured request data) before awaiting/streaming.
        payloadSupplier = null;

        AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
            CompletableFuture<HttpResponse<InputStream>> pending = futureRef.get();
            if (pending != null) {
                pending.cancel(true);
            }
            closeQuietly(streamRef.get());
        });

        AtomicBoolean streamFinished = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> watchdogFuture = new AtomicReference<>();

        try {
            HttpResponse<InputStream> response;
            try {
                response = futureRef.get().get();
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
            } finally {
                // Release CompletableFuture -> HttpResponseImpl -> HttpRequestImpl -> byte[] requestBytes
                // before SSE reading begins so multi-MB serialized payloads are eligible for Young GC.
                futureRef.set(null);
            }

            InputStream body = response.body();
            streamRef.set(body);
            if (effectiveSignal.isAborted()) {
                closeQuietly(body);
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }

            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                String errorBody = readErrorBodyBounded(body, config, effectiveSignal, streamFinished, watchdogFuture);
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                throw HttpErrorClassifier.classifyHeaders(config.providerId(), status, errorBody, response.headers());
            }
            // Drop HttpResponseImpl reference before streaming so its initialRequest/ByteArrayPublisher can be GC'd.
            response = null;

            if (body == null) {
                throw new TransientLlmException("Empty response body", config.providerId(), status, null, null);
            }

            long idleTimeoutNanos = toPositiveNanos(config.streamIdleTimeout());
            long totalTimeoutNanos = toPositiveNanos(config.streamTotalTimeout());
            AtomicReference<StreamTimeoutReason> timeoutReason = new AtomicReference<>();
            InputStream effectiveBody = body;

            if (idleTimeoutNanos > 0L || totalTimeoutNanos > 0L) {
                long streamStartNanos = System.nanoTime();
                AtomicLong lastActivityNanos = new AtomicLong(streamStartNanos);
                effectiveBody = new ActivityTrackingInputStream(body, lastActivityNanos);
                scheduleStreamWatchdog(
                        body,
                        streamStartNanos,
                        lastActivityNanos,
                        idleTimeoutNanos,
                        totalTimeoutNanos,
                        effectiveSignal,
                        streamFinished,
                        timeoutReason,
                        watchdogFuture);
            }

            try (InputStream in = effectiveBody) {
                bodyConsumer.accept(in);
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                StreamTimeoutReason timedOut = timeoutReason.get();
                if (timedOut != null) {
                    throw buildStreamTimeoutException(config, timedOut, null);
                }
            } catch (AbortSignal.AbortedException aborted) {
                throw aborted;
            } catch (IOException ioEx) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                StreamTimeoutReason timedOut = timeoutReason.get();
                if (timedOut != null) {
                    throw buildStreamTimeoutException(config, timedOut, ioEx);
                }
                throw new TransientLlmException("Stream read failed: " + ioEx.getMessage(),
                        config.providerId(), status, null, ioEx);
            }
        } finally {
            streamFinished.set(true);
            cancelWatchdog(watchdogFuture);
            closeQuietly(abortReg);
        }
    }

    static Duration computeErrorBodyReadTimeout(ProviderConfig config) {
        Duration timeout = MAX_ERROR_BODY_READ_TIMEOUT;
        timeout = minPositiveDuration(timeout, config.readTimeout());
        timeout = minPositiveDuration(timeout, config.streamIdleTimeout());
        timeout = minPositiveDuration(timeout, config.streamTotalTimeout());
        return timeout;
    }

    private static Duration minPositiveDuration(Duration current, Duration candidate) {
        if (candidate == null || candidate.isZero() || candidate.isNegative()) {
            return current;
        }
        return candidate.compareTo(current) < 0 ? candidate : current;
    }

    private static String readErrorBodyBounded(
            InputStream body,
            ProviderConfig config,
            AbortSignal effectiveSignal,
            AtomicBoolean streamFinished,
            AtomicReference<ScheduledFuture<?>> watchdogFuture
    ) {
        if (effectiveSignal.isAborted()) {
            closeQuietly(body);
            throw new AbortSignal.AbortedException(effectiveSignal.reason());
        }
        if (body == null) {
            return "";
        }

        Duration timeout = computeErrorBodyReadTimeout(config);
        long timeoutNanos = Math.max(1L, timeout.toNanos());
        AtomicBoolean readDone = new AtomicBoolean(false);
        ScheduledFuture<?> sf = STREAM_WATCHDOG_SCHEDULER.schedule(() -> {
            if (readDone.get() || streamFinished.get() || effectiveSignal.isAborted()) {
                return;
            }
            STREAM_CLOSE_EXECUTOR.execute(() -> closeQuietly(body));
        }, timeoutNanos, TimeUnit.NANOSECONDS);
        watchdogFuture.set(sf);
        if (streamFinished.get() || effectiveSignal.isAborted()) {
            cancelWatchdog(watchdogFuture);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(ERROR_BODY_BUFFER_SIZE, MAX_ERROR_BODY_BYTES));
        byte[] buf = new byte[ERROR_BODY_BUFFER_SIZE];
        try (InputStream errIn = body) {
            int remaining = MAX_ERROR_BODY_BYTES;
            while (remaining > 0) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                int toRead = Math.min(buf.length, remaining);
                int n = errIn.read(buf, 0, toRead);
                if (n == -1) {
                    break;
                }
                if (n > 0) {
                    out.write(buf, 0, n);
                    remaining -= n;
                }
            }
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (IOException ignored) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            // Best-effort read of error body; preserve any partial UTF-8 bytes captured so far.
        } finally {
            readDone.set(true);
            cancelWatchdog(watchdogFuture);
        }

        if (effectiveSignal.isAborted()) {
            throw new AbortSignal.AbortedException(effectiveSignal.reason());
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static long toPositiveNanos(Duration duration) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            return 0L;
        }
        return duration.toNanos();
    }

    private static void scheduleStreamWatchdog(
            InputStream rawBody,
            long streamStartNanos,
            AtomicLong lastActivityNanos,
            long idleTimeoutNanos,
            long totalTimeoutNanos,
            AbortSignal effectiveSignal,
            AtomicBoolean streamFinished,
            AtomicReference<StreamTimeoutReason> timeoutReason,
            AtomicReference<ScheduledFuture<?>> watchdogFuture
    ) {
        Runnable[] taskHolder = new Runnable[1];
        taskHolder[0] = () -> {
            if (streamFinished.get() || effectiveSignal.isAborted()) {
                return;
            }
            long now = System.nanoTime();
            long remainingTotal = totalTimeoutNanos > 0L
                    ? (streamStartNanos + totalTimeoutNanos) - now
                    : Long.MAX_VALUE;
            long remainingIdle = idleTimeoutNanos > 0L
                    ? (lastActivityNanos.get() + idleTimeoutNanos) - now
                    : Long.MAX_VALUE;

            if (remainingTotal <= 0L) {
                if (timeoutReason.compareAndSet(null, StreamTimeoutReason.TOTAL)) {
                    STREAM_CLOSE_EXECUTOR.execute(() -> closeQuietly(rawBody));
                }
                return;
            }
            if (remainingIdle <= 0L) {
                if (timeoutReason.compareAndSet(null, StreamTimeoutReason.IDLE)) {
                    STREAM_CLOSE_EXECUTOR.execute(() -> closeQuietly(rawBody));
                }
                return;
            }

            long nextDelayNanos = Math.max(1L, Math.min(remainingIdle, remainingTotal));
            ScheduledFuture<?> next = STREAM_WATCHDOG_SCHEDULER.schedule(
                    taskHolder[0], nextDelayNanos, TimeUnit.NANOSECONDS);
            watchdogFuture.set(next);
            if (streamFinished.get() || effectiveSignal.isAborted()) {
                cancelWatchdog(watchdogFuture);
            }
        };

        long initialDelayNanos = Math.min(
                idleTimeoutNanos > 0L ? idleTimeoutNanos : Long.MAX_VALUE,
                totalTimeoutNanos > 0L ? totalTimeoutNanos : Long.MAX_VALUE);
        ScheduledFuture<?> initial = STREAM_WATCHDOG_SCHEDULER.schedule(
                taskHolder[0], Math.max(1L, initialDelayNanos), TimeUnit.NANOSECONDS);
        watchdogFuture.set(initial);
        if (streamFinished.get() || effectiveSignal.isAborted()) {
            cancelWatchdog(watchdogFuture);
        }
    }

    private static void cancelWatchdog(AtomicReference<ScheduledFuture<?>> watchdogFuture) {
        ScheduledFuture<?> sf = watchdogFuture.getAndSet(null);
        if (sf != null) {
            sf.cancel(false);
        }
    }

    private static TransientLlmException buildStreamTimeoutException(
            ProviderConfig config,
            StreamTimeoutReason reason,
            Throwable cause
    ) {
        String message = reason == StreamTimeoutReason.TOTAL
                ? "LLM stream total duration timeout exceeded (" + config.streamTotalTimeout() + ")"
                : "LLM stream idle timeout exceeded (" + config.streamIdleTimeout() + " without data)";
        return new TransientLlmException(message, config.providerId(), 408, null, cause);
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
            Map<String, String> authHeaders,
            Map<String, String> extraHeaders
    ) {
        // Maintain case-insensitive deduplication while preserving latest key casing.
        // Precedence (lowest -> highest): Defaults < protocolHeaders < defaultHeaders < requestAuth < extraHeaders.
        Map<String, String> keysByLower = new LinkedHashMap<>();
        Map<String, String> valuesByLower = new LinkedHashMap<>();

        putHeader(keysByLower, valuesByLower, "Content-Type", "application/json");
        putHeader(keysByLower, valuesByLower, "Accept", acceptHeader);
        putAllHeaders(keysByLower, valuesByLower, protocolHeaders);
        putAllHeaders(keysByLower, valuesByLower, defaultHeaders);
        putAllHeaders(keysByLower, valuesByLower, authHeaders);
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
