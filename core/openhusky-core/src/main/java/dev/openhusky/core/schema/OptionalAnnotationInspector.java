package dev.openhusky.core.schema;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-dependency reflective inspector for optional third-party validation and OpenAPI annotations:
 * <ul>
 *   <li>{@code jakarta.validation.constraints.*} and {@code javax.validation.constraints.*}</li>
 *   <li>{@code io.swagger.v3.oas.annotations.media.Schema}</li>
 * </ul>
 *
 * <p>Probes strictly by {@code ann.annotationType().getName()} with cached reflective {@link Method}
 * lookups so {@code openhusky-core} requires zero compile-time or runtime validation/Swagger dependencies.</p>
 */
final class OptionalAnnotationInspector {

    private static final String JAKARTA_PREFIX = "jakarta.validation.constraints.";
    private static final String JAVAX_PREFIX = "javax.validation.constraints.";
    private static final String SWAGGER_SCHEMA = "io.swagger.v3.oas.annotations.media.Schema";

    private static final ConcurrentHashMap<Class<?>, Map<String, Method>> METHOD_CACHE = new ConcurrentHashMap<>();

    private OptionalAnnotationInspector() {}

    record InspectedAnnotations(
            boolean hidden,
            String schemaName,
            String schemaDescription,
            String schemaDefaultValue,
            Boolean schemaRequired, // true = REQUIRED, false = NOT_REQUIRED, null = unset/AUTO
            boolean hasNotNull,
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
        static final InspectedAnnotations EMPTY = new InspectedAnnotations(
                false, null, null, null, null,
                false, false, false,
                null, null,
                null, null, null, null,
                null, null, null, null,
                List.of());
    }

