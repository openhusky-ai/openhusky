package dev.openhusky.core.interaction;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.AdmissionInputSanitizer;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.tool.Principal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict validation, canonical encoding, size enforcement, and synchronous sanitization for
 * RFC-033 interaction plans, answers, and external results (§3.2, §6.1).
 *
 * <p>Uses a dedicated {@link ObjectMapper} copy with duplicate-key and trailing-token rejection
 * so the shared global mapper is never mutated.</p>
 */
public final class InteractionCodec {

    public static final int MAX_FIELDS = 16;
    public static final int MAX_FIELD_ID_LENGTH = 64;
    public static final int MAX_OPTIONS = 50;
    public static final int MAX_TEXT_CODE_POINTS = 4096;
    public static final int MAX_REQUEST_ID_LENGTH = 128;
    public static final int MAX_PLAN_BYTES = 65_536;
    public static final int MAX_ANSWER_BYTES = 65_536;
    public static final int MAX_EXTERNAL_RESULT_BYTES = 65_536;
    public static final int MAX_HTTP_BODY_BYTES = 131_072;

    private static final Pattern ASCII_FIELD_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Set<String> QUESTION_KEYS = Set.of("prompt", "fields");
    private static final Set<String> FIELD_KEYS = Set.of("id", "type", "label", "required", "options");
    private static final Set<String> OPTION_KEYS = Set.of("value", "label");
    private static final Set<String> EXTERNAL_RESULT_KEYS = Set.of("isError", "content");

    private static final ObjectMapper STRICT_MAPPER = createStrictMapper();

    private InteractionCodec() {}

    public static ObjectMapper strictObjectMapper() {
        return STRICT_MAPPER;
    }

    private static ObjectMapper createStrictMapper() {
        ObjectMapper copy = ProviderConfig.sharedObjectMapper().copy();
        copy.enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        copy.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        copy.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        return copy;
    }

    public static boolean isAnonymous(Principal principal) {
        if (principal == null || principal.id() == null || principal.id().isBlank()) {
            return true;
        }
        return "anonymous".equalsIgnoreCase(principal.id().trim());
    }

