package dev.openhusky.core.schema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Reflection-based JSON Schema generator shared by {@code @Tool} scanning and typed structured outputs.
 */
public final class JsonSchemaGenerator {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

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

    private JsonSchemaGenerator() {}

    public static ObjectNode generate(Type type) {
        return generate(type, false);
    }

    public static ObjectNode generate(Type type, boolean strict) {
        return generateNode(type, strict, new HashSet<>());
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

    private static ObjectNode generateNode(Type type, boolean strict, Set<Type> visiting) {
        if (type instanceof ParameterizedType pt) {
            Type raw = pt.getRawType();
            if (raw instanceof Class<?> rawClass) {
                if (rawClass == Optional.class) {
                    ObjectNode inner = generateNode(unwrapOptional(pt), strict, visiting);
                    return strict ? makeNullable(inner) : inner;
                }
                if (Collection.class.isAssignableFrom(rawClass)) {
                    ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
                    Type elemType = pt.getActualTypeArguments().length > 0 ? pt.getActualTypeArguments()[0] : Object.class;
                    arrayNode.set("items", generateNode(elemType, strict, visiting));
                    return arrayNode;
                }
                if (Map.class.isAssignableFrom(rawClass)) {
                    if (strict) {
                        throw new IllegalArgumentException(
                                "Strict JSON schema mode forbids open-ended Map types: " + pt.getTypeName());
                    }
                    ObjectNode objNode = MAPPER.createObjectNode().put("type", "object");
                    Type valType = pt.getActualTypeArguments().length > 1 ? pt.getActualTypeArguments()[1] : Object.class;
                    objNode.set("additionalProperties", generateNode(valType, false, visiting));
                    return objNode;
                }
            }
            return generateNode(raw, strict, visiting);
        }

        if (type instanceof GenericArrayType gat) {
            ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
            arrayNode.set("items", generateNode(gat.getGenericComponentType(), strict, visiting));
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
            arrayNode.set("items", generateNode(clazz.getComponentType(), strict, visiting));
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
                    if (isIgnored(rc, rc.getAccessor(), backingField, ctorParam)) {
                        continue;
                    }
                    ToolParam tp = findAnnotation(ToolParam.class, rc, rc.getAccessor(), backingField, ctorParam);
                    JsonProperty jp = findAnnotation(JsonProperty.class, rc, rc.getAccessor(), backingField, ctorParam);
                    JsonPropertyDescription jpd = findAnnotation(
                            JsonPropertyDescription.class, rc, rc.getAccessor(), backingField, ctorParam);
                    addProperty(props, req, rc.getName(), rc.getType(), rc.getGenericType(),
                            tp, jp, jpd, strict, visiting);
                }
            } else if (!clazz.getName().startsWith("java.")) {
                for (Field field : collectFields(clazz)) {
                    ToolParam tp = field.getAnnotation(ToolParam.class);
                    JsonProperty jp = field.getAnnotation(JsonProperty.class);
                    JsonPropertyDescription jpd = field.getAnnotation(JsonPropertyDescription.class);
                    addProperty(props, req, field.getName(), field.getType(), field.getGenericType(),
                            tp, jp, jpd, strict, visiting);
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

    private static void addProperty(ObjectNode props,
                                    ArrayNode req,
                                    String fallbackName,
                                    Class<?> rawType,
                                    Type genericType,
                                    ToolParam tp,
                                    JsonProperty jp,
                                    JsonPropertyDescription jpd,
                                    boolean strict,
                                    Set<Type> visiting) {
        String propName = resolvePropertyName(tp, jp, fallbackName);
        boolean isOptionalType = rawType == Optional.class;
        // Note: @JsonProperty.required() defaults to false in Jackson, so only Optional<T> and
        // explicit @ToolParam(required = false) mark non-primitive fields as optional/nullable.
        boolean isOptional = isOptionalType || (tp != null && !tp.required() && !rawType.isPrimitive());

        Type propType = isOptionalType ? unwrapOptional(genericType) : genericType;
        ObjectNode propSchema = generateNode(propType, strict, visiting);
        if (strict && isOptional) {
            propSchema = makeNullable(propSchema);
        }

        String description = resolveDescription(tp, jpd);
        if (description != null) {
            propSchema.put("description", description);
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

    private static String resolvePropertyName(ToolParam tp, JsonProperty jp, String fallbackName) {
        if (tp != null && !tp.name().isBlank()) {
            return tp.name().trim();
        }
        if (jp != null && !jp.value().isBlank() && !JsonProperty.USE_DEFAULT_NAME.equals(jp.value())) {
            return jp.value().trim();
        }
        return fallbackName;
    }

    private static String resolveDescription(ToolParam tp, JsonPropertyDescription jpd) {
        if (tp != null && !tp.description().isBlank()) {
            return tp.description().trim();
        }
        if (jpd != null && !jpd.value().isBlank()) {
            return jpd.value().trim();
        }
        return null;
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
}
