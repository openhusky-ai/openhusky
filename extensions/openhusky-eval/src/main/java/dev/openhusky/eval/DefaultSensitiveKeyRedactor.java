package dev.openhusky.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Default {@link TrajectoryRedactor} that recursively scrubs values for sensitive JSON/map keys
 * (such as {@code api_key}, {@code apiKey}, {@code token}, {@code access_token}, {@code password},
 * {@code secret}, {@code authorization}, {@code cookie}, {@code private_key}) with {@code [REDACTED]}.
 *
 * <p>Preserves explicit {@code null} map values in {@link ToolResult#stateDelta()} so key-deletion
 * semantics remain lossless for replay.</p>
 */
public final class DefaultSensitiveKeyRedactor implements TrajectoryRedactor {

    public static final String DEFAULT_REPLACEMENT = "[REDACTED]";

    public static final Set<String> DEFAULT_SENSITIVE_KEYS = Set.of(
            "api_key",
            "apikey",
            "token",
            "access_token",
            "accesstoken",
            "refresh_token",
            "refreshtoken",
            "id_token",
            "idtoken",
            "password",
            "passwd",
            "secret",
            "client_secret",
            "clientsecret",
            "authorization",
            "cookie",
            "set-cookie",
            "private_key",
            "privatekey",
            "credential",
            "credentials"
    );

    public static final DefaultSensitiveKeyRedactor DEFAULT =
            new DefaultSensitiveKeyRedactor(DEFAULT_SENSITIVE_KEYS, DEFAULT_REPLACEMENT);

    private final Set<String> sensitiveKeys;
    private final String replacement;
    private final ObjectMapper mapper = TrajectoryCodec.mapper();

    public DefaultSensitiveKeyRedactor(Collection<String> sensitiveKeys, String replacement) {
        Objects.requireNonNull(sensitiveKeys, "sensitiveKeys");
        Set<String> normalized = new LinkedHashSet<>();
        for (String key : sensitiveKeys) {
            if (key != null && !key.isBlank()) {
                normalized.add(normalizeKey(key));
            }
        }
        this.sensitiveKeys = Set.copyOf(normalized);
        this.replacement = replacement != null ? replacement : DEFAULT_REPLACEMENT;
    }

    public static DefaultSensitiveKeyRedactor withAdditionalKeys(String... extraKeys) {
        Set<String> merged = new LinkedHashSet<>(DEFAULT_SENSITIVE_KEYS);
        if (extraKeys != null) {
            for (String k : extraKeys) {
                if (k != null && !k.isBlank()) {
                    merged.add(k);
                }
            }
        }
        return new DefaultSensitiveKeyRedactor(merged, DEFAULT_REPLACEMENT);
    }

    @Override
    public TrajectoryCassette redact(TrajectoryCassette cassette) {
        if (cassette == null) {
            return null;
        }
        List<RecordedStep> redactedSteps = new ArrayList<>(cassette.steps().size());
        for (RecordedStep step : cassette.steps()) {
            redactedSteps.add(redactStep(step));
        }
        List<RecordedToolCall> redactedTools = new ArrayList<>(cassette.toolCalls().size());
        for (RecordedToolCall call : cassette.toolCalls()) {
            redactedTools.add(redactToolCall(call));
        }
        List<RecordedLifecycleEvent> redactedEvents = new ArrayList<>(cassette.lifecycleEvents().size());
        for (RecordedLifecycleEvent event : cassette.lifecycleEvents()) {
            redactedEvents.add(new RecordedLifecycleEvent(
                    event.type(),
                    event.timestamp(),
                    redactMap(event.attributes())
            ));
        }
        Map<String, Map<String, Object>> redactedState = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> ns : cassette.finalState().entrySet()) {
            redactedState.put(ns.getKey(), redactMap(ns.getValue()));
        }
        return cassette.toBuilder()
                .steps(redactedSteps)
                .toolCalls(redactedTools)
                .lifecycleEvents(redactedEvents)
                .finalState(redactedState)
                .metadata(redactMap(cassette.metadata()))
                .build();
    }

    private RecordedStep redactStep(RecordedStep step) {
        RecordedRequest req = step.request();
        RecordedRequest redactedReq = req == null ? null : new RecordedRequest(
                req.model(),
                req.systemPrompt(),
                redactMessages(req.messages()),
                req.tools(),
                req.temperature(),
                req.maxOutputTokens(),
                req.reasoningEffort(),
                req.responseFormat(),
                req.cacheRetention(),
                req.cacheKey()
        );
        ChatResponse resp = step.response();
        ChatResponse redactedResp = resp == null ? null : new ChatResponse(
                (Message.AssistantMessage) redactMessage(resp.message()),
                resp.stopReason(),
                resp.usage(),
                resp.modelId()
        );
        return new RecordedStep(
                step.stepIndex(),
                step.startedAt(),
                step.durationMs(),
                step.ttftMs(),
                step.generationMs(),
                redactedReq,
                redactedResp,
                step.errorType(),
                step.errorMessage()
        );
    }

    private RecordedToolCall redactToolCall(RecordedToolCall call) {
        String redactedRaw = redactJsonStringIfJson(call.rawArgumentsJson());
        String redactedCanonical = CanonicalJson.canonicalize(redactJsonStringIfJson(call.canonicalArgumentsJson()));
        String redactedEffective = call.effectiveArgumentsJson() != null
                ? redactJsonStringIfJson(call.effectiveArgumentsJson())
                : null;
        ToolResult redactedResult = call.result() != null ? redactToolResult(call.result()) : null;
        return new RecordedToolCall(
                call.stepIndex(),
                call.toolCallId(),
                call.toolName(),
                redactedRaw,
                redactedCanonical,
                redactedEffective,
                call.approvalDecision(),
                call.approvalWaitMs(),
                call.executionMs(),
                call.eager(),
                redactedResult,
                call.exceptionType(),
                call.exceptionMessage()
        );
    }

    private ToolResult redactToolResult(ToolResult result) {
        return new ToolResult(
                redactBlocks(result.content()),
                result.isError(),
                result.stateNamespace(),
                redactMap(result.stateDelta()),
                redactMap(result.details())
        );
    }

    private List<Message> redactMessages(List<Message> messages) {
        List<Message> out = new ArrayList<>(messages.size());
        for (Message msg : messages) {
            out.add(redactMessage(msg));
        }
        return out;
    }

    private Message redactMessage(Message msg) {
        if (msg == null) {
            return null;
        }
        List<ContentBlock> blocks = redactBlocks(msg.content());
        Map<String, Object> meta = redactMap(msg.metadata());
        if (msg instanceof Message.SystemMessage) {
            return new Message.SystemMessage(blocks, meta);
        } else if (msg instanceof Message.UserMessage) {
            return new Message.UserMessage(blocks, meta);
        } else if (msg instanceof Message.AssistantMessage am) {
            return new Message.AssistantMessage(blocks, am.stopReason(), am.usage(), meta);
        } else if (msg instanceof Message.ToolMessage) {
            return new Message.ToolMessage(blocks, meta);
        } else {
            throw new IllegalStateException("Unhandled Message: " + msg);
        }
    }

    private List<ContentBlock> redactBlocks(List<ContentBlock> blocks) {
        List<ContentBlock> out = new ArrayList<>(blocks.size());
        for (ContentBlock block : blocks) {
            if (block instanceof ContentBlock.TextBlock tb) {
                out.add(new ContentBlock.TextBlock(redactJsonStringIfJson(tb.text())));
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                out.add(new ContentBlock.ToolCallBlock(
                        tc.id(),
                        tc.name(),
                        redactJsonStringIfJson(tc.argumentsJson()),
                        tc.thoughtSignature()
                ));
            } else if (block instanceof ContentBlock.ToolResultBlock tr) {
                out.add(new ContentBlock.ToolResultBlock(
                        tr.toolCallId(),
                        tr.toolName(),
                        redactBlocks(tr.content()),
                        tr.isError()
                ));
            } else {
                out.add(block);
            }
        }
        return out;
    }

    private String redactJsonStringIfJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        String trimmed = raw.trim();
        if (!((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]")))) {
            return raw;
        }
        try {
            JsonNode tree = mapper.readTree(trimmed);
            if (tree == null) {
                return raw;
            }
            boolean[] mutated = {false};
            JsonNode scrubbed = redactJsonNode(tree, mutated);
            return mutated[0] ? scrubbed.toString() : raw;
        } catch (Exception ignored) {
            return raw;
        }
    }

    private JsonNode redactJsonNode(JsonNode node, boolean[] mutated) {
        if (node.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if (isSensitiveKey(key) && val != null && !val.isNull()) {
                    out.put(key, replacement);
                    mutated[0] = true;
                } else {
                    out.set(key, redactJsonNode(val, mutated));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode item : node) {
                out.add(redactJsonNode(item, mutated));
            }
            return out;
        }
        return node;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (val == null) {
                // Preserve explicit null values (e.g. stateDelta key deletions).
                out.put(key, null);
            } else if (isSensitiveKey(key)) {
                out.put(key, replacement);
            } else {
                out.put(key, redactValue(val));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    @SuppressWarnings("unchecked")
    private Object redactValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> stringKeyed = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v == null) {
                    stringKeyed.put(k, null);
                } else if (isSensitiveKey(k)) {
                    stringKeyed.put(k, replacement);
                } else {
                    stringKeyed.put(k, redactValue(v));
                }
            }
            return Collections.unmodifiableMap(stringKeyed);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(redactValue(item));
            }
            return Collections.unmodifiableList(out);
        }
        if (value instanceof String str) {
            return redactJsonStringIfJson(str);
        }
        return value;
    }

    private boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String normalized = normalizeKey(key);
        if (sensitiveKeys.contains(normalized)) {
            return true;
        }
        String collapsed = normalized.replace("_", "").replace("-", "");
        return sensitiveKeys.contains(collapsed);
    }

    private static String normalizeKey(String key) {
        return key.trim().toLowerCase(Locale.ROOT);
    }
}
