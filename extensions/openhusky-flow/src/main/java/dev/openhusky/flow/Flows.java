package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.runtime.AgentRuntime;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Primary fluent factory &amp; runner API for {@code openhusky-flow} deterministic orchestration.
 */
public final class Flows {

    private Flows() {}

    /**
     * Runs a root {@link FlowNode} with top-level {@code FlowStarted} / {@code FlowFinished}
     * observer bracketing.
     */
    public static FlowResult run(FlowNode root, FlowContext context) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(context, "context");
        long startNanos = System.nanoTime();
        String rootName = root.name();
        context.notifyFlowStarted(rootName);

        FlowResult result = null;
        try {
            result = root.execute(context);
            if (result == null) {
                result = FlowResult.failed(
                        rootName, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                        new IllegalStateException("Root FlowNode '" + rootName + "' returned null"));
            }
            return result;
        } catch (AbortSignal.AbortedException aborted) {
            result = FlowResult.aborted(rootName, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, aborted);
            return result;
        } catch (RuntimeException ex) {
            result = FlowResult.failed(rootName, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, ex);
            return result;
        } finally {
            FlowResult finalRes = result != null
                    ? result
                    : FlowResult.failed(rootName, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("Flow exited without result"));
            context.notifyFlowFinished(rootName, finalRes.status(), elapsedMs(startNanos), finalRes.totalUsage());
        }
    }

    /** LLM Agent node wrapping an existing {@link AgentRuntime}. */
    public static AgentFlowNode.Builder agent(String name, AgentRuntime runtime) {
        return AgentFlowNode.builder(name, runtime);
    }

    /** Pure Java deterministic transformation / API / validation node (0 LLM tokens). */
    public static FlowNode step(String name, Function<FlowContext, String> fn) {
        return new StepFlowNode(name, null, fn);
    }

    /** Pure Java deterministic node storing its result under {@code outputKey} in {@link FlowContext}. */
    public static FlowNode step(String name, String outputKey, Function<FlowContext, String> fn) {
        return new StepFlowNode(name, outputKey, fn);
    }

    /** Sequential pipeline: stops immediately on {@code SUSPENDED_WAITING_APPROVAL}, {@code ABORTED}, or {@code FAILED}. */
    public static FlowNode sequential(String name, FlowNode... nodes) {
        Objects.requireNonNull(nodes, "nodes");
        return new SequentialFlowNode(name, Arrays.asList(nodes));
    }

    /** Sequential pipeline: stops immediately on {@code SUSPENDED_WAITING_APPROVAL}, {@code ABORTED}, or {@code FAILED}. */
    public static FlowNode sequential(String name, List<FlowNode> nodes) {
        return new SequentialFlowNode(name, nodes);
    }

    /** Parallel fan-out/join on {@code HuskyExecutors} virtual threads with mandatory isolated child sessions. */
    public static FlowNode parallel(String name, FlowNode... branches) {
        return parallel(name, FailurePolicy.FAIL_FAST, branches);
    }

    /** Parallel fan-out/join with explicit {@link FailurePolicy} and mandatory isolated child sessions. */
    public static FlowNode parallel(String name, FailurePolicy failurePolicy, FlowNode... branches) {
        Objects.requireNonNull(branches, "branches");
        return ParallelFlowNode.builder(name)
                .failurePolicy(failurePolicy)
                .branches(branches)
                .build();
    }

    /** Builder for configuring {@link ParallelFlowNode} with custom {@code joinOutputCombiner} or {@code FailurePolicy}. */
    public static ParallelFlowNode.Builder parallelBuilder(String name) {
        return ParallelFlowNode.builder(name);
    }

    /** Deterministic or classifier-backed conditional router (fail-closed if no route &amp; no fallback). */
    public static FlowNode route(String name,
                                 Function<FlowContext, String> selector,
                                 Map<String, FlowNode> routes,
                                 FlowNode fallback) {
        return new RouterFlowNode(name, selector, routes, fallback);
    }

    /** Post-condition bounded loop (e.g., Draft -> Critique -> Revise). Rejects {@code maxIterations < 1}. */
    public static FlowNode loop(String name,
                                FlowNode body,
                                Predicate<FlowContext> continueCondition,
                                int maxIterations) {
        return new LoopFlowNode(name, body, continueCondition, maxIterations, true);
    }

    /** Pre-condition bounded loop. Rejects {@code maxIterations < 1}. */
    public static FlowNode whileLoop(String name,
                                     Predicate<FlowContext> continueCondition,
                                     FlowNode body,
                                     int maxIterations) {
        return new LoopFlowNode(name, body, continueCondition, maxIterations, false);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
