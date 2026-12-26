package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver;
import dev.openhusky.core.policy.ToolArgumentRequest;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.StaleSessionWriteException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Package-private collaborator handling pre-run dangling-approval &amp; worker-crash self-healing
 * as well as Archetype B suspended HITL single-tool resumption and checkpoint state transitions.
 */
final class ApprovalCheckpointRecovery {

    private static final Logger LOG = LoggerFactory.getLogger(ApprovalCheckpointRecovery.class);

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;
    private final ToolBatchExecutor toolBatchExecutor;
    private final ControlPlaneBridge controlPlane;

    ApprovalCheckpointRecovery(AgentRuntime runtime,
                               String sessionId,
                               Principal principal,
                               ToolInvocationRunner toolRunner,
                               ToolBatchExecutor toolBatchExecutor,
                               ControlPlaneBridge controlPlane) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.toolRunner = toolRunner;
        this.toolBatchExecutor = toolBatchExecutor;
        this.controlPlane = controlPlane;
    }

    record ResumedPendingContext(
            List<ContentBlock.ToolCallBlock> allOriginalCalls,
            BatchResultLedger ledger,
            AgentSession.ModelBinding binding,
            ResolvedToolCatalog toolCatalog,
            EffectiveRunConfig effectiveRunConfig,
            String handoffTargetProfileId,
            int handoffCount,
            ToolInvocationRunner.InteractionSuspendRequest suspendedInteraction
    ) {
        ResumedPendingContext(List<ContentBlock.ToolCallBlock> allOriginalCalls,
                              BatchResultLedger ledger,
                              AgentSession.ModelBinding binding,
                              ResolvedToolCatalog toolCatalog,
                              EffectiveRunConfig effectiveRunConfig,
                              String handoffTargetProfileId,
                              int handoffCount) {
            this(allOriginalCalls, ledger, binding, toolCatalog, effectiveRunConfig,
                    handoffTargetProfileId, handoffCount, null);
        }
    }

    void handleDanglingApprovalAndCrashRecovery(RunWindowState windowState,
                                                EffectiveRunConfig runConfig,
                                                long fencingToken) {
        RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = snap.branch();
        if (branch.isEmpty()) {
            return;
        }
        SessionProjection projection = snap.projection();
        Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval();
        if (pendingOpt.isPresent()) {
            SessionEntry.PendingApprovalEntry pending = pendingOpt.get();
            boolean cancelledInControlPlane = runtime.controlPlane().isApprovalCancelled(sessionId, pending.approvalId());
            boolean cancelledInApprovalStore = runtime.approvalStore() != null
                    && runtime.approvalStore().getDecision(sessionId, pending.approvalId())
                            .map(r -> r.decisionKind() == ApprovalDecisionKind.CANCELLED)
                            .orElse(false);
            if (cancelledInControlPlane || cancelledInApprovalStore) {
                finalizeCancelledDanglingApproval(windowState, branch, pending, fencingToken);
                return;
            }
            supersedeDanglingApproval(windowState, branch, pending, runConfig, fencingToken);
            return;
        }
        healUnclosedToolCallMessage(windowState, branch, fencingToken);
    }

    ResumedPendingContext executeResumedPendingTool(String runId,
                                                    RunWindowState windowState,
                                                    List<SessionEntry> branch,
                                                    StepProjectionSnapshot stepSnapshot,
                                                    SessionEntry.PendingApprovalEntry pending,
                                                    ApprovalDecision decision,
                                                    EffectiveRunConfig runConfig,
                                                    AbortSignal.Controller controller,
                                                    long fencingToken,
                                                    Map<String, Object> inheritedAttributes,
                                                    Consumer<AgentEvent> emitter,
                                                    String activeProfileId,
                                                    int handoffCount) {
        return executeResumedPendingTool(
                runId, windowState, branch, stepSnapshot, pending, decision, runConfig, controller,
                fencingToken, inheritedAttributes, emitter, activeProfileId, handoffCount, null, null);
    }

    ResumedPendingContext executeResumedPendingTool(String runId,
                                                    RunWindowState windowState,
                                                    List<SessionEntry> branch,
                                                    StepProjectionSnapshot stepSnapshot,
                                                    SessionEntry.PendingApprovalEntry pending,
                                                    ApprovalDecision decision,
                                                    EffectiveRunConfig runConfig,
                                                    AbortSignal.Controller controller,
                                                    long fencingToken,
                                                    Map<String, Object> inheritedAttributes,
                                                    Consumer<AgentEvent> emitter,
                                                    String activeProfileId,
                                                    int handoffCount,
                                                    DurableToolContext durableCtx,
                                                    ApprovalStore approvalStoreOverride) {
        Objects.requireNonNull(windowState, "windowState");
        Objects.requireNonNull(branch, "branch");
        Objects.requireNonNull(stepSnapshot, "stepSnapshot");
        List<ContentBlock.ToolCallBlock> allOriginalCalls = resolveOriginalToolCalls(branch, pending);
        ContentBlock.ToolCallBlock pendingCall = findToolCall(allOriginalCalls, pending);
        DurableToolContext effectiveDurableCtx = durableCtx != null ? durableCtx.withApprovalId(pending.approvalId()) : null;
        ApprovalStore effectiveApprovalStore = approvalStoreOverride != null ? approvalStoreOverride : runtime.approvalStore();

        BatchResultLedger ledger = toolBatchExecutor.newLedger(windowState, fencingToken, stepSnapshot.state());
        ledger.seedFromCheckpoint(
                pending.completedResults(),
                pending.completedToolDetails(),
                pending.completedApprovalModifications());

        AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, activeProfileId);
        EffectiveRunConfig effectiveRunConfig = runConfig.withOverrides(
                runConfig.modelBindingSupplier(),
                ProfileResolver.resolvePolicyStateSupplier(activeProfile, runConfig));
        AgentSession.ModelBinding binding = ProfileResolver.resolveModelBinding(
                runtime, activeProfile, effectiveRunConfig, principal,
                effectiveRunConfig.sessionModelBindingSupplier().get());
        AgentSession.PolicyState currentPolicy = AgentLoop.effectivePolicyState(
                runtime, effectiveRunConfig.policyStateSupplier());
        Map<String, Object> resolutionAttrs = ToolInvocationRunner.buildResolutionAttributes(
                inheritedAttributes, effectiveRunConfig.toolAttributes());
        ToolResolutionContext resolutionContext = new ToolResolutionContext(
                sessionId, principal, binding.model(), stepSnapshot.state(), resolutionAttrs);
        boolean allowInteractions = effectiveDurableCtx != null && effectiveDurableCtx.interactionsAllowed();
        ResolvedToolCatalog toolCatalog = ResolvedToolCatalog.resolve(
                runtime, activeProfile, effectiveRunConfig, resolutionContext, allowInteractions);
        AgentTool tool = toolCatalog.get(pending.pendingToolName());
        PermissionPolicy.Decision permDecision = ToolInvocationRunner.evaluatePermission(currentPolicy.policy(), tool);

        long approvalWaitMs = pending.timestamp() != null
                ? Math.max(0L, Duration.between(pending.timestamp(), Instant.now()).toMillis())
                : 0L;
        ResumedApprovalInvocation invocation = new ResumedApprovalInvocation(
                runId, windowState, pending, pendingCall, ledger, fencingToken, approvalWaitMs, System.nanoTime(),
                emitter, effectiveDurableCtx, effectiveApprovalStore, toolCatalog);
        try {
            controller.signal().throwIfAborted();
            ResumedPendingContext defaultOutcome = new ResumedPendingContext(
                    allOriginalCalls, ledger, binding, toolCatalog, effectiveRunConfig, null, handoffCount);
            if (tool == null) {
                String msg = "Tool '" + pending.pendingToolName()
                        + "' is no longer available upon approval resume (dynamic tool may have been removed or omitted from RunOptions).";
                resolveAndRejectPendingApproval(invocation, null, msg, msg);
                return defaultOutcome;
            }
            if (permDecision == PermissionPolicy.Decision.DENY) {
                String denyMsg = "Permission denied for tool '" + pending.pendingToolName() + "' under current policy.";
                resolveAndRejectPendingApproval(invocation, tool, denyMsg, denyMsg);
                return defaultOutcome;
            }
            boolean pendingControlled = ArgPolicyMetadata.isControlled(pending.metadata());
            boolean currentControlled = currentPolicy.policy().matchesArgumentPolicy(pending.pendingToolName());
            boolean eitherControlled = pendingControlled || currentControlled;

            if (pendingControlled && !ArgPolicyMetadata.hasValidMarker(pending.metadata())) {
                runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                        ToolArgumentPolicyObserver.Stage.RECOVERY,
                        ToolArgumentPolicyObserver.Reason.MISSING_MARKER, null, 0L);
                String msg = "Controlled approval metadata is invalid or missing; please start a new call.";
                resolveAndRejectPendingApproval(invocation, tool, msg, msg);
                return defaultOutcome;
            }
            if (pendingControlled && !ArgPolicyMetadata.matchesPrincipal(pending.metadata(), principal)) {
                runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                        ToolArgumentPolicyObserver.Stage.RECOVERY,
                        ToolArgumentPolicyObserver.Reason.PRINCIPAL_MISMATCH, null, 0L);
                String msg = "Controlled approval principal does not match current execution principal; please start a new call.";
                resolveAndRejectPendingApproval(invocation, tool, msg, msg);
                return defaultOutcome;
            }
            if (pendingControlled && !ArgPolicyMetadata.matchesProfile(pending.metadata(), activeProfileId)) {
                runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                        ToolArgumentPolicyObserver.Stage.RECOVERY,
                        ToolArgumentPolicyObserver.Reason.PROFILE_MISMATCH, null, 0L);
                String msg = "Controlled approval profile does not match current active profile; please start a new call.";
                resolveAndRejectPendingApproval(invocation, tool, msg, msg);
                return defaultOutcome;
            }
            if (eitherControlled) {
                String pendingFp = pending.policyFingerprint();
                String currentFp = currentPolicy.policy().fingerprint();
                if (!pendingControlled || !currentControlled
                        || pendingFp == null || pendingFp.isBlank() || !pendingFp.equals(currentFp)) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.RECOVERY,
                            ToolArgumentPolicyObserver.Reason.POLICY_CHANGED, null, 0L);
                    String msg = "Approval policy changed for tool '" + pending.pendingToolName()
                            + "'; please start a new call.";
                    resolveAndRejectPendingApproval(invocation, tool, msg, msg);
                    return defaultOutcome;
                }
            }
            if (!decision.isApproved()) {
                String rejectMsg = decision.reason() != null ? decision.reason() : "Rejected by user";
                resolveAndRejectPendingApproval(invocation, tool, rejectMsg, "Approval rejected: " + rejectMsg);
                return defaultOutcome;
            }

            ParsedResumedArguments parsed = parseResumedArguments(pending, decision, eitherControlled);
            if (parsed.parseError() != null) {
                resolveAndRejectPendingApproval(invocation, tool, parsed.parseError(), parsed.parseError());
                return defaultOutcome;
            }

            if (eitherControlled) {
                ArgPolicyMetadata.FrozenArgsSnapshot snap = parsed.snapshot();
                ToolArgumentRequest recReq = new ToolArgumentRequest(
                        pending.pendingToolName(), snap.frozenArgs(), principal, sessionId, runId,
                        activeProfileId, tool.readOnly(), stepSnapshot.state());
                PermissionPolicy.ArgumentEvaluation recEval =
                        ToolInvocationRunner.evaluatePermissionWithArguments(currentPolicy.policy(), tool, recReq);
                runtime.observeArgumentPolicy(recEval.decision(),
                        ToolArgumentPolicyObserver.Stage.RECOVERY,
                        ToolInvocationRunner.reasonFor(recEval),
                        recEval.ruleId(), recEval.durationNanos());
                if (recEval.decision() == PermissionPolicy.Decision.DENY) {
                    String denyMsg = recEval.reason() != null
                            ? recEval.reason() : "Permission denied for tool '" + pending.pendingToolName() + "'.";
                    resolveAndRejectPendingApproval(invocation, tool, denyMsg, denyMsg);
                    return defaultOutcome;
                }
            }

            if (tool instanceof HandoffTool && handoffCount >= runtime.maxHandoffsPerRun()) {
                String limitMsg = "Handoff limit reached (" + runtime.maxHandoffsPerRun()
                        + " handoffs in this run). Continue answering directly without transferring.";
                ensureResolvedTransitionIdempotent(windowState, pending, effectiveApprovalStore, fencingToken);
                AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                        sessionId, runId, pending.approvalId(), pending.pendingToolName(),
                        true, decision.reason(), false, null, Instant.now()));
                commitResumedRejectionOrError(invocation, tool, ToolResult.error(limitMsg));
                return defaultOutcome;
            }

            ToolInvocationRunner.SingleToolOutcome outcome = executeApprovedResumedTool(
                    invocation, decision, tool, parsed, currentPolicy, effectiveRunConfig, controller,
                    inheritedAttributes, activeProfileId, handoffCount, eitherControlled);
            if (outcome.isInteractionSuspended()) {
                ledger.closeWithoutPersisting();
                return new ResumedPendingContext(
                        allOriginalCalls, ledger, binding, toolCatalog, effectiveRunConfig,
                        null, handoffCount, outcome.interactionSuspendRequest());
            }
            ContentBlock.ToolResultBlock resultBlock = outcome.resultBlock();

            if (tool instanceof HandoffTool ht && resultBlock != null && !resultBlock.isError()) {
                int nextHandoffCount = handoffCount + 1;
                String targetProfileId = ht.targetProfileId();
                String reason = HandoffTool.extractReason(parsed.effectiveArgs());
                boolean sticky = ht.targetProfile().sticky();
                if (!outcome.handoffProfileAlreadyCommitted()) {
                    windowState.appendFenced(fencingToken, parentId ->
                            new SessionEntry.ProfileChangeEntry(
                                    UUID.randomUUID().toString(),
                                    parentId,
                                    Instant.now(),
                                    targetProfileId,
                                    activeProfileId,
                                    reason,
                                    sticky));
                }
                AgentLoop.emit(emitter, new AgentEvent.AgentHandoff(
                        sessionId, runId, activeProfileId, targetProfileId,
                        reason, sticky, nextHandoffCount, Instant.now()));
                return new ResumedPendingContext(
                        allOriginalCalls, ledger, binding, toolCatalog, effectiveRunConfig,
                        targetProfileId, nextHandoffCount);
            }
            return defaultOutcome;
        } catch (AbortSignal.AbortedException aborted) {
            if (effectiveDurableCtx != null) {
                ledger.closeWithoutPersisting();
                throw aborted;
            }
            Optional<SessionEntry.PendingApprovalEntry> activePending =
                    windowState.projection().activePendingApproval();
            if (activePending.isPresent() && pending.approvalId().equals(activePending.get().approvalId())) {
                appendPendingApprovalTransition(
                        windowState, pending, SessionEntry.PendingApprovalEntry.STATUS_CANCELLED, fencingToken);
            }
            ledger.closeAndPersistAborted(allOriginalCalls);
            throw aborted;
        } catch (Throwable ex) {
            // RFC-028 §6.2: DurableInfrastructureException, StaleTurnOwnershipException, StaleSessionWriteException,
            // ToolUnknownEffectException, and DurableSessionConflictException MUST escape unwrapped!
            if (ToolInvocationRunner.isDurableEscapeException(ex) || effectiveDurableCtx != null) {
                ledger.closeWithoutPersisting();
                throw ex;
            }
            ledger.closeAndPersistAborted(allOriginalCalls);
            throw ex;
        }
    }

    private void finalizeCancelledDanglingApproval(RunWindowState windowState,
                                                   List<SessionEntry> branch,
                                                   SessionEntry.PendingApprovalEntry pending,
                                                   long fencingToken) {
        appendPendingApprovalTransition(
                windowState, pending, SessionEntry.PendingApprovalEntry.STATUS_CANCELLED, fencingToken);
        if (hasUnclosedAssistantToolCallMessage(branch)) {
            List<ContentBlock.ToolCallBlock> allCalls = resolveOriginalToolCalls(branch, pending);
            Map<String, ContentBlock.ToolResultBlock> completedById = new LinkedHashMap<>();
            for (ContentBlock.ToolResultBlock rb : pending.completedResults()) {
                completedById.put(rb.toolCallId(), rb);
            }
            List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(allCalls.size());
            for (ContentBlock.ToolCallBlock call : allCalls) {
                ContentBlock.ToolResultBlock existing = completedById.get(call.id());
                if (existing != null) {
                    ordered.add(existing);
                } else {
                    ordered.add(ContentBlock.ToolResultBlock.text(
                            call.id(), call.name(), "Approval cancelled", true));
                }
            }
            Map<String, Object> metadata = buildToolMessageMetadata(
                    pending.completedToolDetails(), pending.completedApprovalModifications());
            appendMessage(windowState, new Message.ToolMessage(List.copyOf(ordered), metadata), fencingToken);
        }
    }

    static boolean hasUnclosedAssistantToolCallMessage(List<SessionEntry> branch) {
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                return me.message() instanceof Message.AssistantMessage am && !am.toolCalls().isEmpty();
            }
        }
        return false;
    }

    private void supersedeDanglingApproval(RunWindowState windowState,
                                           List<SessionEntry> branch,
                                           SessionEntry.PendingApprovalEntry pending,
                                           EffectiveRunConfig runConfig,
                                           long fencingToken) {
        if (runConfig.pendingApprovalPolicy() == PendingApprovalPolicy.REJECT_UNTIL_RESOLVED) {
            throw new PendingApprovalConflictException(
                    sessionId,
                    pending.approvalId(),
                    "Session '" + sessionId + "' has unresolved pending approval '" + pending.approvalId() + "'");
        }
        appendPendingApprovalTransition(
                windowState, pending, SessionEntry.PendingApprovalEntry.STATUS_SUPERSEDED, fencingToken);
        List<ContentBlock.ToolCallBlock> allCalls = resolveOriginalToolCalls(branch, pending);
        Map<String, ContentBlock.ToolResultBlock> completedById = new LinkedHashMap<>();
        for (ContentBlock.ToolResultBlock rb : pending.completedResults()) {
            completedById.put(rb.toolCallId(), rb);
        }
        List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(allCalls.size());
        for (ContentBlock.ToolCallBlock call : allCalls) {
            ContentBlock.ToolResultBlock existing = completedById.get(call.id());
            if (existing != null) {
                ordered.add(existing);
            } else {
                ordered.add(ContentBlock.ToolResultBlock.text(
                        call.id(), call.name(), "Superseded by new user message", true));
            }
        }
        Map<String, Object> metadata = buildToolMessageMetadata(
                pending.completedToolDetails(), pending.completedApprovalModifications());
        appendMessage(windowState, new Message.ToolMessage(List.copyOf(ordered), metadata), fencingToken);
    }

    private void healUnclosedToolCallMessage(RunWindowState windowState, List<SessionEntry> branch, long fencingToken) {
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                if (me.message() instanceof Message.AssistantMessage am && !am.toolCalls().isEmpty()) {
                    LOG.warn("Self-healing unclosed AssistantMessage with {} tool call(s) on session '{}'",
                            am.toolCalls().size(), sessionId);
                    List<ContentBlock.ToolResultBlock> recovery = new ArrayList<>(am.toolCalls().size());
                    for (ContentBlock.ToolCallBlock call : am.toolCalls()) {
                        recovery.add(ContentBlock.ToolResultBlock.text(
                                call.id(), call.name(), "Interrupted by worker failure before completion", true));
                    }
                    appendMessage(windowState,
                            new Message.ToolMessage(List.copyOf(recovery), Map.of("recoveredFromCrash", true)),
                            fencingToken);
                }
                break;
            }
        }
    }

    private void resolveAndRejectPendingApproval(ResumedApprovalInvocation invocation,
                                                 AgentTool tool,
                                                 String eventReason,
                                                 String toolErrorMessage) {
        SessionEntry.PendingApprovalEntry pending = invocation.pending();
        ensureResolvedTransitionIdempotent(
                invocation.windowState(), pending, invocation.approvalStore(), invocation.fencingToken());
        AgentLoop.emit(invocation.emitter(), new AgentEvent.ApprovalResolved(
                sessionId, invocation.runId(), pending.approvalId(), pending.pendingToolName(),
                false, eventReason, false, null, Instant.now()));
        commitResumedRejectionOrError(invocation, tool, ToolResult.error(toolErrorMessage));
    }

    private void commitResumedRejectionOrError(ResumedApprovalInvocation invocation,
                                               AgentTool tool,
                                               ToolResult errResult) {
        long durationMs = Math.max(
                invocation.approvalWaitMs(), AbortableTaskExecutor.elapsedMillis(invocation.toolStartNanos()));
        DurableToolContext durableCtx = invocation.durableCtx();
        if (durableCtx != null) {
            String argsJson = invocation.pending().pendingToolArgumentsJson() != null
                    ? invocation.pending().pendingToolArgumentsJson() : "";
            ToolInvocationId invId = durableCtx.invocationIdFor(invocation.pendingCall().id());
            ToolRecoveryPolicy policySnapshot = tool != null
                    ? tool.recoveryPolicy() : ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION;
            durableCtx.journal().recordFinishedAtomic(
                    sessionId,
                    durableCtx.ownership(),
                    invId,
                    durableCtx.stepIndex(),
                    invocation.pending().pendingToolName(),
                    invocation.pending().approvalId(),
                    argsJson,
                    ToolInvocationId.sha256LowerHex(argsJson),
                    policySnapshot,
                    JournalEntryStatus.FAILED,
                    JournalResultPayload.fromToolResult(errResult, null),
                    null,
                    null
            );
            invocation.ledger().commitExternallyPersistedAndEmit(
                    invocation.runId(), invocation.pendingCall(), errResult,
                    durationMs, invocation.approvalWaitMs(), 0L, false, invocation.emitter());
            return;
        }
        invocation.ledger().commitAndEmit(
                invocation.runId(), invocation.pendingCall(), errResult,
                durationMs, invocation.approvalWaitMs(), 0L, false, invocation.emitter());
    }

    private static void markAppliedIfPresent(ApprovalStore store, String approvalId, String entryId) {
        if (store != null && approvalId != null && entryId != null) {
            store.markApplied(approvalId, entryId);
        }
    }

    private static ParsedResumedArguments parseResumedArguments(SessionEntry.PendingApprovalEntry pending,
                                                                ApprovalDecision decision,
                                                                boolean controlled) {
        if (decision.hasModifiedArguments()) {
            try {
                if (controlled) {
                    ArgPolicyMetadata.FrozenArgsSnapshot snap =
                            ArgPolicyMetadata.canonicalizeAndSnapshotFromJson(decision.modifiedArgumentsJson());
                    return new ParsedResumedArguments(snap.frozenArgs(), snap.canonicalJson(), null, snap);
                }
                Map<String, Object> effectiveArgs = ToolInvocationRunner.parseArgsStrict(decision.modifiedArgumentsJson());
                String modifiedCanonicalJson = ToolInvocationRunner.serializeCanonicalArgs(effectiveArgs);
                return new ParsedResumedArguments(effectiveArgs, modifiedCanonicalJson, null, null);
            } catch (Exception ex) {
                return new ParsedResumedArguments(
                        null, null,
                        "Invalid modified JSON arguments for tool '" + pending.pendingToolName() + "': " + DurableErrorSanitizer.toolFailureMessage(ex),
                        null);
            }
        }
        try {
            if (controlled) {
                ArgPolicyMetadata.FrozenArgsSnapshot snap =
                        ArgPolicyMetadata.canonicalizeAndSnapshotFromJson(pending.pendingToolArgumentsJson());
                return new ParsedResumedArguments(snap.frozenArgs(), null, null, snap);
            }
            Map<String, Object> effectiveArgs = ToolInvocationRunner.parseArgsStrict(pending.pendingToolArgumentsJson());
            return new ParsedResumedArguments(effectiveArgs, null, null, null);
        } catch (Exception ex) {
            return new ParsedResumedArguments(
                    null, null,
                    "Invalid JSON arguments for tool '" + pending.pendingToolName() + "': " + DurableErrorSanitizer.toolFailureMessage(ex),
                    null);
        }
    }

    private void grantSessionApprovalIfRequested(RunWindowState windowState,
                                                 SessionEntry.PendingApprovalEntry pending,
                                                 ApprovalDecision decision,
                                                 AgentSession.PolicyState currentPolicy,
                                                 BatchResultLedger ledger,
                                                 long fencingToken) {
        if (decision.kind() != ApprovalDecision.Kind.APPROVE_SESSION) {
            return;
        }
        if (currentPolicy.perRunOverride()) {
            toolRunner.recordLocalSessionApproval(pending.pendingToolName(), currentPolicy.generation());
            return;
        }
        String fp = currentPolicy.policy().fingerprint();
        java.util.Set<String> alreadyGranted = windowState.projection().approvedToolsByPolicy().get(fp);
        if (alreadyGranted == null || !alreadyGranted.contains(pending.pendingToolName())) {
            windowState.appendFenced(fencingToken, parentId ->
                    new SessionEntry.ApprovalGrantEntry(
                            UUID.randomUUID().toString(), parentId, Instant.now(),
                            pending.pendingToolName(), fp, false));
        }
        if (ledger != null) {
            ledger.recordStepSessionApproval(pending.pendingToolName(), currentPolicy.generation());
        }
    }

    private SessionEntry ensureResolvedTransitionIdempotent(RunWindowState windowState,
                                                            SessionEntry.PendingApprovalEntry pending,
                                                            ApprovalStore approvalStore,
                                                            long fencingToken) {
        Optional<SessionEntry.PendingApprovalEntry> active = windowState.projection().activePendingApproval();
        if (active.isPresent() && pending.approvalId().equals(active.get().approvalId())) {
            SessionEntry resolvedEntry = appendPendingApprovalTransition(
                    windowState, pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
            markAppliedIfPresent(approvalStore, pending.approvalId(), resolvedEntry.id());
            return resolvedEntry;
        }
        markAppliedIfPresent(approvalStore, pending.approvalId(), pending.id());
        return pending;
    }

    private ToolInvocationRunner.SingleToolOutcome executeApprovedResumedTool(ResumedApprovalInvocation invocation,
                                                                              ApprovalDecision decision,
                                                                              AgentTool tool,
                                                                              ParsedResumedArguments parsed,
                                                                              AgentSession.PolicyState currentPolicy,
                                                                              EffectiveRunConfig runConfig,
                                                                              AbortSignal.Controller controller,
                                                                              Map<String, Object> inheritedAttributes,
                                                                              String activeProfileId,
                                                                              int handoffCount,
                                                                              boolean controlled) {
        SessionEntry.PendingApprovalEntry pending = invocation.pending();
        ensureResolvedTransitionIdempotent(
                invocation.windowState(), pending, invocation.approvalStore(), invocation.fencingToken());
        if (!controlled) {
            grantSessionApprovalIfRequested(
                    invocation.windowState(), pending, decision, currentPolicy, invocation.ledger(), invocation.fencingToken());
        }

        String modifiedCanonicalJson = parsed.modifiedCanonicalJson();
        boolean modified = modifiedCanonicalJson != null;
        AgentLoop.emit(invocation.emitter(), new AgentEvent.ApprovalResolved(
                sessionId, invocation.runId(), pending.approvalId(), pending.pendingToolName(),
                true, decision.reason(), modified, modifiedCanonicalJson, Instant.now()));
        if (modified) {
            invocation.ledger().recordApprovalModification(invocation.pendingCall().id(), modifiedCanonicalJson);
        }
        controlPlane.pollAbort(invocation.runId(), controller);
        AbortSignal signal = controller.signal();
        signal.throwIfAborted();
        var checkCtx = new ToolInvocationRunner.ArgPolicyCheckContext(
                controlled, activeProfileId, parsed.snapshot());
        return toolRunner.executeValidatedToolOutcome(
                invocation.runId(), invocation.windowState(), pending.assistantMessageEntryId(),
                invocation.pendingCall(), tool, parsed.effectiveArgs(), modifiedCanonicalJson,
                currentPolicy, true, runConfig, signal, inheritedAttributes,
                invocation.emitter(), invocation.ledger(), invocation.toolStartNanos(), invocation.approvalWaitMs(),
                activeProfileId, handoffCount, invocation.durableCtx(), invocation.toolCatalog(), checkCtx);
    }

    static List<ContentBlock.ToolCallBlock> resolveOriginalToolCalls(List<SessionEntry> branch,
                                                                     SessionEntry.PendingApprovalEntry pending) {
        if (pending.assistantMessageEntryId() != null) {
            for (int i = branch.size() - 1; i >= 0; i--) {
                SessionEntry entry = branch.get(i);
                if (pending.assistantMessageEntryId().equals(entry.id())
                        && entry instanceof SessionEntry.MessageEntry me
                        && me.message() instanceof Message.AssistantMessage am
                        && !am.toolCalls().isEmpty()) {
                    return am.toolCalls();
                }
            }
        }
        List<ContentBlock.ToolCallBlock> fallback = new ArrayList<>();
        for (ContentBlock.ToolResultBlock rb : pending.completedResults()) {
            fallback.add(new ContentBlock.ToolCallBlock(rb.toolCallId(), rb.toolName(), "{}"));
        }
        fallback.add(new ContentBlock.ToolCallBlock(
                pending.pendingToolCallId(), pending.pendingToolName(), pending.pendingToolArgumentsJson()));
        fallback.addAll(pending.remainingToolCalls());
        return List.copyOf(fallback);
    }

    static Map<String, Object> buildToolMessageMetadata(Map<String, Map<String, Object>> details,
                                                        Map<String, String> modifications) {
        if ((details == null || details.isEmpty()) && (modifications == null || modifications.isEmpty())) {
            return Map.of();
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        if (details != null && !details.isEmpty()) {
            meta.put("toolDetails", Collections.unmodifiableMap(new LinkedHashMap<>(details)));
        }
        if (modifications != null && !modifications.isEmpty()) {
            meta.put("approvalModifications", Collections.unmodifiableMap(new LinkedHashMap<>(modifications)));
        }
        return Collections.unmodifiableMap(meta);
    }

    private static ContentBlock.ToolCallBlock findToolCall(List<ContentBlock.ToolCallBlock> allCalls,
                                                           SessionEntry.PendingApprovalEntry pending) {
        for (ContentBlock.ToolCallBlock call : allCalls) {
            if (pending.pendingToolCallId().equals(call.id())) {
                return call;
            }
        }
        return new ContentBlock.ToolCallBlock(
                pending.pendingToolCallId(), pending.pendingToolName(), pending.pendingToolArgumentsJson());
    }

    SessionEntry appendPendingApprovalTransition(RunWindowState windowState,
                                                 SessionEntry.PendingApprovalEntry source,
                                                 String newStatus,
                                                 long fencingToken) {
        return windowState.appendFenced(fencingToken, parentId ->
                new SessionEntry.PendingApprovalEntry(
                        UUID.randomUUID().toString(),
                        parentId,
                        Instant.now(),
                        source.approvalId(),
                        source.runId(),
                        source.turnIndex(),
                        source.stepIndex(),
                        source.stepInTurn(),
                        newStatus,
                        source.assistantMessageEntryId(),
                        source.pendingToolCallId(),
                        source.pendingToolName(),
                        source.pendingToolArgumentsJson(),
                        source.reason(),
                        source.remainingToolCalls(),
                        source.completedResults(),
                        source.completedToolDetails(),
                        source.completedApprovalModifications(),
                        source.modelId(),
                        source.providerId(),
                        source.policyFingerprint(),
                        source.metadata()
                ));
    }

    private void appendMessage(RunWindowState windowState, Message message, long fencingToken) {
        windowState.appendFenced(fencingToken, parentId ->
                new SessionEntry.MessageEntry(UUID.randomUUID().toString(), parentId, Instant.now(), message));
    }

    private record ResumedApprovalInvocation(
            String runId,
            RunWindowState windowState,
            SessionEntry.PendingApprovalEntry pending,
            ContentBlock.ToolCallBlock pendingCall,
            BatchResultLedger ledger,
            long fencingToken,
            long approvalWaitMs,
            long toolStartNanos,
            Consumer<AgentEvent> emitter,
            DurableToolContext durableCtx,
            ApprovalStore approvalStore,
            ResolvedToolCatalog toolCatalog
    ) {}

    private record ParsedResumedArguments(
            Map<String, Object> effectiveArgs,
            String modifiedCanonicalJson,
            String parseError,
            ArgPolicyMetadata.FrozenArgsSnapshot snapshot
    ) {}
}
