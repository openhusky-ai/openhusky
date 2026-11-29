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
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Stateless {@link StepInterceptor} that detects both consecutive identical tool calls ({@code A, A, A})
 * and alternating periodic tool-call cycles ({@code A, B, A, B, A, B} up to {@code maxCyclePeriod}):
 * nudging the model at {@code nudgeThreshold} (default 3) and halting cleanly with
 * {@link StopReason#END_TURN} at {@code breakThreshold} (default 5).
 *
 * <p>Emits {@link AgentEvent.DoomLoopDetected} directly through {@link StepInterceptor.Context#emitEvent}
 * (as well as any optional {@code onDetected} callback).</p>
 */
public final class DoomLoopGuardInterceptor implements StepInterceptor {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final int DEFAULT_MAX_CYCLE_PERIOD = 4;

    private final int nudgeThreshold;
    private final int breakThreshold;
    private final int maxCyclePeriod;
    private final Consumer<AgentEvent.DoomLoopDetected> onDetected;

    private DoomLoopGuardInterceptor(Builder builder) {
        this.nudgeThreshold = builder.nudgeThreshold;
        this.breakThreshold = builder.breakThreshold;
        this.maxCyclePeriod = builder.maxCyclePeriod;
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
        Streak streak = detectTrailingLoop(context.request().messages(), maxCyclePeriod);
        if (streak == null) {
            return next.proceed(context);
        }

        if (streak.count() >= breakThreshold) {
            emitDetected(context, new AgentEvent.DoomLoopDetected(
                    context.sessionId(),
                    context.runId(),
                    streak.primaryToolName(),
                    streak.count(),
                    "BREAK",
                    Instant.now()
            ));
            String message = streak.period() == 1
                    ? "Execution halted: tool '" + streak.primaryToolName()
                            + "' was invoked identically " + streak.count()
                            + " consecutive times without making progress."
                    : "Execution halted: detected a repeating " + streak.period()
                            + "-step tool cycle (" + streak.cycleLabel() + ") repeated "
                            + streak.count() + " consecutive times without making progress.";
            return new ChatResponse(
                    Message.AssistantMessage.text(message),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    context.request().model().id()
            );
        }

        if (streak.count() >= nudgeThreshold) {
            emitDetected(context, new AgentEvent.DoomLoopDetected(
                    context.sessionId(),
                    context.runId(),
                    streak.primaryToolName(),
                    streak.count(),
                    "NUDGE",
                    Instant.now()
            ));
            String notice = streak.period() == 1
                    ? "Notice: You have called '" + streak.primaryToolName() + "' with identical arguments "
                            + streak.count() + " consecutive times. Try a different approach, change your arguments, "
                            + "or explain the blocker directly to the user."
                    : "Notice: You are repeating a " + streak.period() + "-step tool cycle (" + streak.cycleLabel()
                            + ") " + streak.count() + " consecutive times. Break out of the loop by trying a different "
                            + "approach or explaining the blocker directly to the user.";
            List<Message> updated = new ArrayList<>(context.request().messages().size() + 1);
            updated.addAll(context.request().messages());
            updated.add(Message.UserMessage.of(notice));
            ChatRequest nudgedRequest = context.request().toBuilder()
                    .messages(updated)
                    .build();
            return next.proceed(context.withRequest(nudgedRequest));
        }

        return next.proceed(context);
    }

    private void emitDetected(Context context, AgentEvent.DoomLoopDetected event) {
        context.emitEvent(event);
        if (onDetected != null) {
            onDetected.accept(event);
        }
    }

    private static Streak detectTrailingLoop(List<Message> messages, int maxCyclePeriod) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }

        List<ToolStepSignature> reversed = new ArrayList<>();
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
                reversed.add(new ToolStepSignature(am.toolCalls().get(0).name(), String.join("|", parts)));
            } else {
                break;
            }
        }

        if (reversed.isEmpty()) {
            return null;
        }

        Collections.reverse(reversed);
        int n = reversed.size();
        int maxPeriod = Math.min(Math.max(1, maxCyclePeriod), n);

        Streak best = null;
        for (int period = 1; period <= maxPeriod; period++) {
            int reps = countTrailingCycleRepetitions(reversed, period);
            if (best == null || reps > best.count()) {
                List<String> cycleTools = new ArrayList<>(period);
                for (int k = n - period; k < n; k++) {
                    cycleTools.add(reversed.get(k).primaryToolName());
                }
                String primaryTool = reversed.get(n - 1).primaryToolName();
                String cycleLabel = String.join(" -> ", cycleTools);
                best = new Streak(primaryTool, reps, period, cycleLabel);
            }
        }
        return best;
    }

    private static int countTrailingCycleRepetitions(List<ToolStepSignature> seq, int period) {
        int n = seq.size();
        if (n < period) {
            return 0;
        }
        int reps = 1;
        int cursor = n - 2 * period;
        while (cursor >= 0) {
            boolean match = true;
            for (int offset = 0; offset < period; offset++) {
                if (!seq.get(cursor + offset).fingerprint().equals(seq.get(n - period + offset).fingerprint())) {
                    match = false;
                    break;
                }
            }
            if (!match) {
                break;
            }
            reps++;
            cursor -= period;
        }
        return reps;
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

    private record ToolStepSignature(String primaryToolName, String fingerprint) {}

    private record Streak(String primaryToolName, int count, int period, String cycleLabel) {}

    public static final class Builder {
        private int nudgeThreshold = 3;
        private int breakThreshold = 5;
        private int maxCyclePeriod = DEFAULT_MAX_CYCLE_PERIOD;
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

        public Builder maxCyclePeriod(int maxCyclePeriod) {
            if (maxCyclePeriod < 1) {
                throw new IllegalArgumentException("maxCyclePeriod must be >= 1");
            }
            this.maxCyclePeriod = maxCyclePeriod;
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
