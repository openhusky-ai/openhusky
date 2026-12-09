package dev.openhusky.core.schema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.ToolParam;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Reflection-based JSON Schema generator shared by {@code @Tool} scanning and typed structured outputs.
 *
 * <p>Supports OpenHusky's {@link ToolParam}, Jackson annotations ({@link JsonProperty},
 * {@link JsonPropertyDescription}, {@link JsonIgnore}, {@link JsonTypeInfo}, {@link JsonSubTypes},
 * {@link JsonTypeName}), JDK 17 {@code sealed} hierarchies, and zero-dependency reflective inspection
 * of Jakarta/Javax Bean Validation and Swagger/OpenAPI 3 {@code @Schema} annotations.</p>
 */
public final class JsonSchemaGenerator {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    /** Internal validation-only keyword emitted solely by {@link #generateValidationSchema(Type, boolean)}. */
    public static final String VALIDATION_NOT_BLANK_KEY = "x-notBlank";

    private static final Map<Class<?>, String> JDK_STRING_DESCRIPTIONS = Map.of(
            Instant.class, "ISO-8601 instant string (e.g. 2025-01-15T10:30:00Z)",
            LocalDate.class, "ISO-8601 calendar date string (YYYY-MM-DD)",
            LocalTime.class, "ISO-8601 local time string (HH:MM:SS)",
            LocalDateTime.class, "ISO-8601 local date-time string (YYYY-MM-DDTHH:MM:SS)",
            OffsetDateTime.class, "ISO-8601 date-time string with UTC offset",
            ZonedDateTime.class, "ISO-8601 date-time string with time zone",
            Duration.class, "ISO-8601 duration string (e.g. PT5M)",
            UUID.class, "UUID string",
            URI.class, "URI string"
    );

    /**
     * Merged property/parameter metadata and validation constraints inspected from {@link ToolParam},
     * Jackson annotations, Jakarta/Javax Bean Validation, and Swagger {@code @Schema}.
     */
    public record PropertyConstraints(
            boolean hidden,
            String explicitName,
            String description,
            String rawDefaultValue,
            boolean optional,
            boolean notNullConstraint,
            boolean notBlank,
            boolean notEmpty,
            String pattern,
            String format,
            BigDecimal minimum,
            BigDecimal maximum,
            BigDecimal exclusiveMinimum,
            BigDecimal exclusiveMaximum,
            Integer minLength,
            Integer maxLength,
            Integer minItems,
            Integer maxItems,
            List<String> allowableValues
    ) {
        public boolean hasDefaultValue() {
            return rawDefaultValue != null && !rawDefaultValue.isEmpty();
        }
    }

    private record SubtypeEntry(Class<?> subClass, String explicitName) {}

    private JsonSchemaGenerator() {}

    public static ObjectNode generate(Type type) {
        return generate(type, false);
    }

    public static ObjectNode generate(Type type, boolean strict) {
        return generateNode(type, strict, false, new HashSet<>());
    }

    /**
     * Generates a companion client-side validation schema preserving the exact structure of
     * {@link #generate(Type, boolean)} while retaining all validation keywords (including
     * {@link #VALIDATION_NOT_BLANK_KEY}) even when {@code strict == true}.
     *
     * <p>Used internally by {@code StructuredOutputCodec} and NEVER sent over the wire to LLM providers.</p>
     */
    public static ObjectNode generateValidationSchema(Type type, boolean strict) {
        return generateNode(type, strict, true, new HashSet<>());
    }

    public static String generateJson(Type type, boolean strict) {
        return generate(type, strict).toString();
    }

    public static String defaultSchemaName(Type type) {
        String raw = rawTypeName(type);
        if (raw == null || raw.isBlank()) {
            return "response";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 64));
        for (int i = 0; i < raw.length() && sb.length() < 64; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String sanitized = sb.toString();
        return sanitized.isBlank() ? "response" : sanitized;
    }