    static InspectedAnnotations inspect(Class<?> rawValueType, AnnotatedElement... elements) {
        if (elements == null || elements.length == 0) {
            return InspectedAnnotations.EMPTY;
        }
        boolean stringLike = rawValueType == String.class
                || (rawValueType != null && CharSequence.class.isAssignableFrom(rawValueType));
        boolean collectionOrArray = rawValueType != null
                && (rawValueType.isArray() || Collection.class.isAssignableFrom(rawValueType));
        boolean integral = isIntegralType(rawValueType);

        boolean anyFound = false;
        boolean hidden = false;
        String schemaName = null;
        String schemaDescription = null;
        String schemaDefaultValue = null;
        Boolean schemaRequired = null;
        boolean hasNotNull = false;
        boolean notBlank = false;
        boolean notEmpty = false;
        String bvPattern = null;
        String schemaPattern = null;
        String format = null;

        BigDecimal bvMin = null;
        BigDecimal bvMax = null;
        BigDecimal bvExclMin = null;
        BigDecimal bvExclMax = null;
        BigDecimal schemaMin = null;
        BigDecimal schemaMax = null;
        BigDecimal schemaExclMin = null;
        BigDecimal schemaExclMax = null;

        Integer bvMinLen = null;
        Integer bvMaxLen = null;
        Integer bvMinItems = null;
        Integer bvMaxItems = null;
        Integer schemaMinLen = null;
        Integer schemaMaxLen = null;
        Integer schemaMinItems = null;
        Integer schemaMaxItems = null;
        List<String> allowableValues = List.of();

        for (AnnotatedElement el : elements) {
            if (el == null) {
                continue;
            }
            Annotation[] annotations = el.getAnnotations();
            for (Annotation ann : annotations) {
                String className = ann.annotationType().getName();
                if (SWAGGER_SCHEMA.equals(className)) {
                    anyFound = true;
                    if (Boolean.TRUE.equals(invokeMethod(ann, "hidden"))) {
                        hidden = true;
                    }
                    if (schemaName == null) {
                        String n = asNonBlankString(invokeMethod(ann, "name"));
                        if (n != null) {
                            schemaName = n;
                        }
                    }
                    if (schemaDescription == null) {
                        String d = asNonBlankString(invokeMethod(ann, "description"));
                        if (d != null) {
                            schemaDescription = d;
                        }
                    }
                    if (schemaDefaultValue == null) {
                        String dv = asNonEmptyString(invokeMethod(ann, "defaultValue"));
                        if (dv != null) {
                            schemaDefaultValue = dv;
                        }
                    }
                    if (schemaRequired == null) {
                        Object reqMode = invokeMethod(ann, "requiredMode");
                        if (reqMode instanceof Enum<?> e) {
                            String modeName = e.name();
                            if ("REQUIRED".equals(modeName)) {
                                schemaRequired = Boolean.TRUE;
                            } else if ("NOT_REQUIRED".equals(modeName)) {
                                schemaRequired = Boolean.FALSE;
                            }
                        }
                        if (schemaRequired == null && Boolean.TRUE.equals(invokeMethod(ann, "required"))) {
                            schemaRequired = Boolean.TRUE;
                        }
                    }
                    if (allowableValues.isEmpty()) {
                        Object av = invokeMethod(ann, "allowableValues");
                        if (av instanceof String[] arr && arr.length > 0) {
                            List<String> vals = new ArrayList<>(arr.length);
                            for (String s : arr) {
                                if (s != null) {
                                    vals.add(s);
                                }
                            }
                            if (!vals.isEmpty()) {
                                allowableValues = List.copyOf(vals);
                            }
                        }
                    }
                    if (schemaPattern == null) {
                        String p = asNonEmptyString(invokeMethod(ann, "pattern"));
                        if (p != null) {
                            schemaPattern = p;
                        }
                    }
                    if (format == null) {
                        String f = asNonBlankString(invokeMethod(ann, "format"));
                        if (f != null) {
                            format = f;
                        }
                    }
                    String minStr = asNonBlankString(invokeMethod(ann, "minimum"));
                    if (minStr != null) {
                        BigDecimal parsed = parseBigDecimalSafe(minStr);
                        if (parsed != null) {
                            boolean excl = Boolean.TRUE.equals(invokeMethod(ann, "exclusiveMinimum"));
                            if (excl) {
                                schemaExclMin = maxDecimal(schemaExclMin, parsed);
                            } else {
                                schemaMin = maxDecimal(schemaMin, parsed);
                            }
                        }
                    }
                    String maxStr = asNonBlankString(invokeMethod(ann, "maximum"));
                    if (maxStr != null) {
                        BigDecimal parsed = parseBigDecimalSafe(maxStr);
                        if (parsed != null) {
                            boolean excl = Boolean.TRUE.equals(invokeMethod(ann, "exclusiveMaximum"));
                            if (excl) {
                                schemaExclMax = minDecimal(schemaExclMax, parsed);
                            } else {
                                schemaMax = minDecimal(schemaMax, parsed);
                            }
                        }
                    }
                    Integer minLenVal = asInt(invokeMethod(ann, "minLength"));
                    if (minLenVal != null && minLenVal > 0) {
                        schemaMinLen = maxInt(schemaMinLen, minLenVal);
                    }
                    Integer maxLenVal = asInt(invokeMethod(ann, "maxLength"));
                    if (maxLenVal != null && maxLenVal > 0 && maxLenVal < Integer.MAX_VALUE) {
                        schemaMaxLen = minInt(schemaMaxLen, maxLenVal);
                    }
                    Integer minItemsVal = asInt(invokeMethod(ann, "minItems"));
                    if (minItemsVal != null && minItemsVal > 0) {
                        schemaMinItems = maxInt(schemaMinItems, minItemsVal);
                    }
                    Integer maxItemsVal = asInt(invokeMethod(ann, "maxItems"));
                    if (maxItemsVal != null && maxItemsVal > 0 && maxItemsVal < Integer.MAX_VALUE) {
                        schemaMaxItems = minInt(schemaMaxItems, maxItemsVal);
                    }
                    continue;
                }

                String simpleConstraint = null;
                if (className.startsWith(JAKARTA_PREFIX)) {
                    simpleConstraint = className.substring(JAKARTA_PREFIX.length());
                } else if (className.startsWith(JAVAX_PREFIX)) {
                    simpleConstraint = className.substring(JAVAX_PREFIX.length());
                }
                if (simpleConstraint == null) {
                    continue;
                }
                anyFound = true;
                switch (simpleConstraint) {
                    case "NotNull" -> hasNotNull = true;
                    case "NotBlank" -> {
                        hasNotNull = true;
                        notBlank = true;
                        if (stringLike) {
                            bvMinLen = maxInt(bvMinLen, 1);
                        }
                    }
                    case "NotEmpty" -> {
                        hasNotNull = true;
                        notEmpty = true;
                        if (stringLike) {
                            bvMinLen = maxInt(bvMinLen, 1);
                        } else if (collectionOrArray) {
                            bvMinItems = maxInt(bvMinItems, 1);
                        }
                    }
                    case "Size" -> {
                        Integer min = asInt(invokeMethod(ann, "min"));
                        Integer max = asInt(invokeMethod(ann, "max"));
                        if (stringLike) {
                            if (min != null && min > 0) {
                                bvMinLen = maxInt(bvMinLen, min);
                            }
                            if (max != null && max >= 0 && max < Integer.MAX_VALUE) {
                                bvMaxLen = minInt(bvMaxLen, max);
                            }
                        } else if (collectionOrArray) {
                            if (min != null && min > 0) {
                                bvMinItems = maxInt(bvMinItems, min);
                            }
                            if (max != null && max >= 0 && max < Integer.MAX_VALUE) {
                                bvMaxItems = minInt(bvMaxItems, max);
                            }
                        }
                    }
                    case "Min" -> {
                        Long val = asLong(invokeMethod(ann, "value"));
                        if (val != null) {
                            bvMin = maxDecimal(bvMin, BigDecimal.valueOf(val));
                        }
                    }
                    case "Max" -> {
                        Long val = asLong(invokeMethod(ann, "value"));
                        if (val != null) {
                            bvMax = minDecimal(bvMax, BigDecimal.valueOf(val));
                        }
                    }
                    case "DecimalMin" -> {
                        String val = asNonBlankString(invokeMethod(ann, "value"));
                        BigDecimal parsed = parseBigDecimalSafe(val);
                        if (parsed != null) {
                            Object incObj = invokeMethod(ann, "inclusive");
                            boolean inclusive = !(incObj instanceof Boolean b) || b;
                            if (inclusive) {
                                bvMin = maxDecimal(bvMin, parsed);
                            } else {
                                bvExclMin = maxDecimal(bvExclMin, parsed);
                            }
                        }
                    }
                    case "DecimalMax" -> {
                        String val = asNonBlankString(invokeMethod(ann, "value"));
                        BigDecimal parsed = parseBigDecimalSafe(val);
                        if (parsed != null) {
                            Object incObj = invokeMethod(ann, "inclusive");
                            boolean inclusive = !(incObj instanceof Boolean b) || b;
                            if (inclusive) {
                                bvMax = minDecimal(bvMax, parsed);
                            } else {
                                bvExclMax = minDecimal(bvExclMax, parsed);
                            }
                        }
                    }
                    case "Positive" -> {
                        if (integral) {
                            bvMin = maxDecimal(bvMin, BigDecimal.ONE);
                        } else {
                            bvExclMin = maxDecimal(bvExclMin, BigDecimal.ZERO);
                        }
                    }
                    case "PositiveOrZero" -> bvMin = maxDecimal(bvMin, BigDecimal.ZERO);
                    case "Negative" -> {
                        if (integral) {
                            bvMax = minDecimal(bvMax, BigDecimal.valueOf(-1L));
                        } else {
                            bvExclMax = minDecimal(bvExclMax, BigDecimal.ZERO);
                        }
                    }
                    case "NegativeOrZero" -> bvMax = minDecimal(bvMax, BigDecimal.ZERO);
                    case "Pattern" -> {
                        String regexp = asNonEmptyString(invokeMethod(ann, "regexp"));
                        if (regexp != null && bvPattern == null) {
                            bvPattern = regexp;
                        }
                    }
                    case "Email" -> format = "email";
                    default -> {
                        // Other validation constraints not mapped to JSON Schema.
                    }
                }
            }
        }

        if (!anyFound) {
            return InspectedAnnotations.EMPTY;
        }

        // Bean Validation takes precedence over Swagger @Schema on direct conflicts.
        String effectivePattern = bvPattern != null ? bvPattern : schemaPattern;
        BigDecimal effectiveMin = bvMin != null ? bvMin : schemaMin;
        BigDecimal effectiveMax = bvMax != null ? bvMax : schemaMax;
        BigDecimal effectiveExclMin = bvExclMin != null ? bvExclMin : schemaExclMin;
        BigDecimal effectiveExclMax = bvExclMax != null ? bvExclMax : schemaExclMax;
        Integer effectiveMinLen = bvMinLen != null ? bvMinLen : schemaMinLen;
        Integer effectiveMaxLen = bvMaxLen != null ? bvMaxLen : schemaMaxLen;
        Integer effectiveMinItems = bvMinItems != null ? bvMinItems : schemaMinItems;
        Integer effectiveMaxItems = bvMaxItems != null ? bvMaxItems : schemaMaxItems;

        return new InspectedAnnotations(
                hidden,
                schemaName,
                schemaDescription,
                schemaDefaultValue,
                schemaRequired,
                hasNotNull,
                notBlank,
                notEmpty,
                effectivePattern,
                format,
                effectiveMin,
                effectiveMax,
                effectiveExclMin,
                effectiveExclMax,
                effectiveMinLen,
                effectiveMaxLen,
                effectiveMinItems,
                effectiveMaxItems,
                allowableValues
        );
    }

