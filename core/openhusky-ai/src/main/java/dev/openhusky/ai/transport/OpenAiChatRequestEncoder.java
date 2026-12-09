package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transform.MessageTransformer;
import dev.openhusky.ai.util.UnicodeSanitizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Package-private stateless request payload encoder for OpenAI Chat Completions and compatible gateways.
 */
final class OpenAiChatRequestEncoder {

    private OpenAiChatRequestEncoder() {}

    static ObjectNode buildPayload(ChatRequest request, ProviderConfig config, boolean streaming) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();
        OpenAiCompat compat = config.effectiveOpenAiCompat();

        root.put("model", model.id());
        root.put("stream", streaming);
        if (streaming && config.includeStreamUsage() && compat.supportsStreamUsage()) {
            root.putObject("stream_options").put("include_usage", true);
        }

        if (request.temperature() != null) {
            root.put("temperature", request.temperature());
        }
        if (request.maxOutputTokens() != null) {
            String maxTokensField = compat.maxTokensField() == OpenAiCompat.MaxTokensField.MAX_TOKENS
                    ? "max_tokens"
                    : "max_completion_tokens";
            root.put(maxTokensField, request.maxOutputTokens());
        }
        applyThinkingOptions(root, request.reasoningEffort(), model, compat);
        if (compat.supportsPromptCacheKey() && request.cacheRetention() != CacheRetention.NONE) {
            String clampedKey = TransportSupport.clampPromptCacheKey(request.cacheKey());
            if (clampedKey != null) {
                root.put("prompt_cache_key", clampedKey);
            }
        }

        MessageTransformer.Target target = new MessageTransformer.Target(
                model.protocol(), config.providerId(), model.id());
        List<Message> transformed = MessageTransformer.transform(request.messages(), target);
        boolean hasTools = !request.tools().isEmpty() || !request.serverTools().isEmpty();
        ObjectNode responseFormatNode = resolveResponseFormat(
                request.responseFormat(), compat, hasTools);
        String effectiveSystemPrompt = resolveEffectiveSystemPrompt(
                request.responseFormat(), compat, transformed, request.systemPrompt());

        String instructionRole = (compat.supportsDeveloperRole() && model.capabilities().thinking())
                ? "developer"
                : "system";
        ArrayNode messagesArray = root.putArray("messages");
        if (!effectiveSystemPrompt.isBlank()) {
            ObjectNode sys = messagesArray.addObject();
            sys.put("role", instructionRole);
            sys.put("content", UnicodeSanitizer.sanitizeSurrogates(effectiveSystemPrompt));
        }

        appendConvertedMessages(messagesArray, transformed, model, compat, instructionRole, config.providerId());

        if (hasTools) {
            ArrayNode toolsArray = root.putArray("tools");
            for (ToolSpec tool : request.tools()) {
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("type", "function");
                ObjectNode fn = toolObj.putObject("function");
                fn.put("name", tool.name());
                fn.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                fn.set("parameters", tool.inputSchema());
            }
            for (ServerTool serverTool : request.serverTools()) {
                if (serverTool instanceof ServerTool.Raw raw) {
                    toolsArray.add(raw.spec().deepCopy());
                } else if (serverTool instanceof ServerTool.WebSearch) {
                    throw new InvalidRequestException(
                            "OpenAI Chat Completions does not support portable ServerTool.WebSearch; "
                                    + "use OpenAI Responses API or ServerTool.raw(...)",
                            config.providerId(), 400, null, null);
                } else if (serverTool instanceof ServerTool.CodeExecution) {
                    throw new InvalidRequestException(
                            "OpenAI Chat Completions does not support portable ServerTool.CodeExecution; "
                                    + "use OpenAI Responses API or ServerTool.raw(...)",
                            config.providerId(), 400, null, null);
                } else if (serverTool instanceof ServerTool.UrlContext) {
                    throw new InvalidRequestException(
                            "OpenAI Chat Completions does not support portable ServerTool.UrlContext; "
                                    + "use Google Gemini or ServerTool.raw(...)",
                            config.providerId(), 400, null, null);
                } else {
                    throw new IllegalStateException("Unhandled ServerTool: " + serverTool);
                }
            }
        }
        if (responseFormatNode != null) {
            root.set("response_format", responseFormatNode);
        }

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private static ObjectNode resolveResponseFormat(
            ResponseFormat responseFormat,
            OpenAiCompat compat,
            boolean hasTools
    ) {
        if (responseFormat == null || responseFormat instanceof ResponseFormat.Text) {
            return null;
        }
        ObjectMapper mapper = TransportSupport.mapper();
        OpenAiCompat.StructuredOutputMode mode = compat.structuredOutputMode();
        if (responseFormat instanceof ResponseFormat.JsonObject) {
            if (mode == OpenAiCompat.StructuredOutputMode.PROMPT_ONLY) {
                return null;
            }
            return mapper.createObjectNode().put("type", "json_object");
        } else if (responseFormat instanceof ResponseFormat.JsonSchema js) {
            return switch (mode) {
                case JSON_SCHEMA -> {
                    ObjectNode rf = mapper.createObjectNode();
                    rf.put("type", "json_schema");
                    ObjectNode jsNode = rf.putObject("json_schema");
                    jsNode.put("name", TransportSupport.sanitizeSchemaName(js.name()));
                    if (!js.description().isEmpty()) {
                        jsNode.put("description", UnicodeSanitizer.sanitizeSurrogates(js.description()));
                    }
                    jsNode.set("schema", js.schemaNode());
                    jsNode.put("strict", js.strict());
                    yield rf;
                }
                case JSON_OBJECT_ONLY -> hasTools ? null : mapper.createObjectNode().put("type", "json_object");
                case PROMPT_ONLY -> null;
            };
        } else {
            throw new IllegalStateException("Unhandled ResponseFormat: " + responseFormat);
        }
    }

