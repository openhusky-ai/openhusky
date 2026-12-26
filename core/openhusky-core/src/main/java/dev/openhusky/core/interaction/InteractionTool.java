package dev.openhusky.core.interaction;

import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.util.Map;

/**
 * Explicit tool contract for tools that suspend a durable turn waiting for user input or an
 * asynchronous external job callback (RFC-033 §3.1).
 *
 * <p>{@link #prepare(ToolContext, Map)} MUST be pure (no external side effects) and return an
 * immutable {@link InteractionPlan} matching {@link #kind()} and {@link #adapterId()}.
 * Direct mode and disabled runtimes exclude {@code InteractionTool} instances from tool catalogs
 * and reject guessed invocations.</p>
 */
public interface InteractionTool extends AgentTool {

    /** Fixed interaction kind declared at tool registration time. */
    InteractionKind kind();

    /** Required non-blank adapter binding for {@link InteractionKind#EXTERNAL} tools; {@code null} for {@link InteractionKind#USER}. */
    default String adapterId() {
        return null;
    }

    /** Pure preparation step producing an immutable {@link InteractionPlan} without external side effects. */
    InteractionPlan prepare(ToolContext context, Map<String, Object> effectiveArgs);

    @Override
    default ToolExecutionMode executionMode() {
        return ToolExecutionMode.SEQUENTIAL;
    }

    @Override
    default boolean readOnly() {
        return false;
    }

    @Override
    default ToolRecoveryPolicy recoveryPolicy() {
        return kind() == InteractionKind.EXTERNAL
                ? ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION
                : ToolRecoveryPolicy.AUTO_RETRY;
    }

    @Override
    default ToolResult execute(ToolContext context, Map<String, Object> args) {
        String name = spec() != null ? spec().name() : getClass().getSimpleName();
        throw new UnsupportedOperationException(
                "InteractionTool '" + name + "' requires Durable Turn Runtime with interactions enabled");
    }
}
