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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Orchestrates tool-call batches: partitions {@code PARALLEL_SAFE} vs {@code SEQUENTIAL} tools,
 * dispatches parallel batches onto {@code runtime.toolExecutor()} via {@link AbortableTaskExecutor},
 * drains mid-turn steering queues, and closes {@link BatchResultLedger} atomically on completion or abort.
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
                reconcileMatchedEagerTasks(runId, matchedEager, signal, emitter, ledger);
            }

            if (parallelSafe.size() > 1) {
                prepareAndDispatchParallelCalls(
                        runId, parallelSafe, sequential, runConfig, signal, inheritedAttributes, emitter, ledger);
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

    private void reconcileMatchedEagerTasks(String runId,
                                            List<EagerToolDispatcher.EagerTask> matchedEager,
                                            AbortSignal signal,
                                            Consumer<AgentEvent> emitter,
                                            BatchResultLedger ledger) {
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

    private void prepareAndDispatchParallelCalls(String runId,
                                                 List<ContentBlock.ToolCallBlock> parallelSafe,
                                                 List<ContentBlock.ToolCallBlock> sequential,
                                                 EffectiveRunConfig runConfig,
                                                 AbortSignal signal,
                                                 Map<String, Object> inheritedAttributes,
                                                 Consumer<AgentEvent> emitter,
                                                 BatchResultLedger ledger) {
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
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
                        AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter);
                signal.throwIfAborted();
                continue;
            }
            if (decision == PermissionPolicy.Decision.DENY) {
                ledger.commitAndEmit(runId, call, ToolResult.error("Permission denied for tool: " + toolName),
                        AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter);
                signal.throwIfAborted();
                continue;
            }

            final Map<String, Object> parsedArgs;
            try {
                parsedArgs = ToolInvocationRunner.parseArgsStrict(call.argumentsJson());
            } catch (Exception ex) {
                ledger.commitAndEmit(runId, call,
                        ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                        AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter);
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
                return persistSuspendedApproval(
                        runId, turnIndex, stepIndex, assistantMessageEntryId, allCalls,
                        sequential, i, outcome.suspendRequest(), ledger, binding, emitter, fencingToken);
            }
            signal.throwIfAborted();
        }

        signal.throwIfAborted();
        if (steering == null) {
            steering = steeringDrainer.get();
        }
        return new ToolBatchOutcome(ledger.snapshotOrdered(allCalls), ledger.snapshotMetadata(), steering, skipped, null);
    }

    private ToolBatchOutcome persistSuspendedApproval(String runId,
                                                      int turnIndex,
                                                      int stepIndex,
                                                      String assistantMessageEntryId,
                                                      List<ContentBlock.ToolCallBlock> allCalls,
                                                      List<ContentBlock.ToolCallBlock> sequential,
                                                      int currentIndex,
                                                      ToolInvocationRunner.SuspendRequest sr,
                                                      BatchResultLedger ledger,
                                                      AgentSession.ModelBinding binding,
                                                      Consumer<AgentEvent> emitter,
                                                      long fencingToken) {
        List<ContentBlock.ToolCallBlock> remaining = (currentIndex + 1 < sequential.size())
                ? List.copyOf(sequential.subList(currentIndex + 1, sequential.size()))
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

    private void dispatchParallelCalls(String runId,
                                       List<PreparedParallelCall> runnableParallel,
                                       Map<String, Map<String, Object>> projectedState,
                                       EffectiveRunConfig runConfig,
                                       AbortSignal signal,
                                       Map<String, Object> inheritedAttributes,
                                       Consumer<AgentEvent> emitter,
                                       BatchResultLedger ledger) {
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        List<AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock>> handles = new CopyOnWriteArrayList<>();

        try (AutoCloseable ignored = signal.onAbort(() -> cancelParallelHandles(handles, signal))) {
            for (PreparedParallelCall prep : runnableParallel) {
                if (signal.isAborted()) {
                    cancelParallelHandles(handles, signal);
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

                ContentBlock.ToolCallBlock call = prep.call();
                AgentTool tool = prep.tool();
                String toolName = tool.spec().name();
                Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : runConfig.toolTimeout();
                Map<String, Object> attrs = ToolInvocationRunner.buildToolAttributes(
                        inheritedAttributes, runConfig.toolAttributes(), projectedState, 0L, false);

                AbortSignal.Controller toolAbort = AbortSignal.createLinked(signal);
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

                // Single-layer submission onto runtime.toolExecutor() — never nests another submit!
                AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock> handle =
                        AbortableTaskExecutor.submitTimedTask(
                                runtime.toolExecutor(),
                                toolName,
                                effectiveTimeout,
                                signal,
                                toolAbort,
                                null,
                                "Interrupted while awaiting parallel tool execution",
                                () -> toolRunner.invokeToolChain(
                                        new ToolInterceptor.Invocation(tool, toolContext, prep.parsedArgs()),
                                        prep.beforePolicy(),
                                        false,
                                        policyStateSupplier),
                                new AbortableTaskExecutor.OutcomeMapper<ToolResult, ContentBlock.ToolResultBlock>() {
                                    @Override
                                    public ContentBlock.ToolResultBlock onSuccess(ToolResult result, long executionMs) {
                                        long durationMs = Math.max(
                                                executionMs, AbortableTaskExecutor.elapsedMillis(prep.startNanos()));
                                        return ledger.commitAndEmit(
                                                runId, call, result, durationMs, 0L, executionMs, false, emitter);
                                    }

                                    @Override
                                    public ContentBlock.ToolResultBlock onWorkerFailure(Throwable ex, long executionMs) {
                                        long durationMs = Math.max(
                                                executionMs, AbortableTaskExecutor.elapsedMillis(prep.startNanos()));
                                        String errorMsg = ex instanceof AbortSignal.AbortedException aborted
                                                ? "Tool '" + toolName + "' aborted: " + aborted.getMessage()
                                                : "Tool execution failed: " + ex.getMessage();
                                        return ledger.commitAndEmit(
                                                runId, call, ToolResult.error(errorMsg),
                                                durationMs, 0L, executionMs, false, emitter);
                                    }

                                    @Override
                                    public ContentBlock.ToolResultBlock onTimeout(String timeoutMsg, long elapsedMs) {
                                        return ledger.commitAndEmit(
                                                runId, call, ToolResult.error(timeoutMsg), prep.startNanos(), emitter);
                                    }

                                    @Override
                                    public ContentBlock.ToolResultBlock onRejected(RejectedExecutionException rejected) {
                                        return ledger.commitAndEmit(
                                                runId, call,
                                                ToolResult.error("Tool '" + toolName + "' rejected by executor: "
                                                        + rejected.getMessage()),
                                                prep.startNanos(), emitter);
                                    }
                                });
                handles.add(handle);
            }

            if (signal.isAborted()) {
                cancelParallelHandles(handles, signal);
                throw new AbortSignal.AbortedException(signal.reason());
            }

            for (AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock> handle : handles) {
                try {
                    handle.await(signal);
                } catch (AbortSignal.AbortedException ae) {
                    cancelParallelHandles(handles, signal);
                    throw ae;
                } catch (CancellationException | AbortableTaskExecutor.TaskInterruptedException ex) {
                    cancelParallelHandles(handles, signal);
                    if (signal.isAborted()) {
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    throw ex;
                } catch (RuntimeException | Error ex) {
                    if (signal.isAborted()) {
                        cancelParallelHandles(handles, signal);
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    throw ex;
                }
            }
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        } finally {
            for (AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock> handle : handles) {
                handle.close();
            }
        }
    }

    private static void cancelParallelHandles(
            List<AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock>> handles,
            AbortSignal signal) {
        String reason = signal.reason();
        for (AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock> handle : handles) {
            handle.abortFromParent(reason);
        }
    }

    record ToolBatchOutcome(
            List<ContentBlock.ToolResultBlock> results,
            Map<String, Object> metadata,
            String steeringText,
            int skippedCount,
            PendingApprovalInfo suspendedApproval
    ) {}

    private record PreparedParallelCall(
            ContentBlock.ToolCallBlock call,
            AgentTool tool,
            AgentSession.PolicyState beforePolicy,
            Map<String, Object> parsedArgs,
            long startNanos
    ) {}
}
