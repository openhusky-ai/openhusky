package dev.openhusky.a2a.client;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentSkill;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Bridges a discovered remote A2A agent into a standard {@code openhusky-core} {@link AgentTool}.
 *
 * <p>Propagates {@link ToolContext#abortSignal()} into remote {@code tasks/cancel}, streams
 * remote SSE status/artifact progress via {@link ToolContext#emitProgress(String)}, forwards
 * W3C {@code traceparent}/{@code tracestate} headers when present in {@link ToolContext#attributes()},
 * and returns structured task details ({@code taskId}, {@code contextId}, {@code state}, and any
 * {@code DataPart} payloads).</p>
 */
public final class A2aAgentTool implements AgentTool {

    private final A2aClient client;
    private final A2aRemoteConfig config;
    private final AgentCard agentCard;
    private final URI rpcUri;
    private final ToolSpec spec;

    public A2aAgentTool(A2aClient client, A2aRemoteConfig config, AgentCard agentCard, URI rpcUri) {
        this.client = Objects.requireNonNull(client, "client");
        this.config = Objects.requireNonNull(config, "config");
        this.agentCard = Objects.requireNonNull(agentCard, "agentCard");
        this.rpcUri = Objects.requireNonNull(rpcUri, "rpcUri");
        this.spec = new ToolSpec(
                config.effectiveToolName(),
                buildDescription(config, agentCard),
                buildInputSchema()
        );
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public ToolExecutionMode executionMode() {
        return config.executionMode();
    }

    @Override
    public Duration timeout() {
        return config.requestTimeout();
    }

    public A2aRemoteConfig config() {
        return config;
    }

    public AgentCard agentCard() {
        return agentCard;
    }

    public URI rpcUri() {
        return rpcUri;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String messageText = stringOrNull(args.get("message"));
        String contextId = stringOrNull(args.get("contextId"));
        String taskId = stringOrNull(args.get("taskId"));
        Object rawData = args.get("data");

        List<A2aPart> parts = new ArrayList<>();
        if (messageText != null && !messageText.isBlank()) {
            parts.add(A2aPart.text(messageText));
        }
        if (rawData instanceof Map<?, ?> dataMap) {
            Map<String, Object> typed = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : dataMap.entrySet()) {
                if (entry.getKey() != null) {
                    typed.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            parts.add(A2aPart.data(typed));
        } else if (rawData != null) {
            return ToolResult.error("Argument 'data' must be a JSON object");
        }

        if (parts.isEmpty()) {
            return ToolResult.error("Argument 'message' (or structured 'data') is required");
        }

        A2aMessage message = A2aMessage.user(parts, contextId, taskId);
        A2aSendParams params = A2aSendParams.of(message);
        AbortSignal signal = context != null ? context.abortSignal() : AbortSignal.none();
        Map<String, String> headers = buildRequestHeaders(context);

        boolean useStreaming = config.streaming()
                && (agentCard.capabilities() == null || agentCard.capabilities().streaming());

        try {
            A2aTask task;
            if (useStreaming) {
                task = client.streamMessage(rpcUri, params, headers, signal, event -> emitProgress(context, event));
            } else {
                task = client.sendMessage(rpcUri, params, headers, signal);
            }
            return toToolResult(task);
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (A2aException ex) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("agentAlias", config.alias());
            details.put("agentName", agentCard.name());
            if (ex.errorCode() != null) {
                details.put("errorCode", ex.errorCode());
            }
            if (ex.httpStatus() != null) {
                details.put("httpStatus", ex.httpStatus());
            }
            return ToolResult.error(
                    "Remote A2A agent '" + config.alias() + "' failed: " + ex.getMessage(),
                    details
            );
        }
    }

    private void emitProgress(ToolContext context, A2aStreamEvent event) {
        if (context == null || event == null) {
            return;
        }
        if (event instanceof A2aStreamEvent.TaskStatusUpdateEvent statusEvent) {
            String state = statusEvent.status().state().wireValue();
            String msg = statusEvent.status().message() != null ? statusEvent.status().message().plainText() : "";
            String line = msg.isBlank()
                    ? "[" + config.alias() + "] " + state
                    : "[" + config.alias() + "] " + state + ": " + msg;
            context.emitProgress(line);
        } else if (event instanceof A2aStreamEvent.TaskArtifactUpdateEvent artifactEvent) {
            String chunk = artifactEvent.artifact().plainText();
            if (!chunk.isBlank()) {
                context.emitProgress(chunk);
            }
        }
    }

    private ToolResult toToolResult(A2aTask task) {
        A2aTaskState state = task.status().state();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("agentAlias", config.alias());
        details.put("agentName", agentCard.name());
        details.put("taskId", task.id());
        details.put("contextId", task.contextId());
        details.put("state", state.wireValue());

        List<A2aPart.DataPart> dataParts = task.allDataParts();
        if (!dataParts.isEmpty()) {
            List<Map<String, Object>> payloads = new ArrayList<>(dataParts.size());
            for (A2aPart.DataPart dp : dataParts) {
                payloads.add(dp.data());
            }
            details.put("dataParts", payloads);
            details.put("data", payloads.get(0));
        }

        String text = task.plainText();
        if (state == A2aTaskState.FAILED || state == A2aTaskState.REJECTED || state == A2aTaskState.CANCELED) {
            String errMsg = !text.isBlank()
                    ? text
                    : "Remote A2A agent '" + config.alias() + "' ended in state '" + state.wireValue() + "'";
            return ToolResult.error(errMsg, details);
        }

        if (state == A2aTaskState.INPUT_REQUIRED || state == A2aTaskState.AUTH_REQUIRED) {
            String summary = !text.isBlank()
                    ? text
                    : "Remote A2A agent '" + config.alias() + "' requires input (state=" + state.wireValue()
                            + ", taskId=" + task.id() + ")";
            return ToolResult.okWithDetails(summary, details);
        }

        return ToolResult.okWithDetails(text, details);
    }

    private Map<String, String> buildRequestHeaders(ToolContext context) {
        Map<String, String> headers = new LinkedHashMap<>(config.effectiveHeaders());
        if (context != null && !context.attributes().isEmpty()) {
            propagateHeaderIfPresent(context.attributes(), headers, "traceparent");
            propagateHeaderIfPresent(context.attributes(), headers, "tracestate");
        }
        return headers;
    }

    private static void propagateHeaderIfPresent(
            Map<String, Object> attributes,
            Map<String, String> headers,
            String headerName
    ) {
        Object val = attributes.get(headerName);
        if (val == null) {
            for (Map.Entry<String, Object> entry : attributes.entrySet()) {
                if (headerName.equalsIgnoreCase(entry.getKey())) {
                    val = entry.getValue();
                    break;
                }
            }
        }
        if (val instanceof String str && !str.isBlank()) {
            headers.put(headerName, str.trim());
        }
    }

    private static String buildDescription(A2aRemoteConfig config, AgentCard card) {
        StringBuilder sb = new StringBuilder();
        sb.append("Delegate a task to remote A2A agent '").append(card.name()).append('\'');
        if (card.description() != null && !card.description().isBlank()) {
            sb.append(": ").append(card.description().trim());
        }
        if (!card.skills().isEmpty()) {
            sb.append(" Skills: ");
            for (int i = 0; i < card.skills().size(); i++) {
                AgentSkill skill = card.skills().get(i);
                if (i > 0) {
                    sb.append("; ");
                }
                sb.append(skill.name());
                if (skill.description() != null && !skill.description().isBlank()) {
                    sb.append(" (").append(skill.description().trim()).append(')');
                }
            }
            sb.append('.');
        }
        return sb.toString();
    }

    private static ObjectNode buildInputSchema() {
        ObjectNode root = A2aJsonRpcCodec.objectMapper().createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");

        ObjectNode msgProp = props.putObject("message");
        msgProp.put("type", "string");
        msgProp.put("description", "Instruction or message to send to the remote A2A agent.");

        ObjectNode ctxProp = props.putObject("contextId");
        ctxProp.put("type", "string");
        ctxProp.put("description", "Optional conversation contextId to continue a multi-turn session.");

        ObjectNode taskProp = props.putObject("taskId");
        taskProp.put("type", "string");
        taskProp.put("description", "Optional taskId to continue or resume an existing task (e.g. input-required).");

        ObjectNode dataProp = props.putObject("data");
        dataProp.put("type", "object");
        dataProp.put("description", "Optional structured JSON object sent as a DataPart (e.g. HITL approval decision).");

        ArrayNode required = root.putArray("required");
        required.add("message");
        return root;
    }

    private static String stringOrNull(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value);
        return s.isBlank() ? null : s;
    }
}