    static boolean isIntegralType(Class<?> clazz) {
        return clazz == int.class || clazz == Integer.class
                || clazz == long.class || clazz == Long.class
                || clazz == short.class || clazz == Short.class
                || clazz == byte.class || clazz == Byte.class
                || clazz == BigInteger.class;
    }

    private static Object invokeMethod(Annotation ann, String methodName) {
        Map<String, Method> methods = METHOD_CACHE.computeIfAbsent(ann.annotationType(), annClass -> {
            Map<String, Method> map = new ConcurrentHashMap<>();
            for (Method m : annClass.getDeclaredMethods()) {
                if (m.getParameterCount() == 0) {
                    m.trySetAccessible();
                    map.put(m.getName(), m);
                }
            }
            return map;
        });
        Method m = methods.get(methodName);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(ann);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String asNonBlankString(Object o) {
        if (o instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    private static String asNonEmptyString(Object o) {
        if (o instanceof String s && !s.isEmpty()) {
            return s;
        }
        return null;
    }

    private static Integer asInt(Object o) {
        return o instanceof Number n ? n.intValue() : null;
    }

    private static Long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    private static BigDecimal parseBigDecimalSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer maxInt(Integer a, Integer b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.max(a, b);
    }

    private static Integer minInt(Integer a, Integer b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.min(a, b);
    }

    private static BigDecimal maxDecimal(BigDecimal a, BigDecimal b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static BigDecimal minDecimal(BigDecimal a, BigDecimal b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) <= 0 ? a : b;
    }
}
