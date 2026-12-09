package dev.openhusky.core.subagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Compact companion toolkit for managing background subagents (RFC-018 §3.2):
 * <ul>
 *   <li>{@code send_subagent} — send a follow-up message to an existing subagent task (sync or async via {@code wait_seconds})</li>
 *   <li>{@code list_subagents} — list tasks owned by the current parent session</li>
 *   <li>{@code get_subagent_result} — retrieve full status/output for a specific task (essential for {@code quiet} mode)</li>
 *   <li>{@code stop_subagent} — cancel a running background subagent locally or cross-pod</li>
 * </ul>
 */
public final class SubagentControlToolkit {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private SubagentControlToolkit() {}

    public static List<AgentTool> tools(BackgroundSubagentManager manager) {
        Objects.requireNonNull(manager, "manager");
        return tools(() -> manager);
    }

    /**
     * Creates subagent control tools resolving {@link BackgroundSubagentManager} lazily on
     * invocation, avoiding circular construction graphs when
     * {@link dev.openhusky.core.runtime.AgentRuntime} is built before
     * {@link BackgroundSubagentManager}.
     */
    public static List<AgentTool> tools(Supplier<BackgroundSubagentManager> managerSupplier) {
        Objects.requireNonNull(managerSupplier, "managerSupplier");
        return List.of(
                new SendSubagentTool(managerSupplier),
                new ListSubagentsTool(managerSupplier),
                new GetSubagentResultTool(managerSupplier),
                new StopSubagentTool(managerSupplier)
        );
    }

    private static BackgroundSubagentManager requireManager(Supplier<BackgroundSubagentManager> supplier) {
        BackgroundSubagentManager manager = supplier.get();
        if (manager == null) {
            throw new IllegalStateException("BackgroundSubagentManager is not available");
        }
        return manager;
    }

    private static final class SendSubagentTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<BackgroundSubagentManager> managerSupplier;

        private SendSubagentTool(Supplier<BackgroundSubagentManager> managerSupplier) {
            this.managerSupplier = managerSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("task_id")
                    .put("type", "string")
                    .put("description", "The taskId of the background subagent to continue.");
            props.putObject("message")
                    .put("type", "string")
                    .put("description", "Follow-up instruction or question for the subagent.");
            props.putObject("wait_seconds")
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("description", "Seconds to wait synchronously (0 = immediate background async; >0 = wait up to N seconds before transitioning to background). Default 0.");
            root.putArray("required").add("task_id").add("message");
            return new ToolSpec(
                    "send_subagent",
                    "Send a follow-up message to an existing background subagent conversation.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            if (arguments == null) {
                return ToolResult.error("Missing required arguments: task_id, message");
            }
            String taskId = readString(arguments.get("task_id"));
            String message = readString(arguments.get("message"));
            int waitSeconds = readInt(arguments.get("wait_seconds"), 0);
            return requireManager(managerSupplier).sendToTask(
                    context.sessionId(), context.principal(), taskId, message, waitSeconds, context.abortSignal());
        }
    }

    private static final class ListSubagentsTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<BackgroundSubagentManager> managerSupplier;

        private ListSubagentsTool(Supplier<BackgroundSubagentManager> managerSupplier) {
            this.managerSupplier = managerSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            root.putObject("properties");
            return new ToolSpec(
                    "list_subagents",
                    "List background subagent tasks owned by the current session.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            List<BackgroundTaskRecord> tasks = requireManager(managerSupplier)
                    .listTasks(context.sessionId(), context.principal());
            List<Map<String, Object>> items = new ArrayList<>(tasks.size());
            for (BackgroundTaskRecord task : tasks) {
                items.add(summarizeTask(task, false));
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("count", items.size());
            payload.put("tasks", items);
            return ToolResult.okWithDetails(toJson(payload), payload);
        }
    }

    private static final class GetSubagentResultTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<BackgroundSubagentManager> managerSupplier;

        private GetSubagentResultTool(Supplier<BackgroundSubagentManager> managerSupplier) {
            this.managerSupplier = managerSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("task_id")
                    .put("type", "string")
                    .put("description", "The taskId of the background subagent whose result to retrieve.");
            root.putArray("required").add("task_id");
            return new ToolSpec(
                    "get_subagent_result",
                    "Retrieve the current status and full output of a background subagent task.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String taskId = arguments != null ? readString(arguments.get("task_id")) : null;
            if (taskId == null) {
                return ToolResult.error("Missing required argument: task_id");
            }
            Optional<BackgroundTaskRecord> found = requireManager(managerSupplier)
                    .getTask(context.sessionId(), context.principal(), taskId);
            if (found.isEmpty()) {
                return ToolResult.error("Unknown or unauthorized subagent task_id: " + taskId);
            }
            Map<String, Object> payload = summarizeTask(found.get(), true);
            return ToolResult.okWithDetails(toJson(payload), payload);
        }
    }

    private static final class StopSubagentTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<BackgroundSubagentManager> managerSupplier;

        private StopSubagentTool(Supplier<BackgroundSubagentManager> managerSupplier) {
            this.managerSupplier = managerSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("task_id")
                    .put("type", "string")
                    .put("description", "The taskId of the running background subagent to cancel.");
            props.putObject("reason")
                    .put("type", "string")
                    .put("description", "Optional reason for stopping the subagent.");
            root.putArray("required").add("task_id");
            return new ToolSpec(
                    "stop_subagent",
                    "Stop/cancel a running background subagent task.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            String taskId = arguments != null ? readString(arguments.get("task_id")) : null;
            if (taskId == null) {
                return ToolResult.error("Missing required argument: task_id");
            }
            String reason = readString(arguments.get("reason"));
            boolean stopped = requireManager(managerSupplier)
                    .stopTask(context.sessionId(), context.principal(), taskId, reason);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("taskId", taskId);
            payload.put("stopped", stopped);
            if (!stopped) {
                return ToolResult.error("Subagent task '" + taskId + "' was not found, not running, or not owned by this session", payload);
            }
            return ToolResult.okWithDetails(toJson(payload), payload);
        }
    }

    private static Map<String, Object> summarizeTask(BackgroundTaskRecord task, boolean includeFullOutput) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskId", task.taskId());
        map.put("childSessionId", task.childSessionId());
        map.put("subagentName", task.subagentName());
        map.put("status", task.status().name());
        map.put("deliveryMode", task.deliveryMode().name());
        map.put("parentClosePolicy", task.parentClosePolicy().name());
        map.put("createdAt", task.createdAt().toString());
        if (task.completedAt() != null) {
            map.put("completedAt", task.completedAt().toString());
        }
        if (includeFullOutput) {
            if (task.resultText() != null) {
                map.put("result", task.resultText());
            }
            if (task.errorMessage() != null) {
                map.put("error", task.errorMessage());
            }
            if (!task.details().isEmpty()) {
                map.put("details", task.details());
            }
        } else if (task.errorMessage() != null) {
            map.put("error", task.errorMessage());
        }
        return map;
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return String.valueOf(obj);
        }
    }

    private static String readString(Object val) {
        if (val instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    private static int readInt(Object val, int defaultValue) {
        if (val instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Math.max(0, Integer.parseInt(s.trim()));
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }
}
