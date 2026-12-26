package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.InvalidRequestException;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.NativeToolDiscovery;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transform.MessageTransformer;
import dev.openhusky.ai.util.UnicodeSanitizer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Package-private stateless request payload encoder for the Anthropic Messages API.
 */
final class AnthropicRequestEncoder {

    private static final int DEFAULT_MAX_TOKENS = 8192;

    private AnthropicRequestEncoder() {}

    static ObjectNode buildPayload(ChatRequest request, ProviderConfig config, boolean streaming) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();

        root.put("model", model.id());
        applyThinkingAndMaxTokens(root, request, model, streaming);

        ObjectNode cacheControl = buildCacheControl(request.cacheRetention(), model.capabilities().promptCaching());
        MessageTransformer.Target target = new MessageTransformer.Target(
                model.protocol(), config.providerId(), model.id());
        MessageTransformer.TransformResult trResult = MessageTransformer.transformWithIdMap(request.messages(), target);
        List<Message> transformed = trResult.messages();

        NativeToolDiscovery nativeMeta = request.nativeToolDiscovery();
        boolean nativeActive = nativeMeta != null
                && nativeMeta.appliesTo(model, ModelSpec.Protocol.ANTHROPIC_MESSAGES);
        if (nativeActive) {
            validateNoConflictingServerToolSearch(request.serverTools(), config.providerId());
        }
        NativeToolDiscoveryHelper.ResolvedPairs pairs = nativeActive
                ? NativeToolDiscoveryHelper.resolvePairs(transformed, trResult.toolCallIdMap(), nativeMeta)
                : null;

        ObjectNode outputConfig = applySystemAndOutputConfig(
                root, request, config, model, transformed, cacheControl, mapper);

        ArrayNode messagesArray = root.putArray("messages");
        appendConvertedMessages(messagesArray, transformed, model, config.providerId(), pairs);
        if (cacheControl != null && !messagesArray.isEmpty()) {
            int targetIdx = messagesArray.size() >= 2 ? messagesArray.size() - 2 : 0;
            applyCacheControlToMessage(messagesArray, targetIdx, cacheControl);
        }

        appendTools(root, request.tools(), request.serverTools(), cacheControl, config.providerId(), nativeMeta, pairs);
        if (outputConfig != null) {
            root.set("output_config", outputConfig);
        }

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private static void applyThinkingAndMaxTokens(
            ObjectNode root,
            ChatRequest request,
            ModelSpec model,
            boolean streaming
    ) {
        int maxTokens = request.maxOutputTokens() != null
                ? request.maxOutputTokens()
                : (model.maxOutputTokens() > 0 ? model.maxOutputTokens() : DEFAULT_MAX_TOKENS);
        boolean thinkingEnabled = request.reasoningEffort() != ReasoningEffort.NONE && model.capabilities().thinking();
        int thinkingBudget = 0;
        if (thinkingEnabled) {
            thinkingBudget = thinkingBudgetFor(request.reasoningEffort());
            if (maxTokens <= thinkingBudget) {
                if (request.maxOutputTokens() == null) {
                    maxTokens = thinkingBudget + 2048;
                } else {
                    thinkingBudget = Math.max(1024, maxTokens - 1024);
                }
            }
        }

        root.put("max_tokens", maxTokens);
        root.put("stream", streaming);

        if (thinkingEnabled) {
            ObjectNode thinkingNode = root.putObject("thinking");
            thinkingNode.put("type", "enabled");
            thinkingNode.put("budget_tokens", thinkingBudget);
            // Temperature is incompatible with extended thinking in Anthropic API.
        } else if (request.temperature() != null) {
            root.put("temperature", request.temperature());
        }
    }

