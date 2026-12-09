package dev.openhusky.otel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;

import java.util.List;
import java.util.Locale;

/**
 * Serializes {@link ChatRequest} and {@link ChatResponse} into bounded OTel GenAI 2025-2026
 * semantic-convention JSON structures ({@code parts[]} format).
 */
final class OtelGenAiContentMapper {

    static final String TRUNCATION_SUFFIX = "...[truncated]";
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private OtelGenAiContentMapper() {}

    record BoundedValue(String value, boolean truncated) {}

    static BoundedValue truncate(String raw, int maxChars) {
        if (raw == null) {
            return new BoundedValue("", false);
        }
        int limit = maxChars > 0 ? maxChars : OpenHuskyOtelConfig.DEFAULT_MAX_CAPTURED_CHARS;
        if (raw.length() <= limit) {
            return new BoundedValue(raw, false);
        }
        if (limit <= TRUNCATION_SUFFIX.length()) {
            return new BoundedValue(raw.substring(0, limit), true);
        }
        return new BoundedValue(raw.substring(0, limit - TRUNCATION_SUFFIX.length()) + TRUNCATION_SUFFIX, true);
    }

    static BoundedValue systemInstructions(ChatRequest request, int maxChars) {
        if (request == null || request.systemPrompt() == null || request.systemPrompt().isBlank()) {
            return null;
        }
        ArrayNode array = MAPPER.createArrayNode();
        ObjectNode part = MAPPER.createObjectNode();
        part.put("type", "text");
        part.put("content", request.systemPrompt());
        array.add(part);
        return truncate(array.toString(), maxChars);
    }

    static BoundedValue toolDefinitions(ChatRequest request, int maxChars) {
        if (request == null || request.tools().isEmpty()) {
            return null;
        }
        ArrayNode array = MAPPER.createArrayNode();
        for (ToolSpec spec : request.tools()) {
            ObjectNode toolNode = MAPPER.createObjectNode();
            toolNode.put("type", "function");
            toolNode.put("name", spec.name());
            if (!spec.description().isBlank()) {
                toolNode.put("description", spec.description());
            }
            toolNode.set("parameters", spec.inputSchema());
            array.add(toolNode);
        }
        return truncate(array.toString(), maxChars);
    }

    static BoundedValue inputMessages(ChatRequest request, int maxChars) {
        if (request == null || request.messages().isEmpty()) {
            return null;
        }
        ArrayNode array = MAPPER.createArrayNode();
        for (Message msg : request.messages()) {
            ObjectNode msgNode = MAPPER.createObjectNode();
            msgNode.put("role", roleOf(msg));
            msgNode.set("parts", partsOf(msg.content()));
            array.add(msgNode);
        }
        return truncate(array.toString(), maxChars);
    }

    static BoundedValue outputMessages(ChatResponse response, int maxChars) {
        if (response == null || response.message() == null) {
            return null;
        }
        ArrayNode array = MAPPER.createArrayNode();
        ObjectNode msgNode = MAPPER.createObjectNode();
        msgNode.put("role", "assistant");
        msgNode.set("parts", partsOf(response.message().content()));
        if (response.stopReason() != null) {
            msgNode.put("finish_reason", response.stopReason().name().toLowerCase(Locale.ROOT));
        }
        array.add(msgNode);
        return truncate(array.toString(), maxChars);
    }

    private static String roleOf(Message msg) {
        if (msg instanceof Message.SystemMessage) {
            return "system";
        } else if (msg instanceof Message.UserMessage) {
            return "user";
        } else if (msg instanceof Message.AssistantMessage) {
            return "assistant";
        } else if (msg instanceof Message.ToolMessage) {
            return "tool";
        } else {
            throw new IllegalStateException("Unhandled Message type: " + msg);
        }
    }

    private static ArrayNode partsOf(List<ContentBlock> blocks) {
        ArrayNode parts = MAPPER.createArrayNode();
        if (blocks == null) {
            return parts;
        }
        for (ContentBlock block : blocks) {
            parts.add(toPart(block));
        }
        return parts;
    }

    private static ObjectNode toPart(ContentBlock block) {
        ObjectNode node = MAPPER.createObjectNode();
        if (block instanceof ContentBlock.TextBlock tb) {
            node.put("type", "text");
            node.put("content", tb.text());
        } else if (block instanceof ContentBlock.ThinkingBlock th) {
            node.put("type", "reasoning");
            node.put("content", th.thinking());
            if (th.redacted()) {
                node.put("redacted", true);
            }
        } else if (block instanceof ContentBlock.ToolCallBlock tc) {
            node.put("type", "tool_call");
            node.put("id", tc.id());
            node.put("name", tc.name());
            node.set("arguments", parseJsonOrText(tc.argumentsJson()));
        } else if (block instanceof ContentBlock.ToolResultBlock tr) {
            node.put("type", "tool_call_response");
            node.put("id", tr.toolCallId());
            if (!tr.toolName().isBlank()) {
                node.put("name", tr.toolName());
            }
            if (tr.isError()) {
                node.put("is_error", true);
            }
            if (tr.content().size() == 1 && tr.content().get(0) instanceof ContentBlock.TextBlock tb) {
                node.set("response", parseJsonOrText(tb.text()));
            } else if (!tr.content().isEmpty()) {
                node.set("response", partsOf(tr.content()));
            } else {
                node.put("response", "");
            }
        } else if (block instanceof ContentBlock.ImageBlock img) {
            if (img.url() != null && !img.url().isBlank()) {
                node.put("type", "uri");
                node.put("modality", "image");
                node.put("uri", img.url());
                if (img.mediaType() != null && !img.mediaType().isBlank()) {
                    node.put("mime_type", img.mediaType());
                }
            } else {
                node.put("type", "blob");
                node.put("modality", "image");
                if (img.mediaType() != null && !img.mediaType().isBlank()) {
                    node.put("mime_type", img.mediaType());
                }
                node.put("content", img.base64Data() != null ? img.base64Data() : "");
            }
        } else if (block instanceof ContentBlock.DocumentBlock doc) {
            node.put("modality", "document");
            if (doc.url() != null) {
                node.put("type", "uri");
                node.put("uri", doc.url());
            } else if (doc.fileId() != null) {
                node.put("type", "file");
                node.put("file_id", doc.fileId());
            } else {
                node.put("type", "blob");
                node.put("content", doc.base64Data() != null ? doc.base64Data() : "");
            }
            if (doc.mediaType() != null) {
                node.put("mime_type", doc.mediaType());
            }
            if (doc.filename() != null) {
                node.put("filename", doc.filename());
            }
        } else {
            throw new IllegalStateException("Unhandled ContentBlock type: " + block);
        }
        return node;
    }

    private static JsonNode parseJsonOrText(String raw) {
        if (raw == null || raw.isBlank()) {
            return MAPPER.getNodeFactory().textNode("");
        }
        String trimmed = raw.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                return MAPPER.readTree(trimmed);
            } catch (Exception ignored) {
                // Fall back to raw text when not valid JSON.
            }
        }
        return MAPPER.getNodeFactory().textNode(raw);
    }
}
