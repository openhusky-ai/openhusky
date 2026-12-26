package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolResult;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline encoding verification for RFC-032's flat 3-property {@code search_tools} schema
 * across OpenAI Chat, OpenAI Responses, Anthropic Messages, and Google Gemini request encoders.
 */
class ToolDiscoverySchemaEncodingTest {

    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);

    private static ChatRequest request() {
        var captured = new AtomicReference<ChatRequest>();
        AgentTool tool = new AgentTool() {
            public ToolSpec spec() {
                return new ToolSpec("get_order", "Lookup", ProviderConfig.sharedObjectMapper().createObjectNode());
            }
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return fail("No calls expected");
            }
        };
        try (var runtime = AgentRuntime.builder().model(MODEL).tool(tool)
                .provider((request, signal, sink) -> {
                    captured.set(request);
                    return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
                })
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> ToolDiscoveryConfig.Exposure.deferred("orders")).build()).build()) {
            runtime.openSession("wire", Principal.of("tester")).prompt("Find tools");
            return captured.get();
        }
    }

    private static void assertFiveFlatProperties(JsonNode schema) {
        assertTrue(schema.isObject(), "Schema must be an object node");
        assertFalse(schema.has("oneOf"), "Must not use oneOf");
        assertFalse(schema.has("anyOf"), "Must not use anyOf");
        JsonNode props = schema.path("properties");
        assertEquals(5, props.size(), "search_tools must expose exactly 5 flat properties");
        assertEquals("string", props.path("query").path("type").asText());
        assertEquals("array", props.path("names").path("type").asText());
        assertEquals("string", props.path("names").path("items").path("type").asText());
        assertEquals("integer", props.path("limit").path("type").asText());
        assertEquals("array", props.path("unload").path("type").asText());
        assertEquals("string", props.path("unload").path("items").path("type").asText());
        assertEquals("boolean", props.path("reset").path("type").asText());
    }

    @Test
    void openAiChatEncodesSearchToolsFlatSchema() {
        ProviderConfig cfg = ProviderConfig.builder("openai", "https://api.openai.com/v1").build();
        ObjectNode payload = OpenAiChatRequestEncoder.buildPayload(request(), cfg, false);
        JsonNode fn = payload.path("tools").get(0).path("function");
        assertEquals("search_tools", fn.path("name").asText());
        assertFiveFlatProperties(fn.path("parameters"));
    }

    @Test
    void openAiResponsesEncodesSearchToolsFlatSchema() {
        ProviderConfig cfg = ProviderConfig.builder("openai", "https://api.openai.com/v1").build();
        ObjectNode payload = OpenAiResponsesRequestEncoder.buildPayload(request(), cfg, false);
        JsonNode tool = payload.path("tools").get(0);
        assertEquals("search_tools", tool.path("name").asText());
        assertFiveFlatProperties(tool.path("parameters"));
    }

    @Test
    void anthropicEncodesSearchToolsFlatSchema() {
        ProviderConfig cfg = ProviderConfig.builder("anthropic", "https://api.anthropic.com").build();
        ObjectNode payload = AnthropicRequestEncoder.buildPayload(request(), cfg, false);
        JsonNode tool = payload.path("tools").get(0);
        assertEquals("search_tools", tool.path("name").asText());
        assertFiveFlatProperties(tool.path("input_schema"));
    }

    @Test
    void geminiEncodesSearchToolsFlatSchema() {
        ProviderConfig cfg = ProviderConfig.builder("google", "https://generativelanguage.googleapis.com").build();
        ObjectNode payload = GeminiRequestEncoder.buildPayload(request(), cfg);
        JsonNode fn = payload.path("tools").get(0).path("functionDeclarations").get(0);
        assertEquals("search_tools", fn.path("name").asText());
        JsonNode params = fn.path("parameters");
        assertFalse(params.has("oneOf"));
        assertFalse(params.has("anyOf"));
        assertFalse(params.has("additionalProperties"), "Gemini encoder strips disallowed schema fields");
        JsonNode props = params.path("properties");
        assertEquals(5, props.size(), "Gemini must preserve all 5 flat properties");
        assertEquals("STRING", props.path("query").path("type").asText().toUpperCase());
        assertEquals("ARRAY", props.path("names").path("type").asText().toUpperCase());
        assertEquals("INTEGER", props.path("limit").path("type").asText().toUpperCase());
        assertEquals("ARRAY", props.path("unload").path("type").asText().toUpperCase());
        assertEquals("BOOLEAN", props.path("reset").path("type").asText().toUpperCase());
    }
}
