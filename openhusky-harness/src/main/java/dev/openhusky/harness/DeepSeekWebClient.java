package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Abortable HTTP transport, virtual-thread-safe sliding-window rate limiter,
 * parallel multi-query fan-out, and API-key redaction for {@link DeepSeekWebTools}.
 */
final class DeepSeekWebClient {

    static final Duration SEARCH_TIMEOUT = Duration.ofSeconds(30);
    static final Duration FETCH_TIMEOUT = Duration.ofSeconds(30);
    static final Duration BALANCE_TIMEOUT = Duration.ofSeconds(10);
    static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private static final String USER_AGENT = "openhusky-harness/0.1.0";

    private final String apiKey;
    private final String baseUrl;
    private final URI parsedBaseUri;
    private final HttpClient httpClient;
    private final int requestsPerSecond;
    private final ReentrantLock rateLimitLock = new ReentrantLock();
    private final Deque<Long> searchStartNanos = new ArrayDeque<>();

    DeepSeekWebClient(
            String apiKey,
            String baseUrl,
            HttpClient httpClient,
            int requestsPerSecond
    ) {
        this.apiKey = nonBlank(apiKey);
        String resolvedBase = nonBlank(baseUrl);
        this.baseUrl = trimTrailingSlashes(resolvedBase != null ? resolvedBase : DeepSeekWebTools.DEFAULT_BASE_URL);
        this.parsedBaseUri = tryParseHttpUri(this.baseUrl);
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.requestsPerSecond = Math.max(1, requestsPerSecond);
    }

    static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    boolean hasApiKey() {
        return apiKey != null;
    }

    String rawApiKey() {
        return apiKey;
    }

    String baseUrl() {
        return baseUrl;
    }

    boolean hasValidEndpoint() {
        return apiKey != null && parsedBaseUri != null;
    }

    DeepSeekWebTools.BalanceResult fetchBalance() {
        URI balanceUri = deriveBalanceUri(parsedBaseUri);
        HttpRequest request = HttpRequest.newBuilder(balanceUri)
                .timeout(BALANCE_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                return new DeepSeekWebTools.BalanceResult(
                        true, false, List.of(), "DeepSeek balance request rejected redirect (HTTP " + status + ")");
            }
            if (status < 200 || status >= 300) {
                return new DeepSeekWebTools.BalanceResult(
                        true, false, List.of(), extractHttpErrorMessage("DeepSeek balance error", status, response.body()));
            }
            JsonNode root = MAPPER.readTree(response.body());
            if (root == null || !root.isObject()) {
                return new DeepSeekWebTools.BalanceResult(
                        true, false, List.of(), "DeepSeek balance returned an invalid response body");
            }
            boolean available = root.has("is_available")
                    ? root.path("is_available").asBoolean(false)
                    : root.path("available").asBoolean(false);
            JsonNode infos = root.has("balance_infos") ? root.get("balance_infos") : root.get("balances");
            List<DeepSeekWebTools.BalanceEntry> entries = new ArrayList<>();
            if (infos != null && infos.isArray()) {
                for (JsonNode item : infos) {
                    if (!item.isObject()) {
                        continue;
                    }
                    String currency = DeepSeekSearchCodec.firstNonBlankText(item, "currency");
                    String total = DeepSeekSearchCodec.firstNonBlankText(item, "total_balance", "totalBalance");
                    String granted = DeepSeekSearchCodec.firstNonBlankText(item, "granted_balance", "grantedBalance");
                    String toppedUp = DeepSeekSearchCodec.firstNonBlankText(item, "topped_up_balance", "toppedUpBalance");
                    entries.add(new DeepSeekWebTools.BalanceEntry(
                            currency != null ? currency : "UNKNOWN",
                            total != null ? total : "0.00",
                            granted != null ? granted : "0.00",
                            toppedUp != null ? toppedUp : "0.00"
                    ));
                }
            }
            return new DeepSeekWebTools.BalanceResult(true, available, entries, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DeepSeekWebTools.BalanceResult(true, false, List.of(), "Balance request interrupted");
        } catch (Exception e) {
            return new DeepSeekWebTools.BalanceResult(
                    true, false, List.of(), sanitizeErrorMessage("DeepSeek balance request failed: " + e.getMessage()));
        }
    }

    DeepSeekSearchCodec.SingleSearchResult runSearchQueries(
            List<String> queries,
            String oriQuestion,
            AbortSignal parentSignal
    ) throws Exception {
        if (queries.size() == 1) {
            return executeSingleSearch(queries.get(0), oriQuestion, parentSignal);
        }

        DeepSeekSearchCodec.SingleSearchResult[] perQuery = new DeepSeekSearchCodec.SingleSearchResult[queries.size()];
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();

        try (AbortSignal.Controller batchController = AbortSignal.createLinked(parentSignal)) {
            ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                AbortSignal batchSignal = batchController.signal();
                List<Future<?>> futures = new ArrayList<>(queries.size());
                for (int i = 0; i < queries.size(); i++) {
                    final int index = i;
                    final String query = queries.get(i);
                    futures.add(executor.submit(() -> {
                        try {
                            perQuery[index] = executeSingleSearch(query, oriQuestion, batchSignal);
                        } catch (Throwable t) {
                            firstFailure.compareAndSet(null, t);
                            batchController.abort("Sibling web_search query failed");
                        }
                    }));
                }
                for (Future<?> future : futures) {
                    try {
                        future.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        batchController.abort("Interrupted");
                        parentSignal.throwIfAborted();
                        throw e;
                    } catch (ExecutionException e) {
                        firstFailure.compareAndSet(null, e.getCause());
                        batchController.abort("Sibling web_search query failed");
                    }
                }
            } finally {
                HuskyExecutors.close(executor);
            }
        }

