package dev.openhusky.mcp;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Lossless application-layer mapper converting {@link McpModels.PromptResult} into protocol-neutral
 * {@code openhusky-ai} {@link Message}s with {@link ContentBlock.TextBlock},
 * {@link ContentBlock.ImageBlock}, and {@link ContentBlock.DocumentBlock} support.
 */
public final class McpPromptMapper {

    public static final int DEFAULT_MAX_EMBEDDED_TEXT_CHARS = 64_000;

    private McpPromptMapper() {}

    /** Converts an MCP {@link McpModels.PromptResult} into protocol-neutral {@code openhusky-ai} messages. */
    public static List<Message> toMessages(McpModels.PromptResult promptResult) {
        return toMessages(promptResult, DEFAULT_MAX_EMBEDDED_TEXT_CHARS);
    }

    /** Overload enforcing a character ceiling on embedded text resources ({@code <= 0} disables truncation). */
    public static List<Message> toMessages(McpModels.PromptResult promptResult, int maxEmbeddedTextChars) {
        Objects.requireNonNull(promptResult, "promptResult");
        List<McpModels.PromptMessage> rawMessages = promptResult.messages();
        if (rawMessages.isEmpty()) {
            return List.of();
        }
        Map<String, Object> firstMetadata = (promptResult.description() != null && !promptResult.description().isBlank())
                ? Map.of("mcpPromptDescription", promptResult.description())
                : Map.of();

        List<Message> mapped = new ArrayList<>(rawMessages.size());
        for (int i = 0; i < rawMessages.size(); i++) {
            McpModels.PromptMessage msg = rawMessages.get(i);
            String role = msg.role();
            if (role == null || role.isBlank()) {
                throw new McpException("Unsupported MCP prompt message role: " + role);
            }
            String normalizedRole = role.trim().toLowerCase(Locale.ROOT);
            ContentBlock block = toContentBlock(msg.content(), maxEmbeddedTextChars);
            Map<String, Object> metadata = (i == 0) ? firstMetadata : Map.of();

            if ("user".equals(normalizedRole)) {
                mapped.add(new Message.UserMessage(List.of(block), metadata));
            } else if ("assistant".equals(normalizedRole)) {
                mapped.add(new Message.AssistantMessage(
                        List.of(block), StopReason.END_TURN, TokenUsage.ZERO, metadata));
            } else {
                throw new McpException("Unsupported MCP prompt message role: " + role);
            }
        }
        return List.copyOf(mapped);
    }

    /**
     * Converts a {@link McpModels.PromptResult} into a single {@link Message.UserMessage} suitable
     * for {@code AgentSession.prompt(Message.UserMessage)}.
     *
     * <p>When all prompt messages have role {@code "user"}, all {@link ContentBlock}s (text, image,
     * document) are preserved losslessly in order. When mixed user/assistant turns exist, role
     * prefixes are rendered cleanly into text blocks while preserving multimodal attachments.</p>
     */
    public static Message.UserMessage toSingleUserMessage(McpModels.PromptResult promptResult) {
        return toSingleUserMessage(promptResult, DEFAULT_MAX_EMBEDDED_TEXT_CHARS);
    }

    public static Message.UserMessage toSingleUserMessage(McpModels.PromptResult promptResult,
                                                          int maxEmbeddedTextChars) {
        List<Message> messages = toMessages(promptResult, maxEmbeddedTextChars);
        Map<String, Object> metadata = (promptResult.description() != null && !promptResult.description().isBlank())
                ? Map.of("mcpPromptDescription", promptResult.description())
                : Map.of();
        if (messages.isEmpty()) {
            return new Message.UserMessage(List.of(new ContentBlock.TextBlock("")), metadata);
        }

        boolean allUser = true;
        for (Message message : messages) {
            if (!(message instanceof Message.UserMessage)) {
                allUser = false;
                break;
            }
        }

        List<ContentBlock> blocks = new ArrayList<>();
        if (allUser) {
            for (Message message : messages) {
                blocks.addAll(message.content());
            }
        } else {
            for (Message message : messages) {
                String roleLabel = message instanceof Message.AssistantMessage ? "Assistant" : "User";
                boolean prefixAdded = false;
                for (ContentBlock block : message.content()) {
                    if (block instanceof ContentBlock.TextBlock tb) {
                        if (!prefixAdded) {
                            blocks.add(new ContentBlock.TextBlock("[" + roleLabel + "]: " + tb.text()));
                            prefixAdded = true;
                        } else {
                            blocks.add(tb);
                        }
                    } else {
                        if (!prefixAdded) {
                            blocks.add(new ContentBlock.TextBlock("[" + roleLabel + "]:"));
                            prefixAdded = true;
                        }
                        blocks.add(block);
                    }
                }
            }
        }
        return new Message.UserMessage(blocks, metadata);
    }

    private static ContentBlock toContentBlock(McpModels.ContentItem item, int maxEmbeddedTextChars) {
        if (item == null) {
            return new ContentBlock.TextBlock("");
        }
        if (item instanceof McpModels.TextItem text) {
            return new ContentBlock.TextBlock(text.text());
        }
        if (item instanceof McpModels.ImageItem image) {
            return ContentBlock.ImageBlock.fromBase64(image.mimeType(), image.data());
        }
        if (item instanceof McpModels.EmbeddedResourceItem res) {
            String safeUri = res.uri() != null ? res.uri() : "";
            if (res.text() != null) {
                return new ContentBlock.TextBlock(
                        "[Resource: " + safeUri + "]\n" + maybeTruncate(res.text(), maxEmbeddedTextChars));
            }
            String effectiveMime = (res.mimeType() != null && !res.mimeType().isBlank())
                    ? res.mimeType()
                    : "application/octet-stream";
            if (res.blob() != null && !res.blob().isBlank()) {
                String lowerMime = effectiveMime.toLowerCase(Locale.ROOT);
                if (lowerMime.startsWith("image/")) {
                    return ContentBlock.ImageBlock.fromBase64(effectiveMime, res.blob());
                }
                if (McpResourceToolkit.isSupportedDocumentMime(lowerMime)) {
                    return ContentBlock.DocumentBlock.fromBase64(
                            effectiveMime, McpResourceToolkit.extractFilename(safeUri), res.blob());
                }
                return new ContentBlock.TextBlock("[Resource: " + safeUri + " (" + effectiveMime + ", binary)]");
            }
            return new ContentBlock.TextBlock("[Resource: " + safeUri + " (" + effectiveMime + ", binary)]");
        }
        if (item instanceof McpModels.ResourceLinkItem link) {
            String safeUri = link.uri() != null ? link.uri() : "";
            String label = (link.name() != null && !link.name().isBlank()) ? link.name() : safeUri;
            String descSuffix = (link.description() != null && !link.description().isBlank())
                    ? " - " + link.description()
                    : "";
            return new ContentBlock.TextBlock("[Resource Link: " + label + " (" + safeUri + ")]" + descSuffix);
        }
        if (item instanceof McpModels.AudioItem audio) {
            return new ContentBlock.TextBlock("[Audio: " + audio.mimeType() + "]");
        }
        throw new IllegalStateException("Unhandled McpModels.ContentItem: " + item);
    }

    private static String maybeTruncate(String text, int maxChars) {
        if (maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        int cut = maxChars;
        if (Character.isLowSurrogate(text.charAt(cut))) {
            cut--;
        }
        return text.substring(0, Math.max(0, cut)) + "\n\n[Truncated embedded resource text]";
    }
}
