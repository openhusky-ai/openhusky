package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;

/**
 * Immutable MCP domain models aligned with the 2025-11-25 specification.
 */
public final class McpModels {

    private McpModels() {}

    public record ServerInfo(
            String name,
            String version,
            String protocolVersion,
            String instructions,
            ServerCapabilities capabilities
    ) {
        public ServerInfo {
            name = name == null ? "" : name;
            version = version == null ? "" : version;
            protocolVersion = protocolVersion == null ? McpProtocol.LATEST_PROTOCOL_VERSION : protocolVersion;
            capabilities = capabilities == null ? ServerCapabilities.EMPTY : capabilities;
        }
    }

    public record ServerCapabilities(
            boolean tools,
            boolean toolsListChanged,
            boolean resources,
            boolean resourcesListChanged,
            boolean prompts,
            boolean promptsListChanged
    ) {
        public static final ServerCapabilities EMPTY =
                new ServerCapabilities(false, false, false, false, false, false);
    }

    public record ToolAnnotations(
            String title,
            Boolean readOnlyHint,
            Boolean destructiveHint,
            Boolean idempotentHint,
            Boolean openWorldHint
    ) {
        public boolean isReadOnly() {
            return Boolean.TRUE.equals(readOnlyHint);
        }

        public boolean isDestructive() {
            return Boolean.TRUE.equals(destructiveHint);
        }
    }

    public record ToolDefinition(
            String name,
            String description,
            JsonNode inputSchema,
            ToolAnnotations annotations
    ) {
        public ToolDefinition {
            name = Objects.requireNonNull(name, "name");
            description = description == null ? "" : description;
        }
    }

    public sealed interface ContentItem permits
            TextItem,
            ImageItem,
            AudioItem,
            EmbeddedResourceItem,
            ResourceLinkItem {}

    public record TextItem(String text) implements ContentItem {
        public TextItem {
            text = text == null ? "" : text;
        }
    }

    public record ImageItem(String data, String mimeType) implements ContentItem {
        public ImageItem {
            data = data == null ? "" : data;
            mimeType = mimeType == null ? "image/png" : mimeType;
        }
    }

    public record AudioItem(String data, String mimeType) implements ContentItem {
        public AudioItem {
            data = data == null ? "" : data;
            mimeType = mimeType == null ? "audio/wav" : mimeType;
        }
    }

    public record EmbeddedResourceItem(
            String uri,
            String mimeType,
            String text,
            String blob
    ) implements ContentItem {}

    public record ResourceLinkItem(
            String uri,
            String name,
            String description,
            String mimeType
    ) implements ContentItem {}

    public record CallToolResult(
            List<ContentItem> content,
            JsonNode structuredContent,
            boolean isError
    ) {
        public CallToolResult {
            content = content == null ? List.of() : List.copyOf(content);
        }
    }

    public record ResourceInfo(
            String uri,
            String name,
            String description,
            String mimeType
    ) {}

    public record ResourceTemplate(
            String uriTemplate,
            String name,
            String description,
            String mimeType
    ) {}

    public record ResourceContent(
            String uri,
            String mimeType,
            String text,
            String blob
    ) {}

    public record ResourceListPage(
            List<ResourceInfo> resources,
            String nextCursor
    ) {
        public ResourceListPage {
            resources = resources == null ? List.of() : List.copyOf(resources);
            nextCursor = (nextCursor == null || nextCursor.isBlank()) ? null : nextCursor;
        }
    }

    public record PromptArgument(
            String name,
            String description,
            boolean required
    ) {}

    public record PromptInfo(
            String name,
            String description,
            List<PromptArgument> arguments
    ) {
        public PromptInfo {
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
        }
    }

    public record PromptMessage(
            String role,
            ContentItem content
    ) {}

    public record PromptResult(
            String description,
            List<PromptMessage> messages
    ) {
        public PromptResult {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    public record ProgressNotification(
            String progressToken,
            double progress,
            Double total,
            String message
    ) {}
}