        parentSignal.throwIfAborted();
        Throwable failure = firstFailure.get();
        if (failure != null) {
            if (failure instanceof AbortSignal.AbortedException ae) {
                throw ae;
            }
            if (failure instanceof Exception ex) {
                throw ex;
            }
            throw new IllegalStateException(failure.getMessage(), failure);
        }

        return DeepSeekSearchCodec.mergeSearchResults(queries, List.of(perQuery), DeepSeekWebTools.MAX_SEARCH_RESULTS);
    }

    private DeepSeekSearchCodec.SingleSearchResult executeSingleSearch(
            String query,
            String oriQuestion,
            AbortSignal signal
    ) throws Exception {
        waitForRequestSlot(signal);
        signal.throwIfAborted();

        ObjectNode body = MAPPER.createObjectNode();
        body.put("query", query);
        body.put("count", DeepSeekWebTools.DEFAULT_SEARCH_COUNT);
        body.put("need_content", false);
        if (oriQuestion != null && !oriQuestion.isEmpty()) {
            body.put("ori_question", oriQuestion);
        }

        JsonNode payload = dispatchPost("/search", body, SEARCH_TIMEOUT, signal);
        return DeepSeekSearchCodec.parseSearchResponse(payload);
    }

    JsonNode dispatchPost(
            String path,
            ObjectNode body,
            Duration timeout,
            AbortSignal signal
    ) throws Exception {
        signal.throwIfAborted();
        URI endpoint = URI.create(baseUrl + path);
        String jsonBody = MAPPER.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        CompletableFuture<HttpResponse<String>> future =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        AutoCloseable abortReg = signal.onAbort(() -> future.cancel(true));
        HttpResponse<String> response;
        try {
            response = future.get();
        } catch (CancellationException e) {
            signal.throwIfAborted();
            throw new IllegalStateException("DeepSeek web request cancelled", e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            signal.throwIfAborted();
            throw e;
        } catch (ExecutionException e) {
            signal.throwIfAborted();
            Throwable cause = e.getCause();
            String msg = cause != null && cause.getMessage() != null ? cause.getMessage() : String.valueOf(cause);
            throw new IllegalStateException("DeepSeek web request failed: " + sanitizeErrorMessage(msg), cause);
        } finally {
            try {
                abortReg.close();
            } catch (Exception ignored) {
                // Best-effort abort listener detach
            }
        }

        signal.throwIfAborted();
        int status = response.statusCode();
        if (status >= 300 && status < 400) {
            throw new IllegalStateException("DeepSeek web request rejected HTTP redirect (HTTP " + status + ")");
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException(extractHttpErrorMessage("DeepSeek API error", status, response.body()));
        }

        try {
            JsonNode parsed = MAPPER.readTree(response.body());
            signal.throwIfAborted();
            return parsed;
        } catch (AbortSignal.AbortedException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("DeepSeek returned an unprocessable response body", e);
        }
    }

    private void waitForRequestSlot(AbortSignal signal) {
        long windowNanos = 1_000_000_000L;
        while (true) {
            signal.throwIfAborted();
            long waitMs;
            rateLimitLock.lock();
            try {
                long now = System.nanoTime();
                while (!searchStartNanos.isEmpty() && (now - searchStartNanos.peekFirst()) >= windowNanos) {
                    searchStartNanos.removeFirst();
                }
                if (searchStartNanos.size() < requestsPerSecond) {
                    searchStartNanos.addLast(now);
                    return;
                }
                long oldest = searchStartNanos.peekFirst();
                long remainingNanos = (oldest + windowNanos) - now;
                waitMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
            } finally {
                rateLimitLock.unlock();
            }
            sleepAbortable(Math.min(waitMs, 50L), signal);
        }
    }

    private static void sleepAbortable(long ms, AbortSignal signal) {
        if (ms <= 0) {
            return;
        }
        signal.throwIfAborted();
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            signal.throwIfAborted();
        }
        signal.throwIfAborted();
    }

    String sanitizeErrorMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "DeepSeek web request failed";
        }
        if (apiKey != null && raw.contains(apiKey)) {
            return raw.replace(apiKey, "[REDACTED]");
        }
        return raw;
    }

    private String extractHttpErrorMessage(String prefix, int status, String body) {
        String base = prefix + " (HTTP " + status + ")";
        if (body == null || body.isBlank()) {
            return base;
        }
        try {
            JsonNode parsed = MAPPER.readTree(body);
            if (parsed != null && parsed.isObject()) {
                String detail = null;
                JsonNode errNode = parsed.get("error");
                if (errNode != null && errNode.isTextual()) {
                    detail = errNode.asText();
                } else if (errNode != null && errNode.isObject()
                        && errNode.has("message") && errNode.get("message").isTextual()) {
                    detail = errNode.get("message").asText();
                } else if (parsed.has("message") && parsed.get("message").isTextual()) {
                    detail = parsed.get("message").asText();
                }
                if (detail != null && !detail.isBlank()) {
                    return sanitizeErrorMessage(base + ": " + detail);
                }
            }
        } catch (Exception ignored) {
            // Non-JSON gateway error body
        }
        return base;
    }

    private static URI deriveBalanceUri(URI baseUri) {
        StringBuilder sb = new StringBuilder();
        sb.append(baseUri.getScheme().toLowerCase(Locale.ROOT))
                .append("://")
                .append(baseUri.getHost());
        if (baseUri.getPort() > 0) {
            sb.append(':').append(baseUri.getPort());
        }
        sb.append("/user/balance");
        return URI.create(sb.toString());
    }

    private static URI tryParseHttpUri(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(raw);
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return uri;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String trimTrailingSlashes(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    private static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
