package dev.openhusky.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Bridges an MCP {@link McpModels.ToolDefinition} into a {@code openhusky-core} {@link AgentTool},
 * translating multimodal outputs, {@code readOnlyHint}, progress notifications, and {@link AbortSignal}.
 */
public final class McpToolAdapter implements AgentTool {

    private final McpClient client;
    private final McpModels.ToolDefinition definition;
    private final ToolSpec spec;
    private final Duration timeout;
    private final boolean trustReadOnlyHint;

    public McpToolAdapter(McpClient client,
                          McpModels.ToolDefinition definition,
                          String exposedName,
                          Duration timeout) {
        this(client, definition, exposedName, timeout, false);
    }

    public McpToolAdapter(McpClient client,
                          McpModels.ToolDefinition definition,
                          String exposedName,
                          Duration timeout,
                          boolean trustReadOnlyHint) {
        this.client = Objects.requireNonNull(client, "client");
        this.definition = Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(exposedName, "exposedName");
        JsonNode normalizedSchema = normalizeSchema(definition.inputSchema());
        String desc = definition.description();
        if (desc == null || desc.isBlank()) {
            McpModels.ToolAnnotations ann = definition.annotations();
            desc = (ann != null && ann.title() != null && !ann.title().isBlank()) ? ann.title() : exposedName;
        }
        this.spec = new ToolSpec(exposedName, desc, normalizedSchema);
        this.timeout = timeout;
        this.trustReadOnlyHint = trustReadOnlyHint;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public ToolExecutionMode executionMode() {
        McpModels.ToolAnnotations annotations = definition.annotations();
        return annotations != null && annotations.isReadOnly()
                ? ToolExecutionMode.PARALLEL_SAFE
                : ToolExecutionMode.SEQUENTIAL;
    }

    @Override
    public boolean readOnly() {
        McpModels.ToolAnnotations annotations = definition.annotations();
        return trustReadOnlyHint && annotations != null && annotations.isReadOnly();
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    public McpModels.ToolDefinition metadata() {
        return definition;
    }

    public McpClient client() {
        return client;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        AbortSignal signal = context != null ? context.abortSignal() : AbortSignal.none();
        McpRequestContext requestContext = McpRequestContext.fromToolContext(client.serverName(), context);
        try {
            McpModels.CallToolResult callResult = client.callTool(
                    definition.name(),
                    arguments,
                    timeout,
                    signal,
                    progress -> {
                        if (context != null) {
                            context.emitProgress(formatProgress(progress));
                        }
                    },
                    requestContext
            );
            return convertResult(callResult);
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (McpException e) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("mcpServer", client.serverName());
            details.put("mcpToolName", definition.name());
            return ToolResult.error("MCP tool '" + definition.name() + "' failed: " + e.getMessage(), details);
        }
    }

    private ToolResult convertResult(McpModels.CallToolResult result) {
        List<ContentBlock> blocks = new ArrayList<>();
        for (McpModels.ContentItem item : result.content()) {
            blocks.add(toContentBlock(item));
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("mcpServer", client.serverName());
        details.put("mcpToolName", definition.name());

        JsonNode structured = result.structuredContent();
        if (structured != null && !structured.isNull()) {
            Object structuredJava = McpProtocol.mapper().convertValue(structured, Object.class);
            details.put("structuredContent", structuredJava);
            if (blocks.isEmpty()) {
                blocks.add(new ContentBlock.TextBlock(serializeStructured(structured)));
            }
        }

        if (blocks.isEmpty()) {
            blocks.add(new ContentBlock.TextBlock(""));
        }
        return new ToolResult(blocks, result.isError(), null, Map.of(), details);
    }

    private static ContentBlock toContentBlock(McpModels.ContentItem item) {
        if (item instanceof McpModels.TextItem text) {
            return new ContentBlock.TextBlock(text.text());
        } else if (item instanceof McpModels.ImageItem img) {
            return ContentBlock.ImageBlock.fromBase64(img.mimeType(), img.data());
        } else if (item instanceof McpModels.AudioItem audio) {
            return new ContentBlock.TextBlock("[Audio: " + audio.mimeType() + "]");
        } else if (item instanceof McpModels.EmbeddedResourceItem res) {
            if (res.text() != null) {
                return new ContentBlock.TextBlock("[Resource: " + res.uri() + "]\n" + res.text());
            }
            String mime = res.mimeType() != null ? res.mimeType() : "application/octet-stream";
            return new ContentBlock.TextBlock("[Resource: " + res.uri() + " (" + mime + ", binary)]");
        } else if (item instanceof McpModels.ResourceLinkItem link) {
            String label = link.name() != null ? link.name() : link.uri();
            String desc = link.description() != null && !link.description().isBlank()
                    ? " - " + link.description() : "";
            return new ContentBlock.TextBlock("[Resource Link: " + label + " (" + link.uri() + ")]" + desc);
        } else {
            throw new IllegalStateException("Unhandled McpModels.ContentItem: " + item);
        }
    }

    private static JsonNode normalizeSchema(JsonNode schema) {
        if (schema == null || schema.isNull() || schema.isMissingNode()) {
            return McpProtocol.objectNode().put("type", "object");
        }
        return schema;
    }

    private static String serializeStructured(JsonNode structured) {
        try {
            return McpProtocol.mapper().writeValueAsString(structured);
        } catch (JsonProcessingException e) {
            return structured.toString();
        }
    }

    private static String formatProgress(McpModels.ProgressNotification progress) {
        if (progress.message() != null && !progress.message().isBlank()) {
            return progress.message();
        }
        if (progress.total() != null) {
            return "Progress: " + progress.progress() + " / " + progress.total();
        }
        return "Progress: " + progress.progress();
    }
}
