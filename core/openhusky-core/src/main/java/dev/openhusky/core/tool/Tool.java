package dev.openhusky.core.tool;

import dev.openhusky.core.durable.ToolRecoveryPolicy;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a public method on a Java object as an {@link AgentTool} discoverable by {@link AnnotatedToolScanner}.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Tool {

    /**
     * Explicit tool name. When empty, derived from the Java method name using {@code camelCase -> snake_case}.
     */
    String name() default "";

    /**
     * Human- and model-readable tool description.
     */
    String description();

    /**
     * Concurrency mode when multiple tools are invoked in a single model step.
     */
    ToolExecutionMode mode() default ToolExecutionMode.SEQUENTIAL;

    /**
     * Whether this tool is strictly read-only (no state mutation or external side effects).
     * Defaults to {@code false} (fail-closed).
     */
    boolean readOnly() default false;

    /**
     * Optional explicit durable recovery policy override (RFC-028 §6.1). When omitted (empty),
     * defaults to {@link ToolRecoveryPolicy#AUTO_RETRY} if {@link #readOnly()} is {@code true}
     * and {@link ToolRecoveryPolicy#SUSPEND_FOR_RECONCILIATION} otherwise.
     */
    ToolRecoveryPolicy[] recoveryPolicy() default {};

    /**
     * Whether a clean, successful execution of this tool allows closing the current turn without
     * another LLM round-trip when every tool in the batch succeeds and declares this flag.
     */
    boolean endsTurnOnSuccess() default false;

    /**
     * Optional per-tool timeout in seconds. Values {@code <= 0} inherit {@code AgentRuntime.toolTimeout()}.
     */
    long timeoutSeconds() default -1;
}
