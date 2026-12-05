package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StructuredOutputWireTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;
    private final List<JsonNode> capturedBodies = new ArrayList<>();
    private final AtomicReference<String> responseMode = new AtomicReference<>("openai");

    @BeforeEach
    void setUp() throws IOException {
        capturedBodies.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            capturedBodies.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            String body = switch (responseMode.get()) {
                case "responses" -> """
                        {"id":"resp_1","model":"gpt-5","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"{\\"ok\\":true}"}]}],"usage":{"input_tokens":10,"output_tokens":5}}
                        """;
                case "gemini" -> """
                        {"candidates":[{"content":{"role":"model","parts":[{"text":"{\\"ok\\":true}"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":5}}
                        """;
                case "anthropic" -> """
                        {"id":"msg_1","model":"claude-sonnet-4-20250514","stop_reason":"end_turn","content":[{"type":"text","text":"{\\"ok\\":true}"}],"usage":{"input_tokens":10,"output_tokens":5}}
                        """;
                default -> """
                        {"id":"chatcmpl-1","model":"gpt-4o","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"{\\"ok\\":true}"}}],"usage":{"prompt_tokens":10,"completion_tokens":5}}
                        """;
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        HuskyExecutors.close(serverExecutor);
    }

    @Test
    void openAiChatCompletionsMapsJsonSchemaObjectOnlyAndPromptOnlyModes() throws Exception {
        responseMode.set("openai");
        ModelSpec gpt4o = new ModelSpec("gpt-4o", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        ResponseFormat.JsonSchema schema = ResponseFormat.jsonSchema(
                "Order Summary!@#",
                "Structured order summary",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"],\"additionalProperties\":false}",
                true);

        // 1. JSON_SCHEMA mode
        OpenAiChatCompletionsProvider openAi = Providers.openai("sk-test", baseUrl);
        openAi.complete(ChatRequest.builder(gpt4o)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req1 = capturedBodies.get(0);
        JsonNode rf1 = req1.path("response_format");
        assertEquals("json_schema", rf1.path("type").asText());
        assertEquals("Order_Summary___", rf1.path("json_schema").path("name").asText());
        assertEquals("Structured order summary", rf1.path("json_schema").path("description").asText());
        assertTrue(rf1.path("json_schema").path("strict").asBoolean());
        assertEquals("string", rf1.path("json_schema").path("schema").path("properties").path("id").path("type").asText());

        // 2. JSON_OBJECT_ONLY without tools -> json_object + schema instruction in system prompt
        OpenAiChatCompletionsProvider deepseek = Providers.deepseek("sk-ds", baseUrl);
        ModelSpec dsModel = new ModelSpec("deepseek-chat", "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 8_192, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        deepseek.complete(ChatRequest.builder(dsModel)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req2 = capturedBodies.get(1);
        assertEquals("json_object", req2.path("response_format").path("type").asText());
        assertEquals("system", req2.path("messages").get(0).path("role").asText());
        assertTrue(req2.path("messages").get(0).path("content").asText().contains("JSON Schema"));

        // 3. JSON_OBJECT_ONLY with tools -> omit response_format, keep schema hint
        ToolSpec tool = new ToolSpec("lookup", "Lookup", MAPPER.readTree("{\"type\":\"object\"}"));
        deepseek.complete(ChatRequest.builder(dsModel)
                .messages(List.of(Message.UserMessage.of("go")))
                .tools(List.of(tool))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req3 = capturedBodies.get(2);
        assertTrue(req3.path("response_format").isMissingNode());
        assertTrue(req3.path("messages").get(0).path("content").asText().contains("JSON Schema"));

        // 4. JSON_OBJECT_ONLY with JsonObject -> ensure system prompt mentions json
        deepseek.complete(ChatRequest.builder(dsModel)
                .systemPrompt("Summarize concisely.")
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(ResponseFormat.jsonObject())
                .build(), AbortSignal.none());

        JsonNode req4 = capturedBodies.get(3);
        assertEquals("json_object", req4.path("response_format").path("type").asText());
        assertTrue(req4.path("messages").get(0).path("content").asText().toLowerCase().contains("json"));

        // 5. PROMPT_ONLY -> omit response_format, append instruction
        OpenAiCompat promptOnlyCompat = new OpenAiCompat(
                OpenAiCompat.MaxTokensField.MAX_TOKENS,
                OpenAiCompat.ThinkingFormat.NONE,
                false, true, false, false, false,
                OpenAiCompat.StructuredOutputMode.PROMPT_ONLY);
        OpenAiChatCompletionsProvider promptOnly = new OpenAiChatCompletionsProvider(
                ProviderConfig.builder("custom", baseUrl).apiKey("sk").openAiCompat(promptOnlyCompat).build());
        promptOnly.complete(ChatRequest.builder(dsModel)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(ResponseFormat.jsonObject())
                .build(), AbortSignal.none());

        JsonNode req5 = capturedBodies.get(4);
        assertTrue(req5.path("response_format").isMissingNode());
        assertTrue(req5.path("messages").get(0).path("content").asText().contains("valid JSON object"));
    }

    @Test
    void openAiResponsesMapsFlatTextFormat() {
        responseMode.set("responses");
        ModelSpec gpt5 = new ModelSpec("gpt-5", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
                400_000, 128_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        OpenAiResponsesProvider provider = Providers.openaiResponses("sk-test", baseUrl);

        provider.complete(ChatRequest.builder(gpt5)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(ResponseFormat.jsonSchema(
                        "Result",
                        "Answer payload",
                        "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}",
                        true))
                .build(), AbortSignal.none());

        JsonNode req1 = capturedBodies.get(0);
        JsonNode fmt1 = req1.path("text").path("format");
        assertEquals("json_schema", fmt1.path("type").asText());
        assertEquals("Result", fmt1.path("name").asText());
        assertEquals("Answer payload", fmt1.path("description").asText());
        assertTrue(fmt1.path("strict").asBoolean());
        assertEquals("boolean", fmt1.path("schema").path("properties").path("ok").path("type").asText());

        provider.complete(ChatRequest.builder(gpt5)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(ResponseFormat.jsonObject())
                .build(), AbortSignal.none());
        assertEquals("json_object", capturedBodies.get(1).path("text").path("format").path("type").asText());

        provider.complete(ChatRequest.builder(gpt5)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(ResponseFormat.text())
                .build(), AbortSignal.none());
        assertTrue(capturedBodies.get(2).path("text").isMissingNode());
    }

    @Test
    void googleGeminiSanitizesSchemasAndSuppressesResponseMimeTypeWithTools() throws Exception {
        responseMode.set("gemini");
        ModelSpec gemini = new ModelSpec("gemini-2.5-pro", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        GoogleGeminiProvider provider = Providers.gemini("gem-key", baseUrl);

        String schemaJson = """
                {
                  "$schema": "http://json-schema.org/draft-07/schema#",
                  "type": "object",
                  "additionalProperties": false,
                  "properties": {
                    "note": { "type": ["string", "null"], "description": "Optional note" },
                    "tags": { "anyOf": [ { "type": "array", "items": { "type": "string" } }, { "type": "null" } ] },
                    "meta": { "anyOf": [ { "type": "null" }, { "type": "object", "additionalProperties": false, "properties": { "k": { "type": "integer" } } } ] }
                  },
                  "required": ["note", "tags", "meta"]
                }
                """;
        ResponseFormat.JsonSchema schema = ResponseFormat.jsonSchema("GemResp", schemaJson);

        // 1. No tools -> responseMimeType + sanitized responseSchema
        provider.complete(ChatRequest.builder(gemini)
                .messages(List.of(Message.UserMessage.of("go")))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req1 = capturedBodies.get(0);
        JsonNode gen1 = req1.path("generationConfig");
        assertEquals("application/json", gen1.path("responseMimeType").asText());
        JsonNode rs = gen1.path("responseSchema");
        assertTrue(rs.path("$schema").isMissingNode());
        assertTrue(rs.path("additionalProperties").isMissingNode());
        assertEquals("string", rs.path("properties").path("note").path("type").asText());
        assertTrue(rs.path("properties").path("note").path("nullable").asBoolean());
        assertEquals("Optional note", rs.path("properties").path("note").path("description").asText());
        assertEquals("array", rs.path("properties").path("tags").path("type").asText());
        assertTrue(rs.path("properties").path("tags").path("nullable").asBoolean());
        assertEquals("object", rs.path("properties").path("meta").path("type").asText());
        assertTrue(rs.path("properties").path("meta").path("nullable").asBoolean());
        assertTrue(rs.path("properties").path("meta").path("additionalProperties").isMissingNode());

        // 2. With tools -> must suppress responseMimeType & responseSchema and inject instruction
        ToolSpec tool = new ToolSpec("search", "Search", MAPPER.readTree("{\"type\":\"object\"}"));
        provider.complete(ChatRequest.builder(gemini)
                .messages(List.of(Message.UserMessage.of("go")))
                .tools(List.of(tool))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req2 = capturedBodies.get(1);
        assertTrue(req2.path("generationConfig").path("responseMimeType").isMissingNode());
        assertTrue(req2.path("generationConfig").path("responseSchema").isMissingNode());
        assertTrue(req2.path("systemInstruction").path("parts").get(0).path("text").asText().contains("JSON Schema"));
    }

    @Test
    void anthropicSupportsNativeOutputConfigOnClaude4AndFallsBackOnLegacyAndDeepSeek() {
        responseMode.set("anthropic");
        AnthropicMessagesProvider anthropic = Providers.anthropic("sk-ant", baseUrl);
        ResponseFormat.JsonSchema schema = ResponseFormat.jsonSchema(
                "Analysis",
                "{\"type\":\"object\",\"properties\":{\"summary\":{\"type\":\"string\"},\"nested\":{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\"}}}},\"required\":[\"summary\",\"nested\"]}");

        // 1. Claude 4 -> native output_config.format with additionalProperties: false added
        ModelSpec claude4 = new ModelSpec("claude-sonnet-4-20250514", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 16_384, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        anthropic.complete(ChatRequest.builder(claude4)
                .messages(List.of(Message.UserMessage.of("analyze")))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req1 = capturedBodies.get(0);
        JsonNode outCfg = req1.path("output_config").path("format");
        assertEquals("json_schema", outCfg.path("type").asText());
        assertFalse(outCfg.path("schema").path("additionalProperties").asBoolean(true));
        assertFalse(outCfg.path("schema").path("properties").path("nested").path("additionalProperties").asBoolean(true));

        // 2. Claude 3.7 Sonnet -> also native
        ModelSpec claude37 = new ModelSpec("claude-3-7-sonnet-20250219", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 16_384, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        anthropic.complete(ChatRequest.builder(claude37)
                .messages(List.of(Message.UserMessage.of("analyze")))
                .responseFormat(schema)
                .build(), AbortSignal.none());
        assertEquals("json_schema", capturedBodies.get(1).path("output_config").path("format").path("type").asText());

        // 3. Legacy claude-3-haiku -> fallback to system prompt
        ModelSpec claude3Haiku = new ModelSpec("claude-3-haiku-20240307", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                200_000, 4_096, ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);
        anthropic.complete(ChatRequest.builder(claude3Haiku)
                .messages(List.of(Message.UserMessage.of("analyze")))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req3 = capturedBodies.get(2);
        assertTrue(req3.path("output_config").isMissingNode());
        assertTrue(req3.path("system").get(0).path("text").asText().contains("JSON Schema"));

        // 4. DeepSeek Anthropic-compat proxy -> fallback to system prompt
        AnthropicMessagesProvider dsAnthropic = new AnthropicMessagesProvider(
                ProviderConfig.builder("deepseek", baseUrl).apiKey("sk-ds").build());
        dsAnthropic.complete(ChatRequest.builder(claude4)
                .messages(List.of(Message.UserMessage.of("analyze")))
                .responseFormat(schema)
                .build(), AbortSignal.none());

        JsonNode req4 = capturedBodies.get(3);
        assertTrue(req4.path("output_config").isMissingNode());
        assertTrue(req4.path("system").get(0).path("text").asText().contains("JSON Schema"));

        // 5. JsonObject on Claude 4 -> fallback to system prompt
        anthropic.complete(ChatRequest.builder(claude4)
                .messages(List.of(Message.UserMessage.of("analyze")))
                .responseFormat(ResponseFormat.jsonObject())
                .build(), AbortSignal.none());

        JsonNode req5 = capturedBodies.get(4);
        assertTrue(req5.path("output_config").isMissingNode());
        assertTrue(req5.path("system").get(0).path("text").asText().contains("valid JSON object"));
    }

    @Test
    void preservesLegacyConstructorsAndBuilderRoundTrip() {
        ModelSpec model = ModelSpec.custom("m1", 8_192, 1_024);
        ChatRequest legacyReq = new ChatRequest(
                model, "sys", List.of(), List.of(), 0.2, 500,
                ReasoningEffort.LOW, CacheRetention.NONE, "k", Map.of(), Map.of());
        assertNull(legacyReq.responseFormat());

        ChatRequest withFmt = legacyReq.toBuilder()
                .responseFormat(ResponseFormat.jsonObject())
                .build();
        assertEquals(ResponseFormat.jsonObject(), withFmt.responseFormat());
        assertEquals(ResponseFormat.jsonObject(), withFmt.withModel(model).responseFormat());

        OpenAiCompat legacyCompat = new OpenAiCompat(
                OpenAiCompat.MaxTokensField.MAX_TOKENS,
                OpenAiCompat.ThinkingFormat.NONE,
                false, true, false, false, false);
        assertEquals(OpenAiCompat.StructuredOutputMode.JSON_SCHEMA, legacyCompat.structuredOutputMode());
    }
}
