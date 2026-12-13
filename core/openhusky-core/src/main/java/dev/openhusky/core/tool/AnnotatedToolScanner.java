package dev.openhusky.core.tool;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.schema.JsonSchemaGenerator;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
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
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pure JDK 17+ reflection + Jackson scanner that converts {@link Tool}-annotated methods
 * into {@link AgentTool} instances with generated JSON Schemas, automatic context injection,
 * default value coercion, and pre-compiled fail-fast parameter constraint validation.
 */
public final class AnnotatedToolScanner {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final int MAX_DTO_CONSTRAINT_DEPTH = 8;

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

        for (int paramIdx = 0; paramIdx < parameters.length; paramIdx++) {
            Parameter param = parameters[paramIdx];
            Class<?> rawType = param.getType();
            if (ToolContext.class.isAssignableFrom(rawType)) {
                bindings.add(new ParamBinding(BindingKind.TOOL_CONTEXT, null, rawType, param.getParameterizedType(),
                        false, false, null, CompiledParamConstraints.EMPTY));
                continue;
            }
            if (Principal.class.isAssignableFrom(rawType)) {
                bindings.add(new ParamBinding(BindingKind.PRINCIPAL, null, rawType, param.getParameterizedType(),
                        false, false, null, CompiledParamConstraints.EMPTY));
                continue;
            }
            if (AbortSignal.class.isAssignableFrom(rawType)) {
                bindings.add(new ParamBinding(BindingKind.ABORT_SIGNAL, null, rawType, param.getParameterizedType(),
                        false, false, null, CompiledParamConstraints.EMPTY));
                continue;
            }

            boolean isOptional = rawType == Optional.class;
            Type valueType = isOptional ? unwrapOptional(param.getParameterizedType()) : param.getParameterizedType();
            JsonSchemaGenerator.PropertyConstraints meta =
                    JsonSchemaGenerator.inspectConstraints(rawType, valueType, param);

            String paramName = resolveParameterName(method, paramIdx, param, meta);
            boolean hasDefault = meta.hasDefaultValue();
            Object parsedDefault = hasDefault
                    ? JsonSchemaGenerator.parseDefaultValue(meta.rawDefaultValue(), valueType)
                    : null;

            boolean isRequired = !isOptional && !meta.optional();

            CompiledParamConstraints compiledConstraints = compileConstraints(
                    paramName, meta, valueType, 0, new HashSet<>());

            ObjectNode propSchema = JsonSchemaGenerator.generate(valueType, false);
            JsonSchemaGenerator.applyConstraintsToSchema(propSchema, meta, valueType, false, false);
            String desc = JsonSchemaGenerator.resolveEffectiveDescription(propSchema, meta, false);
            if (desc != null) {
                propSchema.put("description", desc);
            }
            properties.set(paramName, propSchema);
            if (isRequired) {
                required.add(paramName);
            }

            bindings.add(new ParamBinding(
                    isOptional ? BindingKind.OPTIONAL_ARG : BindingKind.ARG,
                    paramName,
                    rawType,
                    valueType,
                    isRequired,
                    hasDefault,
                    parsedDefault,
                    compiledConstraints
            ));
        }

        if (!required.isEmpty()) {
            schema.set("required", required);
        }

