package io.github.huskyruntime.core.tool;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.transport.ProviderConfig;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Pure JDK 21 reflection + Jackson scanner that converts {@link Tool}-annotated methods
 * into {@link AgentTool} instances with generated JSON Schemas and automatic context injection.
 */
public final class AnnotatedToolScanner {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private AnnotatedToolScanner() {}

    public static List<AgentTool> scan(Object... beans) {
        if (beans == null || beans.length == 0) {
            return List.of();
        }
        Map<String, AgentTool> discovered = new LinkedHashMap<>();
        for (Object bean : beans) {
            if (bean == null) {
                continue;
            }
            for (Method method : bean.getClass().getMethods()) {
                if (method.getDeclaringClass() == Object.class || method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                Tool annotation = method.getAnnotation(Tool.class);
                if (annotation == null) {
                    continue;
                }
                AgentTool tool = buildTool(bean, method, annotation);
                String name = tool.spec().name();
                if (discovered.putIfAbsent(name, tool) != null) {
                    throw new IllegalArgumentException("Duplicate @Tool name discovered during scan: " + name);
                }
            }
        }
        List<AgentTool> sorted = new ArrayList<>(discovered.values());
        sorted.sort(Comparator.comparing(t -> t.spec().name()));
        return List.copyOf(sorted);
    }

    private static AgentTool buildTool(Object bean, Method method, Tool annotation) {
        method.trySetAccessible();
        String toolName = annotation.name().isBlank()
                ? camelToSnake(method.getName())
                : annotation.name().trim();
        Duration timeout = annotation.timeoutSeconds() > 0
                ? Duration.ofSeconds(annotation.timeoutSeconds())
                : null;

        Parameter[] parameters = method.getParameters();
        List<ParamBinding> bindings = new ArrayList<>(parameters.length);

        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = MAPPER.createArrayNode();

        for (Parameter param : parameters) {
            Class<?> rawType = param.getType();
            if (ToolContext.class.isAssignableFrom(rawType)) {
                bindings.add(new ParamBinding(BindingKind.TOOL_CONTEXT, null, rawType, param.getParameterizedType(), false));
                continue;
            }
            if (Principal.class.isAssignableFrom(rawType)) {
                bindings.add(new ParamBinding(BindingKind.PRINCIPAL, null, rawType, param.getParameterizedType(), false));
                continue;
            }
            if (AbortSignal.class.isAssignableFrom(rawType)) {
                bindings.add(new ParamBinding(BindingKind.ABORT_SIGNAL, null, rawType, param.getParameterizedType(), false));
                continue;
            }

            ToolParam tp = param.getAnnotation(ToolParam.class);
            if ((tp == null || tp.name().isBlank()) && !param.isNamePresent()) {
                throw new IllegalStateException(
                        "Parameter name unavailable for @Tool method '" + method.getDeclaringClass().getSimpleName()
                                + "." + method.getName() + "'; compile with -parameters or specify @ToolParam(name = ...)");
            }
            String paramName = (tp != null && !tp.name().isBlank()) ? tp.name().trim() : param.getName();
            boolean isOptional = rawType == Optional.class;
            boolean isRequired = !isOptional && (tp == null || tp.required());

            Type schemaType = isOptional ? unwrapOptional(param.getParameterizedType()) : param.getParameterizedType();
            ObjectNode propSchema = buildSchema(schemaType, new HashSet<>());
            if (tp != null && !tp.description().isBlank()) {
                propSchema.put("description", tp.description().trim());
            }
            properties.set(paramName, propSchema);
            if (isRequired) {
                required.add(paramName);
            }

            bindings.add(new ParamBinding(
                    isOptional ? BindingKind.OPTIONAL_ARG : BindingKind.ARG,
                    paramName,
                    rawType,
                    isOptional ? schemaType : param.getParameterizedType(),
                    isRequired
            ));
        }

        if (!required.isEmpty()) {
            schema.set("required", required);
        }

        ToolSpec spec = new ToolSpec(toolName, annotation.description(), schema);
        ToolExecutionMode mode = annotation.mode();
        boolean readOnly = annotation.readOnly();

        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return mode;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public Duration timeout() {
                return timeout;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return invokeMethod(bean, method, toolName, bindings, context, arguments);
            }
        };
    }

