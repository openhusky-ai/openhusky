package dev.openhusky.mcp.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.mcp.McpProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * Package-private SSE stream session for {@link JdkHttpMcpServerHandler} managing
 * {@link ReentrantLock}-guarded frame writes, deferred SSE header commit, activity-suppressed
 * periodic keepalive heartbeats, and disconnect cancellation.
 */
final class McpJdkSseSession {

    private static final Logger log = LoggerFactory.getLogger(McpJdkSseSession.class);
    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final ScheduledThreadPoolExecutor HEARTBEAT_SCHEDULER = createHeartbeatScheduler();
    private static final ExecutorService HEARTBEAT_WRITER =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-sse-hb-writer-");

    private static ScheduledThreadPoolExecutor createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "openhusky-mcp-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private final HttpExchange exchange;
    private final Duration heartbeatInterval;
    private final Consumer<Headers> corsHeadersApplier;
    private final String protocolVersion;
    private final String sessionId;

    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean headersSent = new AtomicBoolean(false);
    private final AtomicBoolean streamBroken = new AtomicBoolean(false);
    private final AtomicBoolean completed = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);
    private final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
    private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
    private final AtomicReference<OutputStream> outRef = new AtomicReference<>();

    McpJdkSseSession(
            HttpExchange exchange,
            Duration heartbeatInterval,
            Consumer<Headers> corsHeadersApplier,
            String protocolVersion,
            String sessionId
    ) {
        this.exchange = exchange;
        this.heartbeatInterval = heartbeatInterval;
        this.corsHeadersApplier = corsHeadersApplier;
        this.protocolVersion = protocolVersion;
        this.sessionId = sessionId;
    }

    boolean headersSent() {
        return headersSent.get();
    }

    void sendMessage(AbortSignal.Controller controller, ObjectNode jsonRpcMessage) {
        if (streamBroken.get() || jsonRpcMessage == null) {
            return;
        }
        final String json;
        try {
            json = McpProtocol.mapper().writeValueAsString(jsonRpcMessage);
        } catch (JsonProcessingException e) {
            log.debug("Failed serializing MCP SSE frame: {}", e.getMessage());
            return;
        }
        byte[] bytes = ("event: message\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        writeFrame(controller, bytes);
    }

    void startHeartbeat(AbortSignal.Controller controller) {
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
                log.debug("Failed to dispatch MCP SSE heartbeat write: {}", t.getMessage());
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
                // Client may have closed socket.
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
            lastActivityNanos.lazySet(System.nanoTime());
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
        if (protocolVersion != null && !protocolVersion.isBlank()) {
            headers.set(McpProtocol.HEADER_PROTOCOL_VERSION, protocolVersion);
        }
        if (sessionId != null && !sessionId.isBlank()) {
            headers.set(McpProtocol.HEADER_SESSION_ID, sessionId);
        }
        exchange.sendResponseHeaders(200, 0);
        outRef.set(exchange.getResponseBody());
        lastActivityNanos.lazySet(System.nanoTime());
    }

    private void handleWriteFailure(AbortSignal.Controller controller, IOException ioe) {
        streamBroken.set(true);
        cancelHeartbeat();
        controller.abort("MCP SSE client disconnected: " + ioe.getMessage());
    }
}
