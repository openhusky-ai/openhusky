package io.github.huskyruntime.mcp;

import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.Providers;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.Principal;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live end-to-end verification wiring {@link McpToolkit} (real child-process stdio MCP server)
 * into {@link AgentRuntime} against both Google Gemini ({@code gemini-4-hydrogen}) and
 * LiteLLM OpenAI ({@code deepseek-v4-1-flash-1017}), proving 3-provider MCP tool-name compliance,
 * permission wildcard enforcement, and live tool execution.
 */
@Tag("live")
class McpLiveIntegrationTest {

    private static List<String> mockStdioCommand() {
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        String classpath = System.getProperty("java.class.path");
        return List.of(javaBin, "-cp", classpath, MockStdioMcpServer.class.getName());
    }

    @Test
    void liveGeminiAndDeepSeekExecuteStdioMcpToolsThroughAgentRuntime() {
        String googleKey = System.getenv("GOOGLE_AI_STUDIO_API_KEY");
        String litellmUrl = System.getenv("LITELLM_BASE_URL");
        String litellmKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(googleKey != null && !googleKey.isBlank(), "GOOGLE_AI_STUDIO_API_KEY not set");
        Assumptions.assumeTrue(litellmUrl != null && !litellmUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(litellmKey != null && !litellmKey.isBlank(), "LITELLM_API_KEY not set");

        ModelSpec geminiModel = new ModelSpec(
                "gemini-4-hydrogen", "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, new ModelSpec.Capabilities(true, true, true, true), ModelSpec.Pricing.ZERO);
        ModelSpec deepseekModel = new ModelSpec(
                "deepseek-v4-1-flash-1017", "litellm", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, new ModelSpec.Capabilities(true, false, false, true), ModelSpec.Pricing.ZERO);

        try (McpToolkit mcp = McpToolkit.builder()
                .stdioServer("demo", mockStdioCommand())
                .build()) {

            assertFalse(mcp.tools().isEmpty(), "Expected tools from stdio MCP server");

            // 1. Google Gemini 4 Hydrogen executing stdio MCP tool (mcp__demo__echo)
            AgentRuntime geminiRuntime = AgentRuntime.builder()
                    .llmClient(LlmClient.of(Providers.gemini(googleKey)))
                    .model(geminiModel)
                    .reasoningEffort(ReasoningEffort.LOW)
                    .maxOutputTokens(2048)
                    .systemPrompt("Always call the provided MCP echo tool when asked to echo text.")
                    .tools(mcp.tools())
                    .permissionPolicy(PermissionPolicy.failClosed().allow("mcp__demo__*").build())
                    .build();

            List<AgentEvent> geminiEvents = new ArrayList<>();
            AgentSession geminiSession = geminiRuntime.openSession("mcp-live-gemini", Principal.of("tester"));
            RunResult rGemini = geminiSession.prompt(
                    "Call the echo tool with text 'HUSKY_MCP_GEMINI_2026' and report its response.",
                    geminiEvents::add);

            System.out.printf("[LIVE][MCP+Gemini] steps=%d text=%s%n", rGemini.stepsExecuted(), rGemini.finalText().trim());
            assertEquals(StopReason.END_TURN, rGemini.stopReason());
            assertTrue(rGemini.stepsExecuted() >= 2);
            assertTrue(rGemini.finalText().contains("HUSKY_MCP_GEMINI_2026"));
            assertTrue(geminiEvents.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished f
                    && "mcp__demo__echo".equals(f.toolName()) && !f.isError()));

            // 2. LiteLLM OpenAI DeepSeek executing the same stdio MCP server's progress tool
            AgentRuntime deepseekRuntime = AgentRuntime.builder()
                    .llmClient(LlmClient.of(Providers.litellm(litellmUrl, litellmKey)))
                    .model(deepseekModel)
                    .maxOutputTokens(512)
                    .systemPrompt("Always call the provided MCP slow_op tool when asked to run a slow operation.")
                    .tools(mcp.tools())
                    .permissionPolicy(PermissionPolicy.failClosed().allow("mcp__demo__*").build())
                    .build();

            List<AgentEvent> deepseekEvents = new ArrayList<>();
            AgentSession dsSession = deepseekRuntime.openSession("mcp-live-deepseek", Principal.of("tester"));
            RunResult rDs = dsSession.prompt(
                    "Call slow_op with delayMs=30 and report its exact output.",
                    deepseekEvents::add);

            System.out.printf("[LIVE][MCP+DeepSeek] steps=%d progressEvents=%d text=%s%n",
                    rDs.stepsExecuted(),
                    deepseekEvents.stream().filter(AgentEvent.ToolCallProgress.class::isInstance).count(),
                    rDs.finalText().trim());
            assertEquals(StopReason.END_TURN, rDs.stopReason());
            assertTrue(rDs.stepsExecuted() >= 2);
            assertTrue(deepseekEvents.stream().anyMatch(AgentEvent.ToolCallProgress.class::isInstance),
                    "Expected MCP notifications/progress to bridge into AgentEvent.ToolCallProgress");
        }
    }
}