    private static ObjectNode applySystemAndOutputConfig(
            ObjectNode root,
            ChatRequest request,
            ProviderConfig config,
            ModelSpec model,
            List<Message> transformed,
            ObjectNode cacheControl,
            ObjectMapper mapper
    ) {
        String systemText = TransportSupport.collectSystemPrompt(request.systemPrompt(), transformed);

        ObjectNode outputConfig = null;
        ResponseFormat rf = request.responseFormat();
        if (rf instanceof ResponseFormat.JsonObject) {
            systemText = TransportSupport.appendSystemInstruction(systemText, TransportSupport.jsonObjectInstruction());
        } else if (rf instanceof ResponseFormat.JsonSchema js) {
            if (supportsNativeJsonSchema(model.id(), config)) {
                outputConfig = mapper.createObjectNode();
                ObjectNode fmt = outputConfig.putObject("format");
                fmt.put("type", "json_schema");
                fmt.set("schema", ensureAnthropicStrictSchema(js.schemaNode(), false));
            } else {
                systemText = TransportSupport.appendSystemInstruction(systemText, TransportSupport.jsonSchemaInstruction(js));
            }
        }

        if (!systemText.isEmpty()) {
            ArrayNode sysArr = root.putArray("system");
            ObjectNode sysBlock = sysArr.addObject();
            sysBlock.put("type", "text");
            sysBlock.put("text", UnicodeSanitizer.sanitizeSurrogates(systemText));
            if (cacheControl != null) {
                sysBlock.set("cache_control", cacheControl.deepCopy());
            }
        }
        return outputConfig;
    }

    private static void validateNoConflictingServerToolSearch(List<ServerTool> serverTools, String providerId) {
        if (serverTools == null || serverTools.isEmpty()) {
            return;
        }
        for (ServerTool serverTool : serverTools) {
            if (serverTool instanceof ServerTool.Raw raw
                    && raw.spec().path("type").asText("").startsWith("tool_search_tool_")) {
                throw new InvalidRequestException(
                        "Cannot combine native custom tool_search discovery with explicit ServerTool.Raw type="
                                + raw.spec().path("type").asText(""),
                        providerId, 400, null, null);
            }
        }
    }

    private static void appendTools(
            ObjectNode root,
            List<ToolSpec> tools,
            List<ServerTool> serverTools,
            ObjectNode cacheControl,
            String providerId,
            NativeToolDiscovery nativeMeta,
            NativeToolDiscoveryHelper.ResolvedPairs pairs
    ) {
        if (tools.isEmpty() && serverTools.isEmpty() && (pairs == null || pairs.deferredByName().isEmpty())) {
            return;
        }
        ArrayNode toolsArray = root.putArray("tools");
        if (pairs == null) {
            for (int i = 0; i < tools.size(); i++) {
                ToolSpec tool = tools.get(i);
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("name", tool.name());
                toolObj.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                toolObj.set("input_schema", ensureObjectSchema(tool.inputSchema()));
                if (cacheControl != null && i == tools.size() - 1) {
                    toolObj.set("cache_control", cacheControl.deepCopy());
                }
            }
        } else {
            // Non-deferred tools first: DIRECT, search_tools, and fallback active tools (not referenced in history).
            // Referenced active tools and unactivated discoverable tools go in deferred section with defer_loading=true
            // and NEVER receive cache_control.
            List<ToolSpec> nonDeferred = new ArrayList<>();
            Set<String> nonDeferredNames = new LinkedHashSet<>();
            for (ToolSpec tool : tools) {
                if (pairs.isReferencedActive(tool.name())) {
                    continue;
                }
                nonDeferred.add(tool);
                nonDeferredNames.add(tool.name());
            }
            for (String activeName : pairs.activeSet()) {
                if (!pairs.isReferencedActive(activeName) && !nonDeferredNames.contains(activeName)) {
                    ToolSpec spec = pairs.deferredByName().get(activeName);
                    if (spec != null) {
                        nonDeferred.add(spec);
                        nonDeferredNames.add(activeName);
                    }
                }
            }
            for (int i = 0; i < nonDeferred.size(); i++) {
                ToolSpec tool = nonDeferred.get(i);
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("name", tool.name());
                toolObj.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                toolObj.set("input_schema", ensureObjectSchema(tool.inputSchema()));
                if (cacheControl != null && i == nonDeferred.size() - 1) {
                    toolObj.set("cache_control", cacheControl.deepCopy());
                }
            }
            for (ToolSpec deferred : nativeMeta.deferredTools()) {
                if (nonDeferredNames.contains(deferred.name())) {
                    continue;
                }
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("name", deferred.name());
                toolObj.put("description", UnicodeSanitizer.sanitizeSurrogates(deferred.description()));
                toolObj.set("input_schema", ensureObjectSchema(deferred.inputSchema()));
                toolObj.put("defer_loading", true);
            }
        }
        for (ServerTool serverTool : serverTools) {
            if (serverTool instanceof ServerTool.WebSearch) {
                ObjectNode ws = toolsArray.addObject();
                ws.put("type", "web_search_20250305");
                ws.put("name", "web_search");
            } else if (serverTool instanceof ServerTool.CodeExecution) {
                ObjectNode ce = toolsArray.addObject();
                ce.put("type", "code_execution_20250522");
                ce.put("name", "code_execution");
            } else if (serverTool instanceof ServerTool.UrlContext) {
                throw new InvalidRequestException(
                        "Anthropic Messages API does not support portable ServerTool.UrlContext; "
                                + "use Google Gemini or ServerTool.raw(...)",
                        providerId, 400, null, null);
            } else if (serverTool instanceof ServerTool.Raw raw) {
                toolsArray.add(raw.spec().deepCopy());
            } else {
                throw new IllegalStateException("Unhandled ServerTool: " + serverTool);
            }
        }
    }

