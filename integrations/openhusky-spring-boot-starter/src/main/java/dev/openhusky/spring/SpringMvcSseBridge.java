package dev.openhusky.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Package-private Spring MVC {@link SseEmitter} lifecycle bridge shared by
 * {@link OpenHuskyAgUiMvcController} and {@link OpenHuskyA2aMvcController}.
 *
 * <p>Coordinates {@link ReentrantLock}-guarded SSE writes, non-blocking activity-suppressed
 * periodic keepalive heartbeats offloaded from the scheduler thread, bounded
 * {@link CompletableFuture}&lt;{@link EarlyJsonResponse}&gt; startup handshakes with HTTP 504
 * timeout protection, bounded HTTP request body reading (HTTP 413), and configurable
 * {@code DETACH} vs {@code ABORT} client disconnect handling without depending on optional
 * protocol modules ({@code openhusky-agui} or {@code openhusky-a2a}).</p>
 */
final class SpringMvcSseBridge {

    private static final Logger log = LoggerFactory.getLogger(SpringMvcSseBridge.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ScheduledThreadPoolExecutor HEARTBEAT_SCHEDULER = createHeartbeatScheduler();
    private static final ExecutorService HEARTBEAT_WRITER =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-spring-sse-hb-writer-");

    private static ScheduledThreadPoolExecutor createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "openhusky-spring-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    static final class RequestBodyTooLargeException extends RuntimeException {
        private final int maxBytes;

        RequestBodyTooLargeException(int maxBytes) {
            super("Request body exceeds maximum size of " + maxBytes + " bytes");
            this.maxBytes = maxBytes;
        }

        int maxBytes() {
            return maxBytes;
        }
    }

