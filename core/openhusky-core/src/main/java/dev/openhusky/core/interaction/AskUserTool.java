package dev.openhusky.core.interaction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.ToolContext;

import java.util.Map;

/**
 * Built-in explicit {@link InteractionTool} allowing the model to ask the authenticated user a
 * bounded structured form ({@code prompt} + {@code fields}) and suspend cleanly (RFC-033 §3.1, §3.2).
 *
 * <p>Never accepts {@code ttl}, callback URLs, principal overrides, or tool names in model arguments.</p>
 */
public final class AskUserTool implements InteractionTool {

    public static final String DEFAULT_NAME = "ask_user";

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final ToolSpec spec;

    public AskUserTool() {
        this(DEFAULT_NAME);
    }

    public AskUserTool(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("AskUserTool name must not be blank");
        }
        ObjectNode optionSchema = MAPPER.createObjectNode();
        optionSchema.put("type", "object");
        optionSchema.put("additionalProperties", false);
        ObjectNode optionProps = optionSchema.putObject("properties");
        optionProps.putObject("value").put("type", "string").put("description", "Stable non-empty option value");
        optionProps.putObject("label").put("type", "string").put("description", "Display label for the option");
        ArrayNode optionReq = optionSchema.putArray("required");
        optionReq.add("value").add("label");

        ObjectNode fieldSchema = MAPPER.createObjectNode();
        fieldSchema.put("type", "object");
        fieldSchema.put("additionalProperties", false);
        ObjectNode fieldProps = fieldSchema.putObject("properties");
        fieldProps.putObject("id").put("type", "string").put("description", "Unique ASCII field identifier (max 64 chars)");
        ObjectNode typeProp = fieldProps.putObject("type");
        typeProp.put("type", "string");
        typeProp.put("description", "Field input type");
        typeProp.putArray("enum").add("text").add("single").add("multi");
        fieldProps.putObject("label").put("type", "string").put("description", "Display label for the field");
        fieldProps.putObject("required").put("type", "boolean").put("description", "Whether a value is required (defaults to true)");
        ObjectNode optionsProp = fieldProps.putObject("options");
        optionsProp.put("type", "array");
        optionsProp.put("description", "Choices for single/multi fields (1-50 items)");
        optionsProp.set("items", optionSchema);
        ArrayNode fieldReq = fieldSchema.putArray("required");
        fieldReq.add("id").add("type").add("label");

        ObjectNode paramsSchema = MAPPER.createObjectNode();
        paramsSchema.put("type", "object");
        paramsSchema.put("additionalProperties", false);
        ObjectNode paramsProps = paramsSchema.putObject("properties");
        paramsProps.putObject("prompt").put("type", "string").put("description", "Question prompt shown to the user");
        ObjectNode fieldsProp = paramsProps.putObject("fields");
        fieldsProp.put("type", "array");
        fieldsProp.put("description", "Structured form fields (1-16 items)");
        fieldsProp.set("items", fieldSchema);
        ArrayNode paramsReq = paramsSchema.putArray("required");
        paramsReq.add("prompt").add("fields");

        this.spec = new ToolSpec(
                name.trim(),
                "Ask the user to answer a structured form (text, single-choice, or multi-choice fields) "
                        + "and wait for their response before continuing.",
                paramsSchema
        );
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public InteractionKind kind() {
        return InteractionKind.USER;
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public InteractionPlan prepare(ToolContext context, Map<String, Object> effectiveArgs) {
        return InteractionCodec.parseQuestionFromArgs(effectiveArgs);
    }
}
