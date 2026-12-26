package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver;
import dev.openhusky.core.policy.ToolArgumentRequest;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Package-private HITL approval gate managing per-session approval generation caches,
 * blocking approval requests on isolated virtual threads, post-wait policy TOCTOU checks,
 * strict {@code modifiedArgumentsJson} parsing, and {@link SessionEntry.ApprovalGrantEntry} persistence.
 */
final class ToolApprovalGate {

    private static final ThreadFactory APPROVAL_THREAD_FACTORY =
            HuskyExecutors.newThreadFactory("openhusky-approval-", 0);

    private final AgentRuntime runtime;
    private final String sessionId;
    private final ConcurrentHashMap<String, Long> sessionApprovedToolGenerations = new ConcurrentHashMap<>();

    ToolApprovalGate(AgentRuntime runtime, String sessionId) {
        this.runtime = runtime;
        this.sessionId = sessionId;
    }

    record ApprovalOutcome(
            boolean proceed,
            Map<String, Object> effectiveArgs,
            String modifiedCanonicalJson,
            long approvalWaitMs,
            ToolInvocationRunner.SingleToolOutcome terminalOutcome,
            ArgPolicyMetadata.FrozenArgsSnapshot effectiveSnapshot
    ) {
        static ApprovalOutcome approved(Map<String, Object> effectiveArgs,
                                        String modifiedCanonicalJson,
                                        long approvalWaitMs) {
            return new ApprovalOutcome(true, effectiveArgs, modifiedCanonicalJson, approvalWaitMs, null, null);
        }

        static ApprovalOutcome approved(ArgPolicyMetadata.FrozenArgsSnapshot snapshot,
                                        String modifiedCanonicalJson,
                                        long approvalWaitMs) {
            return new ApprovalOutcome(true, snapshot.frozenArgs(), modifiedCanonicalJson, approvalWaitMs, null, snapshot);
        }

        static ApprovalOutcome blocked(ContentBlock.ToolResultBlock resultBlock) {
            return new ApprovalOutcome(false, Map.of(), null, 0L,
                    new ToolInvocationRunner.SingleToolOutcome(resultBlock, null), null);
        }

        static ApprovalOutcome suspended(ToolInvocationRunner.SuspendRequest suspendRequest) {
            return new ApprovalOutcome(false, Map.of(), null, 0L,
                    new ToolInvocationRunner.SingleToolOutcome(null, suspendRequest), null);
        }
    }

    void clearSessionApprovedTools() {
        sessionApprovedToolGenerations.clear();
    }

    void recordLocalSessionApproval(String toolName, long policyGeneration) {
        if (toolName != null && !toolName.isBlank()) {
            sessionApprovedToolGenerations.put(toolName, policyGeneration);
        }
    }

    boolean isApprovedForSession(String toolName,
                                 AgentSession.PolicyState policyState,
                                 StepProjectionSnapshot stepSnapshot,
                                 BatchResultLedger ledger) {
        if (policyState.perRunOverride()) {
            return Objects.equals(policyState.generation(), sessionApprovedToolGenerations.get(toolName));
        }
        if (ledger != null && ledger.isStepApprovedForSession(toolName, policyState.generation())) {
            return true;
        }
        if (stepSnapshot != null && stepSnapshot.matchesPolicyGeneration(policyState.generation())) {
            return stepSnapshot.isToolApprovedForPolicy(policyState.policy().fingerprint(), toolName);
        }
        Optional<SessionHead> head = runtime.sessionStore().loadHead(sessionId);
        if (head.isEmpty()) {
            return false;
        }
        Set<String> granted = head.get().snapshot().approvedToolsByPolicy().get(policyState.policy().fingerprint());
        return granted != null && (granted.contains(toolName) || granted.contains("*"));
    }

