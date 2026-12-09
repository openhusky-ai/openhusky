package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.InvalidRequestException;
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
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private stateless request payload encoder for the Google Gemini Generative Language API.
 */
final class GeminiRequestEncoder {

    private static final Pattern GEMINI_MAJOR_PATTERN = Pattern.compile("gemini(?:-live)?-(\\d+)");
    private static final Pattern GEMINI_3_THINKING_LEVEL_PATTERN = Pattern.compile("gemini-3(?:\\.\\d+)?-(?:pro|flash)");
    private static final Pattern GEMMA_4_PATTERN = Pattern.compile("gemma-?4");
    private static final Set<String> DISALLOWED_SCHEMA_FIELDS = Set.of(
            "$schema", "$id", "$anchor", "$dynamicAnchor", "$vocabulary", "$comment", "additionalProperties"
    );

    private GeminiRequestEncoder() {}

    static ObjectNode buildPayload(ChatRequest request, ProviderConfig config) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();

        MessageTransformer.Target target = new MessageTransformer.Target(
                model.protocol(), config.providerId(), model.id());
        List<Message> transformed = MessageTransformer.transform(request.messages(), target);
        String systemPrompt = TransportSupport.collectSystemPrompt(request.systemPrompt(), transformed);

        boolean hasTools = !request.tools().isEmpty() || !request.serverTools().isEmpty();
        ObjectNode genConfig = mapper.createObjectNode();
        if (request.temperature() != null) {
            genConfig.put("temperature", request.temperature());
        }
        if (request.maxOutputTokens() != null) {
            genConfig.put("maxOutputTokens", request.maxOutputTokens());
        }
        if (request.reasoningEffort() != ReasoningEffort.NONE && model.capabilities().thinking()) {
            ObjectNode thinkingConfig = genConfig.putObject("thinkingConfig");
            thinkingConfig.put("includeThoughts", true);
            if (usesGoogleThinkingLevel(model.id())) {
                thinkingConfig.put("thinkingLevel", thinkingLevelFor(model.id(), request.reasoningEffort()));
            } else {
                thinkingConfig.put("thinkingBudget", thinkingBudgetFor(model.id(), request.reasoningEffort()));
            }
        }

