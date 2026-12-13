package dev.openhusky.core.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Compact toolkit exposing durable scheduled wakeup primitives to an agent (RFC-019 §6.2):
 * <ul>
 *   <li>{@code schedule_wakeup} — one-shot delayed or timestamped wakeup with optional early-cancel {@link TimerCondition}</li>
 *   <li>{@code schedule_recurring} — bounded interval or 5-field cron schedule with anti-runaway caps</li>
 *   <li>{@code manage_schedules} — list or cancel schedules owned by the current session</li>
 * </ul>
 */
public final class ScheduleToolkit {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private ScheduleToolkit() {}

    public static List<AgentTool> tools(ScheduleDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        return tools(() -> dispatcher);
    }

    /**
     * Creates schedule tools resolving {@link ScheduleDispatcher} lazily on invocation,
     * avoiding circular construction graphs when {@link dev.openhusky.core.runtime.AgentRuntime}
     * is built before {@link ScheduleDispatcher}.
     */
    public static List<AgentTool> tools(Supplier<ScheduleDispatcher> dispatcherSupplier) {
        Objects.requireNonNull(dispatcherSupplier, "dispatcherSupplier");
        return List.of(
                new ScheduleWakeupTool(dispatcherSupplier),
                new ScheduleRecurringTool(dispatcherSupplier),
                new ManageSchedulesTool(dispatcherSupplier)
        );
    }

    private static ScheduleDispatcher requireDispatcher(Supplier<ScheduleDispatcher> supplier) {
        ScheduleDispatcher dispatcher = supplier.get();
        if (dispatcher == null) {
            throw new IllegalStateException("ScheduleDispatcher is not available");
        }
        return dispatcher;
    }

    private static final class ScheduleWakeupTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<ScheduleDispatcher> dispatcherSupplier;

