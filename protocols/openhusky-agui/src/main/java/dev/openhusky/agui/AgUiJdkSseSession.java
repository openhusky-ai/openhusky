package dev.openhusky.agui;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Package-private SSE stream session for {@link AgUiJdkHttpHandler}.
 *
 * <p>Coordinates {@link ReentrantLock}-guarded SSE writes, lazy response-header commitment,
 * non-blocking activity-suppressed periodic keepalive heartbeats,
 * {@link AgUiJdkHttpHandler.DisconnectPolicy} handling, and fallback {@link AgUiEvent.RunError}
 * emission.</p>
 */
final class AgUiJdkSseSession {

    private static final Logger log = LoggerFactory.getLogger(AgUiJdkSseSession.class);
    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final ScheduledThreadPoolExecutor HEARTBEAT_SCHEDULER = createHeartbeatScheduler();
    private static final ExecutorService HEARTBEAT_WRITER =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-agui-sse-hb-writer-");

    private static ScheduledThreadPoolExecutor createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "openhusky-agui-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private final HttpExchange exchange;
    private final String logId;
    private final AgUiJdkHttpHandler.DisconnectPolicy effectiveDisconnectPolicy;
    private final Duration heartbeatInterval;
    private final AgUiJdkHttpSupport httpSupport;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean headersSent = new AtomicBoolean(false);
    private final AtomicBoolean runErrorEmitted = new AtomicBoolean(false);
    private final AtomicBoolean streamBroken = new AtomicBoolean(false);
    private final AtomicBoolean completed = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);
    private final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
    private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
    private final AtomicReference<OutputStream> outRef = new AtomicReference<>();

    AgUiJdkSseSession(
            HttpExchange exchange,
            String logId,
            AgUiJdkHttpHandler.DisconnectPolicy effectiveDisconnectPolicy,
            Duration heartbeatInterval,
            AgUiJdkHttpSupport httpSupport
    ) {
        this.exchange = exchange;
        this.logId = logId;
        this.effectiveDisconnectPolicy = effectiveDisconnectPolicy;
        this.heartbeatInterval = heartbeatInterval;
        this.httpSupport = httpSupport;
    }

    boolean headersSent() {
        return headersSent.get();
    }

    void commitHeadersNow() throws IOException {
        writeLock.lock();
        try {
            if (headersSent.compareAndSet(false, true)) {
                commitSseHeaders();
            }
        } finally {
            writeLock.unlock();
        }
    }

    void cancelHeartbeat() {
        ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
    }

    void handleWriteFailure(AbortSignal.Controller controller, IOException ioe) {
        streamBroken.set(true);
        cancelHeartbeat();
        if (effectiveDisconnectPolicy == AgUiJdkHttpHandler.DisconnectPolicy.ABORT) {
            controller.abort("Client disconnected: " + ioe.getMessage());
        } else {
            log.debug("Client disconnected for id={} ({}: {}); detaching SSE stream while run continues",
                    logId, ioe.getClass().getSimpleName(), ioe.getMessage());
        }
    }

    Consumer<EventStreamLog.SequencedEvent> sequencedSink(AbortSignal.Controller controller) {
        return se -> {
            if (streamBroken.get()) {
                return;
            }
            if (se.event() instanceof AgUiEvent.RunError) {
                runErrorEmitted.set(true);
            }
            byte[] bytes = AgUiSseCodec.encodeSseFrame(se.sequenceId(), se.event())
                    .getBytes(StandardCharsets.UTF_8);
            writeLock.lock();
            try {
                if (streamBroken.get()) {
                    return;
                }
                if (headersSent.compareAndSet(false, true)) {
                    commitSseHeaders();
                }
                OutputStream out = outRef.get();
                out.write(bytes);
                out.flush();
                lastActivityNanos.lazySet(System.nanoTime());
            } catch (IOException ioe) {
                handleWriteFailure(controller, ioe);
            } finally {
                writeLock.unlock();
            }
        };
    }

    void startHeartbeat(AbortSignal.Controller controller) {
        boolean hasHeartbeat = heartbeatInterval != null
                && !heartbeatInterval.isZero()
                && !heartbeatInterval.isNegative();
        if (!hasHeartbeat) {
            return;
        }
        long intervalNanos = heartbeatInterval.toNanos();
        long suppressionWindowNanos = suppressionWindowNanos(intervalNanos);
        ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
                return;
            }
            if (!headersSent.get()) {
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
                        writeHeartbeatFrame(controller, suppressionWindowNanos);
                    } finally {
                        heartbeatInFlight.set(false);
                    }
                });
            } catch (Throwable t) {
                heartbeatInFlight.set(false);
                log.debug("Failed to dispatch AG-UI SSE heartbeat write: {}", t.getMessage());
            }
        }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
        heartbeatFutureRef.set(future);
        if (streamBroken.get() || completed.get()) {
            cancelHeartbeat();
        }
    }

    private void writeHeartbeatFrame(AbortSignal.Controller controller, long suppressionWindowNanos) {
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
            if (!headersSent.get()) {
                return;
            }
            if ((System.nanoTime() - lastActivityNanos.get()) < suppressionWindowNanos) {
                return;
            }
            OutputStream out = outRef.get();
            if (out != null) {
                out.write(HEARTBEAT_FRAME);
                out.flush();
                lastActivityNanos.lazySet(System.nanoTime());
            }
        } catch (IOException ioe) {
            handleWriteFailure(controller, ioe);
        } finally {
            writeLock.unlock();
        }
    }

    private static long suppressionWindowNanos(long intervalNanos) {
        long jitterTolerance = Math.min(TimeUnit.MILLISECONDS.toNanos(5), intervalNanos / 10L);
        return Math.max(0L, intervalNanos - jitterTolerance);
    }

    void emitRunErrorIfNeeded(AbortSignal.Controller controller, Exception ex) {
        if (!streamBroken.get() && !runErrorEmitted.get()) {
            AgUiEvent.RunError err = new AgUiEvent.RunError(
                    AgUiHttpProtocol.messageOrDefault(ex, "Run failed"),
                    ex.getClass().getName(),
                    System.currentTimeMillis(),
                    Map.of());
            sequencedSink(controller).accept(new EventStreamLog.SequencedEvent(0L, err));
        }
    }

    void markCompleted() {
        writeLock.lock();
        try {
            completed.set(true);
            cancelHeartbeat();
        } finally {
            writeLock.unlock();
        }
    }

    void close() {
        OutputStream out = outRef.get();
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
                // Client may have already disconnected.
            }
        }
        exchange.close();
    }

    private void commitSseHeaders() throws IOException {
        Headers headers = exchange.getResponseHeaders();
        httpSupport.applyCorsHeaders(headers);
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        outRef.set(exchange.getResponseBody());
        lastActivityNanos.lazySet(System.nanoTime());
    }
}
