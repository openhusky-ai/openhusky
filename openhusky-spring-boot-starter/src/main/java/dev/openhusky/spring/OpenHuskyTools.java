package dev.openhusky.spring;

import org.springframework.core.annotation.AliasFor;
import org.springframework.stereotype.Component;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Spring-managed bean whose {@code @Tool}-annotated public methods should be
 * automatically discovered and registered with {@code AgentRuntime}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Component
public @interface OpenHuskyTools {

    /**
     * Alias for {@link Component#value()}.
     */
    @AliasFor(annotation = Component.class)
    String value() default "";
}