    private static String resolveEffectiveSystemPrompt(
            ResponseFormat responseFormat,
            OpenAiCompat compat,
            List<Message> transformed,
            String systemPrompt
    ) {
        if (responseFormat == null || responseFormat instanceof ResponseFormat.Text) {
            return systemPrompt;
        }
        OpenAiCompat.StructuredOutputMode mode = compat.structuredOutputMode();
        if (responseFormat instanceof ResponseFormat.JsonObject) {
            if (mode == OpenAiCompat.StructuredOutputMode.PROMPT_ONLY) {
                return TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonObjectInstruction());
            }
            if (mode == OpenAiCompat.StructuredOutputMode.JSON_OBJECT_ONLY
                    && !containsJsonKeyword(systemPrompt)
                    && !systemMessagesContainJson(transformed)) {
                return TransportSupport.appendSystemInstruction(systemPrompt, "Respond with a valid JSON object.");
            }
            return systemPrompt;
        } else if (responseFormat instanceof ResponseFormat.JsonSchema js) {
            if (mode == OpenAiCompat.StructuredOutputMode.JSON_SCHEMA) {
                return systemPrompt;
            }
            return TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonSchemaInstruction(js));
        } else {
            throw new IllegalStateException("Unhandled ResponseFormat: " + responseFormat);
        }
    }

    private static boolean containsJsonKeyword(String text) {
        return text != null && text.toLowerCase(Locale.ROOT).contains("json");
    }

    private static boolean systemMessagesContainJson(List<Message> messages) {
        for (Message msg : messages) {
            if (msg instanceof Message.SystemMessage sm && containsJsonKeyword(sm.plainText())) {
                return true;
            }
        }
        return false;
    }

    private static void applyThinkingOptions(
            ObjectNode root,
            ReasoningEffort effort,
            ModelSpec model,
            OpenAiCompat compat
    ) {
        switch (compat.thinkingFormat()) {
            case OPENAI_REASONING_EFFORT, DEEPSEEK_REASONING -> {
                if (effort != ReasoningEffort.NONE) {
                    root.put("reasoning_effort", effort.name().toLowerCase(Locale.ROOT));
                }
            }
            case QWEN_ENABLE_THINKING -> {
                if (effort != ReasoningEffort.NONE) {
                    root.put("enable_thinking", true);
                    root.put("thinking_budget", qwenThinkingBudgetFor(effort));
                }
            }
            case ZHIPU_THINKING -> root.putObject("thinking")
                    .put("type", effort != ReasoningEffort.NONE ? "enabled" : "disabled");
            case VOLCENGINE_THINKING -> {
                if (effort != ReasoningEffort.NONE) {
                    root.putObject("thinking").put("type", "enabled");
                } else if (model.capabilities().thinking()) {
                    root.putObject("thinking").put("type", "disabled");
                }
            }
            case NONE -> {
                // Provider does not accept thinking/reasoning parameters.
            }
        }
    }

    private static int qwenThinkingBudgetFor(ReasoningEffort effort) {
        return switch (effort) {
            case NONE -> 0;
            case MINIMAL -> 1024;
            case LOW -> 2048;
            case MEDIUM -> 8192;
            case HIGH -> 16384;
            case XHIGH -> 32768;
        };
    }

    private static void appendConvertedMessages(
            ArrayNode out,
            List<Message> messages,
            ModelSpec model,
            OpenAiCompat compat,
            String instructionRole,
            String providerId
    ) {
        ObjectMapper mapper = TransportSupport.mapper();
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof Message.SystemMessage sm) {
                appendSystemMessage(out, sm, instructionRole);
            } else if (msg instanceof Message.UserMessage um) {
                appendUserMessage(out, um, providerId);
            } else if (msg instanceof Message.AssistantMessage am) {
                appendAssistantMessage(out, am, model, compat);
            } else if (msg instanceof Message.ToolMessage) {
                i = appendToolMessageRun(out, messages, i, model, compat, providerId, mapper);
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
        }
    }

    private static void appendSystemMessage(ArrayNode out, Message.SystemMessage sm, String instructionRole) {
        String text = UnicodeSanitizer.sanitizeSurrogates(sm.plainText());
        if (!text.isEmpty()) {
            ObjectNode node = out.addObject();
            node.put("role", instructionRole);
            node.put("content", text);
        }
    }

    private static void appendUserMessage(ArrayNode out, Message.UserMessage um, String providerId) {
        boolean hasImages = um.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
        boolean hasDocuments = um.content().stream().anyMatch(ContentBlock.DocumentBlock.class::isInstance);
        if (!hasImages && !hasDocuments) {
            ObjectNode node = out.addObject();
            node.put("role", "user");
            node.put("content", UnicodeSanitizer.sanitizeSurrogates(um.plainText()));
            return;
        }
        ObjectNode node = out.addObject();
        node.put("role", "user");
        ArrayNode parts = node.putArray("content");
        for (ContentBlock block : um.content()) {
            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                ObjectNode part = parts.addObject();
                part.put("type", "text");
                part.put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
            } else if (block instanceof ContentBlock.ImageBlock ib) {
                ObjectNode part = parts.addObject();
                part.put("type", "image_url");
                part.putObject("image_url").put("url", TransportSupport.imageUrl(ib));
            } else if (block instanceof ContentBlock.DocumentBlock doc) {
                parts.add(buildFilePart(doc, providerId));
            }
        }
    }

    private static ObjectNode buildFilePart(ContentBlock.DocumentBlock doc, String providerId) {
        if (doc.url() != null) {
            throw new InvalidRequestException(
                    "OpenAI Chat Completions 'file' content part does not support remote URLs; "
                            + "provide base64Data, fileId, or use OpenAI Responses API",
                    providerId, 400, null, null);
        }
        ObjectNode part = TransportSupport.mapper().createObjectNode();
        part.put("type", "file");
        ObjectNode file = part.putObject("file");
        if (doc.base64Data() != null) {
            file.put("filename", TransportSupport.effectiveDocumentFilename(doc));
            file.put("file_data", "data:" + doc.mediaType() + ";base64," + doc.base64Data());
        } else {
            file.put("file_id", doc.fileId());
        }
        return part;
    }

    private static void appendAssistantMessage(
            ArrayNode out,
            Message.AssistantMessage am,
            ModelSpec model,
            OpenAiCompat compat
    ) {
        ObjectNode node = out.addObject();
        node.put("role", "assistant");

        StringBuilder text = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        String reasoningField = null;
        List<ContentBlock.ToolCallBlock> toolCalls = new ArrayList<>();

        for (ContentBlock block : am.content()) {
            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                text.append(tb.text());
            } else if (block instanceof ContentBlock.ThinkingBlock th && !th.thinking().isEmpty()) {
                if (!thinking.isEmpty()) {
                    thinking.append('\n');
                }
                thinking.append(th.thinking());
                if (reasoningField == null && isReasoningFieldName(th.signature())) {
                    reasoningField = th.signature();
                }
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                toolCalls.add(tc);
            }
        }

        if (!text.isEmpty()) {
            node.put("content", UnicodeSanitizer.sanitizeSurrogates(text.toString()));
        } else if (toolCalls.isEmpty()) {
            node.put("content", "");
        } else {
            node.putNull("content");
        }

        if (!thinking.isEmpty()) {
            String field = reasoningField != null ? reasoningField : "reasoning_content";
            node.put(field, UnicodeSanitizer.sanitizeSurrogates(thinking.toString()));
        } else if (compat.requiresThinkingReplayOnToolTurn()
                && model.capabilities().thinking()
                && !toolCalls.isEmpty()) {
            node.put("reasoning_content", "");
        }

        if (!toolCalls.isEmpty()) {
            ArrayNode tcArray = node.putArray("tool_calls");
            for (ContentBlock.ToolCallBlock tc : toolCalls) {
                ObjectNode tcObj = tcArray.addObject();
                tcObj.put("id", tc.id());
                tcObj.put("type", "function");
                ObjectNode fn = tcObj.putObject("function");
                fn.put("name", tc.name());
                fn.put("arguments", UnicodeSanitizer.sanitizeSurrogates(tc.argumentsJson()));
            }
        }
    }

    private static int appendToolMessageRun(
            ArrayNode out,
            List<Message> messages,
            int startIndex,
            ModelSpec model,
            OpenAiCompat compat,
            String providerId,
            ObjectMapper mapper
    ) {
        List<ContentBlock.ImageBlock> deferredImages = new ArrayList<>();
        List<ContentBlock.DocumentBlock> deferredDocuments = new ArrayList<>();
        int j = startIndex;
        while (j < messages.size() && messages.get(j) instanceof Message.ToolMessage nextTm) {
            for (ContentBlock.ToolResultBlock tr : nextTm.toolResults()) {
                String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
                boolean hasImgs = tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                boolean hasDocs = tr.content().stream().anyMatch(ContentBlock.DocumentBlock.class::isInstance);
                String wireText;
                if (!text.isBlank()) {
                    wireText = text;
                } else if (hasImgs && hasDocs) {
                    wireText = "(see attached image and document)";
                } else if (hasImgs) {
                    wireText = "(see attached image)";
                } else if (hasDocs) {
                    wireText = "(see attached document)";
                } else {
                    wireText = "(no tool output)";
                }

                ObjectNode toolNode = out.addObject();
                toolNode.put("role", "tool");
                toolNode.put("tool_call_id", tr.toolCallId());
                if (compat.requiresToolResultName() && !tr.toolName().isBlank()) {
                    toolNode.put("name", tr.toolName());
                }
                toolNode.put("content", wireText);

                if (hasImgs && model.capabilities().vision()) {
                    for (ContentBlock b : tr.content()) {
                        if (b instanceof ContentBlock.ImageBlock ib) {
                            deferredImages.add(ib);
                        }
                    }
                }
                if (hasDocs) {
                    for (ContentBlock b : tr.content()) {
                        if (b instanceof ContentBlock.DocumentBlock doc) {
                            deferredDocuments.add(doc);
                        }
                    }
                }
            }
            j++;
        }
        if (!deferredImages.isEmpty() || !deferredDocuments.isEmpty()) {
            ObjectNode attachUser = mapper.createObjectNode();
            attachUser.put("role", "user");
            ArrayNode parts = attachUser.putArray("content");
            String label;
            if (!deferredImages.isEmpty() && !deferredDocuments.isEmpty()) {
                label = "Attached image(s) and document(s) from tool result:";
            } else if (!deferredImages.isEmpty()) {
                label = "Attached image(s) from tool result:";
            } else {
                label = "Attached document(s) from tool result:";
            }
            parts.addObject().put("type", "text").put("text", label);
            for (ContentBlock.ImageBlock ib : deferredImages) {
                ObjectNode part = parts.addObject();
                part.put("type", "image_url");
                part.putObject("image_url").put("url", TransportSupport.imageUrl(ib));
            }
            for (ContentBlock.DocumentBlock doc : deferredDocuments) {
                parts.add(buildFilePart(doc, providerId));
            }
            out.add(attachUser);
        }
        return j - 1;
    }

    private static boolean isReasoningFieldName(String signature) {
        if (signature == null) {
            return false;
        }
        for (String field : OpenAiChatCompletionsProvider.REASONING_FIELDS) {
            if (field.equals(signature)) {
                return true;
            }
        }
        return false;
    }
}
