package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

/**
 * Parallel fan-out/join {@link FlowNode} running each branch on {@link HuskyExecutors} virtual threads
 * with mandatory isolated derived child session IDs and branch-local blackboard writes.
 */
public final class ParallelFlowNode implements FlowNode {

    private final String name;
    private final FailurePolicy failurePolicy;
    private final List<FlowNode> branches;
    private final BiFunction<FlowContext, Map<String, FlowResult>, String> joinOutputCombiner;

    private ParallelFlowNode(Builder builder) {
        this.name = builder.name;
        this.failurePolicy = builder.failurePolicy;
        this.branches = List.copyOf(builder.branches);
        this.joinOutputCombiner = builder.joinOutputCombiner;
        validateBranches(this.name, this.branches);
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    private static void validateBranches(String nodeName, List<FlowNode> branches) {
        if (branches.isEmpty()) {
            throw new IllegalArgumentException("ParallelFlowNode '" + nodeName + "' requires at least one branch");
        }
        Set<String> seenNames = new HashSet<>(branches.size());
        Set<String> seenOutputKeys = new HashSet<>(branches.size());
        for (FlowNode branch : branches) {
            Objects.requireNonNull(branch, "ParallelFlowNode branch must not be null");
            String branchName = branch.name();
            if (branchName == null || branchName.isBlank()) {
                throw new IllegalArgumentException("Parallel branch in '" + nodeName + "' must have a non-blank name");
            }
            if (!seenNames.add(branchName)) {
                throw new IllegalArgumentException(
                        "Duplicate parallel branch name '" + branchName + "' in '" + nodeName + "'");
            }
            if (branch instanceof DeclaredOutputKey dk) {
                String outKey = dk.declaredOutputKey();
                if (outKey != null && !outKey.isBlank() && !seenOutputKeys.add(outKey)) {
                    throw new IllegalArgumentException(
                            "Parallel node '" + nodeName + "' sibling branches declare colliding outputKey '" + outKey + "'");
                }
            }
        }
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
        context.notifyNodeStarted(name, "parallel", iter);

        FlowResult finalResult = null;
        ExecutorService ownedExecutor = null;
        try {
            if (context.abortSignal().isAborted()) {
                finalResult = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos),
                        null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                return finalResult;
            }

            ExecutorService executor = context.executor();
            if (executor == null) {
                ownedExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-flow-");
                executor = ownedExecutor;
            }

            try (AbortSignal.Controller parallelAbort = AbortSignal.createLinked(context.abortSignal())) {
                AtomicReference<FlowResult> firstFailFastTrigger = new AtomicReference<>();
                List<FlowContext> branchContexts = new ArrayList<>(branches.size());
                List<Future<FlowResult>> futures = new ArrayList<>(branches.size());

                for (int i = 0; i < branches.size(); i++) {
                    FlowNode branch = branches.get(i);
                    String childSessionId = context.deriveChildSessionId(branch.name(), i);
                    FlowContext branchCtx = context.deriveForBranch(childSessionId, parallelAbort.signal());
                    branchContexts.add(branchCtx);
                    futures.add(executor.submit(() -> runBranch(branch, branchCtx, parallelAbort, firstFailFastTrigger)));
                }

                Map<String, FlowResult> branchResults = new LinkedHashMap<>(branches.size());
                TokenUsage totalUsage = TokenUsage.ZERO;
                for (int i = 0; i < branches.size(); i++) {
                    FlowNode branch = branches.get(i);
                    FlowResult branchRes = awaitBranchFuture(branch.name(), futures.get(i));
                    branchResults.put(branch.name(), branchRes);
                    totalUsage = totalUsage.plus(branchRes.totalUsage());
                }

                finalResult = aggregateOutcome(
                        context, branchContexts, branchResults, totalUsage,
                        firstFailFastTrigger.get(), startNanos);
                return finalResult;
            }
        } finally {
            if (ownedExecutor != null) {
                HuskyExecutors.close(ownedExecutor);
            }
            FlowResult res = finalResult != null
                    ? finalResult
                    : FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("ParallelFlowNode exited without result"));
            context.notifyNodeFinished(name, "parallel", res.status(), res.durationMs(), res.totalUsage());
        }
    }

    private FlowResult runBranch(FlowNode branch,
                                 FlowContext branchCtx,
                                 AbortSignal.Controller parallelAbort,
                                 AtomicReference<FlowResult> firstFailFastTrigger) {
        long branchStart = System.nanoTime();
        FlowResult res;
        try {
            res = branch.execute(branchCtx);
            if (res == null) {
                res = FlowResult.failed(branch.name(), Map.of(), TokenUsage.ZERO, elapsedMs(branchStart), null,
                        new IllegalStateException("Branch '" + branch.name() + "' returned null FlowResult"));
            }
        } catch (AbortSignal.AbortedException aborted) {
            res = FlowResult.aborted(branch.name(), Map.of(), TokenUsage.ZERO, elapsedMs(branchStart), null, aborted);
        } catch (Throwable ex) {
            res = FlowResult.failed(branch.name(), Map.of(), TokenUsage.ZERO, elapsedMs(branchStart), null, ex);
        }
        if (failurePolicy == FailurePolicy.FAIL_FAST && !res.isCompleted()) {
            if (firstFailFastTrigger.compareAndSet(null, res)) {
                parallelAbort.abort("Parallel branch '" + branch.name() + "' terminated with " + res.status());
            }
        }
        return res;
    }

    private FlowResult awaitBranchFuture(String branchName, Future<FlowResult> future) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException ie) {
                    interrupted = true;
                }
            }
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            return FlowResult.failed(branchName, Map.of(), TokenUsage.ZERO, 0L, null, cause);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private FlowResult aggregateOutcome(FlowContext parentContext,
                                        List<FlowContext> branchContexts,
                                        Map<String, FlowResult> branchResults,
                                        TokenUsage totalUsage,
                                        FlowResult failFastTrigger,
                                        long startNanos) {
        if (failurePolicy == FailurePolicy.FAIL_FAST && failFastTrigger != null) {
            return new FlowResult(
                    name,
                    failFastTrigger.status(),
                    "",
                    Map.of(),
                    totalUsage,
                    elapsedMs(startNanos),
                    branchResults,
                    failFastTrigger.pendingApproval(),
                    failFastTrigger.suspendedSessionId(),
                    failFastTrigger.suspendedNodeName(),
                    failFastTrigger.agentRunResult(),
                    failFastTrigger.error()
            );
        }

        // Merge localWrites of COMPLETED branches in deterministic declaration order, guarding against key collisions.
        Map<String, Object> mergedOutputs = new LinkedHashMap<>();
        Set<String> seenDynamicKeys = new HashSet<>();
        FlowResult firstFailed = null;
        FlowResult firstAborted = null;
        FlowResult firstSuspended = null;

        for (int i = 0; i < branches.size(); i++) {
            FlowNode branch = branches.get(i);
            FlowResult br = branchResults.get(branch.name());
            if (br.isCompleted()) {
                Map<String, Object> localWrites = branchContexts.get(i).snapshotLocalWrites();
                for (String key : localWrites.keySet()) {
                    if (!seenDynamicKeys.add(key)) {
                        IllegalArgumentException collision = new IllegalArgumentException(
                                "Parallel node '" + name + "' sibling branches collided on output key '" + key + "'");
                        return new FlowResult(
                                name, FlowStatus.FAILED, "", mergedOutputs, totalUsage, elapsedMs(startNanos),
                                branchResults, null, null, null, null, collision);
                    }
                }
                parentContext.mergeBranchWrites(localWrites);
                mergedOutputs.putAll(localWrites);
                if (!br.outputs().isEmpty()) {
                    mergedOutputs.putAll(br.outputs());
                }
            } else if (br.isFailed() && firstFailed == null) {
                firstFailed = br;
            } else if (br.isAborted() && firstAborted == null) {
                firstAborted = br;
            } else if (br.isSuspended() && firstSuspended == null) {
                firstSuspended = br;
            }
        }

        if ((parentContext.abortSignal().isAborted() || firstAborted != null) && firstFailed == null) {
            Throwable err = firstAborted != null
                    ? firstAborted.error()
                    : new AbortSignal.AbortedException(parentContext.abortSignal().reason());
            return new FlowResult(
                    name, FlowStatus.ABORTED, "", mergedOutputs, totalUsage, elapsedMs(startNanos),
                    branchResults, null, null, null,
                    firstAborted != null ? firstAborted.agentRunResult() : null, err);
        }
        if (firstFailed != null) {
            return new FlowResult(
                    name, FlowStatus.FAILED, "", mergedOutputs, totalUsage, elapsedMs(startNanos),
                    branchResults, null, null, null, firstFailed.agentRunResult(), firstFailed.error());
        }
        if (firstSuspended != null) {
            return new FlowResult(
                    name, FlowStatus.SUSPENDED_WAITING_APPROVAL, "", mergedOutputs, totalUsage, elapsedMs(startNanos),
                    branchResults, firstSuspended.pendingApproval(), firstSuspended.suspendedSessionId(),
                    firstSuspended.suspendedNodeName(), firstSuspended.agentRunResult(), null);
        }

        String combinedOutput = combineOutputs(parentContext, branchResults);
        parentContext.setLastOutput(combinedOutput);
        return new FlowResult(
                name, FlowStatus.COMPLETED, combinedOutput, mergedOutputs, totalUsage, elapsedMs(startNanos),
                branchResults, null, null, null, null, null);
    }

    private String combineOutputs(FlowContext context, Map<String, FlowResult> branchResults) {
        if (joinOutputCombiner != null) {
            String combined = joinOutputCombiner.apply(context, branchResults);
            return combined != null ? combined : "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, FlowResult> entry : branchResults.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append(entry.getKey()).append(": ").append(entry.getValue().output());
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    public static final class Builder {
        private final String name;
        private FailurePolicy failurePolicy = FailurePolicy.FAIL_FAST;
        private final List<FlowNode> branches = new ArrayList<>();
        private BiFunction<FlowContext, Map<String, FlowResult>, String> joinOutputCombiner;

        private Builder(String name) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("ParallelFlowNode name must not be blank");
            }
            this.name = name.trim();
        }

        public Builder failurePolicy(FailurePolicy failurePolicy) {
            this.failurePolicy = Objects.requireNonNull(failurePolicy, "failurePolicy");
            return this;
        }

        public Builder branch(FlowNode branch) {
            this.branches.add(Objects.requireNonNull(branch, "branch"));
            return this;
        }

        public Builder branches(FlowNode... branches) {
            if (branches != null) {
                for (FlowNode branch : branches) {
                    branch(branch);
                }
            }
            return this;
        }

        public Builder branches(Collection<? extends FlowNode> branches) {
            if (branches != null) {
                for (FlowNode branch : branches) {
                    branch(branch);
                }
            }
            return this;
        }

        public Builder joinOutputCombiner(BiFunction<FlowContext, Map<String, FlowResult>, String> combiner) {
            this.joinOutputCombiner = combiner;
            return this;
        }

        public ParallelFlowNode build() {
            return new ParallelFlowNode(this);
        }
    }
}
