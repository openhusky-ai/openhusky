package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.StaleSessionWriteException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    BatchResultLedger newLedger(RunWindowState windowState,
                                long fencingToken,
                                Map<String, Map<String, Object>> initialProjectedState) {
        Objects.requireNonNull(windowState, "windowState");
        Consumer<Message> msgAppender = msg -> windowState.appendFenced(
                fencingToken, parentId -> new SessionEntry.MessageEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), msg));
        BiConsumer<String, Map<String, Object>> patchAppender = (ns, patch) -> windowState.appendFenced(
                fencingToken, parentId -> new SessionEntry.StatePatchEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), ns, patch));
        return new BatchResultLedger(sessionId, msgAppender, patchAppender, initialProjectedState);
    }

    ToolBatchOutcome executeToolBatch(String runId,
                                      RunWindowState windowState,
                                      int turnIndex,
                                      int stepIndex,
                                      int stepInTurn,
                                      String assistantMessageEntryId,
                                      List<ContentBlock.ToolCallBlock> calls,
                                      StepProjectionSnapshot stepSnapshot,
                                      ResolvedToolCatalog toolCatalog,
                                      EffectiveRunConfig runConfig,
                                      AgentSession.ModelBinding binding,
                                      Supplier<String> steeringDrainer,
                                      AbortSignal signal,
                                      Map<String, Object> inheritedAttributes,
                                      Consumer<AgentEvent> emitter,
                                      long fencingToken,
                                      EagerToolDispatcher eagerDispatcher,
                                      String activeProfileId,
                                      int handoffCount) {
        Objects.requireNonNull(windowState, "windowState");
        Objects.requireNonNull(stepSnapshot, "stepSnapshot");
        Objects.requireNonNull(toolCatalog, "toolCatalog");
        BatchResultLedger ledger = newLedger(windowState, fencingToken, stepSnapshot.state());
        BatchContext ctx = new BatchContext(
                runId, windowState, turnIndex, stepIndex, Math.max(1, stepInTurn), assistantMessageEntryId,
                calls, ledger, stepSnapshot, toolCatalog, runConfig, binding, steeringDrainer, signal,
                inheritedAttributes, emitter, fencingToken, activeProfileId, handoffCount, null);
        return runBatchWithPartition(ctx, calls, eagerDispatcher);
    }

    ToolBatchOutcome executeDurableToolBatch(String runId,
                                             RunWindowState windowState,
                                             int turnIndex,
                                             int stepIndex,
                                             int stepInTurn,
                                             String assistantMessageEntryId,
                                             List<ContentBlock.ToolCallBlock> allOriginalCalls,
                                             List<ContentBlock.ToolCallBlock> callsToExecute,
                                             BatchResultLedger preSeededLedger,
                                             StepProjectionSnapshot stepSnapshot,
                                             ResolvedToolCatalog toolCatalog,
                                             EffectiveRunConfig runConfig,
                                             AgentSession.ModelBinding binding,
                                             Supplier<String> steeringDrainer,
                                             AbortSignal signal,
                                             Map<String, Object> inheritedAttributes,
                                             Consumer<AgentEvent> emitter,
                                             long fencingToken,
                                             String activeProfileId,
                                             int handoffCount,
                                             DurableToolContext durableCtx) {
        Objects.requireNonNull(windowState, "windowState");
        Objects.requireNonNull(preSeededLedger, "preSeededLedger");
        Objects.requireNonNull(stepSnapshot, "stepSnapshot");
        Objects.requireNonNull(toolCatalog, "toolCatalog");
        Objects.requireNonNull(durableCtx, "durableCtx");
        BatchContext ctx = new BatchContext(
                runId, windowState, turnIndex, stepIndex, Math.max(1, stepInTurn), assistantMessageEntryId,
                allOriginalCalls, preSeededLedger, stepSnapshot, toolCatalog, runConfig, binding, steeringDrainer,
                signal, inheritedAttributes, emitter, fencingToken, activeProfileId, handoffCount, durableCtx);
        // Durable turns disable EagerToolDispatcher (RFC-028 §2, §5.2).
        return runBatchWithPartition(ctx, callsToExecute != null ? callsToExecute : List.of(), null);
    }

    private ToolBatchOutcome runBatchWithPartition(BatchContext ctx,
                                                   List<ContentBlock.ToolCallBlock> callsToRun,
                                                   EagerToolDispatcher eagerDispatcher) {
        BatchResultLedger ledger = ctx.ledger();
        List<ContentBlock.ToolCallBlock> allCalls = ctx.allCalls();
        try {
            ToolBatchOutcome earlySteered = trySkipBatchOnEarlySteering(ctx, callsToRun, eagerDispatcher);
            if (earlySteered != null) {
                return earlySteered;
            }
            int firstHandoffIdx = findFirstBarrierIndex(callsToRun, ctx.toolCatalog(),
                    ctx.durableCtx() != null && ctx.durableCtx().interactionsAllowed());
            if (firstHandoffIdx < 0) {
                EagerClaimResult claimed = claimEagerTasks(ctx, eagerDispatcher, callsToRun);
                CallPartition partition = partitionRemainingCalls(ctx, claimed.remainingCalls());

                if (!claimed.matchedEager().isEmpty()) {
                    reconcileMatchedEagerTasks(ctx, claimed.matchedEager());
                }
                if (partition.parallelSafe().size() > 1) {
                    prepareAndDispatchParallelCalls(ctx, partition.parallelSafe(), partition.sequential());
                }
                return executeSequentialCalls(ctx, partition.sequential());
            }

            List<ContentBlock.ToolCallBlock> prefixCalls = firstHandoffIdx > 0
                    ? callsToRun.subList(0, firstHandoffIdx)
                    : List.of();
            List<ContentBlock.ToolCallBlock> suffixCalls = callsToRun.subList(firstHandoffIdx, callsToRun.size());

            EagerClaimResult claimed = claimEagerTasks(ctx, eagerDispatcher, prefixCalls);
            CallPartition prefixPartition = partitionRemainingCalls(ctx, claimed.remainingCalls());
            if (!claimed.matchedEager().isEmpty()) {
                reconcileMatchedEagerTasks(ctx, claimed.matchedEager());
            }
            List<ContentBlock.ToolCallBlock> combinedSequential = new ArrayList<>(
                    prefixPartition.sequential().size() + suffixCalls.size());
            if (prefixPartition.parallelSafe().size() > 1) {
                prepareAndDispatchParallelCalls(ctx, prefixPartition.parallelSafe(), combinedSequential);
            } else if (prefixPartition.parallelSafe().size() == 1) {
                combinedSequential.addAll(prefixPartition.parallelSafe());
            }
            combinedSequential.addAll(prefixPartition.sequential());
            combinedSequential.addAll(suffixCalls);
            return executeSequentialCalls(ctx, combinedSequential);
        } catch (ToolUnknownEffectException uee) {
            ledger.closeWithoutPersisting();
            return new ToolBatchOutcome(
                    List.of(), Map.of(), null, 0, null, null, null, ctx.handoffCount(), uee.unknownEffect());
        } catch (StaleSessionWriteException stale) {
            ledger.closeWithoutPersisting();
            throw stale;
        } catch (AbortSignal.AbortedException aborted) {
            if (ctx.durableCtx() != null) {
                ledger.closeWithoutPersisting();
                throw aborted;
            }
            // Atomically close ledger and persist real results for already-completed tools so late workers
            // can never overwrite results or leak post-RunFinished writes/events.
            ledger.closeAndPersistAborted(allCalls);
            throw aborted;
        } catch (Throwable ex) {
            if (ToolInvocationRunner.isDurableEscapeException(ex) || ctx.durableCtx() != null) {
                ledger.closeWithoutPersisting();
                throw ex;
            }
            // Ensure no unexpected exception can leave the ledger open or leave persisted ToolCallBlocks
            // without a matching ToolMessage.
            ledger.closeAndPersistAborted(allCalls);
            throw ex;
        } finally {
            if (eagerDispatcher != null) {
                eagerDispatcher.cancelAndDiscard();
            }
        }
    }

    ToolBatchOutcome continueRemainingBatch(String runId,
                                            RunWindowState windowState,
                                            int turnIndex,
                                            int stepIndex,
                                            int stepInTurn,
                                            String assistantMessageEntryId,
                                            List<ContentBlock.ToolCallBlock> allOriginalCalls,
                                            List<ContentBlock.ToolCallBlock> remainingCalls,
                                            BatchResultLedger ledger,
                                            StepProjectionSnapshot stepSnapshot,
                                            ResolvedToolCatalog toolCatalog,
                                            EffectiveRunConfig runConfig,
                                            AgentSession.ModelBinding binding,
                                            Supplier<String> steeringDrainer,
                                            AbortSignal signal,
                                            Map<String, Object> inheritedAttributes,
                                            Consumer<AgentEvent> emitter,
                                            long fencingToken,
                                            String activeProfileId,
                                            int handoffCount) {
        Objects.requireNonNull(windowState, "windowState");
        Objects.requireNonNull(stepSnapshot, "stepSnapshot");
        Objects.requireNonNull(toolCatalog, "toolCatalog");
        BatchContext ctx = new BatchContext(
                runId, windowState, turnIndex, stepIndex, Math.max(1, stepInTurn), assistantMessageEntryId,
                allOriginalCalls, ledger, stepSnapshot, toolCatalog, runConfig, binding, steeringDrainer, signal,
                inheritedAttributes, emitter, fencingToken, activeProfileId, handoffCount, null);
        try {
            return executeSequentialCalls(ctx, remainingCalls != null ? remainingCalls : List.of());
        } catch (StaleSessionWriteException stale) {
            ledger.closeWithoutPersisting();
            throw stale;
        } catch (AbortSignal.AbortedException aborted) {
            ledger.closeAndPersistAborted(allOriginalCalls);
            throw aborted;
        } catch (Throwable ex) {
            if (ToolInvocationRunner.isDurableEscapeException(ex)) {
                ledger.closeWithoutPersisting();
                throw ex;
            }
            ledger.closeAndPersistAborted(allOriginalCalls);
            throw ex;
        }
    }

    private static int findFirstBarrierIndex(List<ContentBlock.ToolCallBlock> calls,
                                               ResolvedToolCatalog toolCatalog,
                                               boolean interactionBarrierEnabled) {
        for (int i = 0; i < calls.size(); i++) {
            AgentTool tool = toolCatalog.get(calls.get(i).name());
            if (tool instanceof HandoffTool || (interactionBarrierEnabled && tool instanceof InteractionTool)) {
                return i;
            }
        }
        return -1;
    }

    private ToolBatchOutcome trySkipBatchOnEarlySteering(BatchContext ctx,
                                                         List<ContentBlock.ToolCallBlock> callsToRun,
                                                         EagerToolDispatcher eagerDispatcher) {
        ctx.signal().throwIfAborted();
        String earlySteering = ctx.steeringDrainer().get();
        if (earlySteering == null || callsToRun.isEmpty()) {
            return null;
        }
        if (eagerDispatcher != null) {
            eagerDispatcher.cancelAndDiscard();
        }
        for (ContentBlock.ToolCallBlock call : callsToRun) {
            ctx.ledger().recordSkipped(call);
        }
        return new ToolBatchOutcome(
                ctx.ledger().snapshotOrdered(ctx.allCalls()),
                ctx.ledger().snapshotMetadata(),
                earlySteering,
                callsToRun.size(),
                null,
                null,
                ctx.handoffCount());
    }

    private EagerClaimResult claimEagerTasks(BatchContext ctx,
                                             EagerToolDispatcher eagerDispatcher,
                                             List<ContentBlock.ToolCallBlock> eligibleCalls) {
        List<EagerToolDispatcher.EagerTask> matchedEager = new ArrayList<>();
        List<ContentBlock.ToolCallBlock> remainingCalls = new ArrayList<>(eligibleCalls.size());
        if (eagerDispatcher != null) {
            for (ContentBlock.ToolCallBlock call : eligibleCalls) {
                EagerToolDispatcher.EagerTask claimed = eagerDispatcher.claimMatched(call, ctx.policyStateSupplier());
                if (claimed != null) {
                    matchedEager.add(claimed);
                } else {
                    remainingCalls.add(call);
                }
            }
            eagerDispatcher.cancelRemaining();
        } else {
            remainingCalls.addAll(eligibleCalls);
        }
        return new EagerClaimResult(matchedEager, remainingCalls);
    }

    private CallPartition partitionRemainingCalls(BatchContext ctx, List<ContentBlock.ToolCallBlock> remainingCalls) {
        PermissionPolicy batchPolicy = AgentLoop.effectivePolicyState(runtime, ctx.policyStateSupplier()).policy();
        List<ContentBlock.ToolCallBlock> parallelSafe = new ArrayList<>();
        List<ContentBlock.ToolCallBlock> sequential = new ArrayList<>();
        for (ContentBlock.ToolCallBlock call : remainingCalls) {
            AgentTool tool = ctx.toolCatalog().get(call.name());
            PermissionPolicy.Decision perm = tool != null
                    ? ToolInvocationRunner.evaluatePermission(batchPolicy, tool)
                    : batchPolicy.evaluate(call.name());
            if (tool != null
                    && tool.executionMode() == ToolExecutionMode.PARALLEL_SAFE
                    && perm == PermissionPolicy.Decision.ALLOW
                    && !batchPolicy.matchesArgumentPolicy(call.name())) {
                parallelSafe.add(call);
            } else {
                sequential.add(call);
            }
        }
        // Single-call fast path: execute directly on the sequential path with zero outer parallel wrapper.
        if (parallelSafe.size() == 1) {
            sequential.add(0, parallelSafe.remove(0));
        }
        return new CallPartition(parallelSafe, sequential);
    }

    private void reconcileMatchedEagerTasks(BatchContext ctx, List<EagerToolDispatcher.EagerTask> matchedEager) {
        for (EagerToolDispatcher.EagerTask task : matchedEager) {
            ctx.signal().throwIfAborted();
            ContentBlock.ToolCallBlock call = task.call();
            AgentLoop.emit(ctx.emitter(), new AgentEvent.ToolCallStarted(
                    sessionId, ctx.runId(), call.id(), call.name(), call.argumentsJson(), Instant.now()));
            task.attachAndReplayProgress(ctx.emitter());
        }
        for (EagerToolDispatcher.EagerTask task : matchedEager) {
            ctx.signal().throwIfAborted();
            EagerToolDispatcher.EagerOutcome outcome = task.await(ctx.signal());
            ctx.ledger().commitAndEmit(
                    ctx.runId(),
                    task.call(),
                    outcome.result(),
                    outcome.executionMs(),
                    0L,
                    outcome.executionMs(),
                    true,
                    ctx.emitter());
            ctx.signal().throwIfAborted();
        }
    }

    private void prepareAndDispatchParallelCalls(BatchContext ctx,
                                                 List<ContentBlock.ToolCallBlock> parallelSafe,
                                                 List<ContentBlock.ToolCallBlock> sequential) {
        List<PreparedParallelCall> runnableParallel = new ArrayList<>(parallelSafe.size());
        List<ContentBlock.ToolCallBlock> movedToSequential = new ArrayList<>();

        for (ContentBlock.ToolCallBlock call : parallelSafe) {
            preflightParallelCall(ctx, call, runnableParallel, movedToSequential);
        }

        if (!movedToSequential.isEmpty()) {
            sequential.addAll(0, movedToSequential);
        }

        if (!runnableParallel.isEmpty()) {
            ctx.signal().throwIfAborted();
            Map<String, Map<String, Object>> projectedState = ctx.ledger().snapshotProjectedState();
            dispatchParallelCalls(ctx, runnableParallel, projectedState);
            ctx.signal().throwIfAborted();
        }
    }

    private void preflightParallelCall(BatchContext ctx,
                                       ContentBlock.ToolCallBlock call,
                                       List<PreparedParallelCall> runnableParallel,
                                       List<ContentBlock.ToolCallBlock> movedToSequential) {
        ctx.signal().throwIfAborted();
        String toolName = call.name();
        AgentTool tool = ctx.toolCatalog().get(toolName);
        AgentSession.PolicyState beforePolicy = AgentLoop.effectivePolicyState(runtime, ctx.policyStateSupplier());
        PermissionPolicy.Decision decision = tool != null
                ? ToolInvocationRunner.evaluatePermission(beforePolicy.policy(), tool)
                : PermissionPolicy.Decision.DENY;

        if (tool != null && decision == PermissionPolicy.Decision.REQUIRE_APPROVAL) {
            // Policy changed between classification and pre-flight; run HITL approval sequentially.
            movedToSequential.add(call);
            return;
        }

        long startNanos = System.nanoTime();
        AgentLoop.emit(ctx.emitter(), new AgentEvent.ToolCallStarted(
                sessionId, ctx.runId(), call.id(), toolName, call.argumentsJson(), Instant.now()));
        ctx.signal().throwIfAborted();

        if (tool == null) {
            commitParallelPreDispatchError(ctx, call, null, ToolResult.error("Unknown tool: " + toolName), startNanos);
            ctx.signal().throwIfAborted();
            return;
        }
        if (decision == PermissionPolicy.Decision.DENY) {
            commitParallelPreDispatchError(ctx, call, tool, ToolResult.error("Permission denied for tool: " + toolName), startNanos);
            ctx.signal().throwIfAborted();
            return;
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = ToolInvocationRunner.parseArgsStrict(call.argumentsJson());
        } catch (Exception ex) {
            commitParallelPreDispatchError(ctx, call, tool,
                    ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + DurableErrorSanitizer.toolFailureMessage(ex)), startNanos);
            ctx.signal().throwIfAborted();
            return;
        }

        runnableParallel.add(new PreparedParallelCall(call, tool, beforePolicy, parsedArgs, startNanos));
    }

    private ToolBatchOutcome executeSequentialCalls(BatchContext ctx,
                                                    List<ContentBlock.ToolCallBlock> sequential) {
        ctx.signal().throwIfAborted();
        String steering = ctx.steeringDrainer().get();
        int skipped = 0;
        if (steering != null && !sequential.isEmpty()) {
            for (ContentBlock.ToolCallBlock call : sequential) {
                ctx.ledger().recordSkipped(call);
                skipped++;
            }
            return new ToolBatchOutcome(
                    ctx.ledger().snapshotOrdered(ctx.allCalls()), ctx.ledger().snapshotMetadata(),
                    steering, skipped, null, null, ctx.handoffCount());
        }

        for (int i = 0; i < sequential.size(); i++) {
            ctx.signal().throwIfAborted();
            if (i > 0) {
                String midSteering = ctx.steeringDrainer().get();
                if (midSteering != null) {
                    for (int j = i; j < sequential.size(); j++) {
                        ctx.ledger().recordSkipped(sequential.get(j));
                        skipped++;
                    }
                    return new ToolBatchOutcome(
                            ctx.ledger().snapshotOrdered(ctx.allCalls()), ctx.ledger().snapshotMetadata(),
                            midSteering, skipped, null, null, ctx.handoffCount());
                }
            }
            ContentBlock.ToolCallBlock call = sequential.get(i);
            ToolInvocationRunner.SingleToolOutcome outcome = toolRunner.executeSingleTool(
                    ctx.runId(), ctx.windowState(), ctx.assistantMessageEntryId(), call, ctx.stepSnapshot(),
                    ctx.toolCatalog(), ctx.runConfig(), ctx.signal(), ctx.inheritedAttributes(), ctx.emitter(),
                    ctx.ledger(), ctx.fencingToken(), ctx.activeProfileId(), ctx.handoffCount(), ctx.durableCtx());
            if (outcome.isSuspended()) {
                return persistSuspendedApproval(ctx, sequential, i, outcome.suspendRequest());
            }
            if (outcome.isInteractionSuspended()) {
                ctx.ledger().closeWithoutPersisting();
                return new ToolBatchOutcome(
                        List.of(), Map.of(), null, 0, null, null, null, ctx.handoffCount(), null,
                        outcome.interactionSuspendRequest());
            }
            ctx.signal().throwIfAborted();

            AgentTool executedTool = ctx.toolCatalog().get(call.name());
            if (executedTool instanceof HandoffTool ht
                    && outcome.resultBlock() != null
                    && !outcome.resultBlock().isError()) {
                int nextHandoffCount = ctx.handoffCount() + 1;
                String fromProfileId = ctx.activeProfileId();
                String targetProfileId = ht.targetProfileId();
                String reason = extractReasonFromLedgerOrCall(ctx.ledger(), call);
                boolean sticky = ht.targetProfile().sticky();

                if (!outcome.handoffProfileAlreadyCommitted()) {
                    ctx.windowState().appendFenced(ctx.fencingToken(), parentId ->
                            new SessionEntry.ProfileChangeEntry(
                                    UUID.randomUUID().toString(),
                                    parentId,
                                    Instant.now(),
                                    targetProfileId,
                                    fromProfileId,
                                    reason,
                                    sticky));
                }
                AgentLoop.emit(ctx.emitter(), new AgentEvent.AgentHandoff(
                        sessionId, ctx.runId(), fromProfileId, targetProfileId,
                        reason, sticky, nextHandoffCount, Instant.now()));

                for (int j = i + 1; j < sequential.size(); j++) {
                    ctx.ledger().recordHandoffSkipped(sequential.get(j), targetProfileId);
                    skipped++;
                }
                return new ToolBatchOutcome(
                        ctx.ledger().snapshotOrdered(ctx.allCalls()),
                        ctx.ledger().snapshotMetadata(),
                        null,
                        skipped,
                        null,
                        targetProfileId,
                        nextHandoffCount);
            }
        }

        ctx.signal().throwIfAborted();
        if (steering == null) {
            steering = ctx.steeringDrainer().get();
        }
        return new ToolBatchOutcome(
                ctx.ledger().snapshotOrdered(ctx.allCalls()), ctx.ledger().snapshotMetadata(),
                steering, skipped, null, null, ctx.handoffCount());
    }

    private static String extractReasonFromLedgerOrCall(BatchResultLedger ledger,
                                                        ContentBlock.ToolCallBlock call) {
        Map<String, Object> callDetails = ledger.snapshotToolDetails().get(call.id());
        if (callDetails != null) {
            Object r = callDetails.get("reason");
            if (r instanceof String s && !s.isBlank()) {
                return s.trim();
            }
            return null;
        }
        try {
            return HandoffTool.extractReason(ToolInvocationRunner.parseArgsStrict(call.argumentsJson()));
        } catch (Exception ignored) {
            return null;
        }
    }

    private ToolBatchOutcome persistSuspendedApproval(BatchContext ctx,
                                                      List<ContentBlock.ToolCallBlock> sequential,
                                                      int currentIndex,
                                                      ToolInvocationRunner.SuspendRequest sr) {
        List<ContentBlock.ToolCallBlock> remaining = (currentIndex + 1 < sequential.size())
                ? List.copyOf(sequential.subList(currentIndex + 1, sequential.size()))
                : List.of();
        String approvalId = UUID.randomUUID().toString();
        List<ContentBlock.ToolResultBlock> completed = ctx.ledger().snapshotCompleted(ctx.allCalls());
        Map<String, Map<String, Object>> completedDetails = ctx.ledger().snapshotToolDetails();
        Map<String, String> completedMods = ctx.ledger().snapshotApprovalModifications();
        String modelId = ctx.binding() != null && ctx.binding().model() != null ? ctx.binding().model().id() : null;
        String providerId = ctx.binding() != null && ctx.binding().model() != null ? ctx.binding().model().provider() : null;

        Map<String, Object> pendingMeta = new LinkedHashMap<>();
        if (ctx.handoffCount() > 0 || !runtime.profiles().isEmpty()) {
            pendingMeta.put("handoffCount", ctx.handoffCount());
        }
        if (ctx.durableCtx() != null) {
            pendingMeta.put(TurnMessageMetadata.META_TURN_ID, ctx.durableCtx().turnId());
            if (ctx.durableCtx().executionIncarnation() != null) {
                pendingMeta.put(TurnMessageMetadata.META_EXECUTION_INCARNATION,
                        ctx.durableCtx().executionIncarnation());
            }
        }
        if (sr.controlled()) {
            pendingMeta.putAll(ArgPolicyMetadata.toMetadata(principal, ctx.activeProfileId()));
        }
        Map<String, Object> finalPendingMeta = pendingMeta.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(pendingMeta);
        String persistedArgsJson = (sr.controlled() && sr.canonicalArgumentsJson() != null)
                ? sr.canonicalArgumentsJson()
                : sr.call().argumentsJson();

        SessionEntry pendingEntry = ctx.windowState().appendFenced(ctx.fencingToken(), parentId ->
                new SessionEntry.PendingApprovalEntry(
                        UUID.randomUUID().toString(),
                        parentId,
                        Instant.now(),
                        approvalId,
                        ctx.runId(),
                        ctx.turnIndex(),
                        ctx.stepIndex(),
                        Math.max(1, ctx.stepInTurn()),
                        SessionEntry.PendingApprovalEntry.STATUS_PENDING,
                        ctx.assistantMessageEntryId(),
                        sr.call().id(),
                        sr.call().name(),
                        persistedArgsJson,
                        sr.reason(),
                        remaining,
                        completed,
                        completedDetails,
                        completedMods,
                        modelId,
                        providerId,
                        sr.policyFingerprint(),
                        finalPendingMeta
                ));
        ctx.ledger().closeWithoutPersisting();
        AgentLoop.emit(ctx.emitter(), new AgentEvent.ApprovalRequested(
                sessionId, ctx.runId(), approvalId, sr.call().id(), sr.call().name(),
                persistedArgsJson, sr.reason(), Instant.now()));
        PendingApprovalInfo info = new PendingApprovalInfo(
                approvalId, ctx.runId(), sr.call().id(), sr.call().name(), persistedArgsJson, sr.reason());
        return new ToolBatchOutcome(List.of(), Map.of(), null, 0, info, pendingEntry.id(), null, ctx.handoffCount(), null);
    }

    private void dispatchParallelCalls(BatchContext ctx,
                                       List<PreparedParallelCall> runnableParallel,
                                       Map<String, Map<String, Object>> projectedState) {
        AbortSignal signal = ctx.signal();
        List<AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock>> handles = new CopyOnWriteArrayList<>();

        try (AutoCloseable ignored = signal.onAbort(() -> cancelParallelHandles(handles, signal))) {
            for (PreparedParallelCall prep : runnableParallel) {
                if (signal.isAborted()) {
                    cancelParallelHandles(handles, signal);
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock> handle =
                        trySubmitParallelCall(ctx, prep, projectedState);
                if (handle != null) {
                    handles.add(handle);
                }
            }

            if (signal.isAborted()) {
                cancelParallelHandles(handles, signal);
                throw new AbortSignal.AbortedException(signal.reason());
            }

            awaitParallelHandles(handles, signal);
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

    private AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock> trySubmitParallelCall(
            BatchContext ctx,
            PreparedParallelCall prep,
            Map<String, Map<String, Object>> projectedState) {
        Supplier<AgentSession.PolicyState> policyStateSupplier = ctx.policyStateSupplier();
        // Finding 3 Check #1: verify policy right before dispatch (after pre-flight checks).
        String preDispatchPolicyErr = toolRunner.verifyPolicyBeforeExecution(
                prep.tool(), prep.beforePolicy(), false, policyStateSupplier);
        if (preDispatchPolicyErr != null) {
            commitParallelPreDispatchError(ctx, prep.call(), prep.tool(), ToolResult.error(preDispatchPolicyErr), prep.startNanos());
            ctx.signal().throwIfAborted();
            return null;
        }

        ContentBlock.ToolCallBlock call = prep.call();
        AgentTool tool = prep.tool();
        String toolName = tool.spec().name();
        Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : ctx.runConfig().toolTimeout();
        Map<String, Object> attrs = ToolInvocationRunner.buildToolAttributes(
                ctx.inheritedAttributes(), ctx.runConfig().toolAttributes(), projectedState, 0L, false);

        ToolInvocationRunner.DurableDispatchState dispatchState =
                toolRunner.createDispatchState(ctx.durableCtx(), call, tool, null);
        AbortSignal.Controller toolAbort = AbortSignal.createLinked(ctx.signal());
        ToolContext toolContext = new ToolContext(
                sessionId,
                ctx.runId(),
                call.id(),
                principal,
                toolAbort.signal(),
                msg -> AgentLoop.emit(ctx.emitter(), new AgentEvent.ToolCallProgress(
                        sessionId, ctx.runId(), call.id(), toolName, msg, Instant.now())),
                attrs,
                projectedState,
                ctx.assistantMessageEntryId()
        );

        // Single-layer submission onto runtime.toolExecutor() — never nests another submit!
        return AbortableTaskExecutor.submitTimedTask(
                runtime.toolExecutor(),
                toolName,
                effectiveTimeout,
                ctx.signal(),
                toolAbort,
                null,
                "Interrupted while awaiting parallel tool execution",
                () -> toolRunner.invokeToolChain(
                        new ToolInterceptor.Invocation(tool, toolContext, prep.parsedArgs()),
                        prep.beforePolicy(),
                        false,
                        policyStateSupplier,
                        ctx.durableCtx(),
                        dispatchState),
                parallelOutcomeMapper(ctx, prep, toolName, dispatchState));
    }

    private void commitParallelPreDispatchError(BatchContext ctx,
                                                ContentBlock.ToolCallBlock call,
                                                AgentTool tool,
                                                ToolResult err,
                                                long startNanos) {
        if (ctx.durableCtx() != null) {
            String argsJson = call.argumentsJson() != null ? call.argumentsJson() : "";
            ToolInvocationId invId = ctx.durableCtx().invocationIdFor(call.id());
            ToolRecoveryPolicy policySnapshot = tool != null ? tool.recoveryPolicy() : ToolRecoveryPolicy.AUTO_RETRY;
            ctx.durableCtx().journal().recordFinishedAtomic(
                    sessionId,
                    ctx.durableCtx().ownership(),
                    invId,
                    ctx.durableCtx().stepIndex(),
                    call.name(),
                    ctx.durableCtx().activeApprovalId(),
                    argsJson,
                    ToolInvocationId.sha256LowerHex(argsJson),
                    policySnapshot,
                    JournalEntryStatus.FAILED,
                    JournalResultPayload.fromToolResult(err, null),
                    null,
                    null
            );
            ctx.ledger().commitExternallyPersistedAndEmit(
                    ctx.runId(), call, err, AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, ctx.emitter());
            return;
        }
        ctx.ledger().commitAndEmit(
                ctx.runId(), call, err, AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, ctx.emitter());
    }

    private AbortableTaskExecutor.OutcomeMapper<ToolResult, ContentBlock.ToolResultBlock> parallelOutcomeMapper(
            BatchContext ctx,
            PreparedParallelCall prep,
            String toolName,
            ToolInvocationRunner.DurableDispatchState dispatchState) {
        ContentBlock.ToolCallBlock call = prep.call();
        DurableToolContext durableCtx = ctx.durableCtx();
        return new AbortableTaskExecutor.OutcomeMapper<ToolResult, ContentBlock.ToolResultBlock>() {
            @Override
            public ContentBlock.ToolResultBlock onSuccess(ToolResult result, long executionMs) {
                long durationMs = Math.max(executionMs, AbortableTaskExecutor.elapsedMillis(prep.startNanos()));
                ToolResult effective = result != null ? result : ToolResult.ok("");
                if (durableCtx != null) {
                    toolRunner.persistDurableToolFinished(
                            ctx.windowState(), call, prep.tool(), prep.parsedArgs(), null, effective,
                            ctx.activeProfileId(), durableCtx, dispatchState, ctx.toolCatalog());
                    return ctx.ledger().commitExternallyPersistedAndEmit(
                            ctx.runId(), call, effective, durationMs, 0L, executionMs, false, ctx.emitter());
                }
                return ctx.ledger().commitAndEmit(
                        ctx.runId(), call, effective, durationMs, 0L, executionMs, false, ctx.emitter());
            }

            @Override
            public ContentBlock.ToolResultBlock onWorkerFailure(Throwable ex, long executionMs) throws Throwable {
                // RFC-028 §6.2: Durable infrastructure/ownership/unknown-effect exceptions MUST escape unwrapped!
                if (ToolInvocationRunner.isDurableEscapeException(ex)) {
                    throw ex;
                }
                long durationMs = Math.max(executionMs, AbortableTaskExecutor.elapsedMillis(prep.startNanos()));
                String errorMsg = ex instanceof AbortSignal.AbortedException aborted
                        ? "Tool '" + toolName + "' aborted: " + DurableErrorSanitizer.toolFailureMessage(aborted)
                        : "Tool execution failed: " + DurableErrorSanitizer.toolFailureMessage(ex);
                if (durableCtx != null && dispatchState != null && dispatchState.isTimedOutUncertain()
                        && dispatchState.policySnapshot != ToolRecoveryPolicy.AUTO_RETRY
                        && !ctx.signal().isAborted()) {
                    ToolResult uncertain = toolRunner.markDispatchedUnknownOrThrow(
                            toolName, errorMsg, durableCtx, dispatchState);
                    return ctx.ledger().commitExternallyPersistedAndEmit(
                            ctx.runId(), call, uncertain, durationMs, 0L, executionMs, false, ctx.emitter());
                }
                ToolResult err = ToolResult.error(errorMsg);
                if (durableCtx != null) {
                    toolRunner.persistDurableToolFinished(
                            ctx.windowState(), call, prep.tool(), prep.parsedArgs(), null, err,
                            ctx.activeProfileId(), durableCtx, dispatchState, ctx.toolCatalog());
                    return ctx.ledger().commitExternallyPersistedAndEmit(
                            ctx.runId(), call, err, durationMs, 0L, executionMs, false, ctx.emitter());
                }
                return ctx.ledger().commitAndEmit(
                        ctx.runId(), call, err, durationMs, 0L, executionMs, false, ctx.emitter());
            }

            @Override
            public ContentBlock.ToolResultBlock onTimeout(String timeoutMsg, long elapsedMs) {
                boolean uncertain = dispatchState != null && dispatchState.markTimedOutOrCancelled();
                if (durableCtx != null && uncertain
                        && dispatchState.policySnapshot != ToolRecoveryPolicy.AUTO_RETRY
                        && !ctx.signal().isAborted()) {
                    ToolResult uncertainResult = toolRunner.markDispatchedUnknownOrThrow(
                            toolName, timeoutMsg, durableCtx, dispatchState);
                    return ctx.ledger().commitExternallyPersistedAndEmit(
                            ctx.runId(), call, uncertainResult,
                            Math.max(elapsedMs, AbortableTaskExecutor.elapsedMillis(prep.startNanos())),
                            0L, elapsedMs, false, ctx.emitter());
                }
                ToolResult err = ToolResult.error(timeoutMsg);
                if (durableCtx != null) {
                    toolRunner.persistDurableToolFinished(
                            ctx.windowState(), call, prep.tool(), prep.parsedArgs(), null, err,
                            ctx.activeProfileId(), durableCtx, dispatchState, ctx.toolCatalog());
                    return ctx.ledger().commitExternallyPersistedAndEmit(
                            ctx.runId(), call, err,
                            Math.max(elapsedMs, AbortableTaskExecutor.elapsedMillis(prep.startNanos())),
                            0L, elapsedMs, false, ctx.emitter());
                }
                return ctx.ledger().commitAndEmit(
                        ctx.runId(), call, err, prep.startNanos(), ctx.emitter());
            }

            @Override
            public ContentBlock.ToolResultBlock onRejected(RejectedExecutionException rejected) {
                ToolResult err = ToolResult.error("Tool '" + toolName + "' rejected by executor: " + DurableErrorSanitizer.toolFailureMessage(rejected));
                if (durableCtx != null) {
                    toolRunner.persistDurableToolFinished(
                            ctx.windowState(), call, prep.tool(), prep.parsedArgs(), null, err,
                            ctx.activeProfileId(), durableCtx, dispatchState, ctx.toolCatalog());
                    return ctx.ledger().commitExternallyPersistedAndEmit(
                            ctx.runId(), call, err,
                            AbortableTaskExecutor.elapsedMillis(prep.startNanos()), 0L, 0L, false, ctx.emitter());
                }
                return ctx.ledger().commitAndEmit(
                        ctx.runId(), call, err, prep.startNanos(), ctx.emitter());
            }
        };
    }

    private static void awaitParallelHandles(
            List<AbortableTaskExecutor.TimedTaskHandle<ContentBlock.ToolResultBlock>> handles,
            AbortSignal signal) {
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
            PendingApprovalInfo suspendedApproval,
            String suspendedApprovalEntryId,
            String handoffTargetProfileId,
            int handoffCount,
            UnknownEffectInfo suspendedUnknownEffect,
            ToolInvocationRunner.InteractionSuspendRequest suspendedInteraction
    ) {
        ToolBatchOutcome(List<ContentBlock.ToolResultBlock> results,
                         Map<String, Object> metadata,
                         String steeringText,
                         int skippedCount,
                         PendingApprovalInfo suspendedApproval,
                         String suspendedApprovalEntryId,
                         String handoffTargetProfileId,
                         int handoffCount,
                         UnknownEffectInfo suspendedUnknownEffect) {
            this(results, metadata, steeringText, skippedCount, suspendedApproval, suspendedApprovalEntryId,
                    handoffTargetProfileId, handoffCount, suspendedUnknownEffect, null);
        }

        ToolBatchOutcome(List<ContentBlock.ToolResultBlock> results,
                         Map<String, Object> metadata,
                         String steeringText,
                         int skippedCount,
                         PendingApprovalInfo suspendedApproval,
                         String handoffTargetProfileId,
                         int handoffCount) {
            this(results, metadata, steeringText, skippedCount, suspendedApproval, null,
                    handoffTargetProfileId, handoffCount, null, null);
        }
    }

    private record BatchContext(
            String runId,
            RunWindowState windowState,
            int turnIndex,
            int stepIndex,
            int stepInTurn,
            String assistantMessageEntryId,
            List<ContentBlock.ToolCallBlock> allCalls,
            BatchResultLedger ledger,
            StepProjectionSnapshot stepSnapshot,
            ResolvedToolCatalog toolCatalog,
            EffectiveRunConfig runConfig,
            AgentSession.ModelBinding binding,
            Supplier<String> steeringDrainer,
            AbortSignal signal,
            Map<String, Object> inheritedAttributes,
            Consumer<AgentEvent> emitter,
            long fencingToken,
            String activeProfileId,
            int handoffCount,
            DurableToolContext durableCtx
    ) {
        Supplier<AgentSession.PolicyState> policyStateSupplier() {
            return runConfig.policyStateSupplier();
        }
    }

    private record EagerClaimResult(
            List<EagerToolDispatcher.EagerTask> matchedEager,
            List<ContentBlock.ToolCallBlock> remainingCalls
    ) {}

    private record CallPartition(
            List<ContentBlock.ToolCallBlock> parallelSafe,
            List<ContentBlock.ToolCallBlock> sequential
    ) {}

    private record PreparedParallelCall(
            ContentBlock.ToolCallBlock call,
            AgentTool tool,
            AgentSession.PolicyState beforePolicy,
            Map<String, Object> parsedArgs,
            long startNanos
    ) {}
}
