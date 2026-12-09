package dev.openhusky.ai.provider;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LlmClientPingTest {

    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4096);

    @Test
    void pingSuccessSendsMinimalRequestAndReturnsPreview() {
        AtomicReference<ChatRequest> captured = new AtomicReference<>();
        LlmClient client = LlmClient.of((request, signal, onEvent) -> {
            captured.set(request);
            return new ChatResponse(
                    Message.AssistantMessage.text("  OK  "),
                    StopReason.END_TURN,
                    new TokenUsage(5, 1, 0, 0),
                    "gpt-4o-mini-2026"
            );
        });

        LlmClient.PingResult result = client.ping(MODEL);
        assertTrue(result.ok());
        assertTrue(result.latencyMs() >= 0L);
        assertEquals("gpt-4o-mini-2026", result.modelId());
        assertEquals("OK", result.replyPreview());
        assertNull(result.error());

        ChatRequest req = captured.get();
        assertNotNull(req);
        assertEquals(1, req.messages().size());
        assertEquals("Reply OK", req.messages().get(0).plainText());
        assertEquals(16, req.maxOutputTokens());
        assertNull(req.temperature());
        assertEquals(ReasoningEffort.NONE, req.reasoningEffort());
    }

    @Test
    void pingFailureNeverThrowsAndRedactsSecrets() {
        LlmClient client = LlmClient.of((request, signal, onEvent) -> {
            throw new AuthException(
                    "Unauthorized for Bearer super-secret-bearer-token and key sk-ant-api03-verysecret123 and AIzaSyDummyGoogleKey123456",
                    "openai",
                    401,
                    null,
                    null);
        });

        LlmClient.PingResult result = client.ping(MODEL);
        assertFalse(result.ok());
        assertEquals(MODEL.id(), result.modelId());
        assertEquals("", result.replyPreview());
        assertNotNull(result.error());
        assertFalse(result.error().contains("super-secret-bearer-token"), "Bearer token leaked: " + result.error());
        assertFalse(result.error().contains("verysecret123"), "sk- key leaked: " + result.error());
        assertFalse(result.error().contains("DummyGoogleKey"), "Google key leaked: " + result.error());
        assertTrue(result.error().contains("Bearer [REDACTED]"));
        assertTrue(result.error().contains("sk-[REDACTED]"));
        assertTrue(result.error().contains("AIza[REDACTED]"));
    }

    @Test
    void pingEnforcesHardTimeoutViaAbortSignalOnSlowWireServer() throws IOException {
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            handlerEntered.countDown();
            try {
                releaseServer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            // Warm up lazy shared ObjectMapper & HttpClient before timing the wire ping so cold JVM
            // SSLContext/SelectorManager init on slow CI runners cannot expire the timeout pre-connect.
            assertNotNull(ProviderConfig.sharedObjectMapper());
            assertNotNull(ProviderConfig.sharedHttpClient());

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            LlmClient client = LlmClient.of(Providers.openai("sk-test-secret-key", baseUrl));

            long t0 = System.nanoTime();
            LlmClient.PingResult result = client.ping(MODEL, Duration.ofMillis(750));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertFalse(result.ok());
            assertEquals("", result.replyPreview());
            assertNotNull(result.error());
            assertTrue(result.error().contains("timed out"), "Expected timeout error, got: " + result.error());
            assertTrue(elapsedMs < 4000, "Ping should abort promptly on timeout, took " + elapsedMs + " ms");
            assertTrue(handlerEntered.await(1, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(e);
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }
}