    private static ToolResult invokeMethod(Object bean,
                                           Method method,
                                           String toolName,
                                           List<ParamBinding> bindings,
                                           ToolContext context,
                                           Map<String, Object> arguments) {
        Object[] args = new Object[bindings.size()];
        for (int i = 0; i < bindings.size(); i++) {
            ParamBinding binding = bindings.get(i);
            switch (binding.kind()) {
                case TOOL_CONTEXT -> args[i] = context;
                case PRINCIPAL -> args[i] = context.principal();
                case ABORT_SIGNAL -> args[i] = context.abortSignal();
                case OPTIONAL_ARG -> {
                    Object raw = arguments != null ? arguments.get(binding.name()) : null;
                    if (raw == null) {
                        args[i] = Optional.empty();
                    } else {
                        try {
                            JavaType javaType = MAPPER.getTypeFactory().constructType(binding.valueType());
                            args[i] = Optional.ofNullable(MAPPER.convertValue(raw, javaType));
                        } catch (IllegalArgumentException ex) {
                            return ToolResult.error("Invalid argument '" + binding.name() + "': " + ex.getMessage());
                        }
                    }
                }
                case ARG -> {
                    boolean present = arguments != null && arguments.containsKey(binding.name());
                    Object raw = present ? arguments.get(binding.name()) : null;
                    if (binding.required() && (!present || raw == null)) {
                        return ToolResult.error("Missing required argument: " + binding.name());
                    }
                    if (raw == null) {
                        args[i] = binding.rawType().isPrimitive() ? defaultPrimitive(binding.rawType()) : null;
                    } else {
                        try {
                            JavaType javaType = MAPPER.getTypeFactory().constructType(binding.valueType());
                            args[i] = MAPPER.convertValue(raw, javaType);
                        } catch (IllegalArgumentException ex) {
                            return ToolResult.error("Invalid argument '" + binding.name() + "': " + ex.getMessage());
                        }
                    }
                }
            }
        }

        try {
            Object result = method.invoke(bean, args);
            if (result instanceof ToolResult tr) {
                return tr;
            }
            if (result == null) {
                return ToolResult.ok("OK");
            }
            if (result instanceof String s) {
                return ToolResult.ok(s);
            }
            return ToolResult.ok(MAPPER.writeValueAsString(result));
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause() != null ? ite.getCause() : ite;
            if (cause instanceof AbortSignal.AbortedException aborted) {
                throw aborted;
            }
            String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            return ToolResult.error("Tool '" + toolName + "' failed: " + msg);
        } catch (Exception ex) {
            return ToolResult.error("Tool '" + toolName + "' execution error: " + ex.getMessage());
        }
    }

