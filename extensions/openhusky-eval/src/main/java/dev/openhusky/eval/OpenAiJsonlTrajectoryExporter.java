package dev.openhusky.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ToolSpec;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Exports {@link TrajectoryCassette}s into standard multi-turn OpenAI Chat/Tool JSONL records
 * ({@code messages}, {@code tools}, {@code metadata}) suitable for offline evals, SFT, and RL
 * rollout pipelines (such as RELAX / verl).
 */
public final class OpenAiJsonlTrajectoryExporter {

    /**
     * Controls how a multi-step trajectory is expanded into OpenAI JSONL training/eval records.
     */
    public enum ExportMode {
        /** Emit a single record per trajectory using the final step's rendered messages plus final assistant response. */
        FINAL_TURN,
        /** Emit one record per reasoning step, preserving exact post-compaction context boundaries for SFT/RL fidelity. */
        PER_STEP
    }

    private static final ObjectMapper MAPPER = TrajectoryCodec.mapper();

    public List<String> toJsonlLines(TrajectoryCassette cassette, ExportMode mode) {
        Objects.requireNonNull(cassette, "cassette");
        ExportMode effectiveMode = mode != null ? mode : ExportMode.FINAL_TURN;
        List<RecordedStep> validSteps = new ArrayList<>();
        for (RecordedStep step : cassette.steps()) {
            if (step.request() != null && step.response() != null) {
                validSteps.add(step);
            }
        }
        if (validSteps.isEmpty()) {
            return List.of();
        }
        if (effectiveMode == ExportMode.FINAL_TURN) {
            RecordedStep last = validSteps.get(validSteps.size() - 1);
            return List.of(buildRecord(cassette, last, effectiveMode).toString());
        }
        List<String> lines = new ArrayList<>(validSteps.size());
        for (RecordedStep step : validSteps) {
            lines.add(buildRecord(cassette, step, effectiveMode).toString());
        }
        return List.copyOf(lines);
    }

    public String toJsonl(TrajectoryCassette cassette, ExportMode mode) {
        return String.join("\n", toJsonlLines(cassette, mode));
    }

