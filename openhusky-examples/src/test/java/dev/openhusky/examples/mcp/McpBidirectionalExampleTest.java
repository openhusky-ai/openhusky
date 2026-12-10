package dev.openhusky.examples.mcp;

import dev.openhusky.ai.model.Message;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.McpResourceToolkit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class McpBidirectionalExampleTest {

    @Test
    void runsPureJdkStatelessMcpServerAndClientBidirectionallyOffline() throws Exception {
        McpBidirectionalExample.DemoSummary summary = McpBidirectionalExample.runDemo(null);

        // 1. Server instructions propagated during initialize
        assertTrue(summary.endpointUrl().startsWith("http://127.0.0.1:"));
        assertTrue(summary.serverInstructions().contains("Use catalog tools for SKU pricing"));

        // 2. Direct tools/call against MCP-exposed AgentRuntime (agentTool) + live ProgressNotification
        assertFalse(summary.directToolResult().isError());
        String directText = summary.directToolResult().content().stream()
                .filter(McpModels.TextItem.class::isInstance)
                .map(item -> ((McpModels.TextItem) item).text())
                .findFirst()
                .orElse("");
        assertTrue(directText.contains("15% volume discount"));
        assertFalse(summary.progressNotifications().isEmpty(),
                "Expected live notifications/progress events during agentTool execution");

        // 3. McpPromptMapper converted server prompt into openhusky-ai Message(s)
        assertEquals(1, summary.mappedPromptMessages().size());
        assertInstanceOf(Message.UserMessage.class, summary.mappedPromptMessages().get(0));
        assertTrue(summary.mappedPromptMessages().get(0).plainText().contains("checkout-api"));

        // 4. Client AgentRuntime invoked McpToolkit + McpResourceToolkit (static + template resources)
        assertEquals(RunTerminationReason.COMPLETED, summary.clientAgentRunResult().terminationReason());
        assertTrue(summary.clientAgentRunResult().finalText().contains("99.99% SLA"));
        assertTrue(summary.clientAgentEvents().stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tf
                && "mcp__catalog__lookup_sku".equals(tf.toolName())
                && !tf.isError()
                && tf.outputPreview().contains("12000")));
        assertTrue(summary.clientAgentEvents().stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tf
                && McpResourceToolkit.TOOL_LIST_RESOURCES.equals(tf.toolName())
                && !tf.isError()
                && tf.outputPreview().contains("runbook://services/{serviceId}")));
        assertTrue(summary.clientAgentEvents().stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tf
                && McpResourceToolkit.TOOL_READ_RESOURCE.equals(tf.toolName())
                && !tf.isError()
                && tf.outputPreview().contains("platform-sre")));
    }
}
