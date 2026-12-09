package dev.openhusky.core.tool;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Dynamic tool provider SPI invoked at the start of each LLM step (and on HITL approval resume)
 * to supply tenant-, state-, or session-dependent {@link AgentTool}s.
 *
 * <p>Implementations MUST be thread-safe and non-blocking (prefer serving a volatile snapshot
 * refreshed asynchronously in the background rather than performing blocking I/O on the step hot path).</p>
 */
@FunctionalInterface
public interface ToolProvider {

    /**
     * Resolves dynamic tools for the upcoming LLM step (or HITL approval resume).
     *
     * @param context step-entry resolution context containing session ID, principal, model, frozen state, and run attributes
     * @return list of dynamic tools to merge into the step's frozen catalog (may be empty or {@code null})
     */
    List<AgentTool> resolve(ToolResolutionContext context);

    static ToolProvider empty() {
        return ignored -> List.of();
    }

    static ToolProvider of(AgentTool... tools) {
        if (tools == null || tools.length == 0) {
            return empty();
        }
        List<AgentTool> copy = new ArrayList<>(tools.length);
        for (AgentTool tool : tools) {
            copy.add(Objects.requireNonNull(tool, "tool"));
        }
        List<AgentTool> immutable = List.copyOf(copy);
        return ignored -> immutable;
    }

    static ToolProvider of(Collection<? extends AgentTool> tools) {
        if (tools == null || tools.isEmpty()) {
            return empty();
        }
        List<AgentTool> copy = new ArrayList<>(tools.size());
        for (AgentTool tool : tools) {
            copy.add(Objects.requireNonNull(tool, "tool"));
        }
        List<AgentTool> immutable = List.copyOf(copy);
        return ignored -> immutable;
    }
}