    /**
     * Inspects {@link ToolParam}, Jackson annotations, Jakarta/Javax Bean Validation, and Swagger
     * {@code @Schema} across {@code elements} using RFC-020 precedence rules.
     */
    public static PropertyConstraints inspectConstraints(Class<?> rawType,
                                                         Type unwrappedValueType,
                                                         AnnotatedElement... elements) {
        ToolParam tp = findAnnotation(ToolParam.class, elements);
        JsonProperty jp = findAnnotation(JsonProperty.class, elements);
        JsonPropertyDescription jpd = findAnnotation(JsonPropertyDescription.class, elements);
        boolean jsonIgnored = isIgnored(elements);

        Class<?> valueClass = resolveRawClass(unwrappedValueType, rawType);
        OptionalAnnotationInspector.InspectedAnnotations opt =
                OptionalAnnotationInspector.inspect(valueClass, elements);

        boolean hidden = jsonIgnored || opt.hidden();

        String explicitName = null;
        if (tp != null && !tp.name().isBlank()) {
            explicitName = tp.name().trim();
        } else if (jp != null && !jp.value().isBlank() && !JsonProperty.USE_DEFAULT_NAME.equals(jp.value())) {
            explicitName = jp.value().trim();
        } else if (opt.schemaName() != null) {
            explicitName = opt.schemaName();
        }

        String description = null;
        if (tp != null && !tp.description().isBlank()) {
            description = tp.description().trim();
        } else if (jpd != null && !jpd.value().isBlank()) {
            description = jpd.value().trim();
        } else if (opt.schemaDescription() != null) {
            description = opt.schemaDescription();
        }

        String rawDefaultValue = null;
        if (tp != null && !tp.defaultValue().isEmpty()) {
            rawDefaultValue = tp.defaultValue();
        } else if (opt.schemaDefaultValue() != null && !opt.schemaDefaultValue().isEmpty()) {
            rawDefaultValue = opt.schemaDefaultValue();
        }

        boolean isOptionalType = rawType == Optional.class;
        boolean hasDefault = rawDefaultValue != null && !rawDefaultValue.isEmpty();
        boolean explicitOptional;
        if (isOptionalType) {
            explicitOptional = true;
        } else if (hasDefault) {
            explicitOptional = true;
        } else if (tp != null && !tp.required()) {
            explicitOptional = true;
        } else if (opt.schemaRequired() != null) {
            explicitOptional = !opt.schemaRequired();
        } else if (opt.hasNotNull()) {
            explicitOptional = false;
        } else {
            explicitOptional = false;
        }

        boolean stringLike = valueClass == String.class
                || (valueClass != null && CharSequence.class.isAssignableFrom(valueClass));

        boolean notBlank = (tp != null && tp.notBlank()) || opt.notBlank();
        boolean notEmpty = opt.notEmpty();
        boolean notNullConstraint = opt.hasNotNull() || notBlank;

        String pattern = (tp != null && !tp.pattern().isEmpty()) ? tp.pattern() : opt.pattern();
        String format = opt.format();

        BigDecimal minimum = (tp != null && !Double.isNaN(tp.minimum()))
                ? BigDecimal.valueOf(tp.minimum())
                : opt.minimum();
        BigDecimal maximum = (tp != null && !Double.isNaN(tp.maximum()))
                ? BigDecimal.valueOf(tp.maximum())
                : opt.maximum();
        BigDecimal exclusiveMinimum = (tp != null && !Double.isNaN(tp.minimum()))
                ? null
                : opt.exclusiveMinimum();
        BigDecimal exclusiveMaximum = (tp != null && !Double.isNaN(tp.maximum()))
                ? null
                : opt.exclusiveMaximum();

        Integer minLength = (tp != null && tp.minLength() >= 0) ? Integer.valueOf(tp.minLength()) : opt.minLength();
        if (notBlank && stringLike) {
            minLength = minLength == null ? Integer.valueOf(1) : Integer.valueOf(Math.max(minLength, 1));
        }
        Integer maxLength = (tp != null && tp.maxLength() >= 0) ? Integer.valueOf(tp.maxLength()) : opt.maxLength();
        Integer minItems = opt.minItems();
        Integer maxItems = opt.maxItems();
        List<String> allowableValues = opt.allowableValues();

        return new PropertyConstraints(
                hidden,
                explicitName,
                description,
                rawDefaultValue,
                explicitOptional,
                notNullConstraint,
                notBlank,
                notEmpty,
                pattern,
                format,
                minimum,
                maximum,
                exclusiveMinimum,
                exclusiveMaximum,
                minLength,
                maxLength,
                minItems,
                maxItems,
                allowableValues
        );
    }

