package io.swagger.v3.oas.annotations.media;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.METHOD})
public @interface Schema {
    enum RequiredMode { AUTO, REQUIRED, NOT_REQUIRED }

    String name() default "";
    String description() default "";
    boolean hidden() default false;
    boolean required() default false;
    RequiredMode requiredMode() default RequiredMode.AUTO;
    String defaultValue() default "";
    String[] allowableValues() default {};
    String pattern() default "";
    String minimum() default "";
    String maximum() default "";
    boolean exclusiveMinimum() default false;
    boolean exclusiveMaximum() default false;
    int minLength() default 0;
    int maxLength() default Integer.MAX_VALUE;
    int minItems() default 0;
    int maxItems() default Integer.MAX_VALUE;
}
