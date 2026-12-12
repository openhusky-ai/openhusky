package dev.openhusky.core.handoff;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Auto-generated same-session handoff tool ({@code transfer_to_<profileId>}).
 *
 * <p>Enforces {@link ToolExecutionMode#SEQUENTIAL}, {@link #readOnly()} {@code == false}, and
 * {@link #endsTurnOnSuccess()} {@code == false} so speculative eager dispatch and premature
 * turn termination are prevented while the target profile immediately continues the same turn.</p>
 */
public final class HandoffTool implements AgentTool {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ObjectNode INPUT_SCHEMA = buildInputSchema();

    private final AgentProfile targetProfile;
    private final ToolSpec spec;

    private HandoffTool(AgentProfile targetProfile) {
        this.targetProfile = Objects.requireNonNull(targetProfile, "targetProfile");
        this.spec = new ToolSpec(
                targetProfile.transferToolName(),
                "Transfer the conversation to " + targetProfile.displayName() + ": " + targetProfile.description(),
                INPUT_SCHEMA
        );
    }

    /**
     * Creates a {@link HandoffTool} targeting {@code targetProfile}.
     */
    public static HandoffTool forTarget(AgentProfile targetProfile) {
        return new HandoffTool(targetProfile);
    }

    private static ObjectNode buildInputSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ObjectNode reason = properties.putObject("reason");
        reason.put("type", "string");
        reason.put("description",
                "Optional brief internal note explaining why you are transferring and any key context for the target specialist.");
        return schema;
    }

    public AgentProfile targetProfile() {
        return targetProfile;
    }

    public String targetProfileId() {
        return targetProfile.id();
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
    public ToolRecoveryPolicy recoveryPolicy() {
        return ToolRecoveryPolicy.AUTO_RETRY;
    }

    @Override
    public boolean endsTurnOnSuccess() {
        return false;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        String reason = extractReason(arguments);
        String fromProfile = context != null
                ? context.attribute(ToolContext.ATTR_INTERNAL_ACTIVE_PROFILE_ID, String.class).orElse(null)
                : null;
        int handoffCount = context != null
                ? context.attribute(ToolContext.ATTR_INTERNAL_HANDOFF_COUNT, Integer.class).orElse(1)
                : 1;

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("fromProfile", fromProfile);
        details.put("toProfile", targetProfile.id());
        details.put("reason", reason);
        details.put("sticky", targetProfile.sticky());
        details.put("handoffCount", handoffCount);

        return ToolResult.ok("Transferred to '" + targetProfile.id() + "' (" + targetProfile.displayName() + ").")
                .withDetails(details);
    }

    /**
     * Extracts optional {@code reason} string from tool arguments, returning {@code null} when absent or blank.
     */
    public static String extractReason(Map<String, Object> arguments) {
        if (arguments == null) {
            return null;
        }
        Object raw = arguments.get("reason");
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }
}
