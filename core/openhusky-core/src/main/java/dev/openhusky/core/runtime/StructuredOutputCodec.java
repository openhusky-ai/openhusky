package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.schema.JsonSchemaGenerator;

import java.io.IOException;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Package-private schema wrapper, client-side constraint validator, and Jackson codec for {@code promptStructured(...)}.
 */
final class StructuredOutputCodec<T> {

    private static final ObjectMapper CODEC_MAPPER = createCodecMapper();
    private static final ConcurrentHashMap<String, Pattern> PATTERN_CACHE = new ConcurrentHashMap<>();

    private final JavaType targetType;
    private final ObjectNode validationSchema;
    private final boolean wrappedAtRoot;
    private final ResponseFormat.JsonSchema responseFormat;

    private StructuredOutputCodec(
            JavaType targetType,
            ObjectNode validationSchema,
            boolean wrappedAtRoot,
            ResponseFormat.JsonSchema responseFormat
    ) {
        this.targetType = targetType;
        this.validationSchema = validationSchema;
        this.wrappedAtRoot = wrappedAtRoot;
        this.responseFormat = responseFormat;
    }

    static <T> StructuredOutputCodec<T> forType(Type targetType, StructuredOutputOptions options) {
        StructuredOutputOptions effective = options != null ? options : StructuredOutputOptions.defaults();
        JavaType javaType = CODEC_MAPPER.getTypeFactory().constructType(targetType);
        ObjectNode generated = JsonSchemaGenerator.generate(targetType, effective.strict());
        ObjectNode generatedValidation = JsonSchemaGenerator.generateValidationSchema(targetType, effective.strict());

        boolean wrapped = !"object".equals(generated.path("type").asText());
        ObjectNode wireSchema;
        ObjectNode validationSchema;
        if (wrapped) {
            wireSchema = wrapRootObject(generated);
            validationSchema = wrapRootObject(generatedValidation);
        } else {
            wireSchema = generated;
            validationSchema = generatedValidation;
        }

        String name = effective.schemaName() != null
                ? effective.schemaName()
                : JsonSchemaGenerator.defaultSchemaName(targetType);
        ResponseFormat.JsonSchema responseFormat = ResponseFormat.jsonSchema(
                name, effective.schemaDescription(), wireSchema, effective.strict());
        return new StructuredOutputCodec<>(javaType, validationSchema, wrapped, responseFormat);
    }

    private static ObjectNode wrapRootObject(ObjectNode inner) {
        ObjectNode wrapper = CODEC_MAPPER.createObjectNode();
        wrapper.put("type", "object");
        wrapper.putObject("properties").set("result", inner);
        wrapper.putArray("required").add("result");
        wrapper.put("additionalProperties", false);
        return wrapper;
    }

    ResponseFormat.JsonSchema responseFormat() {
        return responseFormat;
    }

