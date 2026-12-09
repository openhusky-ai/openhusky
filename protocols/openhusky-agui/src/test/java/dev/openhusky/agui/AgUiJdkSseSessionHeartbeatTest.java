package dev.openhusky.agui;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import dev.openhusky.ai.provider.AbortSignal;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AgUiJdkSseSessionHeartbeatTest {

    private static HttpExchange stubExchange(OutputStream responseBody) {
        Headers reqHeaders = new Headers();
        Headers respHeaders = new Headers();
        return new HttpExchange() {
            @Override public Headers getRequestHeaders() { return reqHeaders; }
            @Override public Headers getResponseHeaders() { return respHeaders; }
            @Override public URI getRequestURI() { return URI.create("/agui/run"); }
            @Override public String getRequestMethod() { return "POST"; }
            @Override public HttpContext getHttpContext() { return null; }
            @Override public void close() {}
            @Override public InputStream getRequestBody() { return InputStream.nullInputStream(); }
            @Override public OutputStream getResponseBody() { return responseBody; }
            @Override public void sendResponseHeaders(int rCode, long responseLength) {}
            @Override public InetSocketAddress getRemoteAddress() { return InetSocketAddress.createUnresolved("127.0.0.1", 12345); }
            @Override public int getResponseCode() { return 200; }
            @Override public InetSocketAddress getLocalAddress() { return InetSocketAddress.createUnresolved("127.0.0.1", 8080); }
            @Override public String getProtocol() { return "HTTP/1.1"; }
            @Override public Object getAttribute(String name) { return null; }
            @Override public void setAttribute(String name, Object value) {}
            @Override public void setStreams(InputStream i, OutputStream o) {}
            @Override public HttpPrincipal getPrincipal() { return null; }
        };
    }

    @Test
    void stalledSessionDoesNotBlockOtherSessionsOrPileUpHeartbeats() throws Exception {
        AgUiJdkHttpSupport support = new AgUiJdkHttpSupport("*", "Content-Type", 4 * 1024 * 1024);

        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        AtomicInteger slowHeartbeatWrites = new AtomicInteger();
        AtomicInteger slowConcurrentWrites = new AtomicInteger();
        AtomicInteger slowMaxConcurrentWrites = new AtomicInteger();
        AtomicReference<String> writerThreadName = new AtomicReference<>();

        OutputStream slowOut = new OutputStream() {
            @Override public void write(int b) {}

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                String text = new String(b, off, len, StandardCharsets.UTF_8);
                if (text.contains(": keepalive")) {
                    writerThreadName.set(Thread.currentThread().getName());
                    int c = slowConcurrentWrites.incrementAndGet();
                    slowMaxConcurrentWrites.accumulateAndGet(c, Math::max);
                    slowHeartbeatWrites.incrementAndGet();
                    slowWriteEntered.countDown();
                    try {
                        releaseSlowWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        slowConcurrentWrites.decrementAndGet();
                    }
                }
            }
        };

        CountDownLatch fastGotHeartbeat = new CountDownLatch(2);
        OutputStream fastOut = new OutputStream() {
            @Override public void write(int b) {}

            @Override
            public void write(byte[] b, int off, int len) {
                String text = new String(b, off, len, StandardCharsets.UTF_8);
                if (text.contains(": keepalive")) {
                    fastGotHeartbeat.countDown();
                }
            }
        };

        AgUiJdkSseSession slowSession = new AgUiJdkSseSession(
                stubExchange(slowOut), "slow-1", AgUiJdkHttpHandler.DisconnectPolicy.DETACH,
                Duration.ofMillis(40), support);
        AgUiJdkSseSession fastSession = new AgUiJdkSseSession(
                stubExchange(fastOut), "fast-1", AgUiJdkHttpHandler.DisconnectPolicy.DETACH,
                Duration.ofMillis(40), support);

        AbortSignal.Controller c1 = AbortSignal.create();
        AbortSignal.Controller c2 = AbortSignal.create();
        try {
            slowSession.commitHeadersNow();
            fastSession.commitHeadersNow();
            slowSession.startHeartbeat(c1);
            fastSession.startHeartbeat(c2);

            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS), "Slow session should begin heartbeat write");
            // While slowSession's write is blocked, fastSession MUST still receive multiple heartbeats!
            assertTrue(fastGotHeartbeat.await(2, TimeUnit.SECONDS),
                    "Stalled client socket must NOT stall heartbeats for other healthy sessions");
            assertEquals(1, slowHeartbeatWrites.get(),
                    "heartbeatInFlight guard must prevent piling up concurrent heartbeats on stalled session");
            assertEquals(1, slowMaxConcurrentWrites.get());
            assertNotNull(writerThreadName.get());
            assertNotEquals("openhusky-agui-sse-heartbeat", writerThreadName.get(),
                    "Heartbeat I/O must run off the single-threaded scheduler");
        } finally {
            releaseSlowWrite.countDown();
            slowSession.markCompleted();
            fastSession.markCompleted();
            c1.close();
            c2.close();
        }
    }

    @Test
    void recentRealFrameActivitySuppressesRedundantHeartbeats() throws Exception {
        AgUiJdkHttpSupport support = new AgUiJdkHttpSupport("*", "Content-Type", 4 * 1024 * 1024);
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        AgUiJdkSseSession session = new AgUiJdkSseSession(
                stubExchange(captured), "active-1", AgUiJdkHttpHandler.DisconnectPolicy.DETACH,
                Duration.ofMillis(120), support);

        AbortSignal.Controller ctrl = AbortSignal.create();
        try {
            session.startHeartbeat(ctrl);
            var sink = session.sequencedSink(ctrl);
            // Send real frames every 40ms for 240ms (> 2 heartbeat intervals)
            for (int i = 1; i <= 6; i++) {
                sink.accept(new EventStreamLog.SequencedEvent(
                        i, new AgUiEvent.TextMessageContent("m1", "chunk-" + i, System.currentTimeMillis(), Map.of())));
                Thread.sleep(40);
            }
            session.markCompleted();
            String output = captured.toString(StandardCharsets.UTF_8);
            assertTrue(output.contains("chunk-6"));
            assertFalse(output.contains(": keepalive"),
                    "Active stream writing real frames within heartbeatInterval should suppress redundant heartbeats, got:\n" + output);
        } finally {
            session.markCompleted();
            ctrl.close();
        }
    }
}
