package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transform.MessageTransformer;
import dev.openhusky.ai.util.UnicodeSanitizer;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Package-private stateless request payload encoder for the OpenAI Responses API.
 */
final class OpenAiResponsesRequestEncoder {

    private static final int MIN_OUTPUT_TOKENS = 16;

    private OpenAiResponsesRequestEncoder() {}

    static ObjectNode buildPayload(ChatRequest request, boolean streaming) {
        ObjectMapper mapper = TransportSupport.mapper();
        ObjectNode root = mapper.createObjectNode();
        ModelSpec model = request.model();

        root.put("model", model.id());
        root.put("stream", streaming);
        root.put("store", false);

        if (!request.systemPrompt().isBlank()) {
            root.put("instructions", UnicodeSanitizer.sanitizeSurrogates(request.systemPrompt()));
        }
        if (request.temperature() != null) {
            root.put("temperature", request.temperature());
        }
        if (request.maxOutputTokens() != null) {
            root.put("max_output_tokens", Math.max(MIN_OUTPUT_TOKENS, request.maxOutputTokens()));
        }
        if (request.reasoningEffort() != ReasoningEffort.NONE) {
            ObjectNode reasoning = root.putObject("reasoning");
            reasoning.put("effort", request.reasoningEffort().name().toLowerCase(Locale.ROOT));
            reasoning.put("summary", "auto");
            if (model.capabilities().thinking()) {
                root.putArray("include").add("reasoning.encrypted_content");
            }
        }
        if (request.cacheRetention() != CacheRetention.NONE) {
            String clampedKey = TransportSupport.clampPromptCacheKey(request.cacheKey());
            if (clampedKey != null) {
                root.put("prompt_cache_key", clampedKey);
            }
        }

        ArrayNode inputArray = root.putArray("input");
        List<Message> transformed = MessageTransformer.transform(request.messages(), model);
        appendConvertedInput(inputArray, transformed, model);

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArray = root.putArray("tools");
            for (ToolSpec tool : request.tools()) {
                ObjectNode toolObj = toolsArray.addObject();
                toolObj.put("type", "function");
                toolObj.put("name", tool.name());
                toolObj.put("description", UnicodeSanitizer.sanitizeSurrogates(tool.description()));
                toolObj.set("parameters", tool.inputSchema());
            }
        }

        applyResponseFormat(root, request.responseFormat());

        TransportSupport.mergeExtraOptions(root, request.extraOptions());
        return root;
    }

    private static void applyResponseFormat(ObjectNode root, ResponseFormat responseFormat) {
        if (responseFormat == null || responseFormat instanceof ResponseFormat.Text) {
            return;
        }
        ObjectNode format = root.putObject("text").putObject("format");
        if (responseFormat instanceof ResponseFormat.JsonObject) {
            format.put("type", "json_object");
        } else if (responseFormat instanceof ResponseFormat.JsonSchema js) {
            format.put("type", "json_schema");
            format.put("name", TransportSupport.sanitizeSchemaName(js.name()));
            if (!js.description().isEmpty()) {
                format.put("description", UnicodeSanitizer.sanitizeSurrogates(js.description()));
            }
            format.set("schema", js.schemaNode());
            format.put("strict", js.strict());
        } else {
            throw new IllegalStateException("Unhandled ResponseFormat: " + responseFormat);
        }
    }

    private static void appendConvertedInput(ArrayNode out, List<Message> messages, ModelSpec model) {
        ObjectMapper mapper = TransportSupport.mapper();
        String instructionRole = model.capabilities().thinking() ? "developer" : "system";
        int msgCounter = 0;

        for (Message msg : messages) {
            if (msg instanceof Message.SystemMessage sm) {
                String text = UnicodeSanitizer.sanitizeSurrogates(sm.plainText());
                if (!text.isEmpty()) {
                    out.addObject().put("role", instructionRole).put("content", text);
                }
            } else if (msg instanceof Message.UserMessage um) {
                ObjectNode userItem = out.addObject();
                userItem.put("role", "user");
                ArrayNode content = userItem.putArray("content");
                for (ContentBlock block : um.content()) {
                    if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                        content.addObject().put("type", "input_text")
                                .put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                    } else if (block instanceof ContentBlock.ImageBlock ib) {
                        content.addObject()
                                .put("type", "input_image")
                                .put("detail", "auto")
                                .put("image_url", TransportSupport.imageUrl(ib));
                    }
                }
                if (content.isEmpty()) {
                    out.remove(out.size() - 1);
                }
            } else if (msg instanceof Message.AssistantMessage am) {
                int textIdx = 0;
                for (ContentBlock block : am.content()) {
                    if (block instanceof ContentBlock.ThinkingBlock th) {
                        if (th.signature() != null && th.signature().trim().startsWith("{")) {
                            try {
                                out.add(mapper.readTree(th.signature()));
                            } catch (IOException ignored) {
                                // Skip malformed stored reasoning item.
                            }
                        }
                    } else if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                        ObjectNode msgItem = out.addObject();
                        msgItem.put("type", "message");
                        msgItem.put("role", "assistant");
                        msgItem.put("status", "completed");
                        msgItem.put("id", "msg_" + msgCounter + "_" + (textIdx++));
                        ArrayNode content = msgItem.putArray("content");
                        ObjectNode textPart = content.addObject();
                        textPart.put("type", "output_text");
                        textPart.put("text", UnicodeSanitizer.sanitizeSurrogates(tb.text()));
                        textPart.putArray("annotations");
                    } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                        String[] parts = splitToolCallId(tc.id());
                        ObjectNode fnCall = out.addObject();
                        fnCall.put("type", "function_call");
                        fnCall.put("call_id", parts[0]);
                        if (parts[1] != null && parts[1].startsWith("fc_")) {
                            fnCall.put("id", parts[1]);
                        }
                        fnCall.put("name", tc.name());
                        fnCall.put("arguments", UnicodeSanitizer.sanitizeSurrogates(tc.argumentsJson()));
                        fnCall.put("status", "completed");
                    }
                }
            } else if (msg instanceof Message.ToolMessage tm) {
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    String callId = splitToolCallId(tr.toolCallId())[0];
                    ObjectNode outItem = out.addObject();
                    outItem.put("type", "function_call_output");
                    outItem.put("call_id", callId);

                    boolean hasImgs = tr.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
                    String text = UnicodeSanitizer.sanitizeSurrogates(tr.plainText());
                    if (!hasImgs || !model.capabilities().vision()) {
                        String strOut = !text.isBlank() ? text : (hasImgs ? "(see attached image)" : "(no tool output)");
                        outItem.put("output", strOut);
                    } else {
                        ArrayNode arr = outItem.putArray("output");
                        if (!text.isBlank()) {
                            arr.addObject().put("type", "input_text").put("text", text);
                        }
                        for (ContentBlock b : tr.content()) {
                            if (b instanceof ContentBlock.ImageBlock ib) {
                                arr.addObject()
                                        .put("type", "input_image")
                                        .put("detail", "auto")
                                        .put("image_url", TransportSupport.imageUrl(ib));
                            }
                        }
                    }
                }
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
            msgCounter++;
        }
    }

    private static String[] splitToolCallId(String id) {
        int sep = id.indexOf('|');
        if (sep < 0) {
            return new String[]{id, null};
        }
        return new String[]{id.substring(0, sep), id.substring(sep + 1)};
    }
}
