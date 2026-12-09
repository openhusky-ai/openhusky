package dev.openhusky.ai.transport;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class StreamTimeoutAndClientPoolTest {

    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4.1", 128_000, 4_096);

    private static ChatRequest sampleRequest() {
        return ChatRequest.builder(MODEL)
                .messages(List.of(Message.UserMessage.of("hello")))
                .build();
    }

    private static String sseChunk(String content) {
        return "data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-4.1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                + content + "\"}}]}\n\n";
    }

    private static String sseStop() {
        return "data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-4.1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    @Test
    void stalledStreamAfterHttp200TriggersStreamIdleTimeout408() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-idle-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sseChunk("hi ").getBytes(StandardCharsets.UTF_8));
                out.flush();
                // Stall far beyond streamIdleTimeout
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when client closes stalled stream
            }
        });
        server.start();
        try {
            int baselineWatchdogs = TransportSupport.pendingStreamWatchdogCount();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofMillis(180))
                    .streamTotalTimeout(Duration.ofSeconds(10))
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            TransientLlmException ex = assertThrows(TransientLlmException.class,
                    () -> provider.stream(sampleRequest(), AbortSignal.none(), null));
            assertEquals(408, ex.statusCode());
            assertTrue(ex.getMessage().toLowerCase().contains("idle"),
                    "Expected idle timeout message, got: " + ex.getMessage());
            assertEquals(baselineWatchdogs, TransportSupport.pendingStreamWatchdogCount(),
                    "Watchdog must be cleaned up on idle timeout");
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void continuouslyTricklingStreamExceedingTotalTimeoutTriggers408() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-total-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 40; i++) {
                    out.write(sseChunk("x").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(40);
                }
                out.write(sseStop().getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception ignored) {
                // Expected when client closes stream on total timeout
            }
        });
        server.start();
        try {
            int baselineWatchdogs = TransportSupport.pendingStreamWatchdogCount();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofSeconds(5))
                    .streamTotalTimeout(Duration.ofMillis(260))
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            TransientLlmException ex = assertThrows(TransientLlmException.class,
                    () -> provider.stream(sampleRequest(), AbortSignal.none(), null));
            assertEquals(408, ex.statusCode());
            assertTrue(ex.getMessage().toLowerCase().contains("total"),
                    "Expected total timeout message, got: " + ex.getMessage());
            assertEquals(baselineWatchdogs, TransportSupport.pendingStreamWatchdogCount(),
                    "Watchdog must be cleaned up on total timeout");
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void activeStreamExceedingIdleTimeoutInTotalDurationStillSucceeds() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-active-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                // 6 chunks spaced 70ms apart = ~420ms total (> 200ms idle timeout), each gap < 200ms
                for (int i = 0; i < 6; i++) {
                    out.write(sseChunk("a").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(70);
                }
                out.write(sseStop().getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            int baselineWatchdogs = TransportSupport.pendingStreamWatchdogCount();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofMillis(220))
                    .streamTotalTimeout(Duration.ofSeconds(5))
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            ChatResponse resp = provider.stream(sampleRequest(), AbortSignal.none(), null);
            assertEquals("aaaaaa", resp.message().plainText());
            assertEquals(baselineWatchdogs, TransportSupport.pendingStreamWatchdogCount(),
                    "Watchdog must be cancelled immediately when stream finishes");
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void durationZeroDisablesIdleAndTotalTimeouts() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-zero-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sseChunk("first-").getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(200);
                out.write(sseChunk("second").getBytes(StandardCharsets.UTF_8));
                out.write(sseStop().getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ZERO)
                    .streamTotalTimeout(Duration.ZERO)
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            ChatResponse resp = provider.stream(sampleRequest(), AbortSignal.none(), null);
            assertEquals("first-second", resp.message().plainText());
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void genuineUserAbortStillThrowsAbortedExceptionNot408() throws Exception {
        CountDownLatch chunkSent = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-abort-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sseChunk("start").getBytes(StandardCharsets.UTF_8));
                out.flush();
                chunkSent.countDown();
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected on abort close
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofSeconds(10))
                    .streamTotalTimeout(Duration.ofSeconds(30))
                    .build();

            AbortSignal.Controller ctrl = AbortSignal.create();
            HuskyExecutors.startThread("test-user-abort", () -> {
                try {
                    if (chunkSent.await(3, TimeUnit.SECONDS)) {
                        Thread.sleep(30);
                        ctrl.abort("user clicked stop");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            AbortSignal.AbortedException ex = assertThrows(AbortSignal.AbortedException.class,
                    () -> provider.stream(sampleRequest(), ctrl.signal(), null));
            assertEquals("user clicked stop", ex.getMessage());
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void customTimeoutClientsCacheRemainsBoundedAt16() {
        for (int i = 1; i <= 30; i++) {
            Duration customTimeout = Duration.ofMillis(1000L + i * 37L);
            ProviderConfig cfg = ProviderConfig.builder("openai", "http://127.0.0.1:9999")
                    .connectTimeout(customTimeout)
                    .build();
            HttpClient client = cfg.effectiveHttpClient();
            assertNotNull(client);
            assertTrue(ProviderConfig.customTimeoutClientCacheSize() <= ProviderConfig.MAX_CUSTOM_TIMEOUT_CLIENTS,
                    "CUSTOM_TIMEOUT_CLIENTS must stay <= 16, actual=" + ProviderConfig.customTimeoutClientCacheSize());
        }
        assertEquals(ProviderConfig.MAX_CUSTOM_TIMEOUT_CLIENTS, ProviderConfig.customTimeoutClientCacheSize());
    }

    @Test
    void stalledHttp503ErrorBodyTimesOutPromptlyAndPreservesStatusAndPartialBody() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-err503-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"error\":{\"message\":\"upstream overloaded".getBytes(StandardCharsets.UTF_8));
                out.flush();
                // Hang without closing the chunked error body
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when watchdog closes stalled error stream
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofMillis(180))
                    .streamTotalTimeout(Duration.ofSeconds(10))
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            long startNanos = System.nanoTime();
            TransientLlmException ex = assertThrows(TransientLlmException.class,
                    () -> provider.stream(sampleRequest(), AbortSignal.none(), null));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertEquals(503, ex.statusCode());
            assertNotNull(ex.responseBody());
            assertTrue(ex.responseBody().contains("upstream overloaded"),
                    "Expected partial error body to be preserved, got: " + ex.responseBody());
            assertTrue(elapsedMs < 3_000L,
                    "Expected stalled 503 error body to time out promptly, elapsedMs=" + elapsedMs);
            assertEquals(0, TransportSupport.pendingStreamWatchdogCount(),
                    "Error-body watchdog must be cleaned up after timeout");
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void stalledHttp429ErrorBodyPreservesRateLimitAndRetryAfterHeader() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-err429-test-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Retry-After", "42");
            exchange.sendResponseHeaders(429, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"error\":{\"message\":\"rate limited".getBytes(StandardCharsets.UTF_8));
                out.flush();
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when watchdog closes stalled error stream
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofMillis(180))
                    .streamTotalTimeout(Duration.ofSeconds(10))
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            long startNanos = System.nanoTime();
            RateLimitException ex = assertThrows(RateLimitException.class,
                    () -> provider.stream(sampleRequest(), AbortSignal.none(), null));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertEquals(429, ex.statusCode());
            assertEquals(Optional.of(Duration.ofSeconds(42)), ex.retryAfter());
            assertNotNull(ex.responseBody());
            assertTrue(ex.responseBody().contains("rate limited"),
                    "Expected partial 429 error body to be preserved, got: " + ex.responseBody());
            assertTrue(elapsedMs < 3_000L,
                    "Expected stalled 429 error body to time out promptly, elapsedMs=" + elapsedMs);
            assertEquals(0, TransportSupport.pendingStreamWatchdogCount(),
                    "Error-body watchdog must be cleaned up after 429 timeout");
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void oversizedHttp400ErrorBodyIsCappedAtMaxErrorBodyBytes() throws Exception {
        byte[] chunk = "bad-req-".repeat(1024).getBytes(StandardCharsets.UTF_8); // 8 KiB
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-err400-big-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(400, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                // Stream 256 KiB (> 200 KiB and > 64 KiB cap)
                for (int i = 0; i < 32; i++) {
                    out.write(chunk);
                    out.flush();
                }
            } catch (Exception ignored) {
                // Expected when client closes stream immediately upon reaching MAX_ERROR_BODY_BYTES
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofSeconds(5))
                    .streamTotalTimeout(Duration.ofSeconds(10))
                    .build();

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            InvalidRequestException ex = assertThrows(InvalidRequestException.class,
                    () -> provider.stream(sampleRequest(), AbortSignal.none(), null));

            assertEquals(400, ex.statusCode());
            assertNotNull(ex.responseBody());
            int capturedBytes = ex.responseBody().getBytes(StandardCharsets.UTF_8).length;
            assertTrue(capturedBytes <= TransportSupport.MAX_ERROR_BODY_BYTES,
                    "Captured error body must be <= MAX_ERROR_BODY_BYTES, actual=" + capturedBytes);
            assertEquals(TransportSupport.MAX_ERROR_BODY_BYTES, capturedBytes);
            assertTrue(ex.responseBody().startsWith("bad-req-"));
            assertEquals(0, TransportSupport.pendingStreamWatchdogCount(),
                    "Error-body watchdog must be cleaned up after oversized 400 read");
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void abortSignalWhileReadingStalledErrorBodyThrowsAbortedAndCleansWatchdog() throws Exception {
        CountDownLatch partialSent = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("ai-err-abort-srv-");
        server.setExecutor(exec);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"error\":{\"message\":\"stalled".getBytes(StandardCharsets.UTF_8));
                out.flush();
                partialSent.countDown();
                releaseServer.await(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected on abort close
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ProviderConfig cfg = ProviderConfig.builder("openai", baseUrl)
                    .apiKey("test-key")
                    .readTimeout(Duration.ofSeconds(5))
                    .streamIdleTimeout(Duration.ofSeconds(10))
                    .streamTotalTimeout(Duration.ofSeconds(30))
                    .build();

            AbortSignal.Controller ctrl = AbortSignal.create();
            HuskyExecutors.startThread("test-error-body-abort", () -> {
                try {
                    if (partialSent.await(3, TimeUnit.SECONDS)) {
                        Thread.sleep(30);
                        ctrl.abort("cancelled during error read");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });

            OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(cfg);
            long startNanos = System.nanoTime();
            AbortSignal.AbortedException ex = assertThrows(AbortSignal.AbortedException.class,
                    () -> provider.stream(sampleRequest(), ctrl.signal(), null));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertEquals("cancelled during error read", ex.getMessage());
            assertTrue(elapsedMs < 3_000L,
                    "Expected abort during stalled error body to return immediately, elapsedMs=" + elapsedMs);
            assertEquals(0, TransportSupport.pendingStreamWatchdogCount(),
                    "Error-body watchdog must be cleaned up on external abort");
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void errorBodyReadTimeoutCapsDefaultsAndUsesSmallestPositiveConfiguredTimeout() {
        ProviderConfig unlimitedStreams = ProviderConfig.builder("openai", "http://127.0.0.1:9999")
                .readTimeout(Duration.ofMinutes(5))
                .streamIdleTimeout(Duration.ZERO)
                .streamTotalTimeout(Duration.ZERO)
                .build();
        assertEquals(Duration.ofSeconds(15), TransportSupport.computeErrorBodyReadTimeout(unlimitedStreams));

        ProviderConfig shortRead = ProviderConfig.builder("openai", "http://127.0.0.1:9999")
                .readTimeout(Duration.ofMillis(120))
                .streamIdleTimeout(Duration.ofSeconds(5))
                .streamTotalTimeout(Duration.ofSeconds(10))
                .build();
        assertEquals(Duration.ofMillis(120), TransportSupport.computeErrorBodyReadTimeout(shortRead));

        ProviderConfig shortIdle = ProviderConfig.builder("openai", "http://127.0.0.1:9999")
                .readTimeout(Duration.ofSeconds(5))
                .streamIdleTimeout(Duration.ofMillis(150))
                .streamTotalTimeout(Duration.ofSeconds(10))
                .build();
        assertEquals(Duration.ofMillis(150), TransportSupport.computeErrorBodyReadTimeout(shortIdle));

        ProviderConfig shortTotal = ProviderConfig.builder("openai", "http://127.0.0.1:9999")
                .readTimeout(Duration.ofSeconds(5))
                .streamIdleTimeout(Duration.ofSeconds(10))
                .streamTotalTimeout(Duration.ofMillis(180))
                .build();
        assertEquals(Duration.ofMillis(180), TransportSupport.computeErrorBodyReadTimeout(shortTotal));
    }
}
