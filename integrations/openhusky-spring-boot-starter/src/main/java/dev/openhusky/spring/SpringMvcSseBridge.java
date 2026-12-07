package dev.openhusky.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Package-private Spring MVC {@link SseEmitter} lifecycle bridge shared by
 * {@link OpenHuskyAgUiMvcController} and {@link OpenHuskyA2aMvcController}.
 *
 * <p>Coordinates {@link ReentrantLock}-guarded SSE writes, non-blocking {@code tryLock()}
 * periodic keepalive heartbeats on a single shared daemon scheduler, deferred
 * {@link CompletableFuture}&lt;{@link EarlyJsonResponse}&gt; startup handshakes, and
 * configurable {@code DETACH} vs {@code ABORT} client disconnect handling without depending
 * on optional protocol modules ({@code openhusky-agui} or {@code openhusky-a2a}).</p>
 */
final class SpringMvcSseBridge {

    private static final Logger log = LoggerFactory.getLogger(SpringMvcSseBridge.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(
                    HuskyExecutors.newThreadFactory("openhusky-spring-sse-heartbeat-", 0L));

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
    private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
    private final AbortSignal.Controller signalController = AbortSignal.create();

    private SpringMvcSseBridge(
            String logId,
            String disconnectLabel,
            long timeoutMillis,
            Duration heartbeatInterval,
            boolean abortOnDisconnect,
            boolean awaitStartupHandshake
    ) {
        this.logId = logId;
        this.disconnectLabel = disconnectLabel;
        this.heartbeatInterval = heartbeatInterval;
        this.abortOnDisconnect = abortOnDisconnect;
        this.heartbeatRequiresFirstEvent = awaitStartupHandshake;
        this.startupOutcome = awaitStartupHandshake ? new CompletableFuture<>() : null;
        this.emitter = new SseEmitter(timeoutMillis);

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
                logId, disconnectLabel, timeoutMillis, heartbeatInterval, abortOnDisconnect, true);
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
                logId, disconnectLabel, timeoutMillis, heartbeatInterval, abortOnDisconnect, false);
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
        ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
                return;
            }
            if (!writeLock.tryLock()) {
                return;
            }
            try {
                if (streamBroken.get() || completed.get()) {
                    return;
                }
                if (heartbeatRequiresFirstEvent && !firstEventSeen.get()) {
                    return;
                }
                emitter.send(SseEmitter.event().comment("keepalive"));
            } catch (IOException | IllegalStateException ioe) {
                handleDisconnect("Heartbeat failed: " + ioe.getMessage());
            } finally {
                writeLock.unlock();
            }
        }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
        heartbeatFutureRef.set(future);
        if (streamBroken.get() || completed.get()) {
            cancelHeartbeat();
        }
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
            Function<String, EarlyJsonResponse> startupFailureFactory
    ) throws IOException {
        Objects.requireNonNull(startupOutcome, "startupOutcome");
        try {
            EarlyJsonResponse early = startupOutcome.get();
            if (early != null) {
                writeJsonBytes(response, early.status(), early.bodyBytes());
                return null;
            }
            response.setHeader("X-Accel-Buffering", "no");
            if (setNoCacheHeader) {
                response.setHeader("Cache-Control", "no-cache");
            }
            return emitter;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelHeartbeat();
            signalController.abort("Servlet thread interrupted");
            EarlyJsonResponse failure = startupFailureFactory.apply("Interrupted while starting");
            writeJsonBytes(response, failure.status(), failure.bodyBytes());
            return null;
        } catch (ExecutionException e) {
            cancelHeartbeat();
            signalController.abort("Startup failure");
            EarlyJsonResponse failure = startupFailureFactory.apply("Failed to start");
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

    record EarlyJsonResponse(HttpStatus status, byte[] bodyBytes) {

        static EarlyJsonResponse fromJson(HttpStatus status, String rawJson) {
            return new EarlyJsonResponse(status, rawJson.getBytes(StandardCharsets.UTF_8));
        }

        static EarlyJsonResponse fromObject(HttpStatus status, Object body) {
            try {
                return new EarlyJsonResponse(status, MAPPER.writeValueAsBytes(body));
            } catch (IOException e) {
                throw new IllegalStateException("Failed to serialize early JSON response", e);
            }
        }

        static EarlyJsonResponse error(HttpStatus status, String message) {
            return fromObject(status, Map.of("error", message));
        }
    }
}