    private final String logId;
    private final String disconnectLabel;
    private final Duration heartbeatInterval;
    private final boolean abortOnDisconnect;
    private final boolean heartbeatRequiresFirstEvent;
    private final CompletableFuture<EarlyJsonResponse> startupOutcome;
    private final SseEmitter emitter;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean firstEventSeen = new AtomicBoolean(false);
    private final AtomicBoolean terminalErrorEmitted = new AtomicBoolean(false);
    private final AtomicBoolean streamBroken = new AtomicBoolean(false);
    private final AtomicBoolean completed = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);
    private final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
    private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
    private final AbortSignal.Controller signalController = AbortSignal.create();

    private SpringMvcSseBridge(
            String logId,
            String disconnectLabel,
            long timeoutMillis,
            Duration heartbeatInterval,
            boolean abortOnDisconnect,
            boolean awaitStartupHandshake,
            SseEmitter customEmitter
    ) {
        this.logId = logId;
        this.disconnectLabel = disconnectLabel;
        this.heartbeatInterval = heartbeatInterval;
        this.abortOnDisconnect = abortOnDisconnect;
        this.heartbeatRequiresFirstEvent = awaitStartupHandshake;
        this.startupOutcome = awaitStartupHandshake ? new CompletableFuture<>() : null;
        this.emitter = customEmitter != null ? customEmitter : new SseEmitter(timeoutMillis);

        this.emitter.onTimeout(() -> handleDisconnect(this.disconnectLabel + " timeout"));
        this.emitter.onError(ex -> handleDisconnect(
                this.disconnectLabel + " client disconnected: " + messageOrDefault(ex, "error")));
        this.emitter.onCompletion(() -> {
            writeLock.lock();
            try {
                completed.set(true);
                cancelHeartbeat();
            } finally {
                writeLock.unlock();
            }
        });
    }

    /**
     * Creates a bridge that defers SSE response commitment until either the first event is sent
     * or an early JSON response (e.g. HTTP 202/4xx/5xx or JSON-RPC error) is returned.
     */
    static SpringMvcSseBridge withStartupHandshake(
            String logId,
            String disconnectLabel,
            long timeoutMillis,
            Duration heartbeatInterval,
            boolean abortOnDisconnect
    ) {
        return new SpringMvcSseBridge(
                logId, disconnectLabel, timeoutMillis, heartbeatInterval, abortOnDisconnect, true, null);
    }

    /**
     * Creates a bridge for endpoints that commit the SSE stream immediately without an early
     * JSON startup handshake (such as {@code GET /runs/{runId}/stream}).
     */
    static SpringMvcSseBridge immediate(
            String logId,
            String disconnectLabel,
            long timeoutMillis,
            Duration heartbeatInterval,
            boolean abortOnDisconnect
    ) {
        return new SpringMvcSseBridge(
                logId, disconnectLabel, timeoutMillis, heartbeatInterval, abortOnDisconnect, false, null);
    }

    /**
     * Package-private test hook allowing injection of a custom {@link SseEmitter} to deterministically
     * test slow/stalled heartbeat writes and activity suppression.
     */
    static SpringMvcSseBridge forEmitter(
            String logId,
            String disconnectLabel,
            SseEmitter emitter,
            Duration heartbeatInterval,
            boolean abortOnDisconnect,
            boolean awaitStartupHandshake
    ) {
        return new SpringMvcSseBridge(
                logId, disconnectLabel, 0L, heartbeatInterval, abortOnDisconnect, awaitStartupHandshake, emitter);
    }

    static long resolveSseTimeoutMillis(Duration sseTimeout) {
        if (sseTimeout == null || sseTimeout.isZero() || sseTimeout.isNegative()) {
            return 0L;
        }
        return sseTimeout.toMillis();
    }

    /**
     * Reads the HTTP request body as UTF-8 while enforcing {@code maxRequestBodyBytes} against both
     * the declared {@code Content-Length} header and actual streamed bytes (chunked transfer safe).
     * Throws {@link RequestBodyTooLargeException} without buffering excess bytes when exceeded.
     */
    static String readRequestBodyUtf8(HttpServletRequest request, int maxRequestBodyBytes) throws IOException {
        if (maxRequestBodyBytes > 0) {
            long declared = request.getContentLengthLong();
            if (declared > maxRequestBodyBytes) {
                throw new RequestBodyTooLargeException(maxRequestBodyBytes);
            }
            String clHeader = request.getHeader("Content-Length");
            if (clHeader != null && !clHeader.isBlank()) {
                try {
                    if (Long.parseLong(clHeader.trim()) > maxRequestBodyBytes) {
                        throw new RequestBodyTooLargeException(maxRequestBodyBytes);
                    }
                } catch (NumberFormatException ignored) {
                    // Fall through to bounded stream read.
                }
            }
        }

        InputStream in = request.getInputStream();
        if (in == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[8192];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (maxRequestBodyBytes > 0 && total > maxRequestBodyBytes) {
                throw new RequestBodyTooLargeException(maxRequestBodyBytes);
            }
            out.write(buf, 0, n);
        }
        if (total == 0L) {
            return "";
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    SseEmitter emitter() {
        return emitter;
    }

    AbortSignal.Controller signalController() {
        return signalController;
    }

    boolean firstEventSeen() {
        return firstEventSeen.get();
    }

    boolean isStreamBroken() {
        return streamBroken.get();
    }

    void markTerminalErrorEmitted() {
        terminalErrorEmitted.set(true);
    }

    void sendData(String jsonPayload) {
        sendData(null, jsonPayload);
    }

    void sendData(String eventId, String jsonPayload) {
        if (streamBroken.get()) {
            return;
        }
        SseEmitter.SseEventBuilder eventBuilder = SseEmitter.event().data(jsonPayload);
        if (eventId != null && !eventId.isEmpty()) {
            eventBuilder.id(eventId);
        }
        send(eventBuilder);
    }

    void send(SseEmitter.SseEventBuilder eventBuilder) {
        if (streamBroken.get()) {
            return;
        }
        writeLock.lock();
        try {
            if (streamBroken.get() || completed.get()) {
                return;
            }
            emitter.send(eventBuilder);
            lastActivityNanos.lazySet(System.nanoTime());
            firstEventSeen.set(true);
            if (startupOutcome != null) {
                startupOutcome.complete(null);
            }
        } catch (IOException | IllegalStateException ioe) {
            firstEventSeen.set(true);
            if (startupOutcome != null) {
                startupOutcome.complete(null);
            }
            handleDisconnect("Client disconnected: " + ioe.getMessage());
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Emits a fallback terminal SSE error frame if the client is still connected and no terminal
     * error event has been emitted yet.
     */
    void sendTerminalErrorIfNeeded(Supplier<String> jsonSupplier) {
        if (!streamBroken.get() && terminalErrorEmitted.compareAndSet(false, true)) {
            sendData(null, jsonSupplier.get());
        }
    }

    /**
     * Completes the startup handshake with an early JSON response when no SSE event has been
     * sent yet. Returns {@code true} if the early response won the handshake.
     */
    boolean completeEarlyIfNoEvent(EarlyJsonResponse early) {
        if (startupOutcome == null || firstEventSeen.get()) {
            return false;
        }
        return startupOutcome.complete(early);
    }

    /**
     * Completes the startup handshake to commit the SSE stream without an early JSON response.
     */
    void completeStartupAsStream() {
        if (startupOutcome != null) {
            startupOutcome.complete(null);
        }
    }

    void startHeartbeat() {
        if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            return;
        }
        long intervalNanos = heartbeatInterval.toNanos();
        long suppressionWindowNanos = suppressionWindowNanos(intervalNanos);
        ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
                return;
            }
            if (heartbeatRequiresFirstEvent && !firstEventSeen.get()) {
                return;
            }
            if ((System.nanoTime() - lastActivityNanos.get()) < suppressionWindowNanos) {
                return;
            }
            if (!heartbeatInFlight.compareAndSet(false, true)) {
                return;
            }
            try {
                HEARTBEAT_WRITER.execute(() -> {
                    try {
                        writeHeartbeatFrame(suppressionWindowNanos);
                    } finally {
                        heartbeatInFlight.set(false);
                    }
                });
            } catch (Throwable t) {
                heartbeatInFlight.set(false);
                log.debug("Failed to dispatch SSE heartbeat write: {}", t.getMessage());
            }
        }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
        heartbeatFutureRef.set(future);
        if (streamBroken.get() || completed.get()) {
            cancelHeartbeat();
        }
    }

    private void writeHeartbeatFrame(long suppressionWindowNanos) {
        if (streamBroken.get() || completed.get()) {
            cancelHeartbeat();
            return;
        }
        if (!writeLock.tryLock()) {
            return;
        }
        try {
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
                return;
            }
            if (heartbeatRequiresFirstEvent && !firstEventSeen.get()) {
                return;
            }
            if ((System.nanoTime() - lastActivityNanos.get()) < suppressionWindowNanos) {
                return;
            }
            emitter.send(SseEmitter.event().comment("keepalive"));
            lastActivityNanos.lazySet(System.nanoTime());
        } catch (IOException | IllegalStateException ioe) {
            handleDisconnect("Heartbeat failed: " + ioe.getMessage());
        } finally {
            writeLock.unlock();
        }
    }

    private static long suppressionWindowNanos(long intervalNanos) {
        long jitterTolerance = Math.min(TimeUnit.MILLISECONDS.toNanos(5), intervalNanos / 10L);
        return Math.max(0L, intervalNanos - jitterTolerance);
    }

    void cancelHeartbeat() {
        ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
    }

    void finish() {
        writeLock.lock();
        try {
            completed.set(true);
            cancelHeartbeat();
        } finally {
            writeLock.unlock();
        }
        if (startupOutcome != null) {
            if (!startupOutcome.isDone()) {
                startupOutcome.complete(null);
            }
            if (startupOutcome.getNow(null) == null) {
                emitter.complete();
            }
        } else {
            emitter.complete();
        }
    }

    SseEmitter awaitStartupOutcome(
            HttpServletResponse response,
            boolean setNoCacheHeader,
            Duration startupTimeout,
            Function<String, EarlyJsonResponse> startupFailureFactory,
            Function<String, EarlyJsonResponse> startupTimeoutFactory
    ) throws IOException {
        Objects.requireNonNull(startupOutcome, "startupOutcome");
        try {
            EarlyJsonResponse early = (startupTimeout != null && !startupTimeout.isZero() && !startupTimeout.isNegative())
                    ? startupOutcome.get(startupTimeout.toNanos(), TimeUnit.NANOSECONDS)
                    : startupOutcome.get();
            if (early != null) {
                applyEarlyHeaders(response, early.headers());
                writeJsonBytes(response, early.status(), early.bodyBytes());
                return null;
            }
            response.setHeader("X-Accel-Buffering", "no");
            if (setNoCacheHeader) {
                response.setHeader("Cache-Control", "no-cache");
            }
            return emitter;
        } catch (TimeoutException te) {
            EarlyJsonResponse timeoutResp = startupTimeoutFactory.apply(
                    "Timed out after " + startupTimeout + " waiting for stream startup");
            if (startupOutcome.complete(timeoutResp)) {
                streamBroken.set(true);
                cancelHeartbeat();
                signalController.abort("Startup timed out after " + startupTimeout);
                applyEarlyHeaders(response, timeoutResp.headers());
                writeJsonBytes(response, timeoutResp.status(), timeoutResp.bodyBytes());
                return null;
            }
            EarlyJsonResponse winner = startupOutcome.getNow(null);
            if (winner != null) {
                applyEarlyHeaders(response, winner.headers());
                writeJsonBytes(response, winner.status(), winner.bodyBytes());
                return null;
            }
            response.setHeader("X-Accel-Buffering", "no");
            if (setNoCacheHeader) {
                response.setHeader("Cache-Control", "no-cache");
            }
            return emitter;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            streamBroken.set(true);
            cancelHeartbeat();
            signalController.abort("Servlet thread interrupted");
            EarlyJsonResponse failure = startupFailureFactory.apply("Interrupted while starting");
            startupOutcome.complete(failure);
            applyEarlyHeaders(response, failure.headers());
            writeJsonBytes(response, failure.status(), failure.bodyBytes());
            return null;
        } catch (ExecutionException e) {
            streamBroken.set(true);
            cancelHeartbeat();
            signalController.abort("Startup failure");
            EarlyJsonResponse failure = startupFailureFactory.apply("Failed to start");
            startupOutcome.complete(failure);
            applyEarlyHeaders(response, failure.headers());
            writeJsonBytes(response, failure.status(), failure.bodyBytes());
            return null;
        }
    }

    private void handleDisconnect(String reason) {
        streamBroken.set(true);
        cancelHeartbeat();
        if (abortOnDisconnect) {
            signalController.abort(reason);
        } else {
            log.debug("SSE client disconnected for id={} ({}); detaching while run continues", logId, reason);
        }
    }

    static void writeJson(HttpServletResponse response, HttpStatus status, Object body) throws IOException {
        writeJsonBytes(response, status, MAPPER.writeValueAsBytes(body));
    }

    static void writeRawJson(HttpServletResponse response, HttpStatus status, String json) throws IOException {
        writeJsonBytes(response, status, json.getBytes(StandardCharsets.UTF_8));
    }

    static void writeJsonBytes(HttpServletResponse response, HttpStatus status, byte[] bytes) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getOutputStream().write(bytes);
        response.flushBuffer();
    }

    private static String messageOrDefault(Throwable ex, String fallback) {
        if (ex == null) {
            return fallback;
        }
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    static void applyEarlyHeaders(HttpServletResponse response, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                response.setHeader(entry.getKey(), entry.getValue());
            }
        }
        if (headers.containsKey("Retry-After")) {
            response.setHeader("Access-Control-Expose-Headers", "Retry-After");
        }
    }

    record EarlyJsonResponse(HttpStatus status, byte[] bodyBytes, Map<String, String> headers) {

        EarlyJsonResponse {
            headers = (headers == null || headers.isEmpty()) ? Map.of() : Map.copyOf(headers);
        }

        EarlyJsonResponse(HttpStatus status, byte[] bodyBytes) {
            this(status, bodyBytes, Map.of());
        }

        static EarlyJsonResponse fromJson(HttpStatus status, String rawJson) {
            return new EarlyJsonResponse(status, rawJson.getBytes(StandardCharsets.UTF_8), Map.of());
        }

        static EarlyJsonResponse fromObject(HttpStatus status, Object body) {
            return fromObject(status, body, Map.of());
        }

        static EarlyJsonResponse fromObject(HttpStatus status, Object body, Map<String, String> headers) {
            try {
                return new EarlyJsonResponse(status, MAPPER.writeValueAsBytes(body), headers);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to serialize early JSON response", e);
            }
        }

        static EarlyJsonResponse error(HttpStatus status, String message) {
            return fromObject(status, Map.of("error", message), Map.of());
        }

        static EarlyJsonResponse error(HttpStatus status, String message, Map<String, String> headers) {
            return fromObject(status, Map.of("error", message), headers);
        }
    }
}