    ApprovalOutcome evaluateApproval(String runId,
                                     RunWindowState windowState,
                                     ContentBlock.ToolCallBlock call,
                                     AgentTool tool,
                                     Map<String, Object> parsedArgs,
                                     AgentSession.PolicyState beforePolicy,
                                     StepProjectionSnapshot stepSnapshot,
                                     EffectiveRunConfig runConfig,
                                     AbortSignal signal,
                                     Consumer<AgentEvent> emitter,
                                     BatchResultLedger ledger,
                                     long fencingToken,
                                     long startNanos,
                                     boolean controlled,
                                     ArgPolicyMetadata.FrozenArgsSnapshot initialSnapshot,
                                     String approvalReason,
                                     dev.openhusky.core.tool.Principal principal,
                                     String activeProfileId,
                                     Map<String, Map<String, Object>> projectedState) {
        Objects.requireNonNull(windowState, "windowState");
        String toolName = call.name();
        if (!controlled && isApprovedForSession(toolName, beforePolicy, stepSnapshot, ledger)) {
            return ApprovalOutcome.approved(parsedArgs, null, 0L);
        }

        String reason = (approvalReason != null && !approvalReason.isBlank())
                ? approvalReason
                : (controlled
                        ? "Tool '" + toolName + "' requires one-time approval. Session approval is disabled; approval applies only to this call."
                        : "Tool '" + toolName + "' requires user confirmation");
        if (runConfig.approvalMode() == ApprovalMode.SUSPEND) {
            return ApprovalOutcome.suspended(
                    new ToolInvocationRunner.SuspendRequest(
                            call, reason, beforePolicy.policy().fingerprint(),
                            controlled, controlled && initialSnapshot != null ? initialSnapshot.canonicalJson() : null));
        }

        ApprovalDecision.Handler handler = runtime.approvalHandler();
        if (handler == null) {
            return ApprovalOutcome.blocked(ledger.commitAndEmit(
                    runId, call,
                    ToolResult.error("Tool '" + toolName + "' requires approval, but no ApprovalHandler is configured."),
                    AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter));
        }

        Map<String, Object> handlerArgs = (controlled && initialSnapshot != null)
                ? initialSnapshot.frozenArgs()
                : parsedArgs;
        String eventArgsJson = (controlled && initialSnapshot != null)
                ? initialSnapshot.canonicalJson()
                : call.argumentsJson();
        HandlerDecisionResult waited = awaitHandlerDecision(
                runId, call, handlerArgs, eventArgsJson, reason, handler, runConfig.approvalTimeout(), signal, emitter);

        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        // Re-verify policy generation after waiting for human approval (fail closed on mid-wait policy switch).
        AgentSession.PolicyState afterPolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        PermissionPolicy.Decision postDecision = ToolInvocationRunner.evaluatePermission(afterPolicy.policy(), tool);
        boolean policyChanged = afterPolicy.generation() != beforePolicy.generation()
                || (controlled && !afterPolicy.policy().fingerprint().equals(beforePolicy.policy().fingerprint()));
        if (policyChanged || postDecision == PermissionPolicy.Decision.DENY) {
            if (controlled) {
                runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                        ToolArgumentPolicyObserver.Stage.MODIFIED_ARGS,
                        ToolArgumentPolicyObserver.Reason.POLICY_CHANGED, null, 0L);
            }
            return blockWithApprovalResolved(runId, call, waited.approvalId(), toolName,
                    "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.",
                    waited.approvalWaitMs(), startNanos, emitter, ledger);
        }

        ApprovalDecision approval = waited.decision();
        boolean approved = approval != null && approval.isApproved();
        ParsedModifiedArguments parsedModified = parseModifiedArguments(
                toolName, handlerArgs, approval, approved, controlled, initialSnapshot);
        if (parsedModified.errorMessage() != null) {
            return blockWithApprovalResolved(runId, call, waited.approvalId(), toolName,
                    parsedModified.errorMessage(), waited.approvalWaitMs(), startNanos, emitter, ledger);
        }

