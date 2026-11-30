package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.schema.JsonSchemaGenerator;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Spring AOP-aware scanner for {@link Tool}-annotated methods.
 *
 * <p>For non-proxied beans, delegates directly to {@link AnnotatedToolScanner#scan(Object...)}.
 * For Spring CGLIB or JDK dynamic proxies, unwraps target-class metadata to discover {@link Tool}
 * and {@link ToolParam} annotations while invoking methods through the Spring proxy instance so
 * Spring AOP advices ({@code @Transactional}, {@code @Cacheable}, custom aspects) execute normally.</p>
 */
public final class SpringAnnotatedToolScanner {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private SpringAnnotatedToolScanner() {}

    /**
     * Scans one or more Spring beans for {@link Tool}-annotated public methods.
     *
     * @param beans Spring bean instances (plain or AOP-proxied)
     * @return deterministically sorted list of discovered {@link AgentTool}s
     */
    public static List<AgentTool> scan(Object... beans) {
        if (beans == null || beans.length == 0) {
            return List.of();
        }
        Map<String, AgentTool> discovered = new LinkedHashMap<>();
        for (Object bean : beans) {
            if (bean == null) {
                continue;
            }
            if (!AopUtils.isAopProxy(bean)) {
                for (AgentTool tool : AnnotatedToolScanner.scan(bean)) {
                    registerUnique(discovered, tool);
                }
                continue;
            }
            scanProxyBean(bean, discovered);
        }
        List<AgentTool> sorted = new ArrayList<>(discovered.values());
        sorted.sort(Comparator.comparing(t -> t.spec().name()));
        return List.copyOf(sorted);
    }

    private static void scanProxyBean(Object proxyBean, Map<String, AgentTool> discovered) {
        Class<?> targetClass = AopProxyUtils.ultimateTargetClass(proxyBean);
        if (targetClass == null) {
            targetClass = AopUtils.getTargetClass(proxyBean);
        }
        List<Method> candidateMethods = collectCandidateMethods(proxyBean, targetClass);
        for (Method targetMethod : candidateMethods) {
            if (targetMethod.getDeclaringClass() == Object.class
                    || targetMethod.isBridge()
                    || targetMethod.isSynthetic()) {
                continue;
            }
            Tool annotation = AnnotatedElementUtils.findMergedAnnotation(targetMethod, Tool.class);
            if (annotation == null) {
                continue;
            }
            Method invocableMethod = AopUtils.selectInvocableMethod(targetMethod, proxyBean.getClass());
            AgentTool tool = buildTool(proxyBean, targetMethod, invocableMethod, annotation);
            registerUnique(discovered, tool);
        }
    }

    private static List<Method> collectCandidateMethods(Object proxyBean, Class<?> targetClass) {
        if (targetClass != null && !Proxy.isProxyClass(targetClass)) {
            return List.of(targetClass.getMethods());
        }
        List<Method> methods = new ArrayList<>();
        for (Class<?> iface : proxyBean.getClass().getInterfaces()) {
            for (Method method : iface.getMethods()) {
                methods.add(method);
            }
        }
        return methods;
    }

    private static void registerUnique(Map<String, AgentTool> discovered, AgentTool tool) {
        String name = tool.spec().name();
        if (discovered.putIfAbsent(name, tool) != null) {
            throw new IllegalArgumentException("Duplicate @Tool name discovered during scan: " + name);
        }
    }

    private static AgentTool buildTool(Object proxyBean,
                                       Method targetMethod,
                                       Method invocableMethod,
                                       Tool annotation) {
        invocableMethod.trySetAccessible();
        String toolName = annotation.name().isBlank()
                ? camelToSnake(targetMethod.getName())
                : annotation.name().trim();
        Duration timeout = annotation.timeoutSeconds() > 0
                ? Duration.ofSeconds(annotation.timeoutSeconds())
                : null;

        Parameter[] targetParams = targetMethod.getParameters();
        Parameter[] invocableParams = invocableMethod.getParameters();
        List<ParamBinding> bindings = new ArrayList<>(targetParams.length);

        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = MAPPER.createArrayNode();

        for (int i = 0; i < targetParams.length; i++) {
            Parameter param = targetParams[i];
            Parameter fallbackParam = i < invocableParams.length ? invocableParams[i] : null;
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
            if (tp == null && fallbackParam != null) {
                tp = fallbackParam.getAnnotation(ToolParam.class);
            }
            String resolvedName = resolveParamName(tp, param, fallbackParam);
            if (resolvedName == null) {
                throw new IllegalStateException(
                        "Parameter name unavailable for @Tool method '" + targetMethod.getDeclaringClass().getSimpleName()
                                + "." + targetMethod.getName() + "'; compile with -parameters or specify @ToolParam(name = ...)");
            }
            boolean isOptional = rawType == Optional.class;
            boolean isRequired = !isOptional && (tp == null || tp.required());

            Type schemaType = isOptional ? unwrapOptional(param.getParameterizedType()) : param.getParameterizedType();
            ObjectNode propSchema = JsonSchemaGenerator.generate(schemaType, false);
            if (tp != null && !tp.description().isBlank()) {
                propSchema.put("description", tp.description().trim());
            }
            properties.set(resolvedName, propSchema);
            if (isRequired) {
                required.add(resolvedName);
            }

            bindings.add(new ParamBinding(
                    isOptional ? BindingKind.OPTIONAL_ARG : BindingKind.ARG,
                    resolvedName,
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
                return invokeMethod(proxyBean, invocableMethod, toolName, bindings, context, arguments);
            }
        };
    }

    private static String resolveParamName(ToolParam tp, Parameter targetParam, Parameter fallbackParam) {
        if (tp != null && !tp.name().isBlank()) {
            return tp.name().trim();
        }
        if (targetParam.isNamePresent()) {
            return targetParam.getName();
        }
        if (fallbackParam != null && fallbackParam.isNamePresent()) {
            return fallbackParam.getName();
        }
        return null;
    }

    private static ToolResult invokeMethod(Object proxyBean,
                                           Method invocableMethod,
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
            Object result = invocableMethod.invoke(proxyBean, args);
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
        } catch (InvocationTargetException | UndeclaredThrowableException ite) {
            Throwable cause = unwrapThrowable(ite);
            if (cause instanceof AbortSignal.AbortedException aborted) {
                throw aborted;
            }
            String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            return ToolResult.error("Tool '" + toolName + "' failed: " + msg);
        } catch (Exception ex) {
            return ToolResult.error("Tool '" + toolName + "' execution error: " + ex.getMessage());
        }
    }

    private static Throwable unwrapThrowable(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof InvocationTargetException || current instanceof UndeclaredThrowableException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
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

    private static String camelToSnake(String name) {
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
