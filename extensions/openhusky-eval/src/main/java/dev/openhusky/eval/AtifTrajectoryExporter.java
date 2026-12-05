package dev.openhusky.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.tool.ToolResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Exports a {@link TrajectoryCassette} into standard **ATIF v1.x** ({@code ATIF-v1.2}) JSON format
 * compatible with Harbor / Terminal-Bench / cross-framework agent trajectory analysis pipelines.
 */
public final class AtifTrajectoryExporter {

    public static final String SCHEMA_VERSION = "ATIF-v1.2";
    private static final String DEFAULT_AGENT_NAME = "openhusky-agent";
    private static final String DEFAULT_AGENT_VERSION = "0.4.1";

    private static final ObjectMapper MAPPER = TrajectoryCodec.mapper();

    private final String defaultAgentVersion;

    public AtifTrajectoryExporter() {
        this(DEFAULT_AGENT_VERSION);
    }

    public AtifTrajectoryExporter(String defaultAgentVersion) {
        this.defaultAgentVersion = (defaultAgentVersion == null || defaultAgentVersion.isBlank())
                ? DEFAULT_AGENT_VERSION
                : defaultAgentVersion.trim();
    }

    public ObjectNode toJsonNode(TrajectoryCassette cassette) {
        Objects.requireNonNull(cassette, "cassette");
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schema_version", SCHEMA_VERSION);
        root.put("session_id", cassette.sessionId());

        ObjectNode agent = MAPPER.createObjectNode();
        agent.put("name", cassette.agentName() != null ? cassette.agentName() : DEFAULT_AGENT_NAME);
        agent.put("version", defaultAgentVersion);
        if (cassette.model() != null && !cassette.model().isBlank()) {
            agent.put("model_name", cassette.model());
        } else {
            agent.put("model_name", "unknown");
        }
        root.set("agent", agent);

        // Index recorded tool calls by toolCallId for accurate observation linking.
        Map<String, RecordedToolCall> toolCallsById = new LinkedHashMap<>();
        Map<Integer, List<RecordedToolCall>> toolCallsByStep = new LinkedHashMap<>();
        for (RecordedToolCall tc : cassette.toolCalls()) {
            if (!tc.toolCallId().isEmpty()) {
                toolCallsById.put(tc.toolCallId(), tc);
            }
            toolCallsByStep.computeIfAbsent(tc.stepIndex(), ignored -> new ArrayList<>()).add(tc);
        }

        ArrayNode stepsArray = MAPPER.createArrayNode();
        int atifStepId = 1;
        int seenInputMessages = 0;

        for (RecordedStep step : cassette.steps()) {
            RecordedRequest req = step.request();
            if (req != null) {
                if (atifStepId == 1 && !req.systemPrompt().isBlank()) {
                    ObjectNode sysStep = MAPPER.createObjectNode();
                    sysStep.put("step_id", atifStepId++);
                    sysStep.put("timestamp", step.startedAt().toString());
                    sysStep.put("source", "system");
                    sysStep.put("message", req.systemPrompt());
                    stepsArray.add(sysStep);
                }
                List<Message> reqMessages = req.messages();
                // Handle post-compaction message reset gracefully.
                if (reqMessages.size() < seenInputMessages) {
                    seenInputMessages = 0;
                }
                for (int i = seenInputMessages; i < reqMessages.size(); i++) {
                    Message msg = reqMessages.get(i);
                    if (msg instanceof Message.UserMessage) {
                        ObjectNode userStep = MAPPER.createObjectNode();
                        userStep.put("step_id", atifStepId++);
                        userStep.put("timestamp", step.startedAt().toString());
                        userStep.put("source", "user");
                        userStep.put("message", msg.plainText());
                        stepsArray.add(userStep);
                    } else if (msg instanceof Message.SystemMessage) {
                        ObjectNode sysStep = MAPPER.createObjectNode();
                        sysStep.put("step_id", atifStepId++);
                        sysStep.put("timestamp", step.startedAt().toString());
                        sysStep.put("source", "system");
                        sysStep.put("message", msg.plainText());
                        stepsArray.add(sysStep);
                    }
                }
                seenInputMessages = reqMessages.size();
            }

            ObjectNode agentStep = MAPPER.createObjectNode();
            agentStep.put("step_id", atifStepId++);
            agentStep.put("timestamp", step.startedAt().toString());
            agentStep.put("source", "agent");

            ChatResponse resp = step.response();
            List<String> stepCallIds = new ArrayList<>();
            if (resp != null && resp.message() != null) {
                Message.AssistantMessage am = resp.message();
                agentStep.put("message", am.plainText());

                String reasoning = extractThinking(am.content());
                if (!reasoning.isEmpty()) {
                    agentStep.put("reasoning_content", reasoning);
                }

                List<ContentBlock.ToolCallBlock> calls = am.toolCalls();
                if (!calls.isEmpty()) {
                    ArrayNode callsArray = MAPPER.createArrayNode();
                    for (ContentBlock.ToolCallBlock tc : calls) {
                        stepCallIds.add(tc.id());
                        ObjectNode callNode = MAPPER.createObjectNode();
                        callNode.put("id", tc.id());
                        callNode.put("function_name", tc.name());
                        callNode.set("arguments", parseJsonOrObject(tc.argumentsJson()));
                        callsArray.add(callNode);
                    }
                    agentStep.set("tool_calls", callsArray);
                }

                // Link tool execution observations for this step.
                List<RecordedToolCall> matchedCalls = resolveStepToolCalls(
                        step.stepIndex(), stepCallIds, toolCallsById, toolCallsByStep);
                if (!matchedCalls.isEmpty()) {
                    ObjectNode observation = MAPPER.createObjectNode();
                    ArrayNode resultsArray = MAPPER.createArrayNode();
                    for (RecordedToolCall rtc : matchedCalls) {
                        ObjectNode resNode = MAPPER.createObjectNode();
                        resNode.put("source_call_id", rtc.toolCallId());
                        ToolResult tr = rtc.result();
                        if (tr != null) {
                            resNode.put("content", tr.plainText());
                            if (tr.isError()) {
                                resNode.put("is_error", true);
                            }
                            ObjectNode obsExtra = MAPPER.createObjectNode();
                            obsExtra.put("approval_decision", rtc.approvalDecision().name());
                            obsExtra.put("eager", rtc.eager());
                            obsExtra.put("execution_ms", rtc.executionMs());
                            if (tr.hasStateDelta()) {
                                if (tr.stateNamespace() != null) {
                                    obsExtra.put("state_namespace", tr.stateNamespace());
                                }
                                obsExtra.set("state_delta", MAPPER.valueToTree(tr.stateDelta()));
                            }
                            resNode.set("extra", obsExtra);
                        } else {
                            resNode.put("content", rtc.exceptionMessage() != null ? rtc.exceptionMessage() : "");
                            resNode.put("is_error", true);
                        }
                        resultsArray.add(resNode);
                    }
                    observation.set("results", resultsArray);
                    agentStep.set("observation", observation);
                }

                TokenUsage usage = resp.usage();
                if (usage != null) {
                    ObjectNode metrics = MAPPER.createObjectNode();
                    metrics.put("prompt_tokens", usage.totalInputTokens());
                    metrics.put("completion_tokens", usage.outputTokens());
                    metrics.put("cached_tokens", usage.cacheReadTokens());
                    if (usage.cacheWriteTokens() > 0) {
                        metrics.put("cache_write_tokens", usage.cacheWriteTokens());
                    }
                    metrics.put("duration_ms", step.durationMs());
                    metrics.put("ttft_ms", step.ttftMs());
                    metrics.put("generation_ms", step.generationMs());
                    agentStep.set("metrics", metrics);
                }
            } else {
                agentStep.put("message", "");
                if (step.hasError()) {
                    ObjectNode stepExtra = MAPPER.createObjectNode();
                    if (step.errorType() != null) {
                        stepExtra.put("error_type", step.errorType());
                    }
                    if (step.errorMessage() != null) {
                        stepExtra.put("error_message", step.errorMessage());
                    }
                    agentStep.set("extra", stepExtra);
                }
            }
            stepsArray.add(agentStep);
        }
        root.set("steps", stepsArray);

        TokenUsage total = cassette.totalUsage();
        ObjectNode finalMetrics = MAPPER.createObjectNode();
        finalMetrics.put("total_prompt_tokens", total.totalInputTokens());
        finalMetrics.put("total_completion_tokens", total.outputTokens());
        finalMetrics.put("total_cached_tokens", total.cacheReadTokens());
        finalMetrics.put("total_steps", cassette.steps().size());
        finalMetrics.put("duration_ms", cassette.durationMs());
        root.set("final_metrics", finalMetrics);

        ObjectNode extra = MAPPER.createObjectNode();
        extra.put("openhusky_run_id", cassette.runId());
        extra.put("trajectory_id", cassette.trajectoryId());
        extra.put("termination_reason", cassette.terminationReason().name());
        extra.put("stop_reason", cassette.stopReason().name());
        if (cassette.traceContext() != null && cassette.traceContext().isPresent()) {
            extra.put("trace_id", cassette.traceContext().traceId());
            if (cassette.traceContext().spanId() != null) {
                extra.put("span_id", cassette.traceContext().spanId());
            }
            extra.put("sampled", cassette.traceContext().sampled());
        }
        Map<String, Map<String, Object>> aggregatedDeltas = collectStateDeltas(cassette);
        if (!aggregatedDeltas.isEmpty()) {
            extra.set("state_delta", MAPPER.valueToTree(aggregatedDeltas));
        }
        if (!cassette.finalState().isEmpty()) {
            extra.set("final_state", MAPPER.valueToTree(cassette.finalState()));
        }
        root.set("extra", extra);
        return root;
    }