        if (controlled && approved) {
            ArgPolicyMetadata.FrozenArgsSnapshot effectiveSnap = parsedModified.snapshot();
            ToolArgumentRequest recheckReq = new ToolArgumentRequest(
                    toolName, effectiveSnap.frozenArgs(), principal, sessionId, runId,
                    activeProfileId, tool.readOnly(), projectedState);
            PermissionPolicy.ArgumentEvaluation reEval =
                    ToolInvocationRunner.evaluatePermissionWithArguments(afterPolicy.policy(), tool, recheckReq);
            runtime.observeArgumentPolicy(
                    reEval.decision(),
                    approval.hasModifiedArguments()
                            ? ToolArgumentPolicyObserver.Stage.MODIFIED_ARGS
                            : ToolArgumentPolicyObserver.Stage.PRE_APPROVAL,
                    ToolInvocationRunner.reasonFor(reEval),
                    reEval.ruleId(),
                    reEval.durationNanos());
            if (reEval.decision() == PermissionPolicy.Decision.DENY) {
                return blockWithApprovalResolved(runId, call, waited.approvalId(), toolName,
                        reEval.reason() != null ? reEval.reason() : "Permission denied for tool: " + toolName,
                        waited.approvalWaitMs(), startNanos, emitter, ledger);
            }
        }

        if (!controlled && !persistSessionApprovalGrant(
                windowState, toolName, approval, beforePolicy, policyStateSupplier, ledger, fencingToken)) {
            return blockWithApprovalResolved(runId, call, waited.approvalId(), toolName,
                    "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.",
                    waited.approvalWaitMs(), startNanos, emitter, ledger);
        }

