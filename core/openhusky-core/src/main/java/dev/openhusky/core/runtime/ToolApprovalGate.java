package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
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
            ToolInvocationRunner.SingleToolOutcome terminalOutcome
    ) {
        static ApprovalOutcome approved(Map<String, Object> effectiveArgs,
                                        String modifiedCanonicalJson,
                                        long approvalWaitMs) {
            return new ApprovalOutcome(true, effectiveArgs, modifiedCanonicalJson, approvalWaitMs, null);
        }

        static ApprovalOutcome blocked(ContentBlock.ToolResultBlock resultBlock) {
            return new ApprovalOutcome(false, Map.of(), null, 0L,
                    new ToolInvocationRunner.SingleToolOutcome(resultBlock, null));
        }

        static ApprovalOutcome suspended(ToolInvocationRunner.SuspendRequest suspendRequest) {
            return new ApprovalOutcome(false, Map.of(), null, 0L,
                    new ToolInvocationRunner.SingleToolOutcome(null, suspendRequest));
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

    boolean isApprovedForSession(String toolName, AgentSession.PolicyState policyState) {
        if (Objects.equals(policyState.generation(), sessionApprovedToolGenerations.get(toolName))) {
            return true;
        }
        if (policyState.perRunOverride()) {
            return false;
        }
        SessionProjection projection = SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId));
        Set<String> granted = projection.approvedToolsByPolicy().get(policyState.policy().fingerprint());
        return granted != null && (granted.contains(toolName) || granted.contains("*"));
    }

    ApprovalOutcome evaluateApproval(String runId,
                                     ContentBlock.ToolCallBlock call,
                                     AgentTool tool,
                                     Map<String, Object> parsedArgs,
                                     AgentSession.PolicyState beforePolicy,
                                     EffectiveRunConfig runConfig,
                                     AbortSignal signal,
                                     Consumer<AgentEvent> emitter,
                                     BatchResultLedger ledger,
                                     long fencingToken,
                                     long startNanos) {
        String toolName = call.name();
        if (isApprovedForSession(toolName, beforePolicy)) {
            return ApprovalOutcome.approved(parsedArgs, null, 0L);
        }

        String reason = "Tool '" + toolName + "' requires user confirmation";
        if (runConfig.approvalMode() == ApprovalMode.SUSPEND) {
            return ApprovalOutcome.suspended(
                    new ToolInvocationRunner.SuspendRequest(call, reason, beforePolicy.policy().fingerprint()));
        }

        ApprovalDecision.Handler handler = runtime.approvalHandler();
        if (handler == null) {
            return ApprovalOutcome.blocked(ledger.commitAndEmit(
                    runId, call,
                    ToolResult.error("Tool '" + toolName + "' requires approval, but no ApprovalHandler is configured."),
                    AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter));
        }

        String approvalId = UUID.randomUUID().toString();
        ApprovalDecision.Request approvalReq = new ApprovalDecision.Request(
                approvalId, sessionId, runId, call.id(), toolName, parsedArgs, reason);

        // Register pending approval synchronously BEFORE emitting ApprovalRequested so external
        // callers responding immediately to the event can never race ahead of broker registration.
        handler.prepareApproval(approvalReq);
        boolean completed = false;
        final ApprovalDecision approval;
        long approvalWaitMs;
        try {
            AgentLoop.emit(emitter, new AgentEvent.ApprovalRequested(
                    sessionId, runId, approvalId, call.id(), toolName, call.argumentsJson(), reason, Instant.now()));
            signal.throwIfAborted();

            long approvalStartNanos = System.nanoTime();
            approval = invokeApprovalWithTimeout(handler, approvalReq, runConfig.approvalTimeout(), signal);
            approvalWaitMs = AbortableTaskExecutor.elapsedMillis(approvalStartNanos);
            completed = true;
        } finally {
            if (!completed) {
                handler.cancelApproval(approvalId,
                        signal.isAborted() ? signal.reason() : "Approval cancelled");
            }
        }
        signal.throwIfAborted();

        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();

        // Re-verify policy generation after waiting for human approval (fail closed on mid-wait policy switch).
        AgentSession.PolicyState afterPolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        PermissionPolicy.Decision postDecision = afterPolicy.policy().evaluate(tool);
        if (afterPolicy.generation() != beforePolicy.generation() || postDecision == PermissionPolicy.Decision.DENY) {
            return blockWithApprovalResolved(runId, call, approvalId, toolName,
                    "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.",
                    approvalWaitMs, startNanos, emitter, ledger);
        }

        Map<String, Object> effectiveArgs = parsedArgs;
        String modifiedCanonicalJson = null;
        boolean approved = approval != null && approval.isApproved();
        if (approved && approval.hasModifiedArguments()) {
            try {
                Map<String, Object> parsedModified = ToolInvocationRunner.parseArgsStrict(approval.modifiedArgumentsJson());
                modifiedCanonicalJson = ToolInvocationRunner.serializeCanonicalArgs(parsedModified);
                effectiveArgs = parsedModified;
            } catch (Exception ex) {
                String errMsg = "Invalid modified JSON arguments for tool '" + toolName + "': " + ex.getMessage();
                return blockWithApprovalResolved(runId, call, approvalId, toolName,
                        errMsg, approvalWaitMs, startNanos, emitter, ledger);
            }
        }

        if (approval != null && approval.kind() == ApprovalDecision.Kind.APPROVE_SESSION) {
            sessionApprovedToolGenerations.put(toolName, beforePolicy.generation());
            // Guard against concurrent policy mutation right between the check above and cache insertion.
            if (AgentLoop.effectivePolicyState(runtime, policyStateSupplier).generation() != beforePolicy.generation()) {
                sessionApprovedToolGenerations.remove(toolName, beforePolicy.generation());
                return blockWithApprovalResolved(runId, call, approvalId, toolName,
                        "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.",
                        approvalWaitMs, startNanos, emitter, ledger);
            }
            if (!beforePolicy.perRunOverride()) {
                String fp = beforePolicy.policy().fingerprint();
                runtime.sessionStore().appendToLeafFenced(sessionId, fencingToken, parentId ->
                        new SessionEntry.ApprovalGrantEntry(
                                UUID.randomUUID().toString(), parentId, Instant.now(), toolName, fp, false));
            }
        }

        boolean modified = modifiedCanonicalJson != null;
        AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                sessionId, runId, approvalId, toolName, approved,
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
                    Math.max(approvalWaitMs, AbortableTaskExecutor.elapsedMillis(startNanos)),
                    approvalWaitMs, 0L, false, emitter));
        }

        return ApprovalOutcome.approved(effectiveArgs, modifiedCanonicalJson, approvalWaitMs);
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
            try {
                return AbortableTaskExecutor.runInterruptibleOnCurrentThread(parentSignal, () -> {
                    try {
                        ApprovalDecision decision = handler.requestApproval(request, parentSignal);
                        parentSignal.throwIfAborted();
                        return decision;
                    } catch (AbortSignal.AbortedException ae) {
                        throw ae;
                    } catch (Exception ex) {
                        if (parentSignal.isAborted()) {
                            throw new AbortSignal.AbortedException(parentSignal.reason());
                        }
                        return ApprovalDecision.reject("Approval handler failed: " + ex.getMessage());
                    }
                });
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (Exception ex) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval handler failed: " + ex.getMessage());
            }
        }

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
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval timed out after " + timeout);
            } catch (CancellationException ce) {
                approvalAbort.abort("Approval cancelled");
                approvalThread.interrupt();
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval cancelled");
            } catch (InterruptedException ie) {
                approvalAbort.abort("Approval interrupted");
                approvalThread.interrupt();
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                Thread.currentThread().interrupt();
                return ApprovalDecision.reject("Approval interrupted");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof AbortSignal.AbortedException ae) {
                    if (parentSignal.isAborted()) {
                        throw ae;
                    }
                    return ApprovalDecision.reject("Approval aborted: " + ae.getMessage());
                }
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval handler failed: "
                        + (cause != null ? cause.getMessage() : ee.getMessage()));
            }
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (Exception ex) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ApprovalDecision.reject("Approval handler failed: " + ex.getMessage());
        }
    }
}