    public String toJson(TrajectoryCassette cassette) {
        return toJsonNode(cassette).toString();
    }

    public String toPrettyJson(TrajectoryCassette cassette) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(toJsonNode(cassette));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to format ATIF JSON", e);
        }
    }

    public void writeToFile(TrajectoryCassette cassette, Path outputPath) {
        Objects.requireNonNull(outputPath, "outputPath");
        try {
            Path parent = outputPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outputPath, toPrettyJson(cassette), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write ATIF JSON to " + outputPath, e);
        }
    }

    private static List<RecordedToolCall> resolveStepToolCalls(
            int stepIndex,
            List<String> callIds,
            Map<String, RecordedToolCall> byId,
            Map<Integer, List<RecordedToolCall>> byStep
    ) {
        List<RecordedToolCall> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String id : callIds) {
            RecordedToolCall rtc = byId.get(id);
            if (rtc != null) {
                result.add(rtc);
                seen.add(id);
            }
        }
        List<RecordedToolCall> stepCalls = byStep.get(stepIndex);
        if (stepCalls != null) {
            for (RecordedToolCall rtc : stepCalls) {
                if (rtc.toolCallId().isEmpty() || !seen.contains(rtc.toolCallId())) {
                    result.add(rtc);
                }
            }
        }
        return result;
    }

    private static Map<String, Map<String, Object>> collectStateDeltas(TrajectoryCassette cassette) {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (RecordedToolCall rtc : cassette.toolCalls()) {
            ToolResult tr = rtc.result();
            if (tr != null && tr.hasStateDelta()) {
                String ns = (tr.stateNamespace() == null || tr.stateNamespace().isBlank())
                        ? "default"
                        : tr.stateNamespace();
                merged.computeIfAbsent(ns, ignored -> new LinkedHashMap<>()).putAll(tr.stateDelta());
            }
        }
        return merged;
    }

    private static String extractThinking(List<ContentBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block instanceof ContentBlock.ThinkingBlock th && !th.thinking().isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(th.thinking());
            }
        }
        return sb.toString();
    }

    private static JsonNode parseJsonOrObject(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(rawJson);
            return parsed != null ? parsed : MAPPER.createObjectNode();
        } catch (Exception ignored) {
            return MAPPER.getNodeFactory().textNode(rawJson);
        }
    }
}