        String modifiedCanonicalJson = parsedModified.modifiedCanonicalJson();
        boolean modified = modifiedCanonicalJson != null;
        AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                sessionId, runId, waited.approvalId(), toolName, approved,
                approval != null ? approval.reason() : null,
                modified, modifiedCanonicalJson, Instant.now()));
        if (modified) {
            ledger.recordApprovalModification(call.id(), modifiedCanonicalJson);
        }
        signal.throwIfAborted();

        if (!approved) {
            String rejectMsg = approval != null && approval.reason() != null ? approval.reason() : "Rejected by user";
            return ApprovalOutcome.blocked(ledger.commitAndEmit(
                    runId, call, ToolResult.error("Approval rejected: " + rejectMsg),
                    Math.max(waited.approvalWaitMs(), AbortableTaskExecutor.elapsedMillis(startNanos)),
                    waited.approvalWaitMs(), 0L, false, emitter));
        }
        if (controlled) {
            return ApprovalOutcome.approved(parsedModified.snapshot(), modifiedCanonicalJson, waited.approvalWaitMs());
        }
        return ApprovalOutcome.approved(parsedModified.effectiveArgs(), modifiedCanonicalJson, waited.approvalWaitMs());
    }

    private HandlerDecisionResult awaitHandlerDecision(String runId,
                                                       ContentBlock.ToolCallBlock call,
                                                       Map<String, Object> handlerArgs,
                                                       String eventArgsJson,
                                                       String reason,
                                                       ApprovalDecision.Handler handler,
                                                       Duration approvalTimeout,
                                                       AbortSignal signal,
                                                       Consumer<AgentEvent> emitter) {
        String toolName = call.name();
        String approvalId = UUID.randomUUID().toString();
        ApprovalDecision.Request approvalReq = new ApprovalDecision.Request(
                approvalId, sessionId, runId, call.id(), toolName, handlerArgs, reason);

        // Register pending approval synchronously BEFORE emitting ApprovalRequested so external
        // callers responding immediately to the event can never race ahead of broker registration.
        handler.prepareApproval(approvalReq);
        boolean completed = false;
        final ApprovalDecision approval;
        long approvalWaitMs;
        try {
            AgentLoop.emit(emitter, new AgentEvent.ApprovalRequested(
                    sessionId, runId, approvalId, call.id(), toolName, eventArgsJson, reason, Instant.now()));
            signal.throwIfAborted();

            long approvalStartNanos = System.nanoTime();
            approval = invokeApprovalWithTimeout(handler, approvalReq, approvalTimeout, signal);
            approvalWaitMs = AbortableTaskExecutor.elapsedMillis(approvalStartNanos);
            completed = true;
        } finally {
            if (!completed) {
                handler.cancelApproval(approvalId,
                        signal.isAborted() ? signal.reason() : "Approval cancelled");
            }
        }
        signal.throwIfAborted();
        return new HandlerDecisionResult(approvalId, approval, approvalWaitMs);
    }

    private static ParsedModifiedArguments parseModifiedArguments(String toolName,
                                                                  Map<String, Object> originalArgs,
                                                                  ApprovalDecision approval,
                                                                  boolean approved,
                                                                  boolean controlled,
                                                                  ArgPolicyMetadata.FrozenArgsSnapshot initialSnapshot) {
        if (!approved || !approval.hasModifiedArguments()) {
            return new ParsedModifiedArguments(originalArgs, null, null, initialSnapshot);
        }
        try {
            if (controlled) {
                ArgPolicyMetadata.FrozenArgsSnapshot snap =
                        ArgPolicyMetadata.canonicalizeAndSnapshotFromJson(approval.modifiedArgumentsJson());
                return new ParsedModifiedArguments(snap.frozenArgs(), snap.canonicalJson(), null, snap);
            }
            Map<String, Object> parsedModified = ToolInvocationRunner.parseArgsStrict(approval.modifiedArgumentsJson());
            String modifiedCanonicalJson = ToolInvocationRunner.serializeCanonicalArgs(parsedModified);
            return new ParsedModifiedArguments(parsedModified, modifiedCanonicalJson, null, null);
        } catch (Exception ex) {
            return new ParsedModifiedArguments(
                    originalArgs, null,
                    "Invalid modified JSON arguments for tool '" + toolName + "': " + DurableErrorSanitizer.toolFailureMessage(ex),
                    initialSnapshot);
        }
    }

    private boolean persistSessionApprovalGrant(RunWindowState windowState,
                                                String toolName,
                                                ApprovalDecision approval,
                                                AgentSession.PolicyState beforePolicy,
                                                Supplier<AgentSession.PolicyState> policyStateSupplier,
                                                BatchResultLedger ledger,
                                                long fencingToken) {
        if (approval == null || approval.kind() != ApprovalDecision.Kind.APPROVE_SESSION) {
            return true;
        }
        if (beforePolicy.perRunOverride()) {
            sessionApprovedToolGenerations.put(toolName, beforePolicy.generation());
            // Guard against concurrent policy mutation right between the check above and cache insertion.
            if (AgentLoop.effectivePolicyState(runtime, policyStateSupplier).generation() != beforePolicy.generation()) {
                sessionApprovedToolGenerations.remove(toolName, beforePolicy.generation());
                return false;
            }
            return true;
        }
        if (AgentLoop.effectivePolicyState(runtime, policyStateSupplier).generation() != beforePolicy.generation()) {
            return false;
        }
        Objects.requireNonNull(windowState, "windowState");
        String fp = beforePolicy.policy().fingerprint();
        windowState.appendFenced(fencingToken, parentId ->
                new SessionEntry.ApprovalGrantEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), toolName, fp, false));
        if (AgentLoop.effectivePolicyState(runtime, policyStateSupplier).generation() != beforePolicy.generation()) {
            return false;
        }
        if (ledger != null) {
            ledger.recordStepSessionApproval(toolName, beforePolicy.generation());
        }
        return true;
    }

    private ApprovalOutcome blockWithApprovalResolved(String runId,
                                                      ContentBlock.ToolCallBlock call,
                                                      String approvalId,
                                                      String toolName,
                                                      String errorMessage,
                                                      long approvalWaitMs,
                                                      long startNanos,
                                                      Consumer<AgentEvent> emitter,
                                                      BatchResultLedger ledger) {
        AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                sessionId, runId, approvalId, toolName, false, errorMessage, false, null, Instant.now()));
        return ApprovalOutcome.blocked(ledger.commitAndEmit(
                runId, call, ToolResult.error(errorMessage),
                Math.max(approvalWaitMs, AbortableTaskExecutor.elapsedMillis(startNanos)),
                approvalWaitMs, 0L, false, emitter));
    }

    private ApprovalDecision invokeApprovalWithTimeout(ApprovalDecision.Handler handler,
                                                       ApprovalDecision.Request request,
                                                       Duration timeout,
                                                       AbortSignal parentSignal) {
        parentSignal.throwIfAborted();
        if (!AbortableTaskExecutor.hasPositiveTimeout(timeout)) {
            return invokeUntimedApproval(handler, request, parentSignal);
        }
        return invokeTimedApprovalOnVirtualThread(handler, request, timeout, parentSignal);
    }

    private ApprovalDecision invokeUntimedApproval(ApprovalDecision.Handler handler,
                                                   ApprovalDecision.Request request,
                                                   AbortSignal parentSignal) {
        try {
            return AbortableTaskExecutor.runInterruptibleOnCurrentThread(parentSignal, () -> {
                try {
                    ApprovalDecision decision = handler.requestApproval(request, parentSignal);
                    parentSignal.throwIfAborted();
                    return decision;
                } catch (AbortSignal.AbortedException ae) {
                    throw ae;
                } catch (Exception ex) {
                    rethrowIfParentAborted(parentSignal);
                    return ApprovalDecision.reject("Approval handler failed: " + DurableErrorSanitizer.toolFailureMessage(ex));
                }
            });
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (Exception ex) {
            rethrowIfParentAborted(parentSignal);
            return ApprovalDecision.reject("Approval handler failed: " + DurableErrorSanitizer.toolFailureMessage(ex));
        }
    }

    private ApprovalDecision invokeTimedApprovalOnVirtualThread(ApprovalDecision.Handler handler,
                                                                ApprovalDecision.Request request,
                                                                Duration timeout,
                                                                AbortSignal parentSignal) {
        // Run timed HITL approval on an isolated virtual thread so it NEVER consumes or starves runtime.toolExecutor().
        try (AbortSignal.Controller approvalAbort = AbortSignal.createLinked(parentSignal)) {
            CompletableFuture<ApprovalDecision> future = new CompletableFuture<>();
            Thread approvalThread = APPROVAL_THREAD_FACTORY.newThread(() -> {
                try {
                    ApprovalDecision decision = handler.requestApproval(request, approvalAbort.signal());
                    future.complete(decision);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
            try (AutoCloseable ignored = parentSignal.onAbort(() -> {
                approvalAbort.abort(parentSignal.reason());
                approvalThread.interrupt();
                future.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
            })) {
                if (parentSignal.isAborted()) {
                    approvalAbort.abort(parentSignal.reason());
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                approvalThread.start();
                if (parentSignal.isAborted()) {
                    approvalAbort.abort(parentSignal.reason());
                    approvalThread.interrupt();
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException te) {
                approvalAbort.abort("Approval timed out after " + timeout);
                approvalThread.interrupt();
                rethrowIfParentAborted(parentSignal);
                return ApprovalDecision.reject("Approval timed out after " + timeout);
            } catch (CancellationException ce) {
                approvalAbort.abort("Approval cancelled");
                approvalThread.interrupt();
                rethrowIfParentAborted(parentSignal);
                return ApprovalDecision.reject("Approval cancelled");
            } catch (InterruptedException ie) {
                approvalAbort.abort("Approval interrupted");
                approvalThread.interrupt();
                rethrowIfParentAborted(parentSignal);
                Thread.currentThread().interrupt();
                return ApprovalDecision.reject("Approval interrupted");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof AbortSignal.AbortedException ae) {
                    if (parentSignal.isAborted()) {
                        throw ae;
                    }
                    return ApprovalDecision.reject("Approval aborted: " + DurableErrorSanitizer.toolFailureMessage(ae));
                }
                rethrowIfParentAborted(parentSignal);
                return ApprovalDecision.reject("Approval handler failed: "
                        + DurableErrorSanitizer.toolFailureMessage(cause != null ? cause : ee));
            }
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (Exception ex) {
            rethrowIfParentAborted(parentSignal);
            return ApprovalDecision.reject("Approval handler failed: " + DurableErrorSanitizer.toolFailureMessage(ex));
        }
    }

    private static void rethrowIfParentAborted(AbortSignal parentSignal) {
        if (parentSignal.isAborted()) {
            throw new AbortSignal.AbortedException(parentSignal.reason());
        }
    }

    private record HandlerDecisionResult(
            String approvalId,
            ApprovalDecision decision,
            long approvalWaitMs
    ) {}

    private record ParsedModifiedArguments(
            Map<String, Object> effectiveArgs,
            String modifiedCanonicalJson,
            String errorMessage,
            ArgPolicyMetadata.FrozenArgsSnapshot snapshot
    ) {}
}