    static boolean supportsNativeJsonSchema(String modelId, ProviderConfig config) {
        String provider = config.providerId().toLowerCase(Locale.ROOT);
        String baseUrl = config.baseUrl().toLowerCase(Locale.ROOT);
        if (provider.contains("deepseek") || baseUrl.contains("deepseek")) {
            return false;
        }
        if (modelId == null) {
            return true;
        }
        String lower = modelId.toLowerCase(Locale.ROOT);
        if ((lower.startsWith("claude-3-") || lower.startsWith("claude-3."))
                && !lower.startsWith("claude-3-7-")
                && !lower.startsWith("claude-3.7-")) {
            return false;
        }
        return true;
    }

    private static JsonNode ensureAnthropicStrictSchema(JsonNode schema, boolean insidePropertiesMap) {
        ObjectMapper mapper = TransportSupport.mapper();
        if (schema == null || schema.isNull()) {
            return mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        }
        if (schema.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : schema) {
                arr.add(ensureAnthropicStrictSchema(item, false));
            }
            return arr;
        }
        if (!schema.isObject()) {
            return schema;
        }
        ObjectNode out = mapper.createObjectNode();
        boolean isObjectSchema = false;
        Iterator<Map.Entry<String, JsonNode>> fields = schema.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (!insidePropertiesMap && "type".equals(key) && "object".equals(val.asText())) {
                isObjectSchema = true;
            }
            boolean childIsPropertiesMap = !insidePropertiesMap && "properties".equals(key);
            out.set(key, ensureAnthropicStrictSchema(val, childIsPropertiesMap));
        }
        if (!insidePropertiesMap && (isObjectSchema || out.has("properties"))) {
            out.put("additionalProperties", false);
        }
        return out;
    }

    private static void appendConvertedMessages(
            ArrayNode out,
            List<Message> messages,
            ModelSpec model,
            String providerId,
            NativeToolDiscoveryHelper.ResolvedPairs pairs
    ) {
        ObjectMapper mapper = TransportSupport.mapper();
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof Message.SystemMessage) {
                // Folded into top-level system blocks above.
            } else if (msg instanceof Message.UserMessage um) {
                appendUserMessage(out, um, providerId, mapper);
            } else if (msg instanceof Message.AssistantMessage am) {
                appendAssistantMessage(out, am, mapper);
            } else if (msg instanceof Message.ToolMessage) {
                i = appendToolMessageRun(out, messages, i, model, providerId, mapper, pairs);
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
        }
    }

    private static void appendUserMessage(
            ArrayNode out,
            Message.UserMessage um,
            String providerId,
            ObjectMapper mapper
    ) {
        ArrayNode content = mapper.createArrayNode();
        for (ContentBlock block : um.content()) {
            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isBlank()) {
                content.addObject().put("type", "text")
                        .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
            } else if (block instanceof ContentBlock.ImageBlock ib) {
                content.add(buildImageBlock(ib));
            } else if (block instanceof ContentBlock.DocumentBlock doc) {
                content.add(buildDocumentBlock(doc, providerId));
            }
        }
        if (!content.isEmpty()) {
            ObjectNode userNode = out.addObject();
            userNode.put("role", "user");
            userNode.set("content", content);
        }
    }

    private static void appendAssistantMessage(ArrayNode out, Message.AssistantMessage am, ObjectMapper mapper) {
        ArrayNode content = mapper.createArrayNode();
        for (ContentBlock block : am.content()) {
            if (block instanceof ContentBlock.ThinkingBlock th) {
                if (th.redacted() && th.signature() != null) {
                    ObjectNode r = content.addObject();
                    r.put("type", "redacted_thinking");
                    r.put("data", th.signature());
                } else if (th.signature() != null && !th.signature().isBlank()) {
                    ObjectNode t = content.addObject();
                    t.put("type", "thinking");
                    t.put("thinking", UnicodeSanitizer.sanitizeSurrogates(th.thinking()));
                    t.put("signature", th.signature());
                }
            } else if (block instanceof ContentBlock.TextBlock tb && !tb.text().isBlank()) {
                content.addObject().put("type", "text")
                        .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                ObjectNode tu = content.addObject();
                tu.put("type", "tool_use");
                tu.put("id", tc.id());
                tu.put("name", tc.name());
                tu.set("input", TransportSupport.parseJsonObjectOrEmpty(
                        UnicodeSanitizer.sanitizeSurrogates(tc.argumentsJson())));
            }
        }
        if (!content.isEmpty()) {
            ObjectNode asstNode = out.addObject();
            asstNode.put("role", "assistant");
            asstNode.set("content", content);
        }
    }

    private static int appendToolMessageRun(
            ArrayNode out,
            List<Message> messages,
            int startIndex,
            ModelSpec model,
            String providerId,
            ObjectMapper mapper,
            NativeToolDiscoveryHelper.ResolvedPairs pairs
    ) {
        ArrayNode content = mapper.createArrayNode();
        List<ObjectNode> errorAttachments = new ArrayList<>();
        int j = startIndex;
        while (j < messages.size() && messages.get(j) instanceof Message.ToolMessage nextTm) {
            for (ContentBlock.ToolResultBlock tr : nextTm.toolResults()) {
                appendToolResultBlock(content, errorAttachments, tr, model.capabilities().vision(), providerId, mapper, pairs);
            }
            j++;
        }
        for (ObjectNode extra : errorAttachments) {
            content.add(extra);
        }
        if (!content.isEmpty()) {
            ObjectNode userNode = out.addObject();
            userNode.put("role", "user");
            userNode.set("content", content);
        }
        return j - 1;
    }

    private static void appendToolResultBlock(
            ArrayNode content,
            List<ObjectNode> errorAttachments,
            ContentBlock.ToolResultBlock tr,
            boolean visionSupported,
            String providerId,
            ObjectMapper mapper,
            NativeToolDiscoveryHelper.ResolvedPairs pairs
    ) {
        ObjectNode resultBlock = content.addObject();
        resultBlock.put("type", "tool_result");
        resultBlock.put("tool_use_id", tr.toolCallId());
        if (tr.isError()) {
            resultBlock.put("is_error", true);
        }
        if (pairs != null && !tr.isError()) {
            List<ToolSpec> loaded = pairs.loadedTools(tr);
            if (!loaded.isEmpty()) {
                ArrayNode refContent = resultBlock.putArray("content");
                for (ToolSpec spec : loaded) {
                    ObjectNode ref = refContent.addObject();
                    ref.put("type", "tool_reference");
                    ref.put("tool_name", spec.name());
                }
                return;
            }
        }

        boolean includeImages = visionSupported
                && tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
        boolean hasDocuments = tr.content().stream().anyMatch(ContentBlock.DocumentBlock.class::isInstance);
        if ((includeImages || hasDocuments) && tr.isError()) {
            // Anthropic rejects multimodal attachments inside is_error=true tool_result; place them after tool_results.
            String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
            String note = includeImages && !hasDocuments
                    ? "(image attached after the tool results)"
                    : "(attachment placed after the tool results)";
            String withNote = text.isBlank() ? note : text + "\n" + note;
            resultBlock.put("content", withNote);
            String labelPrefix = includeImages && !hasDocuments ? "Images" : "Attachments";
            errorAttachments.add(mapper.createObjectNode()
                    .put("type", "text")
                    .put("text", labelPrefix + " from the error result of tool call "
                            + tr.toolCallId() + " (" + tr.toolName() + "):"));
            for (ContentBlock b : tr.content()) {
                if (includeImages && b instanceof ContentBlock.ImageBlock ib) {
                    errorAttachments.add(buildImageBlock(ib));
                } else if (b instanceof ContentBlock.DocumentBlock doc) {
                    errorAttachments.add(buildDocumentBlock(doc, providerId));
                }
            }
        } else if (includeImages || hasDocuments) {
            ArrayNode trContent = resultBlock.putArray("content");
            boolean addedText = false;
            for (ContentBlock b : tr.content()) {
                if (b instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                    trContent.addObject().put("type", "text")
                            .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                    addedText = true;
                } else if (includeImages && b instanceof ContentBlock.ImageBlock ib) {
                    trContent.add(buildImageBlock(ib));
                } else if (b instanceof ContentBlock.DocumentBlock doc) {
                    trContent.add(buildDocumentBlock(doc, providerId));
                }
            }
            if (!addedText) {
                String fallback = includeImages && !hasDocuments ? "(see attached image)" : "(see attached document)";
                trContent.insertObject(0).put("type", "text").put("text", fallback);
            }
        } else {
            String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
            resultBlock.put("content", !text.isBlank() ? text : "(no tool output)");
        }
    }

    private static void applyCacheControlToMessage(ArrayNode messages, int startIdx, ObjectNode cacheControl) {
        for (int idx = startIdx; idx >= 0; idx--) {
            JsonNode msg = messages.get(idx);
            JsonNode content = msg.get("content");
            if (content instanceof ArrayNode arr && !arr.isEmpty()) {
                for (int b = arr.size() - 1; b >= 0; b--) {
                    JsonNode block = arr.get(b);
                    if (block instanceof ObjectNode obj) {
                        String type = obj.path("type").asText("");
                        if (!"thinking".equals(type) && !"redacted_thinking".equals(type)) {
                            obj.set("cache_control", cacheControl.deepCopy());
                            return;
                        }
                    }
                }
            }
        }
    }

    private static ObjectNode buildCacheControl(CacheRetention retention, boolean promptCachingSupported) {
        if (!promptCachingSupported || retention == null || retention == CacheRetention.NONE) {
            return null;
        }
        ObjectNode node = TransportSupport.mapper().createObjectNode();
        node.put("type", "ephemeral");
        if (retention == CacheRetention.LONG) {
            node.put("ttl", "1h");
        }
        return node;
    }

    private static ObjectNode buildDocumentBlock(ContentBlock.DocumentBlock doc, String providerId) {
        ObjectNode node = TransportSupport.mapper().createObjectNode();
        node.put("type", "document");
        ObjectNode source = node.putObject("source");
        if (doc.base64Data() != null) {
            if ("text/plain".equalsIgnoreCase(doc.mediaType())) {
                String decodedText;
                try {
                    byte[] bytes = Base64.getDecoder().decode(doc.base64Data());
                    decodedText = UnicodeSanitizer.sanitizeSurrogates(new String(bytes, StandardCharsets.UTF_8));
                } catch (IllegalArgumentException e) {
                    throw new InvalidRequestException(
                            "Invalid base64Data for text/plain DocumentBlock",
                            providerId, 400, null, e);
                }
                source.put("type", "text");
                source.put("media_type", "text/plain");
                source.put("data", decodedText);
            } else {
                source.put("type", "base64");
                source.put("media_type", doc.mediaType());
                source.put("data", doc.base64Data());
            }
        } else if (doc.url() != null) {
            source.put("type", "url");
            source.put("url", doc.url());
        } else {
            source.put("type", "file");
            source.put("file_id", doc.fileId());
        }
        if (doc.filename() != null) {
            node.put("title", UnicodeSanitizer.sanitizeSurrogates(doc.filename()));
        }
        return node;
    }

    private static ObjectNode buildImageBlock(ContentBlock.ImageBlock ib) {
        ObjectNode img = TransportSupport.mapper().createObjectNode();
        img.put("type", "image");
        ObjectNode source = img.putObject("source");
        if (ib.url() != null && !ib.url().isBlank()) {
            source.put("type", "url");
            source.put("url", ib.url());
        } else {
            source.put("type", "base64");
            source.put("media_type", ib.mediaType());
            source.put("data", ib.base64Data());
        }
        return img;
    }

    private static ObjectNode ensureObjectSchema(JsonNode schema) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode out = mapper.createObjectNode();
        out.put("type", "object");
        if (schema != null && schema.isObject()) {
            if (schema.has("properties")) {
                out.set("properties", schema.get("properties"));
            } else {
                out.putObject("properties");
            }
            if (schema.has("required")) {
                out.set("required", schema.get("required"));
            }
            if (schema.has("additionalProperties")) {
                out.set("additionalProperties", schema.get("additionalProperties"));
            }
        } else {
            out.putObject("properties");
        }
        return out;
    }

    private static int thinkingBudgetFor(ReasoningEffort effort) {
        return switch (effort) {
            case NONE -> 0;
            case MINIMAL -> 1024;
            case LOW -> 2048;
            case MEDIUM -> 8192;
            case HIGH -> 16384;
            case XHIGH -> 32768;
        };
    }
}
