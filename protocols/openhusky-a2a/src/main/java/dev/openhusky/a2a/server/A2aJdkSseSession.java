package dev.openhusky.a2a.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.ai.provider.AbortSignal;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Package-private SSE stream session for {@link A2aJdkHttpHandler} managing {@link ReentrantLock}-guarded
 * frame writes, deferred SSE header commit, periodic keepalive heartbeats, and disconnect cancellation.
 */
final class A2aJdkSseSession {

    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "openhusky-a2a-sse-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    private final HttpExchange exchange;
    private final JsonNode requestId;
    private final Duration heartbeatInterval;
    private final Consumer<Headers> corsHeadersApplier;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean headersSent = new AtomicBoolean(false);
    private final AtomicBoolean streamBroken = new AtomicBoolean(false);
    private final AtomicBoolean completed = new AtomicBoolean(false);
    private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
    private final AtomicReference<OutputStream> outRef = new AtomicReference<>();

    A2aJdkSseSession(
            HttpExchange exchange,
            JsonNode requestId,
            Duration heartbeatInterval,
            Consumer<Headers> corsHeadersApplier
    ) {
        this.exchange = exchange;
        this.requestId = requestId;
        this.heartbeatInterval = heartbeatInterval;
        this.corsHeadersApplier = corsHeadersApplier;
    }

    boolean headersSent() {
        return headersSent.get();
    }

    void sendEvent(AbortSignal.Controller controller, A2aStreamEvent event) {
        if (streamBroken.get()) {
            return;
        }
        byte[] bytes = A2aJsonRpcCodec.encodeSseFrame(requestId, event).getBytes(StandardCharsets.UTF_8);
        writeFrame(controller, bytes);
    }

    void sendError(AbortSignal.Controller controller, A2aJsonRpcError error) {
        if (streamBroken.get()) {
            return;
        }
        byte[] bytes = A2aJsonRpcCodec.encodeSseErrorFrame(requestId, error).getBytes(StandardCharsets.UTF_8);
        writeFrame(controller, bytes);
    }

    void startHeartbeat(AbortSignal.Controller controller) {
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
                    cancelHeartbeat();
                    return;
                }
                if (!headersSent.get()) {
                    return;
                }
                OutputStream out = outRef.get();
                if (out != null) {
                    out.write(HEARTBEAT_FRAME);
                    out.flush();
                }
            } catch (IOException ioe) {
                handleWriteFailure(controller, ioe);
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
                // Client may have already closed the socket.
            }
        }
        exchange.close();
    }

    private void writeFrame(AbortSignal.Controller controller, byte[] bytes) {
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
        } catch (IOException ioe) {
            handleWriteFailure(controller, ioe);
        } finally {
            writeLock.unlock();
        }
    }

    private void commitSseHeaders() throws IOException {
        Headers headers = exchange.getResponseHeaders();
        corsHeadersApplier.accept(headers);
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        outRef.set(exchange.getResponseBody());
    }

    private void handleWriteFailure(AbortSignal.Controller controller, IOException ioe) {
        streamBroken.set(true);
        cancelHeartbeat();
        controller.abort("A2A SSE client disconnected: " + ioe.getMessage());
    }
}
