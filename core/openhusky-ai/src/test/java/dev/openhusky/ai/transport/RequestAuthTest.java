package dev.openhusky.ai.transport;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RequestAuthTest {

    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        HuskyExecutors.close(serverExecutor);
    }

    @Test
    void factoryMethodsNormalizeAndFailClosedWithoutLeakingSecrets() {
        RequestAuth.RequestContext ctx = new RequestAuth.RequestContext(
                "acme-gw", "POST", URI.create("https://gw.example.com/v1/chat/completions"),
                "{\"secret\":\"payload\"}".getBytes(StandardCharsets.UTF_8));
        assertFalse(ctx.toString().contains("payload"));
        assertTrue(ctx.toString().contains("bodyBytes=20"));

        // bearer strips duplicate "Bearer " prefix (case-insensitive)
        assertEquals(Map.of("Authorization", "Bearer tok-123"),
                RequestAuth.bearer(() -> "  bearer tok-123  ").headers(ctx));
        assertEquals(Map.of("Authorization", "Bearer tok-456"),
                RequestAuth.bearer(() -> "tok-456").headers(ctx));

        // bearer fails closed on null or blank
        assertThrows(AuthException.class, () -> RequestAuth.bearer(() -> null).headers(ctx));
        assertThrows(AuthException.class, () -> RequestAuth.bearer(() -> "   ").headers(ctx));
        assertThrows(AuthException.class, () -> RequestAuth.bearer(() -> "Bearer   ").headers(ctx));

        // header factory
        assertEquals(Map.of("x-custom-key", "val-1"),
                RequestAuth.header(" x-custom-key ", () -> " val-1 ").headers(ctx));
        assertThrows(IllegalArgumentException.class, () -> RequestAuth.header("   ", () -> "v"));
        assertThrows(AuthException.class, () -> RequestAuth.header("x-key", () -> "").headers(ctx));

        // dynamicHeaders and none
        assertEquals(Map.of("x-a", "1", "x-b", "2"),
                RequestAuth.dynamicHeaders(() -> Map.of("x-a", "1", "x-b", "2")).headers(ctx));
        assertEquals(Map.of(), RequestAuth.dynamicHeaders(() -> null).headers(ctx));
        assertEquals(Map.of(), RequestAuth.none().headers(ctx));
    }

    @Test
    void dynamicTokenRefreshesOnRetryAttemptAndAuthExceptionNeverLeaksSecret() {
        AtomicInteger attempts = new AtomicInteger(0);
        List<String> seenAuthHeaders = new CopyOnWriteArrayList<>();

        server.createContext("/v1/chat/completions", exchange -> {
            int attempt = attempts.incrementAndGet();
            seenAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            if (attempt == 1) {
                byte[] err = "{\"error\":{\"message\":\"rate limited\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            byte[] ok = ("data: {\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(ok);
            }
        });

        AtomicInteger tokenSeq = new AtomicInteger(0);
        OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("corp-gw", baseUrl)
                        .requestAuth(RequestAuth.bearer(() -> "rotating-token-" + tokenSeq.incrementAndGet()))
                        .build());

        LlmClient client = new LlmClient(provider, List.of(RetryInterceptor.builder()
                .maxRetries(2)
                .initialBackoff(Duration.ofMillis(1))
                .maxBackoff(Duration.ofMillis(5))
                .jitterFactor(0.0)
                .build()));

        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        ChatResponse response = client.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none());

        assertEquals("ok", response.message().plainText());
        assertEquals(List.of("Bearer rotating-token-1", "Bearer rotating-token-2"), seenAuthHeaders);

        // Runtime failure inside RequestAuth wraps in AuthException without leaking credentials
        String secretValue = "SUPER_SECRET_CRED_999";
        OpenAiChatCompletionsProvider failingProvider = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("corp-gw", baseUrl)
                        .requestAuth(ctx -> {
                            throw new IllegalStateException("Vault error for " + secretValue);
                        })
                        .build());
        AuthException authEx = assertThrows(AuthException.class, () -> failingProvider.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("hi"))).build(),
                AbortSignal.none()));
        assertFalse(authEx.getMessage().contains(secretValue));
        assertTrue(authEx.getMessage().contains("IllegalStateException"));
    }

    @Test
    void customHmacSignerReceivesExactRequestContextAndBodyBytes() throws Exception {
        AtomicReference<String> capturedSignature = new AtomicReference<>();
        AtomicReference<byte[]> capturedServerBody = new AtomicReference<>();
        AtomicReference<RequestAuth.RequestContext> capturedCtx = new AtomicReference<>();

        server.createContext("/v1/chat/completions", exchange -> {
            capturedSignature.set(exchange.getRequestHeaders().getFirst("X-Hmac-Sha256"));
            capturedServerBody.set(exchange.getRequestBody().readAllBytes());
            byte[] ok = ("{\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"signed\"},\"finish_reason\":\"stop\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(ok);
            }
        });

        byte[] hmacKey = "test-hmac-secret".getBytes(StandardCharsets.UTF_8);
        RequestAuth hmacAuth = ctx -> {
            capturedCtx.set(ctx);
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
                String sig = HexFormat.of().formatHex(mac.doFinal(ctx.body()));
                return Map.of("X-Hmac-Sha256", sig);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        OpenAiChatCompletionsProvider provider = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("hmac-gw", baseUrl).requestAuth(hmacAuth).build());

        ModelSpec model = ModelSpec.custom("gpt-4o", 128_000, 4_096);
        ChatResponse response = provider.complete(
                ChatRequest.builder(model).messages(List.of(Message.UserMessage.of("sign me"))).build(),
                AbortSignal.none());

        assertEquals("signed", response.message().plainText());
        assertNotNull(capturedCtx.get());
        assertEquals("hmac-gw", capturedCtx.get().providerId());
        assertEquals("POST", capturedCtx.get().method());
        assertEquals(URI.create(baseUrl + "/v1/chat/completions"), capturedCtx.get().uri());
        assertArrayEquals(capturedServerBody.get(), capturedCtx.get().body());

        Mac verifyMac = Mac.getInstance("HmacSHA256");
        verifyMac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
        String expectedSig = HexFormat.of().formatHex(verifyMac.doFinal(capturedServerBody.get()));
        assertEquals(expectedSig, capturedSignature.get());
    }

    @Test
    void dualAuthSuppressionAcrossAllFourWireProvidersAndHeaderPrecedence() {
        AtomicReference<Headers> chatHeaders = new AtomicReference<>();
        AtomicReference<Headers> respHeaders = new AtomicReference<>();
        AtomicReference<Headers> anthHeaders = new AtomicReference<>();
        AtomicReference<Headers> gemHeaders = new AtomicReference<>();

        server.createContext("/v1/chat/completions", exchange -> {
            chatHeaders.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });
        server.createContext("/v1/responses", exchange -> {
            respHeaders.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"id\":\"r1\",\"model\":\"gpt-4.1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });
        server.createContext("/v1/messages", exchange -> {
            anthHeaders.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"id\":\"m1\",\"model\":\"claude-sonnet-4-5-20250929\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });
        server.createContext("/v1beta/models/gemini-2.5-flash:generateContent", exchange -> {
            gemHeaders.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        // 1. OpenAI Chat + header precedence: extraHeaders > requestAuth > defaultHeaders > protocolHeaders
        OpenAiChatCompletionsProvider chatProvider = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("openai", baseUrl)
                        .apiKey("STATIC_SHOULD_NOT_SEND")
                        .defaultHeaders(Map.of(
                                "Authorization", "Bearer FROM_DEFAULT",
                                "X-Precedence", "default",
                                "X-Auth-Win", "default"))
                        .requestAuth(ctx -> Map.of(
                                "Authorization", "Bearer FROM_REQUEST_AUTH",
                                "X-Auth-Win", "requestAuth",
                                "X-Precedence", "requestAuth"))
                        .build());
        chatProvider.complete(ChatRequest.builder(ModelSpec.custom("gpt-4o", 128_000, 4_096))
                .messages(List.of(Message.UserMessage.of("hi")))
                .extraHeaders(Map.of("X-Precedence", "extra"))
                .build(), AbortSignal.none());

        assertEquals("Bearer FROM_REQUEST_AUTH", chatHeaders.get().getFirst("Authorization"));
        assertEquals("requestAuth", chatHeaders.get().getFirst("X-Auth-Win"));
        assertEquals("extra", chatHeaders.get().getFirst("X-Precedence"));

        // 2. OpenAI Responses suppresses static apiKey when RequestAuth.none() is configured
        OpenAiResponsesProvider respProvider = new OpenAiResponsesProvider(
                ProviderConfig.builder("openai", baseUrl)
                        .apiKey("STATIC_SHOULD_NOT_SEND")
                        .requestAuth(RequestAuth.none())
                        .build());
        respProvider.complete(ChatRequest.builder(ModelSpec.custom("gpt-4.1", 128_000, 4_096))
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
        assertNull(respHeaders.get().getFirst("Authorization"));

        // 3. Anthropic keeps anthropic-version, omits x-api-key when requestAuth != null
        AnthropicMessagesProvider anthProvider = new AnthropicMessagesProvider(
                ProviderConfig.builder("anthropic", baseUrl)
                        .apiKey("STATIC_SHOULD_NOT_SEND")
                        .requestAuth(RequestAuth.bearer(() -> "anth-oauth"))
                        .build());
        anthProvider.complete(ChatRequest.builder(ModelSpec.custom("claude-sonnet-4-5-20250929", 200_000, 4_096))
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
        assertEquals("2023-06-01", anthHeaders.get().getFirst("anthropic-version"));
        assertNull(anthHeaders.get().getFirst("x-api-key"));
        assertEquals("Bearer anth-oauth", anthHeaders.get().getFirst("Authorization"));

        // 4. Gemini omits x-goog-api-key when requestAuth != null
        GoogleGeminiProvider gemProvider = new GoogleGeminiProvider(
                ProviderConfig.builder("google", baseUrl)
                        .apiKey("STATIC_SHOULD_NOT_SEND")
                        .requestAuth(RequestAuth.bearer(() -> "gcp-adc-token"))
                        .build());
        gemProvider.complete(ChatRequest.builder(ModelSpec.custom("gemini-2.5-flash", 128_000, 4_096))
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
        assertNull(gemHeaders.get().getFirst("x-goog-api-key"));
        assertEquals("Bearer gcp-adc-token", gemHeaders.get().getFirst("Authorization"));
    }

    @Test
    void legacyTwelveArgProviderConfigConstructorRemainsCompatible() {
        ProviderConfig legacy = new ProviderConfig(
                "openai",
                baseUrl,
                "sk-legacy",
                "",
                Duration.ofSeconds(10),
                Duration.ofSeconds(30),
                Duration.ofSeconds(60),
                Duration.ofMinutes(5),
                Map.of("X-Test", "1"),
                true,
                null,
                OpenAiCompat.openai()
        );
        assertNull(legacy.requestAuth());
        assertEquals("sk-legacy", legacy.apiKey());
        assertEquals("openai", legacy.providerId());
    }
}
