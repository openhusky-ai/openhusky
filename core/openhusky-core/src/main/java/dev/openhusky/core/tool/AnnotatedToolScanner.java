package dev.openhusky.core.tool;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.schema.JsonSchemaGenerator;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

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
            ObjectNode propSchema = JsonSchemaGenerator.generate(schemaType, false);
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
        boolean endsTurnOnSuccess = annotation.endsTurnOnSuccess();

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
            public boolean endsTurnOnSuccess() {
                return endsTurnOnSuccess;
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
