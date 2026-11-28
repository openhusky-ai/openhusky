package io.github.huskyruntime.core.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Metadata for a parameter of a {@link Tool}-annotated method.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface ToolParam {

    /**
     * Explicit JSON property name. When empty, falls back to {@link java.lang.reflect.Parameter#getName()}.
     */
    String name() default "";

    /**
     * Parameter description included in the generated JSON Schema.
     */
    String description() default "";

    /**
     * Whether this parameter is required (ignored for {@link java.util.Optional} parameters, which are always optional).
     */
    boolean required() default true;
}
