package io.github.huskyruntime.core.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.SessionHeader;
import io.github.huskyruntime.session.SessionStore;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Agent-as-Tool primitive enabling hierarchical multi-agent delegation with linked {@link AbortSignal}
 * cancellation, session lineage ({@code parentSessionId}), optional history inheritance, and
 * {@code maxDelegationDepth} recursion protection.
 */
public final class SubagentTool implements AgentTool {

    public static final String ATTR_DELEGATION_DEPTH = "delegationDepth";

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ObjectNode INPUT_SCHEMA = buildInputSchema();

    private final ToolSpec spec;
    private final AgentRuntime childRuntime;
    private final boolean inheritHistory;
    private final int maxDelegationDepth;
    private final Duration timeout;

    private SubagentTool(Builder builder) {
        this.spec = new ToolSpec(builder.name, builder.description, INPUT_SCHEMA);
        this.childRuntime = builder.childRuntime;
        this.inheritHistory = builder.inheritHistory;
        this.maxDelegationDepth = builder.maxDelegationDepth;
        this.timeout = builder.timeout;
    }

    public static Builder builder(String name, String description, AgentRuntime childRuntime) {
        return new Builder(name, description, childRuntime);
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public ToolExecutionMode executionMode() {
        return ToolExecutionMode.PARALLEL_SAFE;
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        int depth = 0;
        Object depthObj = context.attributes().get(ATTR_DELEGATION_DEPTH);
        if (depthObj instanceof Number num) {
            depth = num.intValue();
        }
        if (depth >= maxDelegationDepth) {
            return ToolResult.error("Maximum subagent delegation depth (" + maxDelegationDepth + ") exceeded");
        }

        Object taskObj = arguments != null ? arguments.get("task") : null;
        String task = taskObj != null ? String.valueOf(taskObj) : "";
        if (task.isBlank()) {
            return ToolResult.error("Missing required argument: task");
        }

        String childSessionId = context.sessionId() + "-sub-" + UUID.randomUUID().toString().substring(0, 8);
        SessionStore store = childRuntime.sessionStore();
        SessionHeader childHeader = SessionHeader.builder(childSessionId)
                .principalId(context.principal().id())
                .parentSessionId(context.sessionId())
                .build();

        if (inheritHistory && store.getHeader(context.sessionId()).isPresent()) {
            store.fork(context.sessionId(), null, childHeader);
        } else {
            store.create(childHeader);
        }

        AgentSession childSession = childRuntime.openSession(childSessionId, context.principal());
        try {
            RunResult result = childSession.promptWithParentSignal(
                    Message.UserMessage.of(task),
                    context.abortSignal(),
                    Map.of(ATTR_DELEGATION_DEPTH, depth + 1),
                    childEvent -> {
                        if (childEvent instanceof AgentEvent.ToolCallStarted tcs) {
                            context.emitProgress("[" + spec.name() + "] calling " + tcs.toolName());
                        } else if (childEvent instanceof AgentEvent.TurnFinished tf) {
                            context.emitProgress("[" + spec.name() + "] finished turn " + tf.turnIndex());
                        }
                    }
            );

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("childSessionId", childSessionId);
            details.put("stepsExecuted", result.stepsExecuted());
            details.put("turnsExecuted", result.turnsExecuted());
            details.put("stopReason", result.stopReason().name());
            details.put("inputTokens", result.totalUsage().inputTokens());
            details.put("outputTokens", result.totalUsage().outputTokens());

            if (result.stopReason() == StopReason.ABORTED) {
                String reason = context.abortSignal().reason();
                throw new AbortSignal.AbortedException(reason != null ? reason : "Subagent aborted");
            }
            if (result.stopReason() == StopReason.ERROR) {
                String errText = result.finalText().isBlank() ? "Subagent ended with ERROR" : result.finalText();
                return ToolResult.error(errText, details);
            }
            return ToolResult.okWithDetails(result.finalText(), details);
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (Exception ex) {
            return ToolResult.error("Subagent '" + spec.name() + "' failed: " + ex.getMessage(),
                    Map.of("childSessionId", childSessionId));
        }
    }

    private static ObjectNode buildInputSchema() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("task")
                .put("type", "string")
                .put("description", "Clear, self-contained task description for the subagent.");
        root.putArray("required").add("task");
        return root;
    }

    public static final class Builder {
        private final String name;
        private final String description;
        private final AgentRuntime childRuntime;
        private boolean inheritHistory = false;
        private int maxDelegationDepth = 3;
        private Duration timeout;

        private Builder(String name, String description, AgentRuntime childRuntime) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Subagent name must not be blank");
            }
            this.name = name.trim();
            this.description = Objects.requireNonNull(description, "description");
            this.childRuntime = Objects.requireNonNull(childRuntime, "childRuntime");
        }

        public Builder inheritHistory(boolean inheritHistory) {
            this.inheritHistory = inheritHistory;
            return this;
        }

        public Builder maxDelegationDepth(int maxDelegationDepth) {
            if (maxDelegationDepth < 1) {
                throw new IllegalArgumentException("maxDelegationDepth must be >= 1");
            }
            this.maxDelegationDepth = maxDelegationDepth;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public SubagentTool build() {
            return new SubagentTool(this);
        }
    }
}