        ToolSpec spec = new ToolSpec(toolName, annotation.description(), schema);
        ToolExecutionMode mode = annotation.mode();
        boolean readOnly = annotation.readOnly();
        boolean endsTurnOnSuccess = annotation.endsTurnOnSuccess();
        ToolRecoveryPolicy[] explicitPolicies = annotation.recoveryPolicy();
        if (explicitPolicies.length > 1) {
            throw new IllegalArgumentException(
                    "At most one recoveryPolicy may be specified on @Tool method '"
                            + method.getDeclaringClass().getSimpleName() + "." + method.getName() + "'");
        }
        ToolRecoveryPolicy recoveryPolicy = explicitPolicies.length == 1
                ? explicitPolicies[0]
                : (readOnly ? ToolRecoveryPolicy.AUTO_RETRY : ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION);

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
            public ToolRecoveryPolicy recoveryPolicy() {
                return recoveryPolicy;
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

    static String resolveParameterName(Method method,
                                       int paramIndex,
                                       Parameter param,
                                       JsonSchemaGenerator.PropertyConstraints meta) {
        if (meta != null && meta.explicitName() != null && !meta.explicitName().isBlank()) {
            return meta.explicitName();
        }
        if (param.isNamePresent()) {
            return param.getName();
        }
        throw new IllegalStateException(
                "Parameter #" + (paramIndex + 1) + " (" + param.getType().getSimpleName() + ") of @Tool method '"
                        + method.getDeclaringClass().getSimpleName() + "." + method.getName()
                        + "' has no discoverable name.\n"
                        + "Fix using one of:\n"
                        + "  1. Compile with javac -parameters (Maven: <compilerArgs><arg>-parameters</arg></compilerArgs> "
                        + "or <parameters>true</parameters>; Gradle: options.compilerArgs.add(\"-parameters\"))\n"
                        + "  2. Annotate the parameter with @ToolParam(name = \"...\")\n"
                        + "  3. Annotate the parameter with @JsonProperty(\"...\")");
    }

    private static ToolResult invokeMethod(Object bean,
                                           Method method,
                                           String toolName,
                                           List<ParamBinding> bindings,
                                           ToolContext context,
                                           Map<String, Object> arguments) {
        Object[] args = new Object[bindings.size()];
        List<String> violations = new ArrayList<>();

        for (int i = 0; i < bindings.size(); i++) {
            ParamBinding binding = bindings.get(i);
            switch (binding.kind()) {
                case TOOL_CONTEXT -> args[i] = context;
                case PRINCIPAL -> args[i] = context.principal();
                case ABORT_SIGNAL -> args[i] = context.abortSignal();
                case OPTIONAL_ARG -> {
                    boolean present = arguments != null && arguments.containsKey(binding.name());
                    Object raw = present ? arguments.get(binding.name()) : null;
                    if (raw == null) {
                        if (binding.hasDefaultValue()) {
                            args[i] = Optional.ofNullable(binding.parsedDefaultValue());
                        } else {
                            args[i] = Optional.empty();
                        }
                    } else {
                        try {
                            JavaType javaType = MAPPER.getTypeFactory().constructType(binding.valueType());
                            Object converted = MAPPER.convertValue(raw, javaType);
                            if (converted != null) {
                                binding.constraints().validate(binding.name(), converted, violations);
                            }
                            args[i] = Optional.ofNullable(converted);
                        } catch (IllegalArgumentException ex) {
                            violations.add(binding.name() + ": invalid value (" + DurableErrorSanitizer.toolFailureMessage(ex) + ")");
                        }
                    }
                }
                case ARG -> {
                    boolean present = arguments != null && arguments.containsKey(binding.name());
                    Object raw = present ? arguments.get(binding.name()) : null;
                    if (!present || raw == null) {
                        if (binding.hasDefaultValue()) {
                            args[i] = binding.parsedDefaultValue();
                        } else if (binding.required()) {
                            violations.add("Missing required argument: " + binding.name());
                        } else {
                            args[i] = binding.rawType().isPrimitive() ? defaultPrimitive(binding.rawType()) : null;
                        }
                    } else {
                        try {
                            JavaType javaType = MAPPER.getTypeFactory().constructType(binding.valueType());
                            Object converted = MAPPER.convertValue(raw, javaType);
                            binding.constraints().validate(binding.name(), converted, violations);
                            args[i] = converted;
                        } catch (IllegalArgumentException ex) {
                            violations.add(binding.name() + ": invalid value (" + DurableErrorSanitizer.toolFailureMessage(ex) + ")");
                        }
                    }
                }
            }
        }

        if (!violations.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("Invalid arguments for tool '").append(toolName).append("':\n");
            for (String violation : violations) {
                sb.append("- ").append(violation).append('\n');
            }
            sb.append("Please fix the arguments and retry.");
            return ToolResult.error(sb.toString());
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
            String msg = DurableErrorSanitizer.toolFailureMessage(cause);
            return ToolResult.error("Tool '" + toolName + "' failed: " + msg);
        } catch (Exception ex) {
            return ToolResult.error("Tool '" + toolName + "' execution error: " + DurableErrorSanitizer.toolFailureMessage(ex));
        }
    }

    private static CompiledParamConstraints compileConstraints(String fieldLabel,
                                                               JsonSchemaGenerator.PropertyConstraints meta,
                                                               Type valueType,
                                                               int depth,
                                                               Set<Class<?>> visiting) {
        Pattern compiledPattern = null;
        if (meta != null && meta.pattern() != null && !meta.pattern().isEmpty()) {
            try {
                compiledPattern = Pattern.compile(meta.pattern());
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException(
                        "Invalid regex pattern '" + meta.pattern() + "' on '" + fieldLabel + "': " + ex.getMessage(), ex);
            }
        }
        if (meta != null && meta.minLength() != null && meta.maxLength() != null
                && meta.minLength() > meta.maxLength()) {
            throw new IllegalArgumentException(
                    "Invalid length bounds on '" + fieldLabel + "': minLength (" + meta.minLength()
                            + ") > maxLength (" + meta.maxLength() + ")");
        }
        if (meta != null && meta.minimum() != null && meta.maximum() != null
                && meta.minimum().compareTo(meta.maximum()) > 0) {
            throw new IllegalArgumentException(
                    "Invalid numeric bounds on '" + fieldLabel + "': minimum (" + meta.minimum()
                            + ") > maximum (" + meta.maximum() + ")");
        }

        List<CompiledFieldConstraint> childConstraints = List.of();
        CompiledParamConstraints elementConstraints = null;

        if (depth < MAX_DTO_CONSTRAINT_DEPTH) {
            Type elemType = extractElementType(valueType);
            if (elemType != null) {
                CompiledParamConstraints elem = compileConstraints(
                        fieldLabel + "[]", null, elemType, depth + 1, visiting);
                if (!elem.isEmpty()) {
                    elementConstraints = elem;
                }
            } else {
                Class<?> rawClass = resolveRawClass(valueType);
                if (isInspectableDtoClass(rawClass) && visiting.add(rawClass)) {
                    try {
                        childConstraints = compileDtoFields(rawClass, depth + 1, visiting);
                    } finally {
                        visiting.remove(rawClass);
                    }
                }
            }
        }

        boolean notNull = meta != null && meta.notNullConstraint();
        boolean notBlank = meta != null && meta.notBlank();
        boolean notEmpty = meta != null && meta.notEmpty();
        Integer minLength = meta != null ? meta.minLength() : null;
        Integer maxLength = meta != null ? meta.maxLength() : null;
        Integer minItems = meta != null ? meta.minItems() : null;
        Integer maxItems = meta != null ? meta.maxItems() : null;
        BigDecimal minimum = meta != null ? meta.minimum() : null;
        BigDecimal maximum = meta != null ? meta.maximum() : null;
        BigDecimal exclusiveMinimum = meta != null ? meta.exclusiveMinimum() : null;
        BigDecimal exclusiveMaximum = meta != null ? meta.exclusiveMaximum() : null;
        List<String> allowableValues = meta != null ? meta.allowableValues() : List.of();

        if (!notNull && !notBlank && !notEmpty
                && minLength == null && maxLength == null
                && minItems == null && maxItems == null
                && minimum == null && maximum == null
                && exclusiveMinimum == null && exclusiveMaximum == null
                && compiledPattern == null
                && allowableValues.isEmpty()
                && childConstraints.isEmpty()
                && elementConstraints == null) {
            return CompiledParamConstraints.EMPTY;
        }

        return new CompiledParamConstraints(
                notNull,
                notBlank,
                notEmpty,
                minLength,
                maxLength,
                minItems,
                maxItems,
                minimum,
                maximum,
                exclusiveMinimum,
                exclusiveMaximum,
                compiledPattern,
                allowableValues,
                childConstraints,
                elementConstraints
        );
    }

    private static List<CompiledFieldConstraint> compileDtoFields(Class<?> clazz,
                                                                  int depth,
                                                                  Set<Class<?>> visiting) {
        List<CompiledFieldConstraint> children = new ArrayList<>();
        if (clazz.isRecord()) {
            RecordComponent[] components = clazz.getRecordComponents();
            Parameter[] ctorParams = canonicalConstructorParams(clazz, components);
            for (int i = 0; i < components.length; i++) {
                RecordComponent rc = components[i];
                Parameter ctorParam = ctorParams != null && i < ctorParams.length ? ctorParams[i] : null;
                Field backingField = findDeclaredField(clazz, rc.getName());
                boolean isOpt = rc.getType() == Optional.class;
                Type propType = isOpt ? unwrapOptional(rc.getGenericType()) : rc.getGenericType();
                JsonSchemaGenerator.PropertyConstraints meta = JsonSchemaGenerator.inspectConstraints(
                        rc.getType(), propType, rc, rc.getAccessor(), backingField, ctorParam);
                if (meta.hidden()) {
                    continue;
                }
                String propName = meta.explicitName() != null ? meta.explicitName() : rc.getName();
                CompiledParamConstraints compiled = compileConstraints(propName, meta, propType, depth, visiting);
                if (!compiled.isEmpty()) {
                    Method accessor = rc.getAccessor();
                    accessor.trySetAccessible();
                    children.add(new CompiledFieldConstraint(propName, accessor, null, isOpt, compiled));
                }
            }
        } else {
            for (Field field : collectDtoFields(clazz)) {
                boolean isOpt = field.getType() == Optional.class;
                Type propType = isOpt ? unwrapOptional(field.getGenericType()) : field.getGenericType();
                JsonSchemaGenerator.PropertyConstraints meta = JsonSchemaGenerator.inspectConstraints(
                        field.getType(), propType, field);
                if (meta.hidden()) {
                    continue;
                }
                String propName = meta.explicitName() != null ? meta.explicitName() : field.getName();
                CompiledParamConstraints compiled = compileConstraints(propName, meta, propType, depth, visiting);
                if (!compiled.isEmpty()) {
                    field.trySetAccessible();
                    children.add(new CompiledFieldConstraint(propName, null, field, isOpt, compiled));
                }
            }
        }
        return children.isEmpty() ? List.of() : List.copyOf(children);
    }

    private static boolean isInspectableDtoClass(Class<?> clazz) {
        if (clazz == null || clazz.isPrimitive() || clazz.isEnum() || clazz.isArray() || clazz.isInterface()) {
            return false;
        }
        if (clazz.getName().startsWith("java.")) {
            return false;
        }
        return !Collection.class.isAssignableFrom(clazz) && !Map.class.isAssignableFrom(clazz);
    }

    private static Type extractElementType(Type type) {
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw
                && Collection.class.isAssignableFrom(raw) && pt.getActualTypeArguments().length > 0) {
            return pt.getActualTypeArguments()[0];
        }
        if (type instanceof GenericArrayType gat) {
            return gat.getGenericComponentType();
        }
        if (type instanceof Class<?> c && c.isArray()) {
            return c.getComponentType();
        }
        return null;
    }