    public void writeJsonl(Collection<TrajectoryCassette> cassettes, ExportMode mode, Path outputPath) {
        Objects.requireNonNull(cassettes, "cassettes");
        Objects.requireNonNull(outputPath, "outputPath");
        try {
            Path parent = outputPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (BufferedWriter writer = Files.newBufferedWriter(outputPath, StandardCharsets.UTF_8)) {
                for (TrajectoryCassette cassette : cassettes) {
                    for (String line : toJsonlLines(cassette, mode)) {
                        writer.write(line);
                        writer.newLine();
                    }
                }
                writer.flush();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write OpenAI JSONL to " + outputPath, e);
        }
    }

    private ObjectNode buildRecord(TrajectoryCassette cassette, RecordedStep step, ExportMode mode) {
        RecordedRequest req = step.request();
        ObjectNode root = MAPPER.createObjectNode();

        ArrayNode messagesArray = MAPPER.createArrayNode();
        if (!req.systemPrompt().isBlank()) {
            ObjectNode sys = MAPPER.createObjectNode();
            sys.put("role", "system");
            sys.put("content", req.systemPrompt());
            messagesArray.add(sys);
        }
        for (Message msg : req.messages()) {
            appendOpenAiMessages(messagesArray, msg);
        }
        appendOpenAiMessages(messagesArray, step.response().message());
        root.set("messages", messagesArray);

        if (!req.tools().isEmpty()) {
            ArrayNode toolsArray = MAPPER.createArrayNode();
            for (ToolSpec spec : req.tools()) {
                ObjectNode toolObj = MAPPER.createObjectNode();
                toolObj.put("type", "function");
                ObjectNode fn = MAPPER.createObjectNode();
                fn.put("name", spec.name());
                if (!spec.description().isBlank()) {
                    fn.put("description", spec.description());
                }
                fn.set("parameters", spec.inputSchema());
                toolObj.set("function", fn);
                toolsArray.add(toolObj);
            }
            root.set("tools", toolsArray);
        } else {
            root.set("tools", MAPPER.createArrayNode());
        }

        ObjectNode metadata = MAPPER.createObjectNode();
        metadata.put("trajectory_id", cassette.trajectoryId());
        metadata.put("session_id", cassette.sessionId());
        metadata.put("run_id", cassette.runId());
        metadata.put("step_index", step.stepIndex());
        metadata.put("export_mode", mode.name());
        metadata.put("termination_reason", cassette.terminationReason().name());
        if (cassette.model() != null && !cassette.model().isBlank()) {
            metadata.put("model", cassette.model());
        }
        if (cassette.traceContext() != null && cassette.traceContext().isPresent()) {
            metadata.put("trace_id", cassette.traceContext().traceId());
            if (cassette.traceContext().spanId() != null) {
                metadata.put("span_id", cassette.traceContext().spanId());
            }
        }
        root.set("metadata", metadata);
        return root;
    }

    private static void appendOpenAiMessages(ArrayNode out, Message msg) {
        if (msg instanceof Message.SystemMessage) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("role", "system");
            node.put("content", msg.plainText());
            out.add(node);
        } else if (msg instanceof Message.UserMessage um) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("role", "user");
            node.put("content", formatUserMessageText(um));
            out.add(node);
        } else if (msg instanceof Message.AssistantMessage am) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("role", "assistant");
            String text = am.plainText();
            if (!text.isEmpty() || !am.hasToolCalls()) {
                node.put("content", text);
            } else {
                node.putNull("content");
            }
            String reasoning = extractReasoning(am.content());
            if (!reasoning.isEmpty()) {
                node.put("reasoning_content", reasoning);
            }
            List<ContentBlock.ToolCallBlock> calls = am.toolCalls();
            if (!calls.isEmpty()) {
                ArrayNode callsArr = MAPPER.createArrayNode();
                for (ContentBlock.ToolCallBlock tc : calls) {
                    ObjectNode tcObj = MAPPER.createObjectNode();
                    tcObj.put("id", tc.id());
                    tcObj.put("type", "function");
                    ObjectNode fn = MAPPER.createObjectNode();
                    fn.put("name", tc.name());
                    fn.put("arguments", tc.argumentsJson());
                    tcObj.set("function", fn);
                    callsArr.add(tcObj);
                }
                node.set("tool_calls", callsArr);
            }
            out.add(node);
        } else if (msg instanceof Message.ToolMessage tm) {
            for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                ObjectNode node = MAPPER.createObjectNode();
                node.put("role", "tool");
                node.put("tool_call_id", tr.toolCallId());
                if (!tr.toolName().isBlank()) {
                    node.put("name", tr.toolName());
                }
                node.put("content", tr.plainText());
                out.add(node);
            }
        } else {
            throw new IllegalStateException("Unhandled Message type: " + msg);
        }
    }

    private static String formatUserMessageText(Message.UserMessage um) {
        String text = um.plainText();
        StringBuilder markers = new StringBuilder();
        for (ContentBlock block : um.content()) {
            if (block instanceof ContentBlock.DocumentBlock doc) {
                if (!markers.isEmpty()) {
                    markers.append(' ');
                }
                String label = doc.filename() != null ? doc.filename()
                        : (doc.mediaType() != null ? doc.mediaType() : "attachment");
                markers.append("[document: ").append(label).append(']');
            }
        }
        if (markers.isEmpty()) {
            return text;
        }
        return text.isBlank() ? markers.toString() : text + "\n" + markers;
    }

    private static String extractReasoning(List<ContentBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock b : blocks) {
            if (b instanceof ContentBlock.ThinkingBlock th && !th.thinking().isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(th.thinking());
            }
        }
        return sb.toString();
    }
}
