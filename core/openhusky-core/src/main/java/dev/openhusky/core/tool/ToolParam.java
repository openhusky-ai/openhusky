package dev.openhusky.core.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Metadata and validation constraints for a parameter of a {@link Tool}-annotated method,
 * a Java {@code record} component, or a POJO field.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.FIELD})
public @interface ToolParam {

    /**
     * Explicit JSON property name. When empty, falls back to {@code @JsonProperty}, Swagger {@code @Schema(name)},
     * or {@link java.lang.reflect.Parameter#getName()} / field name.
     */
    String name() default "";

    /**
     * Parameter or property description included in the generated JSON Schema.
     */
    String description() default "";

    /**
     * Whether this parameter is required (ignored for {@link java.util.Optional} parameters, which are always optional,
     * and overridden to optional when {@link #defaultValue()} is non-empty).
     */
    boolean required() default true;

    /**
     * Optional default value expressed as a string (parsed into the target parameter type at scan time).
     * When non-empty on a {@code @Tool} method parameter, the parameter is treated as optional in JSON Schema
     * and populated automatically when omitted by the model. Empty string means "no default".
     */
    String defaultValue() default "";

    /**
     * Optional Java regular expression validated at runtime and emitted as JSON Schema {@code pattern}
     * (in non-strict mode).
     *
     * <p>Follows JSON Schema draft 2020-12 / OpenAI / Ajv / Pydantic unanchored search semantics
     * ({@code Pattern.matcher(str).find()}). Anchor explicitly with {@code ^...$} when full-string
     * matching is required.</p>
     */
    String pattern() default "";

    /** Inclusive numeric lower bound ({@link Double#NaN} means unset). */
    double minimum() default Double.NaN;

    /** Inclusive numeric upper bound ({@link Double#NaN} means unset). */
    double maximum() default Double.NaN;

    /** Minimum string length ({@code < 0} means unset). */
    int minLength() default -1;

    /** Maximum string length ({@code < 0} means unset). */
    int maxLength() default -1;

    /** When {@code true}, rejects whitespace-only strings at runtime and enforces {@code minLength >= 1}. */
    boolean notBlank() default false;
}
