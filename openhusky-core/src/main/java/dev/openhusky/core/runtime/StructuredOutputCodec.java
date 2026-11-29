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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Package-private schema wrapper, lightweight validator, and Jackson codec for {@code promptStructured(...)}.
 */
final class StructuredOutputCodec<T> {

    private static final ObjectMapper CODEC_MAPPER = createCodecMapper();

    private final JavaType targetType;
    private final ObjectNode wireSchema;
    private final boolean wrappedAtRoot;
    private final ResponseFormat.JsonSchema responseFormat;

    private StructuredOutputCodec(
            JavaType targetType,
            ObjectNode wireSchema,
            boolean wrappedAtRoot,
            ResponseFormat.JsonSchema responseFormat
    ) {
        this.targetType = targetType;
        this.wireSchema = wireSchema;
        this.wrappedAtRoot = wrappedAtRoot;
        this.responseFormat = responseFormat;
    }

    static <T> StructuredOutputCodec<T> forType(Type targetType, StructuredOutputOptions options) {
        StructuredOutputOptions effective = options != null ? options : StructuredOutputOptions.defaults();
        JavaType javaType = CODEC_MAPPER.getTypeFactory().constructType(targetType);
        ObjectNode generated = JsonSchemaGenerator.generate(targetType, effective.strict());

        boolean wrapped = !"object".equals(generated.path("type").asText());
        ObjectNode wireSchema;
        if (wrapped) {
            wireSchema = CODEC_MAPPER.createObjectNode();
            wireSchema.put("type", "object");
            wireSchema.putObject("properties").set("result", generated);
            wireSchema.putArray("required").add("result");
            wireSchema.put("additionalProperties", false);
        } else {
            wireSchema = generated;
        }

        String name = effective.schemaName() != null
                ? effective.schemaName()
                : JsonSchemaGenerator.defaultSchemaName(targetType);
        ResponseFormat.JsonSchema responseFormat = ResponseFormat.jsonSchema(
                name, effective.schemaDescription(), wireSchema, effective.strict());
        return new StructuredOutputCodec<>(javaType, wireSchema, wrapped, responseFormat);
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
        validate(root, wireSchema, "$");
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

        JsonNode enumNode = schema.get("enum");
        if (enumNode != null && enumNode.isArray() && value.isTextual()) {
            String text = value.asText();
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
