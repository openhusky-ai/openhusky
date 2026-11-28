package io.github.huskyruntime.core.interceptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.event.AgentEvent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Stateless {@link StepInterceptor} that detects consecutive repeated identical tool calls
 * across the request message history: nudging the model at {@code nudgeThreshold} (default 3)
 * and halting cleanly with {@link StopReason#END_TURN} at {@code breakThreshold} (default 5).
 */
public final class DoomLoopGuardInterceptor implements StepInterceptor {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final int nudgeThreshold;
    private final int breakThreshold;
    private final Consumer<AgentEvent.DoomLoopDetected> onDetected;

    private DoomLoopGuardInterceptor(Builder builder) {
        this.nudgeThreshold = builder.nudgeThreshold;
        this.breakThreshold = builder.breakThreshold;
        this.onDetected = builder.onDetected;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static DoomLoopGuardInterceptor defaults() {
        return builder().build();
    }

    @Override
    public ChatResponse intercept(Context context, Chain next) {
        Streak streak = detectTrailingStreak(context.request().messages());
        if (streak == null) {
            return next.proceed(context);
        }

        if (streak.count() >= breakThreshold) {
            emitDetected(new AgentEvent.DoomLoopDetected(
                    context.sessionId(),
                    context.runId(),
                    streak.primaryToolName(),
                    streak.count(),
                    "BREAK",
                    Instant.now()
            ));
            String message = "Execution halted: tool '" + streak.primaryToolName()
                    + "' was invoked identically " + streak.count()
                    + " consecutive times without making progress.";
            return new ChatResponse(
                    Message.AssistantMessage.text(message),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    context.request().model().id()
            );
        }

        if (streak.count() >= nudgeThreshold) {
            emitDetected(new AgentEvent.DoomLoopDetected(
                    context.sessionId(),
                    context.runId(),
                    streak.primaryToolName(),
                    streak.count(),
                    "NUDGE",
                    Instant.now()
            ));
            List<Message> updated = new ArrayList<>(context.request().messages().size() + 1);
            updated.addAll(context.request().messages());
            updated.add(Message.UserMessage.of(
                    "Notice: You have called '" + streak.primaryToolName() + "' with identical arguments "
                            + streak.count() + " consecutive times. Try a different approach, change your arguments, "
                            + "or explain the blocker directly to the user."
            ));
            ChatRequest nudgedRequest = context.request().toBuilder()
                    .messages(updated)
                    .build();
            return next.proceed(context.withRequest(nudgedRequest));
        }

        return next.proceed(context);
    }

    private void emitDetected(AgentEvent.DoomLoopDetected event) {
        if (onDetected != null) {
            onDetected.accept(event);
        }
    }

    private static Streak detectTrailingStreak(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }

        String targetFingerprint = null;
        String primaryToolName = null;
        int count = 0;

        for (int i = messages.size() - 1; i >= 0; i--) {
            Message msg = messages.get(i);
            if (msg instanceof Message.ToolMessage) {
                continue;
            }
            if (msg instanceof Message.AssistantMessage am && am.hasToolCalls()) {
                List<String> parts = new ArrayList<>(am.toolCalls().size());
                for (ContentBlock.ToolCallBlock tc : am.toolCalls()) {
                    parts.add(tc.name() + ":" + canonicalJson(tc.argumentsJson()));
                }
                parts.sort(String::compareTo);
                String fp = String.join("|", parts);
                if (targetFingerprint == null) {
                    targetFingerprint = fp;
                    primaryToolName = am.toolCalls().get(0).name();
                    count = 1;
                } else if (targetFingerprint.equals(fp)) {
                    count++;
                } else {
                    break;
                }
            } else {
                break;
            }
        }

        return count > 0 ? new Streak(primaryToolName, count) : null;
    }

    private static String canonicalJson(String json) {
        if (json == null || json.isBlank()) {
            return "{}";
        }
        try {
            JsonNode tree = MAPPER.readTree(json);
            JsonNode canonical = canonicalizeNode(tree);
            return MAPPER.writeValueAsString(canonical);
        } catch (Exception ignored) {
            return json.trim();
        }
    }

    private static JsonNode canonicalizeNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), canonicalizeNode(entry.getValue())));
            ObjectNode copy = MAPPER.createObjectNode();
            sorted.forEach(copy::set);
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            for (JsonNode item : node) {
                copy.add(canonicalizeNode(item));
            }
            return copy;
        }
        return node;
    }

    private record Streak(String primaryToolName, int count) {}

    public static final class Builder {
        private int nudgeThreshold = 3;
        private int breakThreshold = 5;
        private Consumer<AgentEvent.DoomLoopDetected> onDetected;

        private Builder() {}

        public Builder nudgeThreshold(int nudgeThreshold) {
            if (nudgeThreshold < 2) {
                throw new IllegalArgumentException("nudgeThreshold must be >= 2");
            }
            this.nudgeThreshold = nudgeThreshold;
            return this;
        }

        public Builder breakThreshold(int breakThreshold) {
            this.breakThreshold = breakThreshold;
            return this;
        }

        public Builder onDetected(Consumer<AgentEvent.DoomLoopDetected> onDetected) {
            this.onDetected = onDetected;
            return this;
        }

        public DoomLoopGuardInterceptor build() {
            if (breakThreshold <= nudgeThreshold) {
                throw new IllegalArgumentException("breakThreshold must be > nudgeThreshold");
            }
            return new DoomLoopGuardInterceptor(this);
        }
    }
}