        private ScheduleWakeupTool(Supplier<ScheduleDispatcher> dispatcherSupplier) {
            this.dispatcherSupplier = dispatcherSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("delay_seconds")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("description", "Delay in seconds from now before firing (mutually exclusive with run_at). Tip: 60-240s delays stay within typical 5-minute prompt-cache windows.");
            props.putObject("run_at")
                    .put("type", "string")
                    .put("description", "ISO-8601 timestamp (e.g. 2026-05-01T09:00:00Z) when the wakeup should fire (mutually exclusive with delay_seconds).");
            props.putObject("prompt")
                    .put("type", "string")
                    .put("description", "Instruction or reminder message injected when the wakeup fires.");
            props.putObject("cancel_on_task_id")
                    .put("type", "string")
                    .put("description", "Optional background subagent taskId: automatically cancel this timer if that task completes first.");
            props.putObject("cancel_on_any_notification")
                    .put("type", "boolean")
                    .put("description", "If true, automatically cancel this timer if any other notification/subagent report arrives first.");
            ObjectNode delivery = props.putObject("delivery_mode");
            delivery.put("type", "string");
            ArrayNode enumVals = delivery.putArray("enum");
            enumVals.add("wakeup").add("quiet");
            delivery.put("description", "Whether to wake an idle session ('wakeup', default) or queue silently ('quiet').");
            ObjectNode overlap = props.putObject("overlap_policy");
            overlap.put("type", "string");
            overlap.putArray("enum").add("inject_at_step").add("skip_if_busy");
            overlap.put("description", "Behavior when session is busy or suspended at fire time ('inject_at_step' default, or 'skip_if_busy').");
            props.putObject("discard_on_abort")
                    .put("type", "boolean")
                    .put("description", "If true, cancel this timer automatically if the user aborts the current turn (default false so durable reminders survive).");
            props.putObject("dedup_key")
                    .put("type", "string")
                    .put("description", "Optional idempotency key within the session to prevent duplicate active schedules.");
            root.putArray("required").add("prompt");
            return new ToolSpec(
                    "schedule_wakeup",
                    "Schedule a durable one-shot wakeup timer (by delay_seconds or ISO-8601 run_at) without blocking threads. Tip: 60-240s delays stay within typical 5-minute prompt-cache windows. Supports early cancellation if a subagent or notification arrives first.",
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
                return ToolResult.error("Missing required argument: prompt");
            }
            String prompt = readString(arguments.get("prompt"));
            if (prompt == null) {
                return ToolResult.error("Missing required argument: prompt");
            }
            Long delaySeconds = readLong(arguments.get("delay_seconds"));
            String runAtStr = readString(arguments.get("run_at"));
            if ((delaySeconds == null) == (runAtStr == null)) {
                return ToolResult.error("Specify exactly one of 'delay_seconds' or 'run_at'");
            }
            String cancelOnTaskId = readString(arguments.get("cancel_on_task_id"));
            boolean cancelOnAny = readBoolean(arguments.get("cancel_on_any_notification"));
            if (cancelOnTaskId != null && cancelOnAny) {
                return ToolResult.error("Specify at most one of 'cancel_on_task_id' or 'cancel_on_any_notification'");
            }
            TimerCondition condition;
            if (cancelOnTaskId != null) {
                condition = TimerCondition.onTaskCompleted(cancelOnTaskId);
            } else if (cancelOnAny) {
                condition = TimerCondition.onAnyInject();
            } else {
                condition = TimerCondition.none();
            }
            ScheduleDeliveryMode deliveryMode;
            OverlapPolicy overlapPolicy;
            try {
                deliveryMode = ScheduleDeliveryMode.parse(readString(arguments.get("delivery_mode")), ScheduleDeliveryMode.WAKEUP);
                overlapPolicy = OverlapPolicy.parse(readString(arguments.get("overlap_policy")), OverlapPolicy.INJECT_AT_STEP);
            } catch (IllegalArgumentException ex) {
                return ToolResult.error(DurableErrorSanitizer.toolFailureMessage(ex));
            }
            boolean discardOnAbort = readBoolean(arguments.get("discard_on_abort"));
            String dedupKey = readString(arguments.get("dedup_key"));

            ScheduleDispatcher dispatcher = requireDispatcher(dispatcherSupplier);
            Duration minDelay = dispatcher.minInterval();
            Duration maxHorizon = dispatcher.maxFutureHorizon();
            Instant now = dispatcher.clock().instant();

            try {
                ScheduleRecord record;
                if (delaySeconds != null) {
                    Duration delay = Duration.ofSeconds(delaySeconds);
                    if (delay.compareTo(minDelay) < 0) {
                        return ToolResult.error(
                                "delay_seconds (" + delaySeconds + "s) is below minimum allowed delay of "
                                        + minDelay.toSeconds() + "s");
                    }
                    if (delay.compareTo(maxHorizon) > 0) {
                        return ToolResult.error(
                                "delay_seconds (" + delaySeconds + "s) exceeds maximum allowed horizon of "
                                        + maxHorizon.toSeconds() + "s");
                    }
                    record = dispatcher.scheduleOnceDelay(
                            context.sessionId(), context.principal(), delay,
                            prompt, condition, deliveryMode, overlapPolicy, discardOnAbort, dedupKey, Map.of());
                } else {
                    Instant runAt;
                    try {
                        runAt = Instant.parse(runAtStr);
                    } catch (DateTimeParseException ex) {
                        return ToolResult.error("Invalid ISO-8601 run_at timestamp: " + runAtStr);
                    }
                    Duration delay = Duration.between(now, runAt);
                    if (delay.compareTo(minDelay) < 0) {
                        return ToolResult.error(
                                "run_at (" + runAtStr + ") is sooner than minimum allowed delay of "
                                        + minDelay.toSeconds() + "s");
                    }
                    if (delay.compareTo(maxHorizon) > 0) {
                        return ToolResult.error(
                                "run_at (" + runAtStr + ") exceeds maximum allowed future horizon of "
                                        + maxHorizon.toSeconds() + "s");
                    }
                    record = dispatcher.scheduleOnceAt(
                            context.sessionId(), context.principal(), runAt,
                            prompt, condition, deliveryMode, overlapPolicy, discardOnAbort, dedupKey, Map.of());
                }
                Map<String, Object> summary = summarize(record);
                if (record.status() == ScheduleStatus.CANCELLED) {
                    summary.put("alreadySatisfied", Boolean.TRUE);
                }
                return ToolResult.okWithDetails(toJson(summary), summary);
            } catch (RuntimeException ex) {
                return ToolResult.error("Failed to schedule wakeup: " + DurableErrorSanitizer.toolFailureMessage(ex));
            }
        }
    }

    private static final class ScheduleRecurringTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<ScheduleDispatcher> dispatcherSupplier;

        private ScheduleRecurringTool(Supplier<ScheduleDispatcher> dispatcherSupplier) {
            this.dispatcherSupplier = dispatcherSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("interval_seconds")
                    .put("type", "integer")
                    .put("minimum", 10)
                    .put("description", "Fixed interval in seconds between firings (mutually exclusive with cron).");
            props.putObject("cron")
                    .put("type", "string")
                    .put("description", "Standard 5-field cron expression (minute hour dayOfMonth month dayOfWeek; mutually exclusive with interval_seconds).");
            props.putObject("timezone")
                    .put("type", "string")
                    .put("description", "IANA timezone ID for cron evaluation (default 'UTC').");
            props.putObject("prompt")
                    .put("type", "string")
                    .put("description", "Instruction or check prompt injected on each firing.");
            props.putObject("max_fires")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("description", "Maximum number of firings before automatic completion.");
            props.putObject("ttl_hours")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("description", "Maximum lifetime in hours before automatic expiration.");
            ObjectNode delivery = props.putObject("delivery_mode");
            delivery.put("type", "string");
            ArrayNode enumVals = delivery.putArray("enum");
            enumVals.add("wakeup").add("quiet");
            delivery.put("description", "Whether to wake an idle session ('wakeup', default) or queue silently ('quiet').");
            ObjectNode overlap = props.putObject("overlap_policy");
            overlap.put("type", "string");
            overlap.putArray("enum").add("skip_if_busy").add("inject_at_step");
            overlap.put("description", "Behavior when session is busy or suspended at fire time ('skip_if_busy' default, or 'inject_at_step').");
            props.putObject("quiet_on_no_action")
                    .put("type", "boolean")
                    .put("description", "If true, suppress outbound alerts when the wakeup turn concludes with NO_ACTION or HEARTBEAT_OK.");
            props.putObject("discard_on_abort")
                    .put("type", "boolean")
                    .put("description", "If true, cancel this schedule if the user aborts a turn (default false).");
            props.putObject("dedup_key")
                    .put("type", "string")
                    .put("description", "Optional idempotency key within the session.");
            root.putArray("required").add("prompt");
            return new ToolSpec(
                    "schedule_recurring",
                    "Schedule a bounded recurring wakeup (by interval_seconds or 5-field cron) with automatic max_fires, TTL, and overlap_policy guardrails.",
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
                return ToolResult.error("Missing required argument: prompt");
            }
            String prompt = readString(arguments.get("prompt"));
            if (prompt == null) {
                return ToolResult.error("Missing required argument: prompt");
            }
            Long intervalSeconds = readLong(arguments.get("interval_seconds"));
            String cron = readString(arguments.get("cron"));
            if ((intervalSeconds == null) == (cron == null)) {
                return ToolResult.error("Specify exactly one of 'interval_seconds' or 'cron'");
            }
            Integer maxFires = readInt(arguments.get("max_fires"));
            Long ttlHours = readLong(arguments.get("ttl_hours"));
            Duration ttl = (ttlHours != null && ttlHours > 0L) ? Duration.ofHours(ttlHours) : null;
            String dedupKey = readString(arguments.get("dedup_key"));
            ScheduleDeliveryMode deliveryMode;
            OverlapPolicy overlapPolicy;
            try {
                deliveryMode = ScheduleDeliveryMode.parse(readString(arguments.get("delivery_mode")), ScheduleDeliveryMode.WAKEUP);
                overlapPolicy = OverlapPolicy.parse(readString(arguments.get("overlap_policy")), OverlapPolicy.SKIP_IF_BUSY);
            } catch (IllegalArgumentException ex) {
                return ToolResult.error(DurableErrorSanitizer.toolFailureMessage(ex));
            }
            boolean quietOnNoAction = readBoolean(arguments.get("quiet_on_no_action"));
            boolean discardOnAbort = readBoolean(arguments.get("discard_on_abort"));

            try {
                ScheduleDispatcher dispatcher = requireDispatcher(dispatcherSupplier);
                ScheduleRecord record;
                if (intervalSeconds != null) {
                    record = dispatcher.scheduleInterval(
                            context.sessionId(), context.principal(), Duration.ofSeconds(intervalSeconds),
                            prompt, maxFires, ttl, null, deliveryMode, overlapPolicy, quietOnNoAction,
                            discardOnAbort, dedupKey, Map.of());
                } else {
                    String tzStr = readString(arguments.get("timezone"));
                    ZoneId zone = tzStr != null ? ZoneId.of(tzStr) : ZoneId.of("UTC");
                    record = dispatcher.scheduleCron(
                            context.sessionId(), context.principal(), cron, zone,
                            prompt, maxFires, ttl, null, deliveryMode, overlapPolicy, quietOnNoAction,
                            discardOnAbort, dedupKey, Map.of());
                }
                Map<String, Object> summary = summarize(record);
                return ToolResult.okWithDetails(toJson(summary), summary);
            } catch (RuntimeException ex) {
                return ToolResult.error("Failed to schedule recurring wakeup: " + DurableErrorSanitizer.toolFailureMessage(ex));
            }
        }
    }

    private static final class ManageSchedulesTool implements AgentTool {
        private static final ToolSpec SPEC = buildSpec();
        private final Supplier<ScheduleDispatcher> dispatcherSupplier;

        private ManageSchedulesTool(Supplier<ScheduleDispatcher> dispatcherSupplier) {
            this.dispatcherSupplier = dispatcherSupplier;
        }

        private static ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            ObjectNode action = props.putObject("action");
            action.put("type", "string");
            action.putArray("enum").add("list").add("cancel");
            action.put("description", "Action to perform: 'list' schedules or 'cancel' a schedule.");
            props.putObject("schedule_id")
                    .put("type", "string")
                    .put("description", "Schedule ID to cancel (required when action is 'cancel').");
            props.putObject("active_only")
                    .put("type", "boolean")
                    .put("description", "For 'list': return only ACTIVE schedules (default true).");
            root.putArray("required").add("action");
            return new ToolSpec(
                    "manage_schedules",
                    "List or cancel durable scheduled wakeups owned by the current session.",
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
            String action = arguments != null ? readString(arguments.get("action")) : null;
            if (action == null) {
                return ToolResult.error("Missing required argument: action");
            }
            String normalized = action.toLowerCase(Locale.ROOT);
            ScheduleDispatcher dispatcher = requireDispatcher(dispatcherSupplier);
            if ("list".equals(normalized)) {
                Object activeOnlyObj = arguments.get("active_only");
                boolean activeOnly = activeOnlyObj == null || readBoolean(activeOnlyObj);
                List<ScheduleRecord> records = dispatcher.listSchedules(
                        context.sessionId(), context.principal(), activeOnly);
                List<Map<String, Object>> items = new ArrayList<>(records.size());
                for (ScheduleRecord record : records) {
                    items.add(summarize(record));
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("count", items.size());
                payload.put("schedules", items);
                return ToolResult.okWithDetails(toJson(payload), payload);
            }
            if ("cancel".equals(normalized)) {
                String scheduleId = readString(arguments.get("schedule_id"));
                if (scheduleId == null) {
                    return ToolResult.error("Missing required argument 'schedule_id' for cancel action");
                }
                boolean cancelled = dispatcher.cancelSchedule(context.sessionId(), context.principal(), scheduleId);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("scheduleId", scheduleId);
                payload.put("cancelled", cancelled);
                if (!cancelled) {
                    return ToolResult.error("Schedule '" + scheduleId + "' was not found, not active, or not owned by this session", payload);
                }
                return ToolResult.okWithDetails(toJson(payload), payload);
            }
            return ToolResult.error("Unsupported action: '" + action + "' (expected 'list' or 'cancel')");
        }
    }

    private static Map<String, Object> summarize(ScheduleRecord record) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("scheduleId", record.scheduleId());
        map.put("kind", record.kind().name());
        map.put("status", record.status().name());
        map.put("deliveryMode", record.deliveryMode().name());
        map.put("overlapPolicy", record.overlapPolicy().name());
        map.put("quietOnNoAction", record.quietOnNoAction());
        map.put("discardOnAbort", record.discardOnAbort());
        if (record.nextRunAt() != null) {
            map.put("nextRunAt", record.nextRunAt().toString());
        }
        if (record.cronExpression() != null) {
            map.put("cron", record.cronExpression());
            map.put("timezone", record.timezone());
        }
        if (record.intervalSeconds() != null) {
            map.put("intervalSeconds", record.intervalSeconds());
        }
        if (!TimerCondition.TYPE_NONE.equals(record.cancelConditionType())) {
            map.put("cancelCondition", record.cancelConditionType());
            if (record.cancelConditionTarget() != null) {
                map.put("cancelConditionTarget", record.cancelConditionTarget());
            }
        }
        map.put("fireCount", record.fireCount());
        map.put("maxFires", record.maxFires());
        if (record.expiresAt() != null) {
            map.put("expiresAt", record.expiresAt().toString());
        }
        if (record.lastError() != null) {
            map.put("lastError", record.lastError());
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

    private static Long readLong(Object val) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer readInt(Object val) {
        Long l = readLong(val);
        return l == null ? null : l.intValue();
    }

    private static boolean readBoolean(Object val) {
        if (val instanceof Boolean b) {
            return b;
        }
        if (val instanceof String s) {
            return Boolean.parseBoolean(s.trim());
        }
        return false;
    }
}
