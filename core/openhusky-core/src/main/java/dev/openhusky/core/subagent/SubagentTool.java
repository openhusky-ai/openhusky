package dev.openhusky.core.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionStore;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Agent-as-Tool primitive enabling hierarchical multi-agent delegation with linked {@link AbortSignal}
 * cancellation, session lineage ({@code parentSessionId}), optional history inheritance,
 * {@code readOnly()} propagation, {@code session_id} resume, and {@code maxDelegationDepth}
 * recursion protection.
 */
public final class SubagentTool implements AgentTool {

    public static final String ATTR_DELEGATION_DEPTH = "delegationDepth";
    public static final String META_SESSION_KIND = "sessionKind";
    public static final String SESSION_KIND_SUBAGENT = "subagent";
    public static final String META_SUBAGENT_TOOL = "subagentTool";

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ObjectNode INPUT_SCHEMA = buildInputSchema();

    /**
     * Returns {@code true} if {@code header} represents an internal child session spawned by {@link SubagentTool}
     * (either via explicit {@link #META_SESSION_KIND} metadata or the legacy {@code <parent>-sub-<id>} convention).
     */
    public static boolean isSubagentSession(SessionHeader header) {
        if (header == null) {
            return false;
        }
        if (SESSION_KIND_SUBAGENT.equals(header.metadata().get(META_SESSION_KIND))) {
            return true;
        }
        return isLegacySubagentSessionId(header.id(), header.parentSessionId());
    }

    /**
     * Fast check matching legacy subagent child session IDs ({@code <parentSessionId>-sub-<hex>}).
     */
    public static boolean isLegacySubagentSessionId(String sessionId, String parentSessionId) {
        return sessionId != null
                && parentSessionId != null
                && !parentSessionId.isBlank()
                && sessionId.startsWith(parentSessionId + "-sub-");
    }

    private final ToolSpec spec;
    private final AgentRuntime childRuntime;
    private final boolean inheritHistory;
    private final int maxDelegationDepth;
    private final Duration timeout;
    private final boolean readOnly;

    private SubagentTool(Builder builder) {
        this.spec = new ToolSpec(builder.name, builder.description, INPUT_SCHEMA);
        this.childRuntime = builder.childRuntime;
        this.inheritHistory = builder.inheritHistory;
        this.maxDelegationDepth = builder.maxDelegationDepth;
        this.timeout = builder.timeout;
        this.readOnly = resolveReadOnly(builder.childRuntime, builder.readOnly);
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
    public boolean readOnly() {
        return readOnly;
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

        Object sessionIdObj = arguments != null ? arguments.get("session_id") : null;
        String requestedSessionId = sessionIdObj instanceof String s && !s.isBlank() ? s.trim() : null;

        SessionStore store = childRuntime.sessionStore();
        final String childSessionId;
        if (requestedSessionId != null) {
            Optional<SessionHeader> existing;
            try {
                SessionHeader.requireSafeSessionId(requestedSessionId);
                existing = store.getHeader(requestedSessionId);
            } catch (RuntimeException ex) {
                return ToolResult.error("Unknown subagent session_id: " + requestedSessionId);
            }
            if (existing.isEmpty()) {
                return ToolResult.error("Unknown subagent session_id: " + requestedSessionId);
            }
            SessionHeader header = existing.get();
            if (!Objects.equals(header.tenantId(), context.principal().tenantId())) {
                return ToolResult.error("Subagent session_id '" + requestedSessionId + "' belongs to a different tenant");
            }
            if (!Objects.equals(header.principalId(), context.principal().id())) {
                return ToolResult.error("Subagent session_id '" + requestedSessionId + "' belongs to a different principal");
            }
            if (!Objects.equals(header.parentSessionId(), context.sessionId())) {
                return ToolResult.error("Subagent session_id '" + requestedSessionId + "' belongs to a different parent session");
            }
            childSessionId = requestedSessionId;
        } else {
            childSessionId = context.sessionId() + "-sub-" + UUID.randomUUID().toString().substring(0, 8);
            SessionHeader childHeader = SessionHeader.builder(childSessionId)
                    .tenantId(context.principal().tenantId())
                    .principalId(context.principal().id())
                    .parentSessionId(context.sessionId())
                    .metadata(Map.of(
                            META_SESSION_KIND, SESSION_KIND_SUBAGENT,
                            META_SUBAGENT_TOOL, spec.name()
                    ))
                    .build();

            if (inheritHistory && store.getHeader(context.sessionId()).isPresent()) {
                store.fork(context.sessionId(), null, childHeader);
            } else {
                store.create(childHeader);
            }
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
            details.put("resumed", requestedSessionId != null);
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
            String finalText = result.finalText();
            String output = finalText.isBlank()
                    ? "[childSessionId=" + childSessionId + "]"
                    : finalText + "\n[childSessionId=" + childSessionId + "]";
            return ToolResult.okWithDetails(output, details);
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (Exception ex) {
            return ToolResult.error("Subagent '" + spec.name() + "' failed: " + ex.getMessage(),
                    Map.of("childSessionId", childSessionId));
        }
    }

    private static boolean resolveReadOnly(AgentRuntime childRuntime, Boolean explicitReadOnly) {
        if (explicitReadOnly != null) {
            return explicitReadOnly;
        }
        PermissionPolicy policy = childRuntime.permissionPolicy();
        for (AgentTool tool : childRuntime.tools().values()) {
            if (policy.evaluate(tool) != PermissionPolicy.Decision.DENY && !tool.readOnly()) {
                return false;
            }
        }
        return true;
    }

    private static ObjectNode buildInputSchema() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("task")
                .put("type", "string")
                .put("description", "Clear, self-contained task description for the subagent.");
        props.putObject("session_id")
                .put("type", "string")
                .put("description", "Optional childSessionId returned by a previous call to resume the same subagent conversation instead of starting fresh.");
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
        private Boolean readOnly;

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

        public Builder readOnly(boolean readOnly) {
            this.readOnly = readOnly;
            return this;
        }

        public SubagentTool build() {
            return new SubagentTool(this);
        }
    }
}
