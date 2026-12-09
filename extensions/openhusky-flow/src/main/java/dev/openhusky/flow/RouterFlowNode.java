package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Deterministic or classifier-backed conditional router {@link FlowNode}.
 * Fail-closed when no route matches and {@code fallback == null}.
 */
public final class RouterFlowNode implements FlowNode {

    private final String name;
    private final Function<FlowContext, String> selector;
    private final Map<String, FlowNode> routes;
    private final FlowNode fallback;

    RouterFlowNode(String name,
                   Function<FlowContext, String> selector,
                   Map<String, FlowNode> routes,
                   FlowNode fallback) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("RouterFlowNode name must not be blank");
        }
        this.name = name.trim();
        this.selector = Objects.requireNonNull(selector, "selector");
        this.routes = routes == null || routes.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(routes));
        this.fallback = fallback;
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
        context.notifyNodeStarted(name, "router", iter);

        FlowResult result = null;
        try {
            if (context.abortSignal().isAborted()) {
                result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos),
                        null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                return result;
            }
            String key = selector.apply(context);
            if (context.abortSignal().isAborted()) {
                result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos),
                        null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                return result;
            }

            FlowNode target = key != null ? routes.get(key) : null;
            if (target == null) {
                target = fallback;
            }
            if (target == null) {
                result = FlowResult.failed(
                        name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                        new IllegalStateException("Router '" + name + "' found no route for key '" + key
                                + "' and no fallback was configured"));
                return result;
            }

            FlowResult routed = target.execute(context);
            result = new FlowResult(
                    name,
                    routed.status(),
                    routed.output(),
                    routed.outputs(),
                    routed.totalUsage(),
                    elapsedMs(startNanos),
                    routed.branchResults(),
                    routed.pendingApproval(),
                    routed.suspendedSessionId(),
                    routed.suspendedNodeName(),
                    routed.agentRunResult(),
                    routed.error()
            );
            return result;
        } catch (AbortSignal.AbortedException aborted) {
            result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, aborted);
            return result;
        } catch (RuntimeException ex) {
            result = FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, ex);
            return result;
        } finally {
            FlowResult res = result != null
                    ? result
                    : FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("RouterFlowNode exited without result"));
            context.notifyNodeFinished(name, "router", res.status(), res.durationMs(), res.totalUsage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
