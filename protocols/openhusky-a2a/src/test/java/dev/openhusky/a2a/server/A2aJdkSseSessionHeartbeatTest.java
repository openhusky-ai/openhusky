package dev.openhusky.a2a.server;

import com.fasterxml.jackson.databind.node.TextNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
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
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class A2aJdkSseSessionHeartbeatTest {

    private static HttpExchange stubExchange(OutputStream responseBody) {
        Headers reqHeaders = new Headers();
        Headers respHeaders = new Headers();
        return new HttpExchange() {
            @Override public Headers getRequestHeaders() { return reqHeaders; }
            @Override public Headers getResponseHeaders() { return respHeaders; }
            @Override public URI getRequestURI() { return URI.create("/a2a"); }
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
    void stalledA2aSessionDoesNotBlockHealthySessionsOrPileUpHeartbeats() throws Exception {
        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        AtomicInteger slowHeartbeatWrites = new AtomicInteger();
        AtomicReference<String> writerThreadName = new AtomicReference<>();

        OutputStream slowOut = new OutputStream() {
            @Override public void write(int b) {}

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                String text = new String(b, off, len, StandardCharsets.UTF_8);
                if (text.contains(": keepalive")) {
                    writerThreadName.set(Thread.currentThread().getName());
                    slowHeartbeatWrites.incrementAndGet();
                    slowWriteEntered.countDown();
                    try {
                        releaseSlowWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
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

        A2aJdkSseSession slowSession = new A2aJdkSseSession(
                stubExchange(slowOut), TextNode.valueOf("req-slow"), Duration.ofMillis(40), h -> {});
        A2aJdkSseSession fastSession = new A2aJdkSseSession(
                stubExchange(fastOut), TextNode.valueOf("req-fast"), Duration.ofMillis(40), h -> {});

        AbortSignal.Controller c1 = AbortSignal.create();
        AbortSignal.Controller c2 = AbortSignal.create();
        try {
            A2aStreamEvent working = new A2aStreamEvent.TaskStatusUpdateEvent(
                    "t-1", "ctx-1", A2aTaskStatus.of(A2aTaskState.WORKING), false, Map.of());
            slowSession.sendEvent(c1, working);
            fastSession.sendEvent(c2, working);
            slowSession.startHeartbeat(c1);
            fastSession.startHeartbeat(c2);

            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS));
            assertTrue(fastGotHeartbeat.await(2, TimeUnit.SECONDS),
                    "Healthy A2A SSE session must continue receiving heartbeats while another session is stalled");
            assertEquals(1, slowHeartbeatWrites.get(),
                    "heartbeatInFlight guard must prevent concurrent heartbeat pile-up");
            assertNotNull(writerThreadName.get());
            assertNotEquals("openhusky-a2a-sse-heartbeat", writerThreadName.get());
        } finally {
            releaseSlowWrite.countDown();
            slowSession.markCompleted();
            fastSession.markCompleted();
            c1.close();
            c2.close();
        }
    }

    @Test
    void activeA2aStreamSuppressesRedundantHeartbeats() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        A2aJdkSseSession session = new A2aJdkSseSession(
                stubExchange(captured), TextNode.valueOf("req-active"), Duration.ofMillis(120), h -> {});

        AbortSignal.Controller ctrl = AbortSignal.create();
        try {
            session.startHeartbeat(ctrl);
            for (int i = 0; i < 6; i++) {
                session.sendEvent(ctrl, new A2aStreamEvent.TaskStatusUpdateEvent(
                        "t-active", "ctx-active", A2aTaskStatus.of(A2aTaskState.WORKING), false, Map.of()));
                Thread.sleep(40);
            }
            session.markCompleted();
            String output = captured.toString(StandardCharsets.UTF_8);
            assertTrue(output.contains("t-active"));
            assertFalse(output.contains(": keepalive"),
                    "Active A2A SSE stream should suppress redundant heartbeats");
        } finally {
            session.markCompleted();
            ctrl.close();
        }
    }
}
