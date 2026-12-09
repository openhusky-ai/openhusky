package dev.openhusky.mcp.server;

import dev.openhusky.mcp.McpModels;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Read-only resource definition registered on an {@link McpServer}.
 */
public final class McpServerResource {

    private final McpModels.ResourceInfo info;
    private final Function<McpServerContext, List<McpModels.ResourceContent>> reader;

    private McpServerResource(McpModels.ResourceInfo info,
                              Function<McpServerContext, List<McpModels.ResourceContent>> reader) {
        this.info = Objects.requireNonNull(info, "info");
        if (info.uri() == null || info.uri().isBlank()) {
            throw new IllegalArgumentException("Resource URI must not be blank");
        }
        this.reader = Objects.requireNonNull(reader, "reader");
    }

    public McpModels.ResourceInfo info() {
        return info;
    }

    public List<McpModels.ResourceContent> read(McpServerContext context) {
        List<McpModels.ResourceContent> contents = reader.apply(context);
        return contents == null ? List.of() : List.copyOf(contents);
    }

    public static McpServerResource text(String uri,
                                         String name,
                                         String description,
                                         String mimeType,
                                         Supplier<String> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        return text(uri, name, description, mimeType, ignored -> supplier.get());
    }

    public static McpServerResource text(String uri,
                                         String name,
                                         String description,
                                         String mimeType,
                                         Function<McpServerContext, String> reader) {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(reader, "reader");
        String effectiveMime = (mimeType == null || mimeType.isBlank()) ? "text/plain" : mimeType;
        String effectiveName = (name == null || name.isBlank()) ? uri : name;
        McpModels.ResourceInfo info = new McpModels.ResourceInfo(uri, effectiveName, description, effectiveMime);
        return new McpServerResource(info, ctx -> {
            String text = reader.apply(ctx);
            return List.of(new McpModels.ResourceContent(uri, effectiveMime, text != null ? text : "", null));
        });
    }

    public static McpServerResource of(McpModels.ResourceInfo info,
                                       Function<McpServerContext, McpModels.ResourceContent> reader) {
        Objects.requireNonNull(reader, "reader");
        return new McpServerResource(info, ctx -> {
            McpModels.ResourceContent content = reader.apply(ctx);
            return content == null ? List.of() : List.of(content);
        });
    }

    public static McpServerResource ofMultiple(McpModels.ResourceInfo info,
                                               Function<McpServerContext, List<McpModels.ResourceContent>> reader) {
        return new McpServerResource(info, reader);
    }
}
