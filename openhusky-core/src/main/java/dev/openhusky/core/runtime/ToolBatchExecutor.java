package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.StaleSessionWriteException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Orchestrates tool-call batches: partitions {@code PARALLEL_SAFE} vs {@code SEQUENTIAL} tools,
 * dispatches parallel batches onto {@code runtime.toolExecutor()}, drains mid-turn steering queues,
 * and closes {@link BatchResultLedger} atomically on completion or abort.
 */
final class ToolBatchExecutor {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;

    ToolBatchExecutor(AgentRuntime runtime,
                      String sessionId,
                      Principal principal,
                      ToolInvocationRunner toolRunner) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.toolRunner = toolRunner;
    }

    BatchResultLedger newLedger(long fencingToken) {
        Consumer<Message> msgAppender = msg -> runtime.sessionStore().appendToLeafFenced(
                sessionId, fencingToken, parentId -> new SessionEntry.MessageEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), msg));
        BiConsumer<String, Map<String, Object>> patchAppender = (ns, patch) -> runtime.sessionStore().appendToLeafFenced(
                sessionId, fencingToken, parentId -> new SessionEntry.StatePatchEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), ns, patch));
        return new BatchResultLedger(sessionId, msgAppender, patchAppender);
    }

    ToolBatchOutcome executeToolBatch(String runId,
                                      int turnIndex,
                                      int stepIndex,
                                      String assistantMessageEntryId,
                                      List<ContentBlock.ToolCallBlock> calls,
                                      EffectiveRunConfig runConfig,
                                      AgentSession.ModelBinding binding,
                                      Supplier<String> steeringDrainer,
                                      AbortSignal signal,
                                      Map<String, Object> inheritedAttributes,
                                      Consumer<AgentEvent> emitter,
                                      long fencingToken,
                                      EagerToolDispatcher eagerDispatcher) {
        BatchResultLedger ledger = newLedger(fencingToken);
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();

        try {
            signal.throwIfAborted();
            String earlySteering = steeringDrainer.get();
            if (earlySteering != null && !calls.isEmpty()) {
                if (eagerDispatcher != null) {
                    eagerDispatcher.cancelAndDiscard();
                }
                for (ContentBlock.ToolCallBlock call : calls) {
                    ledger.recordSkipped(call);
                }
                return new ToolBatchOutcome(
                        ledger.snapshotOrdered(calls), ledger.snapshotMetadata(), earlySteering, calls.size(), null);
            }

            List<EagerToolDispatcher.EagerTask> matchedEager = new ArrayList<>();
            List<ContentBlock.ToolCallBlock> remainingCalls = new ArrayList<>(calls.size());
            if (eagerDispatcher != null) {
                for (ContentBlock.ToolCallBlock call : calls) {
                    EagerToolDispatcher.EagerTask claimed = eagerDispatcher.claimMatched(call, policyStateSupplier);
                    if (claimed != null) {
                        matchedEager.add(claimed);
                    } else {
                        remainingCalls.add(call);
                    }
                }
                eagerDispatcher.cancelRemaining();
            } else {
                remainingCalls.addAll(calls);
            }

            PermissionPolicy batchPolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier).policy();
            List<ContentBlock.ToolCallBlock> parallelSafe = new ArrayList<>();
            List<ContentBlock.ToolCallBlock> sequential = new ArrayList<>();
            for (ContentBlock.ToolCallBlock call : remainingCalls) {
                AgentTool tool = runtime.tools().get(call.name());
                PermissionPolicy.Decision perm = tool != null ? batchPolicy.evaluate(tool) : batchPolicy.evaluate(call.name());
                if (tool != null
                        && tool.executionMode() == ToolExecutionMode.PARALLEL_SAFE
                        && perm == PermissionPolicy.Decision.ALLOW) {
                    parallelSafe.add(call);
                } else {
                    sequential.add(call);
                }
            }

            // Single-call fast path: execute directly on the sequential path with zero outer parallel wrapper.
            if (parallelSafe.size() == 1) {
                sequential.add(0, parallelSafe.remove(0));
            }

            if (!matchedEager.isEmpty()) {
                for (EagerToolDispatcher.EagerTask task : matchedEager) {
                    signal.throwIfAborted();
                    ContentBlock.ToolCallBlock call = task.call();
                    AgentLoop.emit(emitter, new AgentEvent.ToolCallStarted(
                            sessionId, runId, call.id(), call.name(), call.argumentsJson(), Instant.now()));
                    task.attachAndReplayProgress(emitter);
                }
                for (EagerToolDispatcher.EagerTask task : matchedEager) {
                    signal.throwIfAborted();
                    EagerToolDispatcher.EagerOutcome outcome = task.await(signal);
                    ledger.commitAndEmit(
                            runId,
                            task.call(),
                            outcome.result(),
                            outcome.executionMs(),
                            0L,
                            outcome.executionMs(),
                            true,
                            emitter);
                    signal.throwIfAborted();
                }
            }

            if (parallelSafe.size() > 1) {
                List<PreparedParallelCall> runnableParallel = new ArrayList<>(parallelSafe.size());
                List<ContentBlock.ToolCallBlock> movedToSequential = new ArrayList<>();

                for (ContentBlock.ToolCallBlock call : parallelSafe) {
                    signal.throwIfAborted();
                    String toolName = call.name();
                    AgentTool tool = runtime.tools().get(toolName);
                    AgentSession.PolicyState beforePolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
                    PermissionPolicy.Decision decision = tool != null
                            ? beforePolicy.policy().evaluate(tool)
                            : PermissionPolicy.Decision.DENY;

                    if (tool != null && decision == PermissionPolicy.Decision.REQUIRE_APPROVAL) {
                        // Policy changed between classification and pre-flight; run HITL approval sequentially.
                        movedToSequential.add(call);
                        continue;
                    }

                    long startNanos = System.nanoTime();
                    AgentLoop.emit(emitter, new AgentEvent.ToolCallStarted(
                            sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));
                    signal.throwIfAborted();

                    if (tool == null) {
                        ledger.commitAndEmit(runId, call, ToolResult.error("Unknown tool: " + toolName),
                                elapsedMillis(startNanos), 0L, 0L, false, emitter);
                        signal.throwIfAborted();
                        continue;
                    }
                    if (decision == PermissionPolicy.Decision.DENY) {
                        ledger.commitAndEmit(runId, call, ToolResult.error("Permission denied for tool: " + toolName),
                                elapsedMillis(startNanos), 0L, 0L, false, emitter);
                        signal.throwIfAborted();
                        continue;
                    }

                    final Map<String, Object> parsedArgs;
                    try {
                        parsedArgs = ToolInvocationRunner.parseArgsStrict(call.argumentsJson());
                    } catch (Exception ex) {
                        ledger.commitAndEmit(runId, call,
                                ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                                elapsedMillis(startNanos), 0L, 0L, false, emitter);
                        signal.throwIfAborted();
                        continue;
                    }

                    runnableParallel.add(new PreparedParallelCall(call, tool, beforePolicy, parsedArgs, startNanos));
                }

                if (!movedToSequential.isEmpty()) {
                    sequential.addAll(0, movedToSequential);
                }

                if (!runnableParallel.isEmpty()) {
                    signal.throwIfAborted();
                    Map<String, Map<String, Object>> projectedState =
                            SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();
                    dispatchParallelCalls(
                            runId, runnableParallel, projectedState, runConfig,
                            signal, inheritedAttributes, emitter, ledger);
                    signal.throwIfAborted();
                }
            }

            return executeSequentialCalls(
                    runId, turnIndex, stepIndex, assistantMessageEntryId, calls, sequential,
                    ledger, runConfig, binding, steeringDrainer, signal, inheritedAttributes, emitter, fencingToken);
        } catch (StaleSessionWriteException stale) {
            ledger.closeWithoutPersisting();
            throw stale;
        } catch (AbortSignal.AbortedException aborted) {
            // Atomically close ledger and persist real results for already-completed tools so late workers
            // can never overwrite results or leak post-RunFinished writes/events.
            ledger.closeAndPersistAborted(calls);
            throw aborted;
        } catch (Throwable ex) {
            // Ensure no unexpected exception can leave the ledger open or leave persisted ToolCallBlocks
            // without a matching ToolMessage.
            ledger.closeAndPersistAborted(calls);
            throw ex;
        } finally {
            if (eagerDispatcher != null) {
                eagerDispatcher.cancelAndDiscard();
            }
        }
    }

    ToolBatchOutcome continueRemainingBatch(String runId,
                                            int turnIndex,
                                            int stepIndex,
                                            String assistantMessageEntryId,
                                            List<ContentBlock.ToolCallBlock> allOriginalCalls,
                                            List<ContentBlock.ToolCallBlock> remainingCalls,
                                            BatchResultLedger ledger,
                                            EffectiveRunConfig runConfig,
                                            AgentSession.ModelBinding binding,
                                            Supplier<String> steeringDrainer,
                                            AbortSignal signal,
                                            Map<String, Object> inheritedAttributes,
                                            Consumer<AgentEvent> emitter,
                                            long fencingToken) {
        try {
            return executeSequentialCalls(
                    runId, turnIndex, stepIndex, assistantMessageEntryId, allOriginalCalls,
                    remainingCalls != null ? remainingCalls : List.of(),
                    ledger, runConfig, binding, steeringDrainer, signal, inheritedAttributes, emitter, fencingToken);
        } catch (StaleSessionWriteException stale) {
            ledger.closeWithoutPersisting();
            throw stale;
        } catch (AbortSignal.AbortedException aborted) {
            ledger.closeAndPersistAborted(allOriginalCalls);
            throw aborted;
        } catch (Throwable ex) {
            ledger.closeAndPersistAborted(allOriginalCalls);
            throw ex;
        }
    }

    private ToolBatchOutcome executeSequentialCalls(String runId,
                                                    int turnIndex,
                                                    int stepIndex,
                                                    String assistantMessageEntryId,
                                                    List<ContentBlock.ToolCallBlock> allCalls,
                                                    List<ContentBlock.ToolCallBlock> sequential,
                                                    BatchResultLedger ledger,
                                                    EffectiveRunConfig runConfig,
                                                    AgentSession.ModelBinding binding,
                                                    Supplier<String> steeringDrainer,
                                                    AbortSignal signal,
                                                    Map<String, Object> inheritedAttributes,
                                                    Consumer<AgentEvent> emitter,
                                                    long fencingToken) {
        signal.throwIfAborted();
        String steering = steeringDrainer.get();
        int skipped = 0;
        if (steering != null && !sequential.isEmpty()) {
            for (ContentBlock.ToolCallBlock call : sequential) {
                ledger.recordSkipped(call);
                skipped++;
            }
            return new ToolBatchOutcome(ledger.snapshotOrdered(allCalls), ledger.snapshotMetadata(), steering, skipped, null);
        }

        for (int i = 0; i < sequential.size(); i++) {
            signal.throwIfAborted();
            if (i > 0) {
                String midSteering = steeringDrainer.get();
                if (midSteering != null) {
                    for (int j = i; j < sequential.size(); j++) {
                        ledger.recordSkipped(sequential.get(j));
                        skipped++;
                    }
                    return new ToolBatchOutcome(ledger.snapshotOrdered(allCalls), ledger.snapshotMetadata(), midSteering, skipped, null);
                }
            }
            ContentBlock.ToolCallBlock call = sequential.get(i);
            ToolInvocationRunner.SingleToolOutcome outcome = toolRunner.executeSingleTool(
                    runId, call, runConfig, signal, inheritedAttributes, emitter, ledger, fencingToken);
            if (outcome.isSuspended()) {
                ToolInvocationRunner.SuspendRequest sr = outcome.suspendRequest();
                List<ContentBlock.ToolCallBlock> remaining = (i + 1 < sequential.size())
                        ? List.copyOf(sequential.subList(i + 1, sequential.size()))
                        : List.of();
                String approvalId = UUID.randomUUID().toString();
                List<ContentBlock.ToolResultBlock> completed = ledger.snapshotCompleted(allCalls);
                Map<String, Map<String, Object>> completedDetails = ledger.snapshotToolDetails();
                Map<String, String> completedMods = ledger.snapshotApprovalModifications();
                String modelId = binding != null && binding.model() != null ? binding.model().id() : null;
                String providerId = binding != null && binding.model() != null ? binding.model().provider() : null;

                runtime.sessionStore().appendToLeafFenced(sessionId, fencingToken, parentId ->
                        new SessionEntry.PendingApprovalEntry(
                                UUID.randomUUID().toString(),
                                parentId,
                                Instant.now(),
                                approvalId,
                                runId,
                                turnIndex,
                                stepIndex,
                                SessionEntry.PendingApprovalEntry.STATUS_PENDING,
                                assistantMessageEntryId,
                                sr.call().id(),
                                sr.call().name(),
                                sr.call().argumentsJson(),
                                sr.reason(),
                                remaining,
                                completed,
                                completedDetails,
                                completedMods,
                                modelId,
                                providerId,
                                sr.policyFingerprint(),
                                Map.of()
                        ));
                ledger.closeWithoutPersisting();
                AgentLoop.emit(emitter, new AgentEvent.ApprovalRequested(
                        sessionId, runId, approvalId, sr.call().id(), sr.call().name(),
                        sr.call().argumentsJson(), sr.reason(), Instant.now()));
                PendingApprovalInfo info = new PendingApprovalInfo(
                        approvalId, runId, sr.call().id(), sr.call().name(), sr.call().argumentsJson(), sr.reason());
                return new ToolBatchOutcome(List.of(), Map.of(), null, 0, info);
            }
            signal.throwIfAborted();
        }

        signal.throwIfAborted();
        if (steering == null) {
            steering = steeringDrainer.get();
        }
        return new ToolBatchOutcome(ledger.snapshotOrdered(allCalls), ledger.snapshotMetadata(), steering, skipped, null);
    }

    private void dispatchParallelCalls(String runId,
                                       List<PreparedParallelCall> runnableParallel,
                                       Map<String, Map<String, Object>> projectedState,
                                       EffectiveRunConfig runConfig,
                                       AbortSignal signal,
                                       Map<String, Object> inheritedAttributes,
                                       Consumer<AgentEvent> emitter,
                                       BatchResultLedger ledger) {
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        List<Future<?>> workerFutures = new CopyOnWriteArrayList<>();
        List<CompletableFuture<ContentBlock.ToolResultBlock>> completions = new CopyOnWriteArrayList<>();
        List<PendingParallelCall> pendingCalls = new ArrayList<>(runnableParallel.size());
        List<AbortSignal.Controller> toolAborts = new CopyOnWriteArrayList<>();

        try (AutoCloseable batchAbortReg = signal.onAbort(() ->
                cancelParallelTasks(toolAborts, workerFutures, completions, signal))) {
            for (PreparedParallelCall prep : runnableParallel) {
                if (signal.isAborted()) {
                    cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                    throw new AbortSignal.AbortedException(signal.reason());
                }

                // Finding 3 Check #1: verify policy right before dispatch (after SessionProjector I/O).
                String preDispatchPolicyErr = toolRunner.verifyPolicyBeforeExecution(
                        prep.tool(), prep.beforePolicy(), false, policyStateSupplier);
                if (preDispatchPolicyErr != null) {
                    ledger.commitAndEmit(runId, prep.call(), ToolResult.error(preDispatchPolicyErr), prep.startNanos(), emitter);
                    signal.throwIfAborted();
                    continue;
                }

                Map<String, Object> attrs = new LinkedHashMap<>();
                if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
                    attrs.putAll(inheritedAttributes);
                }
                if (runConfig.toolAttributes() != null && !runConfig.toolAttributes().isEmpty()) {
                    attrs.putAll(runConfig.toolAttributes());
                }
                attrs.put("projectedState", projectedState);
                attrs.put(ToolContext.ATTR_APPROVAL_WAIT_MS, 0L);
                attrs.put(ToolContext.ATTR_EAGER, Boolean.FALSE);

                ContentBlock.ToolCallBlock call = prep.call();
                AgentTool tool = prep.tool();
                String toolName = tool.spec().name();
                Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : runConfig.toolTimeout();
                boolean hasPositiveTimeout = effectiveTimeout != null
                        && !effectiveTimeout.isZero()
                        && !effectiveTimeout.isNegative();

                AbortSignal.Controller toolAbort = AbortSignal.createLinked(signal);
                toolAborts.add(toolAbort);
                ToolContext toolContext = new ToolContext(
                        sessionId,
                        runId,
                        call.id(),
                        principal,
                        toolAbort.signal(),
                        msg -> AgentLoop.emit(emitter, new AgentEvent.ToolCallProgress(
                                sessionId, runId, call.id(), toolName, msg, Instant.now())),
                        attrs
                );

                CompletableFuture<ContentBlock.ToolResultBlock> completion = new CompletableFuture<>();
                completions.add(completion);
                AtomicBoolean done = new AtomicBoolean(false);
                AtomicReference<Future<?>> workerFutureRef = new AtomicReference<>();

                long deadlineNanos = 0L;
                if (hasPositiveTimeout) {
                    long timeoutNanos = effectiveTimeout.toNanos();
                    deadlineNanos = System.nanoTime() + timeoutNanos;
                    // Register per-call timeout watchdog at DISPATCH time so even tasks stuck queued
                    // behind a hung tool on a bounded pool time out promptly.
                    Executor delayed = CompletableFuture.delayedExecutor(timeoutNanos, TimeUnit.NANOSECONDS);
                    delayed.execute(() -> {
                        if (!done.get() && done.compareAndSet(false, true)) {
                            if (signal.isAborted()) {
                                toolAbort.abort(signal.reason());
                                Future<?> wf = workerFutureRef.get();
                                if (wf != null) {
                                    wf.cancel(true);
                                }
                                completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                                return;
                            }
                            String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                            toolAbort.abort(timeoutMsg);
                            Future<?> wf = workerFutureRef.get();
                            if (wf != null) {
                                wf.cancel(true);
                            }
                            ContentBlock.ToolResultBlock timeoutBlock = ledger.commitAndEmit(
                                    runId, call, ToolResult.error(timeoutMsg), prep.startNanos(), emitter);
                            completion.complete(timeoutBlock);
                        }
                    });
                }

                pendingCalls.add(new PendingParallelCall(
                        completion, call, toolName, effectiveTimeout, prep.startNanos(),
                        hasPositiveTimeout, deadlineNanos, done, toolAbort, workerFutureRef));

                // Single-layer submission onto runtime.toolExecutor() — never nests another submit!
                final Future<?> submitted;
                try {
                    submitted = runtime.toolExecutor().submit(() -> {
                        long execStartNanos = System.nanoTime();
                        try {
                            if (done.get()) {
                                return;
                            }
                            if (signal.isAborted()) {
                                if (done.compareAndSet(false, true)) {
                                    completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                                }
                                return;
                            }

                            execStartNanos = System.nanoTime();
                            ToolResult result = toolRunner.invokeToolChain(
                                    new ToolInterceptor.Invocation(tool, toolContext, prep.parsedArgs()),
                                    prep.beforePolicy(),
                                    false,
                                    policyStateSupplier);
                            long executionMs = elapsedMillis(execStartNanos);
                            // Do NOT discard a completed tool's normal ToolResult on concurrent abort.
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            if (done.compareAndSet(false, true)) {
                                long durationMs = Math.max(executionMs, elapsedMillis(prep.startNanos()));
                                ContentBlock.ToolResultBlock committed = ledger.commitAndEmit(
                                        runId, call, result, durationMs, 0L, executionMs, false, emitter);
                                completion.complete(committed);
                            }
                        } catch (AbortSignal.AbortedException aborted) {
                            long executionMs = elapsedMillis(execStartNanos);
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            if (done.compareAndSet(false, true)) {
                                if (signal.isAborted()) {
                                    completion.completeExceptionally(aborted);
                                } else {
                                    long durationMs = Math.max(executionMs, elapsedMillis(prep.startNanos()));
                                    ContentBlock.ToolResultBlock abortedBlock = ledger.commitAndEmit(
                                            runId, call,
                                            ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                                            durationMs, 0L, executionMs, false, emitter);
                                    completion.complete(abortedBlock);
                                }
                            }
                        } catch (Throwable ex) {
                            long executionMs = elapsedMillis(execStartNanos);
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            if (done.compareAndSet(false, true)) {
                                if (signal.isAborted()) {
                                    completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                                } else if (ex instanceof Error err) {
                                    completion.completeExceptionally(err);
                                } else {
                                    long durationMs = Math.max(executionMs, elapsedMillis(prep.startNanos()));
                                    ContentBlock.ToolResultBlock errBlock = ledger.commitAndEmit(
                                            runId, call,
                                            ToolResult.error("Tool execution failed: " + ex.getMessage()),
                                            durationMs, 0L, executionMs, false, emitter);
                                    completion.complete(errBlock);
                                }
                            }
                        } finally {
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            toolAbort.close();
                        }
                    });
                } catch (RejectedExecutionException rejected) {
                    if (done.compareAndSet(false, true)) {
                        if (signal.isAborted()) {
                            completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                        } else {
                            ContentBlock.ToolResultBlock errBlock = ledger.commitAndEmit(
                                    runId, call,
                                    ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage()),
                                    prep.startNanos(), emitter);
                            completion.complete(errBlock);
                        }
                    }
                    toolAbort.close();
                    continue;
                }
                workerFutureRef.set(submitted);
                workerFutures.add(submitted);
                if (signal.isAborted() || toolAbort.signal().isAborted()) {
                    submitted.cancel(true);
                }
            }

            if (signal.isAborted()) {
                cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                throw new AbortSignal.AbortedException(signal.reason());
            }

            long graceNanos = TimeUnit.SECONDS.toNanos(2);
            for (PendingParallelCall pending : pendingCalls) {
                CompletableFuture<ContentBlock.ToolResultBlock> cf = pending.completion();
                try {
                    if (!pending.hasPositiveTimeout()) {
                        cf.get();
                    } else {
                        long remainingNanos = Math.max(1L, (pending.deadlineNanos() + graceNanos) - System.nanoTime());
                        try {
                            cf.get(remainingNanos, TimeUnit.NANOSECONDS);
                        } catch (TimeoutException te) {
                            if (pending.done().compareAndSet(false, true)) {
                                if (signal.isAborted()) {
                                    pending.toolAbort().abort(signal.reason());
                                    Future<?> wf = pending.workerFutureRef().get();
                                    if (wf != null) {
                                        wf.cancel(true);
                                    }
                                    throw new AbortSignal.AbortedException(signal.reason());
                                }
                                String timeoutMsg = "Tool '" + pending.toolName() + "' timed out after " + pending.effectiveTimeout();
                                pending.toolAbort().abort(timeoutMsg);
                                Future<?> wf = pending.workerFutureRef().get();
                                if (wf != null) {
                                    wf.cancel(true);
                                }
                                ContentBlock.ToolResultBlock timeoutBlock = ledger.commitAndEmit(
                                        runId, pending.call(), ToolResult.error(timeoutMsg), pending.startNanos(), emitter);
                                cf.complete(timeoutBlock);
                            } else {
                                cf.get(graceNanos, TimeUnit.NANOSECONDS);
                            }
                        }
                    }
                } catch (TimeoutException te) {
                    if (signal.isAborted()) {
                        cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    String timeoutMsg = "Tool '" + pending.toolName() + "' timed out after " + pending.effectiveTimeout();
                    pending.toolAbort().abort(timeoutMsg);
                    Future<?> wf = pending.workerFutureRef().get();
                    if (wf != null) {
                        wf.cancel(true);
                    }
                    ledger.commitAndEmit(runId, pending.call(), ToolResult.error(timeoutMsg), pending.startNanos(), emitter);
                } catch (CancellationException ce) {
                    cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                    if (signal.isAborted()) {
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    throw ce;
                } catch (InterruptedException ie) {
                    cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                    if (signal.isAborted()) {
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while awaiting parallel tool execution", ie);
                } catch (ExecutionException ee) {
                    Throwable cause = ee.getCause();
                    if (cause instanceof AbortSignal.AbortedException ae) {
                        cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                        throw ae;
                    }
                    if (signal.isAborted()) {
                        cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    if (cause instanceof Error err) {
                        throw err;
                    }
                    throw new RuntimeException(cause);
                }
            }
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        } finally {
            for (AbortSignal.Controller tc : toolAborts) {
                tc.close();
            }
        }
    }

    private static void cancelParallelTasks(List<AbortSignal.Controller> toolAborts,
                                            List<Future<?>> workerFutures,
                                            List<CompletableFuture<ContentBlock.ToolResultBlock>> completions,
                                            AbortSignal signal) {
        String reason = signal.reason();
        AbortSignal.AbortedException ae = new AbortSignal.AbortedException(reason != null ? reason : "Aborted");
        for (AbortSignal.Controller tc : toolAborts) {
            tc.abort(reason);
        }
        for (Future<?> f : workerFutures) {
            f.cancel(true);
        }
        for (CompletableFuture<ContentBlock.ToolResultBlock> cf : completions) {
            cf.completeExceptionally(ae);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    record ToolBatchOutcome(
            List<ContentBlock.ToolResultBlock> results,
            Map<String, Object> metadata,
            String steeringText,
            int skippedCount,
            PendingApprovalInfo suspendedApproval
    ) {}

    private record PendingParallelCall(
            CompletableFuture<ContentBlock.ToolResultBlock> completion,
            ContentBlock.ToolCallBlock call,
            String toolName,
            Duration effectiveTimeout,
            long startNanos,
            boolean hasPositiveTimeout,
            long deadlineNanos,
            AtomicBoolean done,
            AbortSignal.Controller toolAbort,
            AtomicReference<Future<?>> workerFutureRef
    ) {}

    private record PreparedParallelCall(
            ContentBlock.ToolCallBlock call,
            AgentTool tool,
            AgentSession.PolicyState beforePolicy,
            Map<String, Object> parsedArgs,
            long startNanos
    ) {}
}
