package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Pure Java deterministic transformation / validation / API {@link FlowNode} (0 LLM tokens).
 */
public final class StepFlowNode implements FlowNode, DeclaredOutputKey {

    private final String name;
    private final String outputKey;
    private final Function<FlowContext, String> fn;

    StepFlowNode(String name, String outputKey, Function<FlowContext, String> fn) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("StepFlowNode name must not be blank");
        }
        this.name = name.trim();
        this.outputKey = (outputKey == null || outputKey.isBlank()) ? null : outputKey.trim();
        this.fn = Objects.requireNonNull(fn, "fn");
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String declaredOutputKey() {
        return outputKey;
    }

    @Override
    public FlowResult execute(FlowContext context) {
        Objects.requireNonNull(context, "context");
        long startNanos = System.nanoTime();
        int iter = context.loopIteration();
        context.notifyNodeStarted(name, "step", iter);

        FlowResult result = null;
        try {
            if (context.abortSignal().isAborted()) {
                result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos),
                        null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                return result;
            }

            String raw = fn.apply(context);
            if (context.abortSignal().isAborted()) {
                result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos),
                        null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                return result;
            }

            String out = raw != null ? raw : "";
            context.setLastOutput(out);
            Map<String, Object> outputs = new LinkedHashMap<>();
            if (outputKey != null) {
                context.put(outputKey, out);
                outputs.put(outputKey, out);
            }
            result = FlowResult.completed(name, out, outputs, TokenUsage.ZERO, elapsedMs(startNanos), null);
            return result;
        } catch (AbortSignal.AbortedException aborted) {
            result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, aborted);
            return result;
        } catch (RuntimeException ex) {
            result = FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, ex);
            return result;
        } finally {
            FlowResult finalRes = result != null
                    ? result
                    : FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("StepFlowNode exited without result"));
            context.notifyNodeFinished(name, "step", finalRes.status(), finalRes.durationMs(), finalRes.totalUsage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
