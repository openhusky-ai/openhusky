package dev.openhusky.core.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight stateful task-planning toolkit backed by {@code StatePatchEntry(namespace = "plan")} (RFC-025).
 *
 * <p>Provides a single sequential {@code update_plan} tool that validates step updates, preserves
 * the plan {@code goal}, increments {@code revision}, and emits durable {@code stateDelta} updates
 * that survive compaction and multi-Pod failover while streaming live AG-UI {@code STATE_DELTA} patches.</p>
 */
public final class PlanToolkit {

    public static final String TOOL_UPDATE_PLAN = "update_plan";
    public static final String STATE_NAMESPACE = "plan";
    public static final int DEFAULT_MAX_STEPS = 32;
    public static final int MAX_STEPS_HARD_CAP = 128;

    private static final int MAX_GOAL_CHARS = 500;
    private static final int MAX_STEP_ID_CHARS = 64;
    private static final int MAX_STEP_TITLE_CHARS = 240;
    private static final int MAX_STEP_NOTE_CHARS = 500;
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    /** Concise prompt guidance instructing the LLM when and how to call {@code update_plan}. */
    public static final String PLANNING_PROMPT_GUIDANCE = """
            For non-trivial multi-step tasks, use `update_plan` to maintain a clear, up-to-date execution plan.
            - Call `update_plan` when starting a complex task, when steps change status (`pending`, `in_progress`, `completed`, `blocked`, `skipped`), or when revising remaining steps.
            - Keep step IDs stable across updates so progress can be tracked cleanly.
            - Skip calling `update_plan` for simple single-turn questions.""";

    /** Ready-to-use {@code SKILL.md} body compatible with {@code protocols/openhusky-skills} (zero module coupling). */
    public static final String PLANNING_SKILL_MARKDOWN = """
            ---
            name: structured-planning
            description: Maintain an explicit step-by-step execution plan using update_plan for multi-step tasks.
            ---

            # Structured Task Planning

            Use `update_plan` whenever a request requires multiple sequential or coordinated tool calls:
            1. Start by defining concise steps with stable `id` values and initial statuses.
            2. Mark active steps as `in_progress` and transition finished steps to `completed`, `blocked`, or `skipped`.
            3. Omit `goal` on follow-up updates unless the overall objective changed.""";

    private final String stateNamespace;
    private final int maxSteps;
    private final boolean singleInProgressStep;
    private final AgentTool updatePlanTool;

