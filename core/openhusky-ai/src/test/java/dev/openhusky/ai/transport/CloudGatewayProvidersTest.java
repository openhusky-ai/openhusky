package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CloudGatewayProvidersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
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
    void azureOpenAiV1ChatAndResponsesNormalizeEndpointsAndAuthModes() {
        List<String> seenPaths = new CopyOnWriteArrayList<>();
        List<Headers> seenHeaders = new CopyOnWriteArrayList<>();

        server.createContext("/openai/v1/chat/completions", exchange -> {
            seenPaths.add(exchange.getRequestURI().toString());
            seenHeaders.add(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"azure-chat\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });
        server.createContext("/openai/v1/responses", exchange -> {
            seenPaths.add(exchange.getRequestURI().toString());
            seenHeaders.add(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"id\":\"r1\",\"model\":\"gpt-4.1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"azure-resp\"}]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec chatModel = ModelCatalog.defaults().require("gpt-4o");
        ModelSpec respModel = ModelCatalog.defaults().require("gpt-4.1");

        // Host only, /openai, and /openai/v1 all normalize to /openai/v1/chat/completions
        for (String endpoint : List.of(baseUrl, baseUrl + "/openai", baseUrl + "/openai/v1")) {
            OpenAiChatCompletionsProvider p = Providers.azureOpenAi(endpoint, "az-key-1");
            assertEquals("azure-openai", p.id());
            ChatResponse r = p.complete(ChatRequest.builder(chatModel)
                    .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
            assertEquals("azure-chat", r.message().plainText());
        }
        for (int i = 0; i < 3; i++) {
            assertEquals("/openai/v1/chat/completions", seenPaths.get(i));
            assertEquals("az-key-1", seenHeaders.get(i).getFirst("api-key"));
            assertNull(seenHeaders.get(i).getFirst("Authorization"));
        }

        // Entra ID mode via RequestAuth.bearer on Responses API
        OpenAiResponsesProvider entraResponses = Providers.azureOpenAiResponses(
                baseUrl + "/openai", RequestAuth.bearer(() -> "entra-jwt-token"));
        ChatResponse r = entraResponses.complete(ChatRequest.builder(respModel)
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
        assertEquals("azure-resp", r.message().plainText());
        assertEquals("/openai/v1/responses", seenPaths.get(3));
        assertNull(seenHeaders.get(3).getFirst("api-key"));
        assertEquals("Bearer entra-jwt-token", seenHeaders.get(3).getFirst("Authorization"));

        // Auto-detect Azure OpenAI compat
        assertEquals(OpenAiCompat.openai(), OpenAiCompat.autoDetect("azure-openai", "https://custom.local"));
        assertEquals(OpenAiCompat.openai(), OpenAiCompat.autoDetect("custom", "https://my-res.openai.azure.com"));
        assertEquals(OpenAiCompat.openai(), OpenAiCompat.autoDetect("custom", "https://my-res.services.ai.azure.com"));
    }

    @Test
    void azureOpenAiLegacyDeploymentFormatsPathAndQueryAndRejectsUnsafeInput() {
        AtomicReference<String> seenUri = new AtomicReference<>();
        AtomicReference<Headers> seenHeaders = new AtomicReference<>();

        server.createContext("/openai/deployments/", exchange -> {
            seenUri.set(exchange.getRequestURI().toString());
            seenHeaders.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"id\":\"c1\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"legacy-ok\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        OpenAiChatCompletionsProvider legacy = Providers.azureOpenAiLegacy(
                baseUrl + "/openai/v1", "my-gpt4o-deploy", "2024-10-21", "az-legacy-key");
        ChatResponse resp = legacy.complete(ChatRequest.builder(ModelSpec.custom("gpt-4o", 128_000, 4_096))
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());

        assertEquals("legacy-ok", resp.message().plainText());
        assertEquals("/openai/deployments/my-gpt4o-deploy/chat/completions?api-version=2024-10-21", seenUri.get());
        assertEquals("az-legacy-key", seenHeaders.get().getFirst("api-key"));
        assertNull(seenHeaders.get().getFirst("Authorization"));

        assertThrows(IllegalArgumentException.class,
                () -> Providers.azureOpenAiLegacy(baseUrl, "../bad", "2024-10-21", "k"));
        assertThrows(IllegalArgumentException.class,
                () -> Providers.azureOpenAiLegacy(baseUrl, "dep", "2024?x=1", "k"));
        assertThrows(IllegalArgumentException.class,
                () -> Providers.azureOpenAi("sk-swapped-key", "https://my-res.openai.azure.com"));
    }

    @Test
    void vertexAiGeminiResolvesRegionalGlobalExpressAndProxyEndpointsAndRejectsPathInjection() {
        ModelSpec gemini = ModelCatalog.defaults().require("gemini-2.5-pro");

        GoogleGeminiProvider regional = Providers.vertexAiGemini(
                "my-proj", "us-central1", RequestAuth.bearer(() -> "tok"));
        assertEquals("vertex-ai", regional.id());
        assertEquals(
                "https://us-central1-aiplatform.googleapis.com/v1/projects/my-proj/locations/us-central1/publishers/google/models/gemini-2.5-pro:generateContent",
                regional.resolveGeminiEndpoint(gemini, false));
        assertEquals(
                "https://us-central1-aiplatform.googleapis.com/v1/projects/my-proj/locations/us-central1/publishers/google/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
                regional.resolveGeminiEndpoint(gemini, true));

        GoogleGeminiProvider global = Providers.vertexAiGemini(
                "my-proj", "GLOBAL", RequestAuth.bearer(() -> "tok"));
        assertEquals(
                "https://aiplatform.googleapis.com/v1/projects/my-proj/locations/global/publishers/google/models/gemini-2.5-pro:generateContent",
                global.resolveGeminiEndpoint(gemini, false));
        assertEquals(
                "https://aiplatform.googleapis.com/v1/projects/my-proj/locations/global/publishers/google/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
                global.resolveGeminiEndpoint(gemini, true));

        GoogleGeminiProvider express = Providers.vertexAiGeminiExpress("vertex-express-key");
        assertEquals(
                "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-pro:generateContent",
                express.resolveGeminiEndpoint(gemini, false));
        assertEquals(
                "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
                express.resolveGeminiEndpoint(gemini, true));

        // Custom /publishers/google proxy baseUrl
        GoogleGeminiProvider proxy = new GoogleGeminiProvider(
                ProviderConfig.builder("vertex-proxy", "https://proxy.corp.internal/v1/publishers/google")
                        .requestAuth(RequestAuth.bearer(() -> "tok"))
                        .build());
        assertEquals(
                "https://proxy.corp.internal/v1/publishers/google/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
                proxy.resolveGeminiEndpoint(gemini, true));

        // Path injection rejected
        assertThrows(IllegalArgumentException.class,
                () -> Providers.vertexAiGemini("proj/../../evil", "us-central1", RequestAuth.none()));
        assertThrows(IllegalArgumentException.class,
                () -> Providers.vertexAiGemini("my-proj", "us-central1?key=x", RequestAuth.none()));

        // Express mode sends x-goog-api-key header, NEVER query param
        AtomicReference<String> seenUri = new AtomicReference<>();
        AtomicReference<Headers> seenHeaders = new AtomicReference<>();
        server.createContext("/v1/publishers/google/models/", exchange -> {
            seenUri.set(exchange.getRequestURI().toString());
            seenHeaders.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"express-ok\"}]},\"finishReason\":\"STOP\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });
        GoogleGeminiProvider localExpress = Providers.vertexAiGeminiExpress("v-key-123", baseUrl);
        ChatResponse resp = localExpress.complete(ChatRequest.builder(gemini)
                .messages(List.of(Message.UserMessage.of("hi"))).build(), AbortSignal.none());
        assertEquals("express-ok", resp.message().plainText());
        assertEquals("/v1/publishers/google/models/gemini-2.5-pro:generateContent", seenUri.get());
        assertFalse(seenUri.get().contains("key="));
        assertEquals("v-key-123", seenHeaders.get().getFirst("x-goog-api-key"));
    }

    @Test
    void multiTurnThinkingSignaturesSurviveOnVertexAiAndAzureOpenAiResponses() throws Exception {
        // 1. Vertex AI Gemini thoughtSignature preservation across Turn 1 -> Turn 2
        List<JsonNode> vertexRequests = new CopyOnWriteArrayList<>();
        server.createContext("/v1/projects/p1/locations/global/publishers/google/models/", exchange -> {
            vertexRequests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = ("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                    + "{\"text\":\"deep thought\",\"thought\":true,\"thoughtSignature\":\"sig-vertex-abc\"},"
                    + "{\"text\":\"answer 1\"}"
                    + "]},\"finishReason\":\"STOP\"}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec catalogGemini = ModelCatalog.defaults().require("gemini-2.5-pro");
        assertEquals("google", catalogGemini.provider()); // differs from config.providerId() = "vertex-ai"!
        GoogleGeminiProvider vertex = Providers.vertexAiGemini("p1", "global", RequestAuth.bearer(() -> "tok"), baseUrl);

        ChatResponse turn1 = vertex.complete(ChatRequest.builder(catalogGemini)
                .messages(List.of(Message.UserMessage.of("Q1"))).build(), AbortSignal.none());
        assertEquals("vertex-ai", turn1.message().metadata().get("provider"));

        vertex.complete(ChatRequest.builder(catalogGemini)
                .messages(List.of(
                        Message.UserMessage.of("Q1"),
                        turn1.message(),
                        Message.UserMessage.of("Q2")))
                .build(), AbortSignal.none());

        JsonNode turn2Payload = vertexRequests.get(1);
        JsonNode modelParts = turn2Payload.path("contents").get(1).path("parts");
        assertEquals("sig-vertex-abc", modelParts.get(0).path("thoughtSignature").asText());

        // 2. Azure OpenAI Responses reasoning.encrypted_content preservation across Turn 1 -> Turn 2
        List<JsonNode> azureRequests = new CopyOnWriteArrayList<>();
        server.createContext("/openai/v1/responses", exchange -> {
            azureRequests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = ("{\"id\":\"r1\",\"model\":\"gpt-5\",\"status\":\"completed\",\"output\":["
                    + "{\"type\":\"reasoning\",\"id\":\"rs_1\",\"encrypted_content\":\"enc-blob-xyz\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"step\"}]},"
                    + "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"done\"}]}"
                    + "]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        ModelSpec catalogGpt5 = ModelCatalog.defaults().require("gpt-5");
        assertEquals("openai", catalogGpt5.provider()); // differs from config.providerId() = "azure-openai"!
        OpenAiResponsesProvider azureResp = Providers.azureOpenAiResponses(baseUrl, "az-key");

        ChatResponse azTurn1 = azureResp.complete(ChatRequest.builder(catalogGpt5)
                .messages(List.of(Message.UserMessage.of("Q1")))
                .reasoningEffort(ReasoningEffort.MEDIUM)
                .build(), AbortSignal.none());
        assertEquals("azure-openai", azTurn1.message().metadata().get("provider"));

        azureResp.complete(ChatRequest.builder(catalogGpt5)
                .messages(List.of(
                        Message.UserMessage.of("Q1"),
                        azTurn1.message(),
                        Message.UserMessage.of("Q2")))
                .reasoningEffort(ReasoningEffort.MEDIUM)
                .build(), AbortSignal.none());

        JsonNode azTurn2Input = azureRequests.get(1).path("input");
        assertEquals("reasoning", azTurn2Input.get(1).path("type").asText());
        assertEquals("enc-blob-xyz", azTurn2Input.get(1).path("encrypted_content").asText());
    }

    @Test
    void volcengineArkResolvesEndpointAutoDetectsCompatAndHandlesThinkingPerModelCapability() throws Exception {
        List<JsonNode> capturedPayloads = new CopyOnWriteArrayList<>();
        AtomicReference<String> seenPath = new AtomicReference<>();

        server.createContext("/api/v3/chat/completions", exchange -> {
            seenPath.set(exchange.getRequestURI().toString());
            capturedPayloads.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] ok = "{\"id\":\"c1\",\"model\":\"doubao-seed-1-6\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ark-ok\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(ok); }
        });

        assertEquals(OpenAiCompat.volcengineArk(),
                OpenAiCompat.autoDetect("volcengine-ark", "https://custom.local"));
        assertEquals(OpenAiCompat.volcengineArk(),
                OpenAiCompat.autoDetect("custom", "https://ark.cn-beijing.volces.com/api/v3"));
        assertEquals(OpenAiCompat.volcengineArk(),
                OpenAiCompat.autoDetect("custom", "https://ark.ap-southeast.bytepluses.com/api/v3"));

        OpenAiChatCompletionsProvider ark = Providers.volcengineArk("ark-key", baseUrl + "/api/v3");
        assertEquals("volcengine-ark", ark.id());

        ModelSpec thinkingModel = ModelCatalog.defaults().require("doubao-seed-1-6");
        ModelSpec nonThinkingModel = ModelCatalog.defaults().require("doubao-1-5-pro-32k");

        // 1. Thinking model with HIGH -> thinking.type = "enabled"
        ark.complete(ChatRequest.builder(thinkingModel)
                .messages(List.of(Message.UserMessage.of("hi")))
                .reasoningEffort(ReasoningEffort.HIGH)
                .build(), AbortSignal.none());

        // 2. Thinking model with NONE -> thinking.type = "disabled"
        ark.complete(ChatRequest.builder(thinkingModel)
                .messages(List.of(Message.UserMessage.of("hi")))
                .reasoningEffort(ReasoningEffort.NONE)
                .build(), AbortSignal.none());

        // 3. Non-thinking model with NONE -> NO "thinking" field emitted
        ark.complete(ChatRequest.builder(nonThinkingModel)
                .messages(List.of(Message.UserMessage.of("hi")))
                .reasoningEffort(ReasoningEffort.NONE)
                .build(), AbortSignal.none());

        assertEquals("/api/v3/chat/completions", seenPath.get());
        assertEquals("enabled", capturedPayloads.get(0).path("thinking").path("type").asText());
        assertEquals("disabled", capturedPayloads.get(1).path("thinking").path("type").asText());
        assertTrue(capturedPayloads.get(2).path("thinking").isMissingNode());
    }
}
