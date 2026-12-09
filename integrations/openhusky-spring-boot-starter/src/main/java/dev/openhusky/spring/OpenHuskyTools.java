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

    /**
     * Optional named-agent allowlist. Empty (default) exposes this bean's {@code @Tool}
     * methods to all auto-configured agents (and single-agent default mode). Non-empty
     * binds them exclusively to the named agents listed here.
     */
    String[] agents() default {};
}
