package dev.openhusky.ai.transport;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class EndpointResolutionAndValidationTest {

    @Test
    void providerConfigValidatesHttpSchemeAndAllowsCaseInsensitiveSchemes() {
        IllegalArgumentException swapped = assertThrows(IllegalArgumentException.class,
                () -> ProviderConfig.builder("litellm", "sk-secret-key").apiKey("https://proxy.example.com").build());
        assertTrue(swapped.getMessage().contains("did you swap baseUrl and apiKey?"));

        assertThrows(IllegalArgumentException.class,
                () -> ProviderConfig.builder("openai", "   ").apiKey("sk-1").build());
        assertThrows(IllegalArgumentException.class,
                () -> ProviderConfig.builder("openai", "api.openai.com").apiKey("sk-1").build());
        assertThrows(IllegalArgumentException.class,
                () -> ProviderConfig.builder("openai", "ftp://api.openai.com").apiKey("sk-1").build());

        ProviderConfig httpUpper = ProviderConfig.builder("ollama", "HTTP://localhost:11434///").build();
        assertEquals("HTTP://localhost:11434", httpUpper.baseUrl());

        ProviderConfig httpsMixed = ProviderConfig.builder("openai", "Https://api.openai.com/v1/").build();
        assertEquals("Https://api.openai.com/v1", httpsMixed.baseUrl());
    }

    @Test
    void resolvesVersionedTerminalAndExplicitEndpointsWithoutDuplication() {
        // Unversioned base URL
        ProviderConfig rootOpenAi = ProviderConfig.builder("openai", "https://api.openai.com").build();
        assertEquals("https://api.openai.com/v1/chat/completions",
                TransportSupport.resolveEndpointUrl(rootOpenAi, "/v1/chat/completions"));

        // Versioned base URLs
        ProviderConfig v1OpenAi = ProviderConfig.builder("openai", "https://api.openai.com/v1").build();
        assertEquals("https://api.openai.com/v1/chat/completions",
                TransportSupport.resolveEndpointUrl(v1OpenAi, "/v1/chat/completions"));

        ProviderConfig zhipuV4 = ProviderConfig.builder("zhipu", "https://open.bigmodel.cn/api/paas/v4").build();
        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions",
                TransportSupport.resolveEndpointUrl(zhipuV4, "/v1/chat/completions"));

        ProviderConfig geminiBeta = ProviderConfig.builder("google", "https://generativelanguage.googleapis.com/v1beta").build();
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                TransportSupport.resolveEndpointUrl(geminiBeta, "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));

        ProviderConfig geminiAlpha = ProviderConfig.builder("google", "https://proxy.example.com/v2alpha1").build();
        assertEquals("https://proxy.example.com/v2alpha1/models/gemini-2.5-flash:generateContent",
                TransportSupport.resolveEndpointUrl(geminiAlpha, "/v1beta/models/gemini-2.5-flash:generateContent"));

        // Terminal base URLs used directly
        for (String terminal : List.of(
                "https://proxy.example.com/custom/chat/completions",
                "https://proxy.example.com/v1/responses",
                "https://proxy.example.com/v1/messages",
                "https://proxy.example.com/v1beta/models/gemini:generateContent",
                "https://proxy.example.com/v1beta/models/gemini:streamGenerateContent?alt=sse"
        )) {
            ProviderConfig cfg = ProviderConfig.builder("custom", terminal).build();
            assertEquals(terminal, TransportSupport.resolveEndpointUrl(cfg, "/v1/chat/completions"));
        }

        // Explicit endpointPath normalized and deduplicated
        ProviderConfig explicitRel = ProviderConfig.builder("custom", "https://proxy.example.com/api")
                .endpointPath("chat/completions")
                .build();
        assertEquals("https://proxy.example.com/api/chat/completions",
                TransportSupport.resolveEndpointUrl(explicitRel, "/v1/chat/completions"));

        ProviderConfig explicitAlreadyPresent = ProviderConfig.builder("custom", "https://proxy.example.com/api/chat/completions")
                .endpointPath("/chat/completions")
                .build();
        assertEquals("https://proxy.example.com/api/chat/completions",
                TransportSupport.resolveEndpointUrl(explicitAlreadyPresent, "/v1/chat/completions"));
    }

    @Test
    void zhipuWithV4BaseUrlAndGeminiTerminalUrlHitExpectedWirePaths() throws IOException {
        AtomicReference<String> capturedUri = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedUri.set(exchange.getRequestURI().toString());
            String path = exchange.getRequestURI().getPath();
            byte[] body;
            String contentType;
            if (path.endsWith(":streamGenerateContent")) {
                contentType = "text/event-stream; charset=utf-8";
                body = ("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"OK\"}]},\"finishReason\":\"STOP\"}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith(":generateContent")) {
                contentType = "application/json";
                body = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"OK\"}]},\"finishReason\":\"STOP\"}]}"
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                contentType = "application/json";
                body = "{\"id\":\"cmpl-1\",\"model\":\"glm-4.5\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}"
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            // 1. Providers.zhipu(apiKey, baseUrl) with /api/paas/v4 suffix hits /api/paas/v4/chat/completions
            ModelSpec glmModel = ModelSpec.custom("glm-4.5", 128_000, 4096);
            OpenAiChatCompletionsProvider zhipu = Providers.zhipu("sk-zhipu", base + "/api/paas/v4");
            ChatResponse zhipuResp = zhipu.complete(
                    ChatRequest.builder(glmModel).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    AbortSignal.none());
            assertEquals("OK", zhipuResp.message().plainText());
            assertEquals("/api/paas/v4/chat/completions", capturedUri.get());

            // 2. Gemini terminal :streamGenerateContent without ?alt=sse gets ?alt=sse appended
            ModelSpec geminiModel = new ModelSpec("gemini-2.5-flash", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                    128_000, 4096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
            GoogleGeminiProvider geminiStream = Providers.gemini("k",
                    base + "/v1beta/models/gemini-2.5-flash:streamGenerateContent");
            ChatResponse gStreamResp = geminiStream.stream(
                    ChatRequest.builder(geminiModel).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    AbortSignal.none(),
                    ev -> {});
            assertEquals("OK", gStreamResp.message().plainText());
            assertEquals("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", capturedUri.get());

            // 3. Gemini terminal :streamGenerateContent?alt=sse is not duplicated
            GoogleGeminiProvider geminiStreamWithQuery = Providers.gemini("k",
                    base + "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse");
            geminiStreamWithQuery.stream(
                    ChatRequest.builder(geminiModel).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    AbortSignal.none(),
                    ev -> {});
            assertEquals("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", capturedUri.get());

            // 4. Gemini terminal :generateContent used directly on complete()
            GoogleGeminiProvider geminiComplete = Providers.gemini("k",
                    base + "/v1beta/models/gemini-2.5-flash:generateContent");
            ChatResponse gCompResp = geminiComplete.complete(
                    ChatRequest.builder(geminiModel).messages(List.of(Message.UserMessage.of("hi"))).build(),
                    AbortSignal.none());
            assertEquals("OK", gCompResp.message().plainText());
            assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", capturedUri.get());
        } finally {
            server.stop(0);
        }
    }
}
