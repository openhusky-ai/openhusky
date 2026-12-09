package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic sequential pipeline {@link FlowNode}.
 * Immediately stops and returns when any child returns {@link FlowStatus#SUSPENDED_WAITING_APPROVAL},
 * {@link FlowStatus#ABORTED}, or {@link FlowStatus#FAILED}.
 */
public final class SequentialFlowNode implements FlowNode {

    private final String name;
    private final List<FlowNode> nodes;

    SequentialFlowNode(String name, List<FlowNode> nodes) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("SequentialFlowNode name must not be blank");
        }
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("SequentialFlowNode requires at least one child node");
        }
        for (FlowNode node : nodes) {
            Objects.requireNonNull(node, "SequentialFlowNode child node must not be null");
        }
        this.name = name.trim();
        this.nodes = List.copyOf(nodes);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public FlowResult execute(FlowContext context) {
        Objects.requireNonNull(context, "context");
        long startNanos = System.nanoTime();
        int iter = context.loopIteration();
        context.notifyNodeStarted(name, "sequential", iter);

        FlowResult result = null;
        try {
            TokenUsage totalUsage = TokenUsage.ZERO;
            Map<String, Object> accumulatedOutputs = new LinkedHashMap<>();
            String lastOutput = context.lastOutput();
            FlowResult lastChild = null;

            for (FlowNode node : nodes) {
                if (context.abortSignal().isAborted()) {
                    result = FlowResult.aborted(
                            name, accumulatedOutputs, totalUsage, elapsedMs(startNanos),
                            null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                    return result;
                }
                FlowResult child = node.execute(context);
                lastChild = child;
                totalUsage = totalUsage.plus(child.totalUsage());
                if (!child.outputs().isEmpty()) {
                    accumulatedOutputs.putAll(child.outputs());
                }
                if (!child.isCompleted()) {
                    result = new FlowResult(
                            name,
                            child.status(),
                            child.output(),
                            accumulatedOutputs,
                            totalUsage,
                            elapsedMs(startNanos),
                            child.branchResults(),
                            child.pendingApproval(),
                            child.suspendedSessionId(),
                            child.suspendedNodeName(),
                            child.agentRunResult(),
                            child.error()
                    );
                    return result;
                }
                lastOutput = child.output();
            }

            result = FlowResult.completed(
                    name, lastOutput, accumulatedOutputs, totalUsage, elapsedMs(startNanos),
                    lastChild != null ? lastChild.agentRunResult() : null);
            return result;
        } finally {
            FlowResult finalRes = result != null
                    ? result
                    : FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("SequentialFlowNode exited without result"));
            context.notifyNodeFinished(name, "sequential", finalRes.status(), finalRes.durationMs(), finalRes.totalUsage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