    T decode(String rawText) {
        String json = extractJson(rawText);
        JsonNode root;
        try {
            root = CODEC_MAPPER.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getMessage(), e);
        }
        if (root == null) {
            throw new IllegalArgumentException("Response contained no JSON value");
        }
        validate(root, validationSchema, "$");
        JsonNode valueNode = wrappedAtRoot ? root.get("result") : root;
        try {
            return CODEC_MAPPER.readValue(CODEC_MAPPER.treeAsTokens(valueNode), targetType);
        } catch (IOException e) {
            throw new IllegalArgumentException("JSON failed target type binding: " + e.getMessage(), e);
        }
    }

    static String extractJson(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            throw new IllegalArgumentException("Model produced empty response; expected valid JSON");
        }
        String trimmed = rawText.trim();
        if (trimmed.startsWith("```") && trimmed.endsWith("```") && trimmed.length() > 6) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                int endFence = trimmed.lastIndexOf("```");
                if (endFence > firstNewline) {
                    return trimmed.substring(firstNewline + 1, endFence).trim();
                }
            }
        }
        return trimmed;
    }

    private static void validate(JsonNode value, JsonNode schema, String path) {
        if (value == null || value.isNull()) {
            if (!allowsNull(schema)) {
                throw new IllegalArgumentException("Field '" + path + "' must not be null");
            }
            return;
        }

        if (schema.has("anyOf") && schema.get("anyOf").isArray()) {
            RuntimeException lastError = null;
            for (JsonNode branch : schema.get("anyOf")) {
                if ("null".equals(branch.path("type").asText())) {
                    continue;
                }
                try {
                    validate(value, branch, path);
                    return;
                } catch (RuntimeException ex) {
                    lastError = ex;
                }
            }
            if (lastError != null) {
                throw lastError;
            }
            return;
        }

        List<String> allowedTypes = extractAllowedTypes(schema);
        if (allowedTypes.contains("object") && value.isObject()) {
            JsonNode req = schema.get("required");
            if (req != null && req.isArray()) {
                for (JsonNode r : req) {
                    String field = r.asText();
                    if (!value.has(field)) {
                        throw new IllegalArgumentException("Missing required field '" + path + "." + field + "'");
                    }
                }
            }
            JsonNode props = schema.get("properties");
            if (props != null && props.isObject()) {
                props.fields().forEachRemaining(entry -> {
                    String propName = entry.getKey();
                    if (value.has(propName)) {
                        validate(value.get(propName), entry.getValue(), path + "." + propName);
                    }
                });
            }
            return;
        }

        if (allowedTypes.contains("array") && value.isArray()) {
            JsonNode minItems = schema.get("minItems");
            if (minItems != null && minItems.isIntegralNumber() && value.size() < minItems.asInt()) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' must have at least " + minItems.asInt() + " items (got " + value.size() + ")");
            }
            JsonNode maxItems = schema.get("maxItems");
            if (maxItems != null && maxItems.isIntegralNumber() && value.size() > maxItems.asInt()) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' must have at most " + maxItems.asInt() + " items (got " + value.size() + ")");
            }
            JsonNode itemsSchema = schema.get("items");
            if (itemsSchema != null && itemsSchema.isObject()) {
                for (int i = 0; i < value.size(); i++) {
                    validate(value.get(i), itemsSchema, path + "[" + i + "]");
                }
            }
            return;
        }

        if (!allowedTypes.isEmpty()) {
            boolean matches = false;
            for (String t : allowedTypes) {
                if (matchesType(value, t)) {
                    matches = true;
                    break;
                }
            }
            if (!matches) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' expected " + allowedTypes + " but got " + value.getNodeType());
            }
        }

        if (value.isTextual()) {
            String text = value.asText();
            JsonNode enumNode = schema.get("enum");
            if (enumNode != null && enumNode.isArray()) {
                boolean validEnum = false;
                for (JsonNode allowed : enumNode) {
                    if (text.equals(allowed.asText())) {
                        validEnum = true;
                        break;
                    }
                }
                if (!validEnum) {
                    throw new IllegalArgumentException("Field '" + path + "' has invalid enum value '" + text + "'");
                }
            }
            if (schema.path(JsonSchemaGenerator.VALIDATION_NOT_BLANK_KEY).asBoolean(false) && text.isBlank()) {
                throw new IllegalArgumentException("Field '" + path + "' must not be blank");
            }
            JsonNode minLen = schema.get("minLength");
            if (minLen != null && minLen.isIntegralNumber() && text.length() < minLen.asInt()) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' length " + text.length() + " must be >= " + minLen.asInt());
            }
            JsonNode maxLen = schema.get("maxLength");
            if (maxLen != null && maxLen.isIntegralNumber() && text.length() > maxLen.asInt()) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' length " + text.length() + " must be <= " + maxLen.asInt());
            }
            JsonNode patternNode = schema.get("pattern");
            if (patternNode != null && patternNode.isTextual()) {
                String regex = patternNode.asText();
                Pattern compiled = PATTERN_CACHE.computeIfAbsent(regex, Pattern::compile);
                if (!compiled.matcher(text).find()) {
                    throw new IllegalArgumentException(
                            "Field '" + path + "' value '" + text + "' does not match pattern '" + regex + "'");
                }
            }
        } else if (value.isNumber()) {
            BigDecimal num = value.decimalValue();
            JsonNode minNode = schema.get("minimum");
            if (minNode != null && minNode.isNumber() && num.compareTo(minNode.decimalValue()) < 0) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' value " + num.toPlainString() + " must be >= " + minNode.asText());
            }
            JsonNode exclMinNode = schema.get("exclusiveMinimum");
            if (exclMinNode != null && exclMinNode.isNumber() && num.compareTo(exclMinNode.decimalValue()) <= 0) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' value " + num.toPlainString() + " must be > " + exclMinNode.asText());
            }
            JsonNode maxNode = schema.get("maximum");
            if (maxNode != null && maxNode.isNumber() && num.compareTo(maxNode.decimalValue()) > 0) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' value " + num.toPlainString() + " must be <= " + maxNode.asText());
            }
            JsonNode exclMaxNode = schema.get("exclusiveMaximum");
            if (exclMaxNode != null && exclMaxNode.isNumber() && num.compareTo(exclMaxNode.decimalValue()) >= 0) {
                throw new IllegalArgumentException(
                        "Field '" + path + "' value " + num.toPlainString() + " must be < " + exclMaxNode.asText());
            }
        }
    }

    private static boolean allowsNull(JsonNode schema) {
        JsonNode type = schema.get("type");
        if (type != null) {
            if (type.isTextual() && "null".equals(type.asText())) {
                return true;
            }
            if (type.isArray()) {
                for (JsonNode item : type) {
                    if ("null".equals(item.asText())) {
                        return true;
                    }
                }
            }
        }
        JsonNode anyOf = schema.get("anyOf");
        if (anyOf != null && anyOf.isArray()) {
            for (JsonNode branch : anyOf) {
                if ("null".equals(branch.path("type").asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> extractAllowedTypes(JsonNode schema) {
        List<String> types = new ArrayList<>();
        JsonNode type = schema.get("type");
        if (type == null) {
            return types;
        }
        if (type.isTextual()) {
            if (!"null".equals(type.asText())) {
                types.add(type.asText());
            }
        } else if (type.isArray()) {
            for (JsonNode item : type) {
                String t = item.asText();
                if (!"null".equals(t)) {
                    types.add(t);
                }
            }
        }
        return types;
    }

    private static boolean matchesType(JsonNode value, String schemaType) {
        return switch (schemaType) {
            case "string" -> value.isTextual();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            default -> true;
        };
    }

    private static ObjectMapper createCodecMapper() {
        ObjectMapper mapper = ProviderConfig.sharedObjectMapper().copy();
        SimpleModule module = new SimpleModule("OpenHuskyOptionalModule");
        module.addDeserializer(Optional.class, new OptionalDeserializer());
        mapper.registerModule(module);
        return mapper;
    }

    private static final class OptionalDeserializer extends JsonDeserializer<Optional<?>>
            implements ContextualDeserializer {

        private final JsonDeserializer<?> valueDeserializer;

        OptionalDeserializer() {
            this(null);
        }

        private OptionalDeserializer(JsonDeserializer<?> valueDeserializer) {
            this.valueDeserializer = valueDeserializer;
        }

        @Override
        public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property)
                throws JsonMappingException {
            JavaType contextualType = ctxt.getContextualType();
            if (contextualType == null && property != null) {
                contextualType = property.getType();
            }
            JavaType innerType = (contextualType != null && contextualType.containedTypeCount() > 0)
                    ? contextualType.containedType(0)
                    : ctxt.constructType(Object.class);
            JsonDeserializer<?> innerDeser = ctxt.findContextualValueDeserializer(innerType, property);
            return new OptionalDeserializer(innerDeser);
        }

        @Override
        public Optional<?> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (p.currentToken() == JsonToken.VALUE_NULL) {
                return Optional.empty();
            }
            Object value = valueDeserializer != null
                    ? valueDeserializer.deserialize(p, ctxt)
                    : ctxt.readValue(p, Object.class);
            return Optional.ofNullable(value);
        }

        @Override
        public Optional<?> getNullValue(DeserializationContext ctxt) {
            return Optional.empty();
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return Optional.empty();
        }
    }
}