    public static void validateRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw invalid("requestId must not be blank");
        }
        if (requestId.length() > MAX_REQUEST_ID_LENGTH) {
            throw invalid("requestId length exceeds " + MAX_REQUEST_ID_LENGTH + " characters");
        }
    }

    public static void validateQuestionStructure(String prompt, List<InteractionPlan.Field> fields) {
        if (prompt == null || prompt.isBlank()) {
            throw invalid("Question prompt must not be blank");
        }
        if (fields == null || fields.isEmpty() || fields.size() > MAX_FIELDS) {
            throw invalid("Question must declare between 1 and " + MAX_FIELDS + " fields");
        }
        Set<String> seenIds = new HashSet<>();
        for (InteractionPlan.Field field : fields) {
            if (field == null) {
                throw invalid("Field must not be null");
            }
            if (!ASCII_FIELD_ID.matcher(field.id()).matches()) {
                throw invalid("Invalid field id '" + field.id() + "' (must match ASCII [A-Za-z0-9_-]{1,64})");
            }
            if (!seenIds.add(field.id())) {
                throw invalid("Duplicate field id: " + field.id());
            }
            if (field.type() == InteractionPlan.FieldType.TEXT) {
                if (!field.options().isEmpty()) {
                    throw invalid("Text field '" + field.id() + "' must not declare options");
                }
            } else {
                List<InteractionPlan.Option> opts = field.options();
                if (opts.isEmpty() || opts.size() > MAX_OPTIONS) {
                    throw invalid("Choice field '" + field.id() + "' must declare between 1 and " + MAX_OPTIONS + " options");
                }
                Set<String> seenValues = new HashSet<>();
                for (InteractionPlan.Option opt : opts) {
                    if (opt == null || opt.value() == null || opt.value().isEmpty() || opt.value().isBlank()) {
                        throw invalid("Option value must be non-blank for field '" + field.id() + "'");
                    }
                    if (!seenValues.add(opt.value())) {
                        throw invalid("Duplicate option value '" + opt.value() + "' in field '" + field.id() + "'");
                    }
                }
            }
        }
    }

    public static InteractionPlan.Question parseQuestionFromArgs(Map<String, Object> args) {
        if (args == null) {
            throw invalid("AskUser arguments must not be null");
        }
        for (String key : args.keySet()) {
            if (!QUESTION_KEYS.contains(key)) {
                throw invalid("Unknown argument '" + key + "' in ask_user tool (only prompt and fields are allowed)");
            }
        }
        JsonNode node = STRICT_MAPPER.valueToTree(args);
        return parseQuestionJsonNode(node);
    }

    public static InteractionPlan.Question parseQuestionJson(String json) {
        if (json == null || json.isBlank()) {
            throw invalid("Question JSON must not be blank");
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PLAN_BYTES) {
            throw tooLarge("Question plan exceeds " + MAX_PLAN_BYTES + " bytes");
        }
        try {
            return parseQuestionJsonNode(STRICT_MAPPER.readTree(json));
        } catch (DurableException de) {
            throw de;
        } catch (Exception ex) {
            throw invalid("Malformed question JSON: " + ex.getMessage());
        }
    }

    public static InteractionPlan.Question parseQuestionJsonNode(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid("Question must be a JSON object");
        }
        rejectUnknownFields(node, QUESTION_KEYS, "question");
        JsonNode promptNode = node.get("prompt");
        if (promptNode == null || !promptNode.isTextual() || promptNode.asText().isBlank()) {
            throw invalid("Question 'prompt' must be a non-blank string");
        }
        JsonNode fieldsNode = node.get("fields");
        if (fieldsNode == null || !fieldsNode.isArray() || fieldsNode.isEmpty() || fieldsNode.size() > MAX_FIELDS) {
            throw invalid("Question 'fields' must be a JSON array of 1 to " + MAX_FIELDS + " elements");
        }
        List<InteractionPlan.Field> fields = new ArrayList<>(fieldsNode.size());
        for (JsonNode fNode : fieldsNode) {
            if (fNode == null || !fNode.isObject()) {
                throw invalid("Each field must be a JSON object");
            }
            rejectUnknownFields(fNode, FIELD_KEYS, "field");
            String id = requireText(fNode, "id", "field");
            String typeStr = requireText(fNode, "type", "field");
            InteractionPlan.FieldType type;
            try {
                type = InteractionPlan.FieldType.fromWireValue(typeStr);
            } catch (IllegalArgumentException iae) {
                throw invalid(iae.getMessage());
            }
            String label = requireText(fNode, "label", "field");
            boolean required = true;
            JsonNode reqNode = fNode.get("required");
            if (reqNode != null) {
                if (!reqNode.isBoolean()) {
                    throw invalid("Field 'required' must be a boolean");
                }
                required = reqNode.booleanValue();
            }
            List<InteractionPlan.Option> options = List.of();
            JsonNode optsNode = fNode.get("options");
            if (optsNode != null) {
                if (!optsNode.isArray()) {
                    throw invalid("Field 'options' must be an array");
                }
                options = new ArrayList<>(optsNode.size());
                for (JsonNode oNode : optsNode) {
                    if (oNode == null || !oNode.isObject()) {
                        throw invalid("Each option must be a JSON object");
                    }
                    rejectUnknownFields(oNode, OPTION_KEYS, "option");
                    String value = requireText(oNode, "value", "option");
                    String optLabel = requireText(oNode, "label", "option");
                    options.add(new InteractionPlan.Option(value, optLabel));
                }
            }
            fields.add(new InteractionPlan.Field(id, type, label, required, options));
        }
        InteractionPlan.Question q = new InteractionPlan.Question(promptNode.asText(), fields, null);
        // Ensure encoded compact form fits MAX_PLAN_BYTES
        encodeQuestionPlan(q);
        return q;
    }

    public static String encodeQuestionPlan(InteractionPlan.Question question) {
        Objects.requireNonNull(question, "question");
        ObjectNode root = STRICT_MAPPER.createObjectNode();
        root.put("prompt", question.prompt());
        ArrayNode fieldsArr = root.putArray("fields");
        for (InteractionPlan.Field field : question.fields()) {
            ObjectNode fn = fieldsArr.addObject();
            fn.put("id", field.id());
            fn.put("type", field.type().wireValue());
            fn.put("label", field.label());
            fn.put("required", field.required());
            if (!field.options().isEmpty()) {
                ArrayNode optsArr = fn.putArray("options");
                for (InteractionPlan.Option opt : field.options()) {
                    ObjectNode on = optsArr.addObject();
                    on.put("value", opt.value());
                    on.put("label", opt.label());
                }
            }
        }
        return encodeBounded(root, MAX_PLAN_BYTES, "Interaction question plan");
    }

    public static String encodeExternalJobPlan(InteractionPlan.ExternalJob job) {
        Objects.requireNonNull(job, "job");
        JsonNode payload = job.payload();
        return encodeBounded(payload, MAX_PLAN_BYTES, "Interaction external job payload");
    }

    public static JsonNode parseExternalJobPayload(String json) {
        if (json == null || json.isBlank()) {
            return STRICT_MAPPER.nullNode();
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_PLAN_BYTES) {
            throw tooLarge("External job payload exceeds " + MAX_PLAN_BYTES + " bytes");
        }
        try {
            return STRICT_MAPPER.readTree(json);
        } catch (Exception ex) {
            throw invalid("Malformed external job payload JSON: " + ex.getMessage());
        }
    }

    public static JsonNode parseStrictJson(String rawJson, int maxBytes, String label) {
        if (rawJson == null || rawJson.isBlank()) {
            throw invalid(label + " must not be blank");
        }
        int byteLen = rawJson.getBytes(StandardCharsets.UTF_8).length;
        if (byteLen > maxBytes) {
            throw tooLarge(label + " exceeds " + maxBytes + " bytes");
        }
        try {
            return STRICT_MAPPER.readTree(rawJson);
        } catch (Exception ex) {
            throw invalid("Malformed " + label + ": " + ex.getMessage());
        }
    }

    /**
     * Validates an answer object against the persisted {@link InteractionPlan.Question}, computes
     * the pre-sanitization canonical digest, runs {@link AdmissionInputSanitizer} and
     * {@link InputGuardrail}s (with {@link InputGuardrail.Source#INTERACTION_ANSWER}) synchronously
     * on text fields in form order, and re-validates the resulting sanitized object.
     */
    public record ValidatedAnswer(String sanitizedCompactJson, String canonicalPayloadDigest) {}

    public static ValidatedAnswer validateAndSanitizeAnswer(
            InteractionPlan.Question question,
            String rawAnswerJson,
            Principal principal,
            String sessionId,
            String turnId,
            int turnIndex,
            AdmissionInputSanitizer sanitizer,
            List<InputGuardrail> guardrails,
            Map<String, Map<String, Object>> readOnlySessionState
    ) {
        JsonNode node = parseStrictJson(rawAnswerJson, MAX_ANSWER_BYTES, "answer");
        return validateAndSanitizeAnswer(
                question, node, principal, sessionId, turnId, turnIndex, sanitizer, guardrails, readOnlySessionState);
    }

    public static ValidatedAnswer validateAndSanitizeAnswer(
            InteractionPlan.Question question,
            JsonNode rawAnswerNode,
            Principal principal,
            String sessionId,
            String turnId,
            int turnIndex,
            AdmissionInputSanitizer sanitizer,
            List<InputGuardrail> guardrails,
            Map<String, Map<String, Object>> readOnlySessionState
    ) {
        Objects.requireNonNull(question, "question");
        Map<String, Object> rawValidated = validateAnswerStructure(question, rawAnswerNode);
        String canonicalDigest = computePayloadDigest(rawValidated);

        Map<String, Object> sanitizedMap = new LinkedHashMap<>(rawValidated);
        AdmissionInputSanitizer effectiveSanitizer = sanitizer != null ? sanitizer : AdmissionInputSanitizer.noop();
        List<InputGuardrail> effectiveGuardrails = guardrails != null ? guardrails : List.of();
        Map<String, Map<String, Object>> stateSnapshot = readOnlySessionState != null ? readOnlySessionState : Map.of();

        for (InteractionPlan.Field field : question.fields()) {
            if (field.type() != InteractionPlan.FieldType.TEXT || !sanitizedMap.containsKey(field.id())) {
                continue;
            }
            String rawText = (String) sanitizedMap.get(field.id());
            List<ContentBlock> sanitizedBlocks = effectiveSanitizer.sanitize(
                    principal, sessionId, List.of(new ContentBlock.TextBlock(rawText)));
            String currentText = requireSingleTextBlock(sanitizedBlocks, "AdmissionInputSanitizer", field.id());

            Message.UserMessage tempMsg = new Message.UserMessage(
                    List.of(new ContentBlock.TextBlock(currentText)), Map.of());
            for (InputGuardrail guardrail : effectiveGuardrails) {
                InputGuardrail.Context ctx = new InputGuardrail.Context(
                        sessionId,
                        turnId,
                        turnIndex,
                        principal,
                        InputGuardrail.Source.INTERACTION_ANSWER,
                        tempMsg,
                        stateSnapshot,
                        Map.of(),
                        AbortSignal.none()
                );
                InputGuardrail.Result gr = guardrail.evaluate(ctx);
                if (gr == null || gr instanceof InputGuardrail.Result.Allow) {
                    continue;
                }
                if (gr instanceof InputGuardrail.Result.Block block) {
                    String msg = (block.fallbackMessage() != null && !block.fallbackMessage().isBlank())
                            ? block.fallbackMessage()
                            : "Answer blocked by input guardrail (" + block.code() + ")";
                    throw invalid(msg);
                }
                if (gr instanceof InputGuardrail.Result.Modify mod) {
                    if (guardrail.executionMode() == InputGuardrail.ExecutionMode.PARALLEL_TRIPWIRE) {
                        throw invalid("Parallel tripwire guardrail '" + guardrail.name()
                                + "' returned Modify for interaction answer (only Allow/Block permitted)");
                    }
                    String rewritten = requireSingleTextBlock(
                            mod.sanitizedMessage().content(),
                            "InputGuardrail '" + guardrail.name() + "'",
                            field.id());
                    tempMsg = new Message.UserMessage(
                            List.of(new ContentBlock.TextBlock(rewritten)), Map.of());
                    currentText = rewritten;
                }
            }
            sanitizedMap.put(field.id(), currentText);
        }

        // Re-validate the entire sanitized object against the persisted question definition!
        JsonNode sanitizedNode = STRICT_MAPPER.valueToTree(sanitizedMap);
        Map<String, Object> revalidated = validateAnswerStructure(question, sanitizedNode);
        String compactJson = encodeBounded(STRICT_MAPPER.valueToTree(revalidated), MAX_ANSWER_BYTES, "Sanitized answer");
        return new ValidatedAnswer(compactJson, canonicalDigest);
    }

    public static Map<String, Object> validateAnswerStructure(InteractionPlan.Question question, JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid("Answer must be a JSON object");
        }
        Map<String, InteractionPlan.Field> fieldsById = new LinkedHashMap<>();
        for (InteractionPlan.Field f : question.fields()) {
            fieldsById.put(f.id(), f);
        }
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!fieldsById.containsKey(key)) {
                throw invalid("Unknown answer field: " + key);
            }
        }
        Map<String, Object> validated = new LinkedHashMap<>();
        for (InteractionPlan.Field field : question.fields()) {
            String id = field.id();
            if (!node.has(id)) {
                if (field.required()) {
                    throw invalid("Required field '" + id + "' is missing");
                }
                continue;
            }
            JsonNode val = node.get(id);
            if (val == null || val.isNull()) {
                throw invalid("Field '" + id + "' must not be null");
            }
            switch (field.type()) {
                case TEXT -> {
                    if (!val.isTextual()) {
                        throw invalid("Field '" + id + "' must be a string");
                    }
                    String text = val.asText();
                    if (field.required() && text.isBlank()) {
                        throw invalid("Required text field '" + id + "' must not be blank");
                    }
                    int codePoints = text.codePointCount(0, text.length());
                    if (codePoints > MAX_TEXT_CODE_POINTS) {
                        throw invalid("Text field '" + id + "' exceeds " + MAX_TEXT_CODE_POINTS + " code points");
                    }
                    validated.put(id, text);
                }
                case SINGLE -> {
                    if (!val.isTextual()) {
                        throw invalid("Single-choice field '" + id + "' must be a string");
                    }
                    String selected = val.asText();
                    if (field.required() && selected.isBlank()) {
                        throw invalid("Required single-choice field '" + id + "' must not be blank");
                    }
                    Set<String> allowed = optionValues(field);
                    if (!allowed.contains(selected)) {
                        throw invalid("Invalid option value for field '" + id + "'");
                    }
                    validated.put(id, selected);
                }
                case MULTI -> {
                    if (!val.isArray()) {
                        throw invalid("Multi-choice field '" + id + "' must be an array of strings");
                    }
                    if (field.required() && val.isEmpty()) {
                        throw invalid("Required multi-choice field '" + id + "' must not be empty");
                    }
                    Set<String> allowed = optionValues(field);
                    Set<String> seen = new LinkedHashSet<>();
                    List<String> list = new ArrayList<>(val.size());
                    for (JsonNode item : val) {
                        if (item == null || !item.isTextual()) {
                            throw invalid("Multi-choice field '" + id + "' elements must be strings");
                        }
                        String v = item.asText();
                        if (!allowed.contains(v)) {
                            throw invalid("Invalid option value in multi-choice field '" + id + "'");
                        }
                        if (!seen.add(v)) {
                            throw invalid("Duplicate option value in multi-choice field '" + id + "'");
                        }
                        list.add(v);
                    }
                    validated.put(id, List.copyOf(list));
                }
            }
        }
        encodeBounded(STRICT_MAPPER.valueToTree(validated), MAX_ANSWER_BYTES, "Answer");
        return validated;
    }

    public static String encodeExternalResult(boolean isError, String content) {
        String safeContent = content != null ? content : "";
        ObjectNode root = STRICT_MAPPER.createObjectNode();
        root.put("isError", isError);
        root.put("content", safeContent);
        return encodeBounded(root, MAX_EXTERNAL_RESULT_BYTES, "External result");
    }

    public record DecodedExternalResult(boolean isError, String content) {}

    public static DecodedExternalResult decodeExternalResult(String json) {
        JsonNode node = parseStrictJson(json, MAX_EXTERNAL_RESULT_BYTES, "external result");
        if (!node.isObject()) {
            throw invalid("External result must be a JSON object");
        }
        rejectUnknownFields(node, EXTERNAL_RESULT_KEYS, "external result");
        JsonNode errNode = node.get("isError");
        if (errNode == null || !errNode.isBoolean()) {
            throw invalid("External result 'isError' must be a boolean");
        }
        JsonNode contentNode = node.get("content");
        if (contentNode == null || !contentNode.isTextual()) {
            throw invalid("External result 'content' must be a string");
        }
        return new DecodedExternalResult(errNode.booleanValue(), contentNode.asText());
    }

    public static String computePayloadDigest(Object value) {
        String canonical = DurableJsonCodec.encodeCanonicalJson(value);
        return dev.openhusky.core.durable.ToolInvocationId.sha256LowerHex(canonical);
    }

    public static String encodeCompactJson(Object value) {
        try {
            return STRICT_MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw invalid("Failed to encode JSON: " + ex.getMessage());
        }
    }

    public static String encodeBounded(JsonNode node, int maxBytes, String label) {
        final String compact;
        try {
            compact = STRICT_MAPPER.writeValueAsString(node);
        } catch (Exception ex) {
            throw invalid("Failed to encode " + label + ": " + ex.getMessage());
        }
        int len = compact.getBytes(StandardCharsets.UTF_8).length;
        if (len > maxBytes) {
            throw tooLarge(label + " exceeds " + maxBytes + " bytes (got " + len + ")");
        }
        return compact;
    }

    private static String requireSingleTextBlock(List<ContentBlock> blocks, String source, String fieldId) {
        if (blocks == null || blocks.size() != 1 || !(blocks.get(0) instanceof ContentBlock.TextBlock tb)) {
            throw invalid(source + " must return exactly one TextBlock for text field '" + fieldId + "'");
        }
        return tb.text() != null ? tb.text() : "";
    }

    private static Set<String> optionValues(InteractionPlan.Field field) {
        Set<String> allowed = new HashSet<>(field.options().size() * 2);
        for (InteractionPlan.Option o : field.options()) {
            allowed.add(o.value());
        }
        return allowed;
    }

    private static void rejectUnknownFields(JsonNode node, Set<String> allowed, String label) {
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            String key = it.next();
            if (!allowed.contains(key)) {
                throw invalid("Unknown field '" + key + "' in " + label);
            }
        }
    }

    private static String requireText(JsonNode node, String field, String label) {
        JsonNode val = node.get(field);
        if (val == null || !val.isTextual() || val.asText().isBlank()) {
            throw invalid("Field '" + field + "' in " + label + " must be a non-blank string");
        }
        return val.asText();
    }

    private static DurableException invalid(String message) {
        return new DurableException(InteractionErrorCodes.INVALID, message);
    }

    private static DurableException tooLarge(String message) {
        return new DurableException(InteractionErrorCodes.PAYLOAD_TOO_LARGE, message);
    }
}
