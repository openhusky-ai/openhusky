package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Bounded iterative {@link FlowNode} supporting both post-condition ({@link Flows#loop})
 * and pre-condition ({@link Flows#whileLoop}) semantics with mandatory {@code maxIterations >= 1}.
 */
public final class LoopFlowNode implements FlowNode {

    private final String name;
    private final FlowNode body;
    private final Predicate<FlowContext> continueCondition;
    private final int maxIterations;
    private final boolean postCondition;

    LoopFlowNode(String name,
                 FlowNode body,
                 Predicate<FlowContext> continueCondition,
                 int maxIterations,
                 boolean postCondition) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("LoopFlowNode name must not be blank");
        }
        if (maxIterations < 1) {
            throw new IllegalArgumentException("maxIterations must be >= 1, got " + maxIterations);
        }
        this.name = name.trim();
        this.body = Objects.requireNonNull(body, "body");
        this.continueCondition = Objects.requireNonNull(continueCondition, "continueCondition");
        this.maxIterations = maxIterations;
        this.postCondition = postCondition;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public FlowResult execute(FlowContext context) {
        Objects.requireNonNull(context, "context");
        long startNanos = System.nanoTime();
        int outerIter = context.loopIteration();
        context.notifyNodeStarted(name, "loop", outerIter);

        FlowResult result = null;
        int prevIter = outerIter;
        try {
            TokenUsage totalUsage = TokenUsage.ZERO;
            Map<String, Object> accumulatedOutputs = new LinkedHashMap<>();
            String lastOutput = context.lastOutput();
            FlowResult lastBody = null;

            for (int iter = 1; iter <= maxIterations; iter++) {
                if (context.abortSignal().isAborted()) {
                    result = FlowResult.aborted(
                            name, accumulatedOutputs, totalUsage, elapsedMs(startNanos),
                            null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                    return result;
                }
                context.setLoopIteration(iter);
                if (!postCondition && !continueCondition.test(context)) {
                    break;
                }

                FlowResult iterRes = body.execute(context);
                lastBody = iterRes;
                totalUsage = totalUsage.plus(iterRes.totalUsage());
                if (!iterRes.outputs().isEmpty()) {
                    accumulatedOutputs.putAll(iterRes.outputs());
                }
                if (!iterRes.isCompleted()) {
                    result = new FlowResult(
                            name,
                            iterRes.status(),
                            iterRes.output(),
                            accumulatedOutputs,
                            totalUsage,
                            elapsedMs(startNanos),
                            iterRes.branchResults(),
                            iterRes.pendingApproval(),
                            iterRes.suspendedSessionId(),
                            iterRes.suspendedNodeName(),
                            iterRes.agentRunResult(),
                            iterRes.error()
                    );
                    return result;
                }
                lastOutput = iterRes.output();

                if (postCondition && !continueCondition.test(context)) {
                    break;
                }
            }

            result = FlowResult.completed(
                    name, lastOutput, accumulatedOutputs, totalUsage, elapsedMs(startNanos),
                    lastBody != null ? lastBody.agentRunResult() : null);
            return result;
        } catch (AbortSignal.AbortedException aborted) {
            result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, aborted);
            return result;
        } catch (RuntimeException ex) {
            result = FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, ex);
            return result;
        } finally {
            context.setLoopIteration(prevIter);
            FlowResult res = result != null
                    ? result
                    : FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("LoopFlowNode exited without result"));
            context.notifyNodeFinished(name, "loop", res.status(), res.durationMs(), res.totalUsage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