    private static ObjectNode buildSchema(Type type, Set<Type> visiting) {
        if (type instanceof ParameterizedType pt) {
            Type raw = pt.getRawType();
            if (raw instanceof Class<?> rawClass) {
                if (rawClass == Optional.class) {
                    return buildSchema(unwrapOptional(pt), visiting);
                }
                if (Collection.class.isAssignableFrom(rawClass)) {
                    ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
                    Type elemType = pt.getActualTypeArguments().length > 0 ? pt.getActualTypeArguments()[0] : Object.class;
                    arrayNode.set("items", buildSchema(elemType, visiting));
                    return arrayNode;
                }
                if (Map.class.isAssignableFrom(rawClass)) {
                    ObjectNode objNode = MAPPER.createObjectNode().put("type", "object");
                    Type valType = pt.getActualTypeArguments().length > 1 ? pt.getActualTypeArguments()[1] : Object.class;
                    objNode.set("additionalProperties", buildSchema(valType, visiting));
                    return objNode;
                }
            }
            return buildSchema(raw, visiting);
        }

        if (!(type instanceof Class<?> clazz)) {
            return MAPPER.createObjectNode().put("type", "object");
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
        if (clazz.isEnum()) {
            ObjectNode enumNode = MAPPER.createObjectNode().put("type", "string");
            ArrayNode values = enumNode.putArray("enum");
            for (Object constant : clazz.getEnumConstants()) {
                values.add(((Enum<?>) constant).name());
            }
            return enumNode;
        }
        if (clazz.isArray()) {
            ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
            arrayNode.set("items", buildSchema(clazz.getComponentType(), visiting));
            return arrayNode;
        }
        if (Collection.class.isAssignableFrom(clazz)) {
            ObjectNode arrayNode = MAPPER.createObjectNode().put("type", "array");
            arrayNode.set("items", MAPPER.createObjectNode().put("type", "object"));
            return arrayNode;
        }
        if (Map.class.isAssignableFrom(clazz)) {
            return MAPPER.createObjectNode().put("type", "object").put("additionalProperties", true);
        }

        if (!visiting.add(clazz)) {
            return MAPPER.createObjectNode().put("type", "object");
        }
        try {
            ObjectNode objNode = MAPPER.createObjectNode().put("type", "object");
            ObjectNode props = objNode.putObject("properties");
            ArrayNode req = MAPPER.createArrayNode();

            if (clazz.isRecord()) {
                for (RecordComponent rc : clazz.getRecordComponents()) {
                    ToolParam tp = rc.getAnnotation(ToolParam.class);
                    String propName = (tp != null && !tp.name().isBlank()) ? tp.name().trim() : rc.getName();
                    boolean isOpt = rc.getType() == Optional.class;
                    Type propType = isOpt ? unwrapOptional(rc.getGenericType()) : rc.getGenericType();
                    ObjectNode propSchema = buildSchema(propType, visiting);
                    if (tp != null && !tp.description().isBlank()) {
                        propSchema.put("description", tp.description().trim());
                    }
                    props.set(propName, propSchema);
                    if (!isOpt && (tp == null || tp.required())) {
                        req.add(propName);
                    }
                }
            } else if (!clazz.getName().startsWith("java.")) {
                for (Field field : collectFields(clazz)) {
                    ToolParam tp = field.getAnnotation(ToolParam.class);
                    String propName = (tp != null && !tp.name().isBlank()) ? tp.name().trim() : field.getName();
                    boolean isOpt = field.getType() == Optional.class;
                    Type propType = isOpt ? unwrapOptional(field.getGenericType()) : field.getGenericType();
                    ObjectNode propSchema = buildSchema(propType, visiting);
                    if (tp != null && !tp.description().isBlank()) {
                        propSchema.put("description", tp.description().trim());
                    }
                    props.set(propName, propSchema);
                    if (!isOpt && (tp == null || tp.required())) {
                        req.add(propName);
                    }
                }
            }

            if (!req.isEmpty()) {
                objNode.set("required", req);
            }
            return objNode;
        } finally {
            visiting.remove(clazz);
        }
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
                if (!Modifier.isStatic(mod) && !field.isSynthetic()) {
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

    private static Object defaultPrimitive(Class<?> primitive) {
        if (primitive == boolean.class) return false;
        if (primitive == int.class) return 0;
        if (primitive == long.class) return 0L;
        if (primitive == double.class) return 0.0d;
        if (primitive == float.class) return 0.0f;
        if (primitive == short.class) return (short) 0;
        if (primitive == byte.class) return (byte) 0;
        if (primitive == char.class) return '\0';
        return null;
    }

    static String camelToSnake(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        return name.replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
                .replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                .toLowerCase(Locale.ROOT);
    }

    private enum BindingKind {
        TOOL_CONTEXT,
        PRINCIPAL,
        ABORT_SIGNAL,
        ARG,
        OPTIONAL_ARG
    }

    private record ParamBinding(
            BindingKind kind,
            String name,
            Class<?> rawType,
            Type valueType,
            boolean required
    ) {}
}