    /**
     * Parses a string {@code defaultValue} into the target Java {@code targetType} at scan/schema time.
     * Throws {@link IllegalArgumentException} on malformed or incompatible default values.
     */
    public static Object parseDefaultValue(String rawDefault, Type targetType) {
        if (rawDefault == null || rawDefault.isEmpty()) {
            return null;
        }
        Class<?> rawClass = resolveRawClass(targetType, Object.class);
        if (rawClass == String.class || rawClass == CharSequence.class || rawClass == Object.class) {
            return rawDefault;
        }
        String trimmed = rawDefault.trim();
        if (rawClass == boolean.class || rawClass == Boolean.class) {
            if ("true".equalsIgnoreCase(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException(
                    "Invalid boolean defaultValue '" + rawDefault + "' (expected 'true' or 'false')");
        }
        if (rawClass == int.class || rawClass == Integer.class) {
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid integer defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == long.class || rawClass == Long.class) {
            try {
                return Long.parseLong(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid long defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == short.class || rawClass == Short.class) {
            try {
                return Short.parseShort(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid short defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == byte.class || rawClass == Byte.class) {
            try {
                return Byte.parseByte(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid byte defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == BigInteger.class) {
            try {
                return new BigInteger(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid BigInteger defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == double.class || rawClass == Double.class) {
            try {
                double d = Double.parseDouble(trimmed);
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new IllegalArgumentException("Invalid finite double defaultValue '" + rawDefault + "'");
                }
                return d;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid double defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == float.class || rawClass == Float.class) {
            try {
                float f = Float.parseFloat(trimmed);
                if (Float.isNaN(f) || Float.isInfinite(f)) {
                    throw new IllegalArgumentException("Invalid finite float defaultValue '" + rawDefault + "'");
                }
                return f;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid float defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass == BigDecimal.class) {
            try {
                return new BigDecimal(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid BigDecimal defaultValue '" + rawDefault + "'", ex);
            }
        }
        if (rawClass.isEnum()) {
            Object[] constants = rawClass.getEnumConstants();
            for (Object c : constants) {
                Enum<?> e = (Enum<?>) c;
                if (enumWireName(rawClass, e).equals(trimmed) || e.name().equals(trimmed)) {
                    return e;
                }
            }
            throw new IllegalArgumentException(
                    "Invalid enum defaultValue '" + rawDefault + "' for " + rawClass.getSimpleName());
        }
        JavaType javaType = MAPPER.getTypeFactory().constructType(targetType);
        try {
            return MAPPER.readValue(rawDefault, javaType);
        } catch (Exception jsonEx) {
            try {
                return MAPPER.convertValue(rawDefault, javaType);
            } catch (IllegalArgumentException convertEx) {
                throw new IllegalArgumentException(
                        "Invalid defaultValue '" + rawDefault + "' for type " + targetType.getTypeName()
                                + ": " + convertEx.getMessage(), convertEx);
            }
        }
    }

    /**
     * Applies inspected {@link PropertyConstraints} onto a generated property schema node, respecting
     * cross-vendor {@code strict=true} vs {@code strict=false} rules.
     */
    public static void applyConstraintsToSchema(ObjectNode propSchema,
                                                PropertyConstraints constraints,
                                                Type valueType,
                                                boolean strict,
                                                boolean includeValidationMetadata) {
        if (constraints == null) {
            return;
        }
        if (!constraints.allowableValues().isEmpty() && !propSchema.has("enum")) {
            ArrayNode enumArr = propSchema.putArray("enum");
            for (String allowed : constraints.allowableValues()) {
                enumArr.add(allowed);
            }
        }

        if (!strict || includeValidationMetadata) {
            if (constraints.pattern() != null) {
                propSchema.put("pattern", constraints.pattern());
            }
            if (constraints.minimum() != null) {
                putNumber(propSchema, "minimum", constraints.minimum());
            }
            if (constraints.maximum() != null) {
                putNumber(propSchema, "maximum", constraints.maximum());
            }
            if (constraints.exclusiveMinimum() != null) {
                putNumber(propSchema, "exclusiveMinimum", constraints.exclusiveMinimum());
            }
            if (constraints.exclusiveMaximum() != null) {
                putNumber(propSchema, "exclusiveMaximum", constraints.exclusiveMaximum());
            }
            if (constraints.minLength() != null) {
                propSchema.put("minLength", constraints.minLength());
            }
            if (constraints.maxLength() != null) {
                propSchema.put("maxLength", constraints.maxLength());
            }
            if (constraints.minItems() != null) {
                propSchema.put("minItems", constraints.minItems());
            }
            if (constraints.maxItems() != null) {
                propSchema.put("maxItems", constraints.maxItems());
            }
            if (constraints.format() != null) {
                propSchema.put("format", constraints.format());
            }
            if (!strict && constraints.hasDefaultValue()) {
                Object parsedDefault = parseDefaultValue(constraints.rawDefaultValue(), valueType);
                propSchema.set("default", MAPPER.valueToTree(parsedDefault));
            }
            if (includeValidationMetadata && constraints.notBlank()) {
                propSchema.put(VALIDATION_NOT_BLANK_KEY, true);
            }
        }
    }

    /**
     * Builds the effective description for a schema node, appending a concise constraint summary
     * when {@code strict == true} omits unsupported wire keywords.
     */
    public static String resolveEffectiveDescription(ObjectNode existingNode,
                                                     PropertyConstraints constraints,
                                                     boolean strict) {
        String baseDesc = constraints != null ? constraints.description() : null;
        if (baseDesc == null && existingNode != null && existingNode.has("description")) {
            baseDesc = existingNode.path("description").asText(null);
        }
        if (!strict || constraints == null) {
            return baseDesc;
        }
        String hint = buildStrictConstraintHint(constraints);
        if (hint == null) {
            return baseDesc;
        }
        if (baseDesc == null || baseDesc.isBlank()) {
            return "Constraints: " + hint;
        }
        return baseDesc + " (constraints: " + hint + ")";
    }

    private static String buildStrictConstraintHint(PropertyConstraints c) {
        List<String> parts = new ArrayList<>();
        if (c.notBlank()) {
            parts.add("non-blank");
        } else if (c.notEmpty()) {
            parts.add("non-empty");
        }
        if (c.format() != null) {
            parts.add("format=" + c.format());
        }
        if (c.minimum() != null) {
            parts.add("min>=" + formatDecimal(c.minimum()));
        }
        if (c.exclusiveMinimum() != null) {
            parts.add("min>" + formatDecimal(c.exclusiveMinimum()));
        }
        if (c.maximum() != null) {
            parts.add("max<=" + formatDecimal(c.maximum()));
        }
        if (c.exclusiveMaximum() != null) {
            parts.add("max<" + formatDecimal(c.exclusiveMaximum()));
        }
        if (c.minLength() != null) {
            parts.add("minLength=" + c.minLength());
        }
        if (c.maxLength() != null) {
            parts.add("maxLength=" + c.maxLength());
        }
        if (c.minItems() != null) {
            parts.add("minItems=" + c.minItems());
        }
        if (c.maxItems() != null) {
            parts.add("maxItems=" + c.maxItems());
        }
        if (c.pattern() != null) {
            parts.add("pattern=" + c.pattern());
        }
        if (c.hasDefaultValue()) {
            parts.add("default=" + c.rawDefaultValue());
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static String rawTypeName(Type type) {
        if (type instanceof Class<?> clazz) {
            if (clazz.isArray()) {
                return rawTypeName(clazz.getComponentType()) + "_list";
            }
            String simple = clazz.getSimpleName();
            return simple.isBlank() ? "response" : simple;
        }
        if (type instanceof ParameterizedType pt) {
            StringBuilder sb = new StringBuilder(rawTypeName(pt.getRawType()));
            for (Type arg : pt.getActualTypeArguments()) {
                sb.append('_').append(rawTypeName(arg));
            }
            return sb.toString();
        }
        if (type instanceof GenericArrayType gat) {
            return rawTypeName(gat.getGenericComponentType()) + "_list";
        }
        return "response";
    }

    private static ObjectNode generateNode(Type type,
                                           boolean strict,
                                           boolean includeValidationMetadata,
                                           Set<Type> visiting) {
        if (type instanceof ParameterizedType pt) {
            Type raw = pt.getRawType();
            if (raw instanceof Class<?> rawClass) {
                if (rawClass == Optional.class) {
                    ObjectNode inner = generateNode(unwrapOptional(pt), strict, includeValidationMetadata, visiting);
                    return strict ? makeNullable(inner) : inner;
                }
                if (Collection.class.isAssignableFrom(rawClass)) {
                    ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
                    Type elemType = pt.getActualTypeArguments().length > 0 ? pt.getActualTypeArguments()[0] : Object.class;
                    arrayNode.set("items", generateNode(elemType, strict, includeValidationMetadata, visiting));
                    return arrayNode;
                }
                if (Map.class.isAssignableFrom(rawClass)) {
                    if (strict) {
                        throw new IllegalArgumentException(
                                "Strict JSON schema mode forbids open-ended Map types: " + pt.getTypeName());
                    }
                    ObjectNode objNode = MAPPER.createObjectNode().put("type", "object");
                    Type valType = pt.getActualTypeArguments().length > 1 ? pt.getActualTypeArguments()[1] : Object.class;
                    objNode.set("additionalProperties", generateNode(valType, false, includeValidationMetadata, visiting));
                    return objNode;
                }
            }
            return generateNode(raw, strict, includeValidationMetadata, visiting);
        }

        if (type instanceof GenericArrayType gat) {
            ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
            arrayNode.set("items", generateNode(gat.getGenericComponentType(), strict, includeValidationMetadata, visiting));
            return arrayNode;
        }

        if (!(type instanceof Class<?> clazz)) {
            return emptyObjectNode(strict);
        }

        if (clazz == String.class || CharSequence.class.isAssignableFrom(clazz)) {
            return MAPPER.createObjectNode().put("type", "string");
        }
        if (clazz == int.class || clazz == Integer.class
                || clazz == long.class || clazz == Long.class
                || clazz == short.class || clazz == Short.class
                || clazz == byte.class || clazz == Byte.class
                || clazz == BigInteger.class) {
            return MAPPER.createObjectNode().put("type", "integer");
        }
        if (clazz == double.class || clazz == Double.class
                || clazz == float.class || clazz == Float.class
                || clazz == BigDecimal.class) {
            return MAPPER.createObjectNode().put("type", "number");
        }
        if (clazz == boolean.class || clazz == Boolean.class) {
            return MAPPER.createObjectNode().put("type", "boolean");
        }
        String jdkDesc = JDK_STRING_DESCRIPTIONS.get(clazz);
        if (jdkDesc != null) {
            return MAPPER.createObjectNode().put("type", "string").put("description", jdkDesc);
        }
        if (clazz.isEnum()) {
            ObjectNode enumNode = MAPPER.createObjectNode().put("type", "string");
            ArrayNode values = enumNode.putArray("enum");
            for (Object constant : clazz.getEnumConstants()) {
                values.add(enumWireName(clazz, (Enum<?>) constant));
            }
            return enumNode;
        }
        if (clazz.isArray()) {
            ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
            arrayNode.set("items", generateNode(clazz.getComponentType(), strict, includeValidationMetadata, visiting));
            return arrayNode;
        }
        if (Collection.class.isAssignableFrom(clazz)) {
            ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
            arrayNode.set("items", emptyObjectNode(strict));
            return arrayNode;
        }
        if (Map.class.isAssignableFrom(clazz)) {
            if (strict) {
                throw new IllegalArgumentException(
                        "Strict JSON schema mode forbids open-ended Map types: " + clazz.getName());
            }
            return MAPPER.createObjectNode().put("type", "object").put("additionalProperties", true);
        }

        // Polymorphic JDK 17 sealed hierarchies or @JsonSubTypes tagged unions.
        if (isPolymorphicType(clazz)) {
            return generatePolymorphicNode(clazz, strict, includeValidationMetadata, visiting);
        }

        if (!visiting.add(clazz)) {
            return emptyObjectNode(strict);
        }
        try {
            ObjectNode objNode = MAPPER.createObjectNode().put("type", "object");
            ObjectNode props = objNode.putObject("properties");
            ArrayNode req = MAPPER.createArrayNode();

            if (clazz.isRecord()) {
                RecordComponent[] components = clazz.getRecordComponents();
                Parameter[] ctorParams = canonicalConstructorParams(clazz, components);
                for (int i = 0; i < components.length; i++) {
                    RecordComponent rc = components[i];
                    Parameter ctorParam = ctorParams != null && i < ctorParams.length ? ctorParams[i] : null;
                    Field backingField = findDeclaredField(clazz, rc.getName());
                    Type propType = rc.getType() == Optional.class ? unwrapOptional(rc.getGenericType()) : rc.getGenericType();
                    PropertyConstraints constraints = inspectConstraints(
                            rc.getType(), propType, rc, rc.getAccessor(), backingField, ctorParam);
                    if (constraints.hidden()) {
                        continue;
                    }
                    addProperty(props, req, rc.getName(), rc.getType(), rc.getGenericType(),
                            constraints, strict, includeValidationMetadata, visiting);
                }
            } else if (!clazz.getName().startsWith("java.")) {
                for (Field field : collectFields(clazz)) {
                    Type propType = field.getType() == Optional.class ? unwrapOptional(field.getGenericType()) : field.getGenericType();
                    PropertyConstraints constraints = inspectConstraints(field.getType(), propType, field);
                    if (constraints.hidden()) {
                        continue;
                    }
                    addProperty(props, req, field.getName(), field.getType(), field.getGenericType(),
                            constraints, strict, includeValidationMetadata, visiting);
                }
            }

            if (strict || !req.isEmpty()) {
                objNode.set("required", req);
            }
            if (strict) {
                objNode.put("additionalProperties", false);
            }
            return objNode;
        } finally {
            visiting.remove(clazz);
        }
    }

    private static boolean isPolymorphicType(Class<?> clazz) {
        if (clazz.getName().startsWith("java.")) {
            return false;
        }
        if (clazz.isAnnotationPresent(JsonSubTypes.class)) {
            return true;
        }
        if (clazz.isSealed()) {
            Class<?>[] permitted = clazz.getPermittedSubclasses();
            return permitted != null && permitted.length > 0;
        }
        return false;
    }

    private static ObjectNode generatePolymorphicNode(Class<?> clazz,
                                                      boolean strict,
                                                      boolean includeValidationMetadata,
                                                      Set<Type> visiting) {
        if (!visiting.add(clazz)) {
            return emptyObjectNode(strict);
        }
        try {
            List<SubtypeEntry> subtypes = collectConcreteSubtypes(clazz);
            if (subtypes.isEmpty()) {
                return emptyObjectNode(strict);
            }

            JsonTypeInfo typeInfo = clazz.getAnnotation(JsonTypeInfo.class);
            if (typeInfo != null
                    && (typeInfo.include() == JsonTypeInfo.As.WRAPPER_ARRAY
                    || typeInfo.include() == JsonTypeInfo.As.EXTERNAL_PROPERTY)) {
                if (strict) {
                    throw new IllegalArgumentException(
                            "Unsupported @JsonTypeInfo.As mode for strict JSON Schema: " + typeInfo.include());
                }
                typeInfo = null; // non-strict fallback: emit plain anyOf
            }

            ObjectNode root = MAPPER.createObjectNode();
            ArrayNode anyOf = root.putArray("anyOf");
            for (SubtypeEntry entry : subtypes) {
                ObjectNode branch = generateNode(entry.subClass(), strict, includeValidationMetadata, visiting);
                if (typeInfo != null) {
                    String discriminatorValue = resolveDiscriminatorValue(entry, typeInfo);
                    if (typeInfo.include() == JsonTypeInfo.As.PROPERTY
                            || typeInfo.include() == JsonTypeInfo.As.EXISTING_PROPERTY) {
                        String propName = !typeInfo.property().isBlank()
                                ? typeInfo.property().trim()
                                : defaultTypePropertyName(typeInfo.use());
                        injectDiscriminatorProperty(branch, propName, discriminatorValue, strict);
                    } else if (typeInfo.include() == JsonTypeInfo.As.WRAPPER_OBJECT) {
                        ObjectNode wrapper = MAPPER.createObjectNode().put("type", "object");
                        wrapper.putObject("properties").set(discriminatorValue, branch);
                        wrapper.putArray("required").add(discriminatorValue);
                        if (strict) {
                            wrapper.put("additionalProperties", false);
                        }
                        branch = wrapper;
                    }
                }
                anyOf.add(branch);
            }
            return root;
        } finally {
            visiting.remove(clazz);
        }
    }

    private static List<SubtypeEntry> collectConcreteSubtypes(Class<?> clazz) {
        JsonSubTypes jsonSubTypes = clazz.getAnnotation(JsonSubTypes.class);
        if (jsonSubTypes != null && jsonSubTypes.value().length > 0) {
            List<SubtypeEntry> entries = new ArrayList<>();
            Set<Class<?>> seen = new HashSet<>();
            for (JsonSubTypes.Type st : jsonSubTypes.value()) {
                Class<?> sub = st.value();
                String explicitName = (st.name() != null && !st.name().isBlank()) ? st.name().trim() : null;
                if (isConcreteSubtype(sub)) {
                    if (seen.add(sub)) {
                        entries.add(new SubtypeEntry(sub, explicitName));
                    }
                } else if (sub.isSealed()) {
                    List<Class<?>> leaves = new ArrayList<>();
                    collectSealedLeaves(sub, leaves, new HashSet<>());
                    leaves.sort(Comparator.comparing(Class::getName));
                    for (Class<?> leaf : leaves) {
                        if (seen.add(leaf)) {
                            entries.add(new SubtypeEntry(leaf, null));
                        }
                    }
                }
            }
            return entries;
        }
        List<Class<?>> leaves = new ArrayList<>();
        collectSealedLeaves(clazz, leaves, new HashSet<>());
        leaves.sort(Comparator.comparing(Class::getName));
        List<SubtypeEntry> entries = new ArrayList<>(leaves.size());
        for (Class<?> leaf : leaves) {
            entries.add(new SubtypeEntry(leaf, null));
        }
        return entries;
    }

    private static void collectSealedLeaves(Class<?> current, List<Class<?>> out, Set<Class<?>> visited) {
        if (current == null || !visited.add(current)) {
            return;
        }
        Class<?>[] permitted = current.getPermittedSubclasses();
        if (permitted == null || permitted.length == 0) {
            if (isConcreteSubtype(current)) {
                out.add(current);
            }
            return;
        }
        for (Class<?> sub : permitted) {
            if (sub.isSealed() && !isConcreteSubtype(sub)) {
                collectSealedLeaves(sub, out, visited);
            } else if (isConcreteSubtype(sub)) {
                if (visited.add(sub)) {
                    out.add(sub);
                }
            } else if (sub.isSealed()) {
                collectSealedLeaves(sub, out, visited);
            }
        }
    }

    private static boolean isConcreteSubtype(Class<?> c) {
        return c != null && !c.isInterface() && !Modifier.isAbstract(c.getModifiers());
    }

    private static String defaultTypePropertyName(JsonTypeInfo.Id id) {
        if (id == JsonTypeInfo.Id.CLASS) {
            return "@class";
        }
        if (id == JsonTypeInfo.Id.MINIMAL_CLASS) {
            return "@c";
        }
        return "@type";
    }

    private static String resolveDiscriminatorValue(SubtypeEntry entry, JsonTypeInfo typeInfo) {
        if (entry.explicitName() != null && !entry.explicitName().isBlank()) {
            return entry.explicitName();
        }
        JsonTypeName typeName = entry.subClass().getAnnotation(JsonTypeName.class);
        if (typeName != null && !typeName.value().isBlank()) {
            return typeName.value().trim();
        }
        if (typeInfo.use() == JsonTypeInfo.Id.CLASS) {
            return entry.subClass().getName();
        }
        return entry.subClass().getSimpleName();
    }

    private static void injectDiscriminatorProperty(ObjectNode branch,
                                                    String propName,
                                                    String discriminatorValue,
                                                    boolean strict) {
        ObjectNode props;
        JsonNode existingProps = branch.get("properties");
        if (existingProps instanceof ObjectNode obj) {
            props = obj;
        } else {
            props = branch.putObject("properties");
        }
        // Preserve discriminator first in properties for readability while keeping existing fields intact.
        Map<String, JsonNode> reordered = new LinkedHashMap<>();
        ObjectNode discNode = MAPPER.createObjectNode().put("type", "string");
        discNode.putArray("enum").add(discriminatorValue);
        reordered.put(propName, discNode);
        props.fields().forEachRemaining(e -> {
            if (!propName.equals(e.getKey())) {
                reordered.put(e.getKey(), e.getValue());
            }
        });
        props.removeAll();
        for (Map.Entry<String, JsonNode> e : reordered.entrySet()) {
            props.set(e.getKey(), e.getValue());
        }

        ArrayNode req;
        JsonNode existingReq = branch.get("required");
        if (existingReq instanceof ArrayNode arr) {
            req = arr;
        } else {
            req = branch.putArray("required");
        }
        boolean alreadyRequired = false;
        for (JsonNode r : req) {
            if (propName.equals(r.asText())) {
                alreadyRequired = true;
                break;
            }
        }
        if (!alreadyRequired) {
            req.add(propName);
        }
        if (strict) {
            branch.put("additionalProperties", false);
        }
    }

    private static void addProperty(ObjectNode props,
                                    ArrayNode req,
                                    String fallbackName,
                                    Class<?> rawType,
                                    Type genericType,
                                    PropertyConstraints constraints,
                                    boolean strict,
                                    boolean includeValidationMetadata,
                                    Set<Type> visiting) {
        String propName = constraints.explicitName() != null ? constraints.explicitName() : fallbackName;
        boolean isOptionalType = rawType == Optional.class;
        boolean isOptional = isOptionalType || (constraints.optional() && !rawType.isPrimitive());

        Type propType = isOptionalType ? unwrapOptional(genericType) : genericType;
        ObjectNode propSchema = generateNode(propType, strict, includeValidationMetadata, visiting);
        applyConstraintsToSchema(propSchema, constraints, propType, strict, includeValidationMetadata);

        String effectiveDescription = resolveEffectiveDescription(propSchema, constraints, strict);

        if (strict && isOptional) {
            propSchema = makeNullable(propSchema);
        }

        if (effectiveDescription != null) {
            propSchema.put("description", effectiveDescription);
        }

        props.set(propName, propSchema);
        if (strict || !isOptional) {
            req.add(propName);
        }
    }

    private static Parameter[] canonicalConstructorParams(Class<?> recordClass, RecordComponent[] components) {
        try {
            Class<?>[] paramTypes = new Class<?>[components.length];
            for (int i = 0; i < components.length; i++) {
                paramTypes[i] = components[i].getType();
            }
            Constructor<?> ctor = recordClass.getDeclaredConstructor(paramTypes);
            return ctor.getParameters();
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Field findDeclaredField(Class<?> clazz, String name) {
        try {
            return clazz.getDeclaredField(name);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    private static <A extends Annotation> A findAnnotation(Class<A> annType, AnnotatedElement... elements) {
        if (elements == null) {
            return null;
        }
        for (AnnotatedElement el : elements) {
            if (el != null) {
                A found = el.getAnnotation(annType);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isIgnored(AnnotatedElement... elements) {
        return findAnnotation(JsonIgnore.class, elements) != null;
    }

    private static ObjectNode makeNullable(ObjectNode inner) {
        JsonNode typeNode = inner.get("type");
        if (typeNode != null && typeNode.isTextual() && !inner.has("enum")) {
            String t = typeNode.asText();
            if ("string".equals(t) || "integer".equals(t) || "number".equals(t) || "boolean".equals(t)) {
                ArrayNode arr = MAPPER.createArrayNode();
                arr.add(t).add("null");
                inner.set("type", arr);
                return inner;
            }
        }
        if (typeNode != null && typeNode.isArray()) {
            for (JsonNode item : typeNode) {
                if ("null".equals(item.asText())) {
                    return inner;
                }
            }
        }
        if (inner.has("anyOf")) {
            for (JsonNode branch : inner.get("anyOf")) {
                if ("null".equals(branch.path("type").asText())) {
                    return inner;
                }
            }
        }
        ObjectNode wrapper = MAPPER.createObjectNode();
        ArrayNode anyOf = wrapper.putArray("anyOf");
        anyOf.add(inner);
        anyOf.addObject().put("type", "null");
        return wrapper;
    }

    private static ObjectNode emptyObjectNode(boolean strict) {
        ObjectNode obj = MAPPER.createObjectNode().put("type", "object");
        if (strict) {
            obj.putObject("properties");
            obj.putArray("required");
            obj.put("additionalProperties", false);
        }
        return obj;
    }

    private static String enumWireName(Class<?> enumClass, Enum<?> constant) {
        try {
            Field f = enumClass.getField(constant.name());
            JsonProperty jp = f.getAnnotation(JsonProperty.class);
            if (jp != null && !jp.value().isBlank() && !JsonProperty.USE_DEFAULT_NAME.equals(jp.value())) {
                return jp.value().trim();
            }
        } catch (NoSuchFieldException ignored) {
            // Fall back to enum constant name.
        }
        return constant.name();
    }

    private static List<Field> collectFields(Class<?> clazz) {
        List<Class<?>> hierarchy = new ArrayList<>();
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            hierarchy.add(c);
        }
        List<Field> fields = new ArrayList<>();
        for (int i = hierarchy.size() - 1; i >= 0; i--) {
            for (Field field : hierarchy.get(i).getDeclaredFields()) {
                int mod = field.getModifiers();
                if (!Modifier.isStatic(mod)
                        && !Modifier.isTransient(mod)
                        && !field.isSynthetic()
                        && !isIgnored(field)) {
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    private static Type unwrapOptional(Type type) {
        if (type instanceof ParameterizedType pt && pt.getActualTypeArguments().length > 0) {
            return pt.getActualTypeArguments()[0];
        }
        return Object.class;
    }

    private static Class<?> resolveRawClass(Type type, Class<?> fallback) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            return raw;
        }
        return fallback;
    }

    private static void putNumber(ObjectNode node, String key, BigDecimal value) {
        BigDecimal norm = value.stripTrailingZeros();
        if (norm.scale() <= 0) {
            try {
                node.put(key, norm.longValueExact());
                return;
            } catch (ArithmeticException ignored) {
                // Exceeds long range; fall through to BigDecimal.
            }
        }
        node.put(key, norm);
    }

    private static String formatDecimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