        ResponseFormat rf = request.responseFormat();
        if (rf instanceof ResponseFormat.JsonObject) {
            if (hasTools) {
                // Gemini returns HTTP 400 when tools and responseMimeType="application/json" are sent together.
                systemPrompt = TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonObjectInstruction());
            } else {
                genConfig.put("responseMimeType", "application/json");
            }
        } else if (rf instanceof ResponseFormat.JsonSchema js) {
            if (hasTools) {
                systemPrompt = TransportSupport.appendSystemInstruction(systemPrompt, TransportSupport.jsonSchemaInstruction(js));
            } else {
                genConfig.put("responseMimeType", "application/json");
                genConfig.set("responseSchema", sanitizeSchema(js.schemaNode(), false));
            }
        }

        if (!systemPrompt.isEmpty()) {
            ObjectNode sysInst = root.putObject("systemInstruction");
            sysInst.putArray("parts").addObject().put("text", UnicodeSanitizer.sanitizeSurrogates(systemPrompt));
        }

        ArrayNode contents = root.putArray("contents");
        appendConvertedContents(contents, transformed, model, config.providerId());

        if (hasTools) {
            ArrayNode toolsArr = root.putArray("tools");
            if (!request.tools().isEmpty()) {
                ObjectNode toolEntry = toolsArr.addObject();
                ArrayNode decls = toolEntry.putArray("functionDeclarations");
                for (ToolSpec tool : request.tools()) {
                    ObjectNode fn = decls.addObject();
                    fn.put("name", tool.name());
                    fn.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                    fn.set("parameters", sanitizeSchema(tool.inputSchema(), false));
                }
            }
            for (ServerTool serverTool : request.serverTools()) {
                if (serverTool instanceof ServerTool.WebSearch) {
                    toolsArr.addObject().putObject("googleSearch");
                } else if (serverTool instanceof ServerTool.CodeExecution) {
                    toolsArr.addObject().putObject("codeExecution");
                } else if (serverTool instanceof ServerTool.UrlContext) {
                    toolsArr.addObject().putObject("urlContext");
                } else if (serverTool instanceof ServerTool.Raw raw) {
                    toolsArr.add(raw.spec().deepCopy());
                } else {
                    throw new IllegalStateException("Unhandled ServerTool: " + serverTool);
                }
            }
        }

        if (!genConfig.isEmpty()) {
            root.set("generationConfig", genConfig);
        }

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private static void appendConvertedContents(
            ArrayNode contents,
            List<Message> messages,
            ModelSpec model,
            String providerId
    ) {
        ObjectMapper mapper = TransportSupport.mapper();
        boolean includeToolCallId = requiresToolCallId(model.id());

        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof Message.SystemMessage) {
                // Folded into top-level systemInstruction.
            } else if (msg instanceof Message.UserMessage um) {
                appendUserMessage(contents, um, providerId, mapper);
            } else if (msg instanceof Message.AssistantMessage am) {
                appendAssistantMessage(contents, am, includeToolCallId, mapper);
            } else if (msg instanceof Message.ToolMessage) {
                i = appendToolMessageRun(contents, messages, i, model, includeToolCallId, providerId, mapper);
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
        }
    }

    private static void appendUserMessage(
            ArrayNode contents,
            Message.UserMessage um,
            String providerId,
            ObjectMapper mapper
    ) {
        ArrayNode parts = mapper.createArrayNode();
        for (ContentBlock block : um.content()) {
            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                parts.addObject().put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
            } else if (block instanceof ContentBlock.ImageBlock ib) {
                parts.add(buildImagePart(ib));
            } else if (block instanceof ContentBlock.DocumentBlock doc) {
                parts.add(buildDocumentPart(doc, providerId));
            }
        }
        if (!parts.isEmpty()) {
            ObjectNode userNode = contents.addObject();
            userNode.put("role", "user");
            userNode.set("parts", parts);
        }
    }

    private static void appendAssistantMessage(
            ArrayNode contents,
            Message.AssistantMessage am,
            boolean includeToolCallId,
            ObjectMapper mapper
    ) {
        ArrayNode parts = mapper.createArrayNode();
        for (ContentBlock block : am.content()) {
            if (block instanceof ContentBlock.ThinkingBlock th) {
                String sanitized = UnicodeSanitizer.sanitizeSurrogates(th.thinking());
                boolean hasSig = th.signature() != null && !th.signature().isBlank();
                if (sanitized.isBlank() && !hasSig) {
                    continue;
                }
                ObjectNode part = parts.addObject();
                if (!sanitized.isBlank()) {
                    part.put("thought", true);
                }
                part.put("text", sanitized);
                if (hasSig) {
                    part.put("thoughtSignature", th.signature());
                }
            } else if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                parts.addObject().put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                ObjectNode part = parts.addObject();
                ObjectNode fnCall = part.putObject("functionCall");
                fnCall.put("name", tc.name());
                fnCall.set("args", TransportSupport.parseJsonObjectOrEmpty(tc.argumentsJson()));
                if (includeToolCallId) {
                    fnCall.put("id", tc.id());
                }
                if (tc.thoughtSignature() != null && !tc.thoughtSignature().isBlank()) {
                    part.put("thoughtSignature", tc.thoughtSignature());
                }
            }
        }
        if (!parts.isEmpty()) {
            ObjectNode modelNode = contents.addObject();
            modelNode.put("role", "model");
            modelNode.set("parts", parts);
        }
    }

    private static int appendToolMessageRun(
            ArrayNode contents,
            List<Message> messages,
            int startIndex,
            ModelSpec model,
            boolean includeToolCallId,
            String providerId,
            ObjectMapper mapper
    ) {
        ArrayNode parts = mapper.createArrayNode();
        int j = startIndex;
        while (j < messages.size() && messages.get(j) instanceof Message.ToolMessage nextTm) {
            for (ContentBlock.ToolResultBlock tr : nextTm.toolResults()) {
                boolean hasImgs = model.capabilities().vision()
                        && tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                boolean hasDocs = tr.content().stream().anyMatch(ContentBlock.DocumentBlock.class::isInstance);
                String rawText = tr.plainText();
                String wireText;
                if (!rawText.isBlank()) {
                    wireText = UnicodeSanitizer.sanitizeSurrogates(rawText);
                } else if (hasImgs && hasDocs) {
                    wireText = "(see attached image and document)";
                } else if (hasImgs) {
                    wireText = "(see attached image)";
                } else if (hasDocs) {
                    wireText = "(see attached document)";
                } else {
                    wireText = "";
                }

                ObjectNode part = parts.addObject();
                ObjectNode fnResp = part.putObject("functionResponse");
                fnResp.put("name", tr.toolName());
                if (includeToolCallId) {
                    fnResp.put("id", tr.toolCallId());
                }
                ObjectNode respObj = fnResp.putObject("response");
                respObj.put(tr.isError() ? "error" : "output", wireText);

                if (hasImgs || hasDocs) {
                    for (ContentBlock b : tr.content()) {
                        if (hasImgs && b instanceof ContentBlock.ImageBlock ib) {
                            parts.add(buildImagePart(ib));
                        } else if (b instanceof ContentBlock.DocumentBlock doc) {
                            parts.add(buildDocumentPart(doc, providerId));
                        }
                    }
                }
            }
            j++;
        }
        if (!parts.isEmpty()) {
            ObjectNode userNode = contents.addObject();
            userNode.put("role", "user");
            userNode.set("parts", parts);
        }
        return j - 1;
    }

    private static ObjectNode buildDocumentPart(ContentBlock.DocumentBlock doc, String providerId) {
        ObjectNode part = TransportSupport.mapper().createObjectNode();
        if (doc.base64Data() != null) {
            ObjectNode inline = part.putObject("inlineData");
            inline.put("mimeType", doc.mediaType());
            inline.put("data", doc.base64Data());
            return part;
        }
        if (doc.url() != null) {
            String url = doc.url();
            if (url.startsWith("data:")) {
                int base64Idx = url.indexOf(";base64,");
                if (base64Idx > 5) {
                    String mime = url.substring(5, base64Idx);
                    String data = url.substring(base64Idx + ";base64,".length());
                    ObjectNode inline = part.putObject("inlineData");
                    inline.put("mimeType", mime);
                    inline.put("data", data);
                    return part;
                }
            }
            String effectiveMime = resolveGeminiDocumentMimeType(doc, url);
            if (effectiveMime == null) {
                throw new InvalidRequestException(
                        "Gemini fileData requires a mediaType for document URL: " + url,
                        providerId, 400, null, null);
            }
            ObjectNode fileData = part.putObject("fileData");
            fileData.put("fileUri", url);
            fileData.put("mimeType", effectiveMime);
            return part;
        }
        String fileId = doc.fileId();
        String lowerId = fileId.toLowerCase(Locale.ROOT);
        if (lowerId.startsWith("https://") || lowerId.startsWith("gs://")) {
            String effectiveMime = resolveGeminiDocumentMimeType(doc, fileId);
            if (effectiveMime == null) {
                throw new InvalidRequestException(
                        "Gemini fileData requires a mediaType for document URL: " + fileId,
                        providerId, 400, null, null);
            }
            ObjectNode fileData = part.putObject("fileData");
            fileData.put("fileUri", fileId);
            fileData.put("mimeType", effectiveMime);
            return part;
        }
        throw new InvalidRequestException(
                "Gemini does not support opaque provider fileId '" + fileId
                        + "'; use DocumentBlock.fromUrl(...) with a Gemini Files API / GCS URI or inline base64Data",
                providerId, 400, null, null);
    }

    private static String resolveGeminiDocumentMimeType(ContentBlock.DocumentBlock doc, String uri) {
        if (doc.mediaType() != null && !doc.mediaType().isBlank()) {
            return doc.mediaType();
        }
        String fromUri = TransportSupport.inferDocumentMediaType(uri);
        if (fromUri != null) {
            return fromUri;
        }
        return TransportSupport.inferDocumentMediaType(doc.filename());
    }

    private static ObjectNode buildImagePart(ContentBlock.ImageBlock ib) {
        ObjectNode part = TransportSupport.mapper().createObjectNode();
        if (ib.base64Data() != null && !ib.base64Data().isBlank()) {
            ObjectNode inline = part.putObject("inlineData");
            inline.put("mimeType", ib.mediaType());
            inline.put("data", ib.base64Data());
            return part;
        }
        String url = ib.url();
        if (url != null && url.startsWith("data:")) {
            int comma = url.indexOf(',');
            int semi = url.indexOf(';');
            if (comma > 5 && semi > 5 && semi < comma) {
                String mime = url.substring(5, semi);
                String data = url.substring(comma + 1);
                ObjectNode inline = part.putObject("inlineData");
                inline.put("mimeType", mime);
                inline.put("data", data);
                return part;
            }
        }
        part.putObject("fileData").put("fileUri", url != null ? url : "");
        return part;
    }

    private static JsonNode sanitizeSchema(JsonNode schema, boolean insidePropertiesMap) {
        ObjectMapper mapper = TransportSupport.mapper();
        if (schema == null || schema.isNull()) {
            return mapper.createObjectNode().put("type", "object");
        }
        if (schema.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : schema) {
                arr.add(sanitizeSchema(item, false));
            }
            return arr;
        }
        if (!schema.isObject()) {
            return schema;
        }
        if (!insidePropertiesMap && schema.has("anyOf") && schema.get("anyOf").isArray()) {
            JsonNode flattened = tryFlattenNullableAnyOf(schema, mapper);
            if (flattened != null) {
                return flattened;
            }
        }
        ObjectNode out = mapper.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> fields = schema.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!insidePropertiesMap && DISALLOWED_SCHEMA_FIELDS.contains(key)) {
                continue;
            }
            if (!insidePropertiesMap && "type".equals(key) && entry.getValue().isArray()) {
                applySanitizedTypeArray(out, entry.getValue(), mapper);
                continue;
            }
            boolean childIsPropertiesMap = !insidePropertiesMap && "properties".equals(key);
            out.set(key, sanitizeSchema(entry.getValue(), childIsPropertiesMap));
        }
        return out;
    }

    private static JsonNode tryFlattenNullableAnyOf(JsonNode schema, ObjectMapper mapper) {
        JsonNode anyOf = schema.get("anyOf");
        if (anyOf.size() != 2) {
            return null;
        }
        JsonNode first = anyOf.get(0);
        JsonNode second = anyOf.get(1);
        JsonNode nonNull = null;
        if (isNullTypeSchema(first) && !isNullTypeSchema(second)) {
            nonNull = second;
        } else if (isNullTypeSchema(second) && !isNullTypeSchema(first)) {
            nonNull = first;
        }
        if (nonNull == null) {
            return null;
        }
        JsonNode sanitizedInner = sanitizeSchema(nonNull, false);
        ObjectNode out = mapper.createObjectNode();
        if (sanitizedInner.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> innerFields = sanitizedInner.fields();
            while (innerFields.hasNext()) {
                Map.Entry<String, JsonNode> e = innerFields.next();
                out.set(e.getKey(), e.getValue());
            }
        }
        Iterator<Map.Entry<String, JsonNode>> outerFields = schema.fields();
        while (outerFields.hasNext()) {
            Map.Entry<String, JsonNode> e = outerFields.next();
            String key = e.getKey();
            if ("anyOf".equals(key) || DISALLOWED_SCHEMA_FIELDS.contains(key)) {
                continue;
            }
            out.set(key, sanitizeSchema(e.getValue(), "properties".equals(key)));
        }
        out.put("nullable", true);
        return out;
    }

    private static boolean isNullTypeSchema(JsonNode node) {
        return node != null && node.isObject() && "null".equals(node.path("type").asText())
                && !node.has("properties") && !node.has("items");
    }

    private static void applySanitizedTypeArray(ObjectNode out, JsonNode typeArray, ObjectMapper mapper) {
        List<String> nonNullTypes = new ArrayList<>();
        boolean hasNull = false;
        for (JsonNode item : typeArray) {
            if (item.isTextual()) {
                String t = item.asText();
                if ("null".equals(t)) {
                    hasNull = true;
                } else {
                    nonNullTypes.add(t);
                }
            }
        }
        if (nonNullTypes.size() == 1) {
            out.put("type", nonNullTypes.get(0));
            if (hasNull) {
                out.put("nullable", true);
            }
            return;
        }
        if (!nonNullTypes.isEmpty()) {
            ArrayNode arr = mapper.createArrayNode();
            nonNullTypes.forEach(arr::add);
            out.set("type", arr);
            if (hasNull) {
                out.put("nullable", true);
            }
        }
    }

    static boolean usesGoogleThinkingLevel(String modelId) {
        if (modelId == null) {
            return false;
        }
        String id = modelId.toLowerCase(Locale.ROOT);
        Integer major = getGeminiMajorVersion(id);
        return GEMINI_3_THINKING_LEVEL_PATTERN.matcher(id).find()
                || (major != null && major >= 4)
                || "gemini-flash-latest".equals(id)
                || "gemini-flash-lite-latest".equals(id)
                || GEMMA_4_PATTERN.matcher(id).find();
    }

    static boolean requiresToolCallId(String modelId) {
        if (modelId == null) {
            return false;
        }
        Integer major = getGeminiMajorVersion(modelId.toLowerCase(Locale.ROOT));
        return modelId.startsWith("claude-")
                || modelId.startsWith("gpt-oss-")
                || (major != null && major >= 3);
    }

    private static Integer getGeminiMajorVersion(String lowerModelId) {
        Matcher m = GEMINI_MAJOR_PATTERN.matcher(lowerModelId);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String thinkingLevelFor(String modelId, ReasoningEffort effort) {
        String lower = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        Integer major = getGeminiMajorVersion(lower);
        boolean supportsMinimal = (major == null || major < 4)
                && !lower.contains("pro")
                && !lower.contains("3.8");
        return switch (effort) {
            case NONE, LOW -> "LOW";
            case MINIMAL -> supportsMinimal ? "MINIMAL" : "LOW";
            case MEDIUM -> "MEDIUM";
            case HIGH, XHIGH -> "HIGH";
        };
    }

    static int thinkingBudgetFor(String modelId, ReasoningEffort effort) {
        String lower = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        ReasoningEffort effective = effort == ReasoningEffort.XHIGH ? ReasoningEffort.HIGH : effort;
        if (lower.contains("2.5-pro")) {
            return switch (effective) {
                case NONE -> 0;
                case MINIMAL -> 128;
                case LOW -> 2048;
                case MEDIUM -> 8192;
                case HIGH, XHIGH -> 32768;
            };
        }
        if (lower.contains("2.5-flash-lite")) {
            return switch (effective) {
                case NONE -> 0;
                case MINIMAL -> 512;
                case LOW -> 2048;
                case MEDIUM -> 8192;
                case HIGH, XHIGH -> 24576;
            };
        }
        if (lower.contains("2.5-flash")) {
            return switch (effective) {
                case NONE -> 0;
                case MINIMAL -> 128;
                case LOW -> 2048;
                case MEDIUM -> 8192;
                case HIGH, XHIGH -> 24576;
            };
        }
        return -1;
    }
}