    private PlanToolkit(Builder builder) {
        this.stateNamespace = builder.stateNamespace;
        this.maxSteps = builder.maxSteps;
        this.singleInProgressStep = builder.singleInProgressStep;
        this.updatePlanTool = new UpdatePlanTool(stateNamespace, maxSteps, singleInProgressStep);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static List<AgentTool> tools() {
        return DEFAULT_TOOLKIT.getTools();
    }

    public static AgentTool updatePlanTool() {
        return DEFAULT_TOOLKIT.tool();
    }

    public static String guidance() {
        return PLANNING_PROMPT_GUIDANCE;
    }

    private static final PlanToolkit DEFAULT_TOOLKIT = builder().build();

    public String stateNamespace() {
        return stateNamespace;
    }

    public int maxSteps() {
        return maxSteps;
    }

    public boolean singleInProgressStep() {
        return singleInProgressStep;
    }

    public List<AgentTool> getTools() {
        return List.of(updatePlanTool);
    }

    public AgentTool tool() {
        return updatePlanTool;
    }

    public static final class Builder {
        private String stateNamespace = STATE_NAMESPACE;
        private int maxSteps = DEFAULT_MAX_STEPS;
        private boolean singleInProgressStep = false;

        private Builder() {}

        public Builder stateNamespace(String stateNamespace) {
            if (stateNamespace == null || stateNamespace.isBlank()) {
                throw new IllegalArgumentException("stateNamespace must not be blank");
            }
            this.stateNamespace = stateNamespace.trim();
            return this;
        }

        public Builder maxSteps(int maxSteps) {
            if (maxSteps < 1 || maxSteps > MAX_STEPS_HARD_CAP) {
                throw new IllegalArgumentException(
                        "maxSteps must be between 1 and " + MAX_STEPS_HARD_CAP + ", got " + maxSteps);
            }
            this.maxSteps = maxSteps;
            return this;
        }

        public Builder singleInProgressStep(boolean singleInProgressStep) {
            this.singleInProgressStep = singleInProgressStep;
            return this;
        }

        public PlanToolkit build() {
            return new PlanToolkit(this);
        }
    }

    private static final class UpdatePlanTool implements AgentTool {

        private final String namespace;
        private final int maxSteps;
        private final boolean singleInProgressStep;
        private final ToolSpec spec;

        private UpdatePlanTool(String namespace, int maxSteps, boolean singleInProgressStep) {
            this.namespace = namespace;
            this.maxSteps = maxSteps;
            this.singleInProgressStep = singleInProgressStep;
            this.spec = new ToolSpec(
                    TOOL_UPDATE_PLAN,
                    "Create or update the structured task execution plan visible to the user and runtime.",
                    buildInputSchema(maxSteps)
            );
        }

        private static ObjectNode buildInputSchema(int maxSteps) {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");

            ObjectNode goal = props.putObject("goal");
            goal.put("type", "string");
            goal.put("maxLength", MAX_GOAL_CHARS);
            goal.put("description", "Optional high-level task goal; omit on updates to preserve the existing goal.");

            ObjectNode steps = props.putObject("steps");
            steps.put("type", "array");
            steps.put("minItems", 1);
            steps.put("maxItems", maxSteps);

            ObjectNode item = steps.putObject("items");
            item.put("type", "object");
            ObjectNode itemProps = item.putObject("properties");

            ObjectNode id = itemProps.putObject("id");
            id.put("type", "string");
            id.put("maxLength", MAX_STEP_ID_CHARS);

            ObjectNode title = itemProps.putObject("title");
            title.put("type", "string");
            title.put("maxLength", MAX_STEP_TITLE_CHARS);

            ObjectNode status = itemProps.putObject("status");
            status.put("type", "string");
            ArrayNode statusEnum = status.putArray("enum");
            for (PlanStepStatus s : PlanStepStatus.values()) {
                statusEnum.add(s.wireValue());
            }

            ObjectNode note = itemProps.putObject("note");
            note.put("type", "string");
            note.put("maxLength", MAX_STEP_NOTE_CHARS);

            ArrayNode itemReq = item.putArray("required");
            itemReq.add("id");
            itemReq.add("title");
            itemReq.add("status");

            ArrayNode req = root.putArray("required");
            req.add("steps");
            return root;
        }

        @Override
        public ToolSpec spec() {
            return spec;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            if (arguments == null) {
                return ToolResult.error("Missing required 'steps' array.");
            }

            Object rawGoal = arguments.get("goal");
            String goal = null;
            if (rawGoal != null) {
                if (!(rawGoal instanceof String gs)) {
                    return ToolResult.error("Field 'goal' must be a string.");
                }
                String trimmedGoal = gs.trim();
                if (trimmedGoal.length() > MAX_GOAL_CHARS) {
                    return ToolResult.error("Field 'goal' exceeds maximum length of " + MAX_GOAL_CHARS + " characters.");
                }
                if (!trimmedGoal.isEmpty()) {
                    goal = trimmedGoal;
                }
            }
            if (goal == null && context != null) {
                goal = context.stateValue(namespace, "goal", String.class)
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .orElse(null);
            }

            Object rawSteps = arguments.get("steps");
            if (!(rawSteps instanceof List<?> stepList) || stepList.isEmpty()) {
                return ToolResult.error("Field 'steps' must be a non-empty array of plan step objects.");
            }
            if (stepList.size() > maxSteps) {
                return ToolResult.error("Field 'steps' exceeds maximum of " + maxSteps + " steps (got " + stepList.size() + ").");
            }

            List<PlanStep> parsedSteps = new ArrayList<>(stepList.size());
            Set<String> seenIds = new HashSet<>(stepList.size());
            int inProgressCount = 0;

            for (int i = 0; i < stepList.size(); i++) {
                Object entry = stepList.get(i);
                if (!(entry instanceof Map<?, ?> stepMap)) {
                    return ToolResult.error("Step at index " + i + " must be an object with 'id', 'title', and 'status'.");
                }

                Object rawId = stepMap.get("id");
                if (!(rawId instanceof String idStr) || idStr.isBlank()) {
                    return ToolResult.error("Step at index " + i + " requires a non-blank string 'id'.");
                }
                String stepId = idStr.trim();
                if (stepId.length() > MAX_STEP_ID_CHARS) {
                    return ToolResult.error("Step '" + stepId + "' id exceeds maximum length of " + MAX_STEP_ID_CHARS + " characters.");
                }
                if (!seenIds.add(stepId)) {
                    return ToolResult.error("Duplicate step id '" + stepId + "'. Every step must have a unique id.");
                }

                Object rawTitle = stepMap.get("title");
                if (!(rawTitle instanceof String titleStr) || titleStr.isBlank()) {
                    return ToolResult.error("Step '" + stepId + "' requires a non-blank string 'title'.");
                }
                String stepTitle = titleStr.trim();
                if (stepTitle.length() > MAX_STEP_TITLE_CHARS) {
                    return ToolResult.error("Step '" + stepId + "' title exceeds maximum length of " + MAX_STEP_TITLE_CHARS + " characters.");
                }

                Object rawStatus = stepMap.get("status");
                if (!(rawStatus instanceof String statusStr)) {
                    return ToolResult.error("Step '" + stepId + "' requires a valid string 'status'.");
                }
                PlanStepStatus stepStatus = PlanStepStatus.fromWireValue(statusStr).orElse(null);
                if (stepStatus == null) {
                    return ToolResult.error("Step '" + stepId + "' has invalid status '" + statusStr
                            + "'. Expected one of: pending, in_progress, completed, blocked, skipped.");
                }
                if (stepStatus == PlanStepStatus.IN_PROGRESS) {
                    inProgressCount++;
                }

                String note = null;
                Object rawNote = stepMap.get("note");
                if (rawNote != null) {
                    if (!(rawNote instanceof String noteStr)) {
                        return ToolResult.error("Step '" + stepId + "' field 'note' must be a string.");
                    }
                    String trimmedNote = noteStr.trim();
                    if (trimmedNote.length() > MAX_STEP_NOTE_CHARS) {
                        return ToolResult.error("Step '" + stepId + "' note exceeds maximum length of "
                                + MAX_STEP_NOTE_CHARS + " characters.");
                    }
                    if (!trimmedNote.isEmpty()) {
                        note = trimmedNote;
                    }
                }

                parsedSteps.add(new PlanStep(stepId, stepTitle, stepStatus, note));
            }

            if (singleInProgressStep && inProgressCount > 1) {
                return ToolResult.error("Only one step may have status 'in_progress' at a time (found "
                        + inProgressCount + ").");
            }

            int priorRevision = context != null
                    ? context.stateValue(namespace, "revision", Number.class)
                            .map(Number::intValue)
                            .orElse(0)
                    : 0;
            int nextRevision = Math.max(0, priorRevision) + 1;

            List<Map<String, Object>> wireSteps = new ArrayList<>(parsedSteps.size());
            int pending = 0;
            int completed = 0;
            int blocked = 0;
            int skipped = 0;
            for (PlanStep step : parsedSteps) {
                wireSteps.add(step.toMap());
                switch (step.status()) {
                    case PENDING -> pending++;
                    case IN_PROGRESS -> { /* already counted in inProgressCount */ }
                    case COMPLETED -> completed++;
                    case BLOCKED -> blocked++;
                    case SKIPPED -> skipped++;
                }
            }

            Map<String, Object> summary = new LinkedHashMap<>(6);
            summary.put("total", parsedSteps.size());
            summary.put("pending", pending);
            summary.put("inProgress", inProgressCount);
            summary.put("completed", completed);
            summary.put("blocked", blocked);
            summary.put("skipped", skipped);

            Map<String, Object> delta = new LinkedHashMap<>();
            if (goal != null) {
                delta.put("goal", goal);
            }
            delta.put("steps", List.copyOf(wireSteps));
            delta.put("revision", nextRevision);
            delta.put("updatedAt", Instant.now().toString());
            delta.put("summary", Map.copyOf(summary));

            Map<String, Object> details = new LinkedHashMap<>(2);
            details.put("revision", nextRevision);
            details.put("summary", Map.copyOf(summary));

            String resultText = "Plan updated (revision " + nextRevision + "): "
                    + completed + "/" + parsedSteps.size() + " completed"
                    + (inProgressCount > 0 ? ", " + inProgressCount + " in_progress" : "")
                    + (blocked > 0 ? ", " + blocked + " blocked" : "") + ".";

            return ToolResult.okWithState(resultText, namespace, delta).withDetails(details);
        }
    }
}