    private static Class<?> resolveRawClass(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            return raw;
        }
        return null;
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

    private static List<Field> collectDtoFields(Class<?> clazz) {
        List<Class<?>> hierarchy = new ArrayList<>();
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            hierarchy.add(c);
        }
        List<Field> fields = new ArrayList<>();
        for (int i = hierarchy.size() - 1; i >= 0; i--) {
            for (Field field : hierarchy.get(i).getDeclaredFields()) {
                int mod = field.getModifiers();
                if (!Modifier.isStatic(mod) && !Modifier.isTransient(mod) && !field.isSynthetic()) {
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
            boolean required,
            boolean hasDefaultValue,
            Object parsedDefaultValue,
            CompiledParamConstraints constraints
    ) {}

    private record CompiledFieldConstraint(
            String name,
            Method accessor,
            Field field,
            boolean optionalWrapper,
            CompiledParamConstraints constraints
    ) {
        Object readValue(Object target) {
            try {
                Object raw = accessor != null ? accessor.invoke(target) : field.get(target);
                if (optionalWrapper && raw instanceof Optional<?> opt) {
                    return opt.orElse(null);
                }
                return raw;
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    record CompiledParamConstraints(
            boolean notNull,
            boolean notBlank,
            boolean notEmpty,
            Integer minLength,
            Integer maxLength,
            Integer minItems,
            Integer maxItems,
            BigDecimal minimum,
            BigDecimal maximum,
            BigDecimal exclusiveMinimum,
            BigDecimal exclusiveMaximum,
            Pattern compiledPattern,
            List<String> allowableValues,
            List<CompiledFieldConstraint> childConstraints,
            CompiledParamConstraints elementConstraints
    ) {
        static final CompiledParamConstraints EMPTY = new CompiledParamConstraints(
                false, false, false,
                null, null, null, null,
                null, null, null, null,
                null, List.of(), List.of(), null);

        boolean isEmpty() {
            return this == EMPTY;
        }

        void validate(String path, Object value, List<String> violations) {
            if (isEmpty()) {
                return;
            }
            if (value == null) {
                if (notNull || notBlank || notEmpty) {
                    violations.add(path + ": must not be null");
                }
                return;
            }
            if (value instanceof CharSequence cs) {
                String str = cs.toString();
                if (notBlank && str.isBlank()) {
                    violations.add(path + ": must not be blank");
                } else if (notEmpty && str.isEmpty()) {
                    violations.add(path + ": must not be empty");
                }
                if (minLength != null && str.length() < minLength) {
                    violations.add(path + ": length " + str.length() + " must be >= " + minLength);
                }
                if (maxLength != null && str.length() > maxLength) {
                    violations.add(path + ": length " + str.length() + " must be <= " + maxLength);
                }
                if (compiledPattern != null && !compiledPattern.matcher(str).find()) {
                    violations.add(path + ": value '" + str + "' does not match pattern '" + compiledPattern.pattern() + "'");
                }
                if (!allowableValues.isEmpty() && !allowableValues.contains(str)) {
                    violations.add(path + ": value '" + str + "' must be one of " + allowableValues);
                }
                return;
            }
            if (value instanceof Number num) {
                BigDecimal bd = toBigDecimal(num);
                if (bd != null) {
                    if (minimum != null && bd.compareTo(minimum) < 0) {
                        violations.add(path + ": value " + bd.stripTrailingZeros().toPlainString()
                                + " must be >= " + minimum.stripTrailingZeros().toPlainString());
                    }
                    if (exclusiveMinimum != null && bd.compareTo(exclusiveMinimum) <= 0) {
                        violations.add(path + ": value " + bd.stripTrailingZeros().toPlainString()
                                + " must be > " + exclusiveMinimum.stripTrailingZeros().toPlainString());
                    }
                    if (maximum != null && bd.compareTo(maximum) > 0) {
                        violations.add(path + ": value " + bd.stripTrailingZeros().toPlainString()
                                + " must be <= " + maximum.stripTrailingZeros().toPlainString());
                    }
                    if (exclusiveMaximum != null && bd.compareTo(exclusiveMaximum) >= 0) {
                        violations.add(path + ": value " + bd.stripTrailingZeros().toPlainString()
                                + " must be < " + exclusiveMaximum.stripTrailingZeros().toPlainString());
                    }
                }
                return;
            }
            if (value instanceof Collection<?> col) {
                int size = col.size();
                if (notEmpty && size == 0) {
                    violations.add(path + ": must not be empty");
                }
                if (minItems != null && size < minItems) {
                    violations.add(path + ": size " + size + " must be >= " + minItems);
                }
                if (maxItems != null && size > maxItems) {
                    violations.add(path + ": size " + size + " must be <= " + maxItems);
                }
                if (elementConstraints != null) {
                    int idx = 0;
                    for (Object elem : col) {
                        elementConstraints.validate(path + "[" + idx + "]", elem, violations);
                        idx++;
                    }
                }
                return;
            }
            if (value instanceof Map<?, ?> map) {
                if (notEmpty && map.isEmpty()) {
                    violations.add(path + ": must not be empty");
                }
                return;
            }
            if (value.getClass().isArray()) {
                int len = Array.getLength(value);
                if (notEmpty && len == 0) {
                    violations.add(path + ": must not be empty");
                }
                if (minItems != null && len < minItems) {
                    violations.add(path + ": length " + len + " must be >= " + minItems);
                }
                if (maxItems != null && len > maxItems) {
                    violations.add(path + ": length " + len + " must be <= " + maxItems);
                }
                if (elementConstraints != null) {
                    for (int idx = 0; idx < len; idx++) {
                        elementConstraints.validate(path + "[" + idx + "]", Array.get(value, idx), violations);
                    }
                }
                return;
            }
            if (!childConstraints.isEmpty()) {
                for (CompiledFieldConstraint child : childConstraints) {
                    Object childVal = child.readValue(value);
                    child.constraints().validate(path + "." + child.name(), childVal, violations);
                }
            }
        }

        private static BigDecimal toBigDecimal(Number num) {
            if (num instanceof BigDecimal bd) {
                return bd;
            }
            if (num instanceof BigInteger bi) {
                return new BigDecimal(bi);
            }
            if (num instanceof Integer || num instanceof Long || num instanceof Short || num instanceof Byte) {
                return BigDecimal.valueOf(num.longValue());
            }
            double d = num.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return null;
            }
            return BigDecimal.valueOf(d);
        }
    }
}
