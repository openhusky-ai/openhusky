package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Single-tool execution runner handling HITL approval gates, session approval caching,
 * policy TOCTOU checks, optional execution timeouts, and the {@link ToolInterceptor} chain.
 */
final class ToolInvocationRunner {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ThreadFactory APPROVAL_THREAD_FACTORY =
            HuskyExecutors.newThreadFactory("openhusky-approval-", 0);

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ConcurrentHashMap<String, Long> sessionApprovedToolGenerations = new ConcurrentHashMap<>();

    ToolInvocationRunner(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
    }

    record SuspendRequest(
            ContentBlock.ToolCallBlock call,
            String reason,
            String policyFingerprint
    ) {}

    record SingleToolOutcome(
            ContentBlock.ToolResultBlock resultBlock,
            SuspendRequest suspendRequest
    ) {
        boolean isSuspended() {
            return suspendRequest != null;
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

    SingleToolOutcome executeSingleTool(String runId,
                                        ContentBlock.ToolCallBlock call,
                                        EffectiveRunConfig runConfig,
                                        AbortSignal signal,
                                        Map<String, Object> inheritedAttributes,
                                        Consumer<AgentEvent> emitter,
                                        BatchResultLedger ledger,
                                        long fencingToken) {
        signal.throwIfAborted();
        long startNanos = System.nanoTime();
        String toolName = call.name();
        AgentLoop.emit(emitter, new AgentEvent.ToolCallStarted(
                sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));
        signal.throwIfAborted();

        AgentTool tool = runtime.tools().get(toolName);
        if (tool == null) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(runId, call, ToolResult.error("Unknown tool: " + toolName),
                            elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        AgentSession.PolicyState beforePolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        PermissionPolicy.Decision decision = beforePolicy.policy().evaluate(tool);
        if (decision == PermissionPolicy.Decision.DENY) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(runId, call, ToolResult.error("Permission denied for tool: " + toolName),
                            elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = parseArgsStrict(call.argumentsJson());
        } catch (Exception ex) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(runId, call,
                            ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                            elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        Map<String, Object> effectiveArgs = parsedArgs;
        String modifiedCanonicalJson = null;
        long approvalWaitMs = 0L;

        boolean requiresApproval = decision == PermissionPolicy.Decision.REQUIRE_APPROVAL;
        boolean approvedForCurrentPolicy = requiresApproval && isApprovedForSession(toolName, beforePolicy);
        if (requiresApproval && !approvedForCurrentPolicy) {
            String reason = "Tool '" + toolName + "' requires user confirmation";
            if (runConfig.approvalMode() == ApprovalMode.SUSPEND) {
                return new SingleToolOutcome(
                        null,
                        new SuspendRequest(call, reason, beforePolicy.policy().fingerprint()));
            }
            ApprovalDecision.Handler handler = runtime.approvalHandler();
            if (handler == null) {
                return new SingleToolOutcome(
                        ledger.commitAndEmit(runId, call,
                                ToolResult.error("Tool '" + toolName + "' requires approval, but no ApprovalHandler is configured."),
                                elapsedMillis(startNanos), 0L, 0L, false, emitter),
                        null);
            }
            String approvalId = UUID.randomUUID().toString();
            ApprovalDecision.Request approvalReq = new ApprovalDecision.Request(
                    approvalId, sessionId, runId, call.id(), toolName, parsedArgs, reason);

            // Register pending approval synchronously BEFORE emitting ApprovalRequested so external
            // callers responding immediately to the event can never race ahead of broker registration.
            handler.prepareApproval(approvalReq);
            boolean completed = false;
            final ApprovalDecision approval;
            long approvalStartNanos = System.nanoTime();
            try {
                AgentLoop.emit(emitter, new AgentEvent.ApprovalRequested(
                        sessionId, runId, approvalId, call.id(), toolName, call.argumentsJson(), reason, Instant.now()));
                signal.throwIfAborted();

                approvalStartNanos = System.nanoTime();
                approval = invokeApprovalWithTimeout(handler, approvalReq, runConfig.approvalTimeout(), signal);
                approvalWaitMs = elapsedMillis(approvalStartNanos);
                completed = true;
            } finally {
                if (!completed) {
                    handler.cancelApproval(approvalId,
                            signal.isAborted() ? signal.reason() : "Approval cancelled");
                }
            }
            signal.throwIfAborted();

            // Re-verify policy generation after waiting for human approval (fail closed on mid-wait policy switch).
            AgentSession.PolicyState afterPolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
            PermissionPolicy.Decision postDecision = afterPolicy.policy().evaluate(tool);
            if (afterPolicy.generation() != beforePolicy.generation() || postDecision == PermissionPolicy.Decision.DENY) {
                String policyMsg = "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.";
                AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                        sessionId, runId, approvalId, toolName, false, policyMsg, false, null, Instant.now()));
                return new SingleToolOutcome(
                        ledger.commitAndEmit(runId, call, ToolResult.error(policyMsg),
                                Math.max(approvalWaitMs, elapsedMillis(startNanos)), approvalWaitMs, 0L, false, emitter),
                        null);
            }

            boolean approved = approval != null && approval.isApproved();
            if (approved && approval.hasModifiedArguments()) {
                try {
                    Map<String, Object> parsedModified = parseArgsStrict(approval.modifiedArgumentsJson());
                    modifiedCanonicalJson = MAPPER.writeValueAsString(parsedModified);
                    effectiveArgs = parsedModified;
                } catch (Exception ex) {
                    String errMsg = "Invalid modified JSON arguments for tool '" + toolName + "': " + ex.getMessage();
                    AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                            sessionId, runId, approvalId, toolName, false, errMsg, false, null, Instant.now()));
                    return new SingleToolOutcome(
                            ledger.commitAndEmit(runId, call, ToolResult.error(errMsg),
                                    Math.max(approvalWaitMs, elapsedMillis(startNanos)), approvalWaitMs, 0L, false, emitter),
                            null);
                }
            }

            if (approval != null && approval.kind() == ApprovalDecision.Kind.APPROVE_SESSION) {
                sessionApprovedToolGenerations.put(toolName, beforePolicy.generation());
                // Guard against concurrent policy mutation right between the check above and cache insertion.
                if (AgentLoop.effectivePolicyState(runtime, policyStateSupplier).generation() != beforePolicy.generation()) {
                    sessionApprovedToolGenerations.remove(toolName, beforePolicy.generation());
                    String policyMsg = "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.";
                    AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                            sessionId, runId, approvalId, toolName, false, policyMsg, false, null, Instant.now()));
                    return new SingleToolOutcome(
                            ledger.commitAndEmit(runId, call, ToolResult.error(policyMsg),
                                    Math.max(approvalWaitMs, elapsedMillis(startNanos)), approvalWaitMs, 0L, false, emitter),
                            null);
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
                return new SingleToolOutcome(
                        ledger.commitAndEmit(runId, call, ToolResult.error("Approval rejected: " + rejectMsg),
                                Math.max(approvalWaitMs, elapsedMillis(startNanos)), approvalWaitMs, 0L, false, emitter),
                        null);
            }
        }

        ContentBlock.ToolResultBlock resultBlock = executeValidatedTool(
                runId, call, tool, effectiveArgs, modifiedCanonicalJson, beforePolicy,
                requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger, startNanos, approvalWaitMs);
        return new SingleToolOutcome(resultBlock, null);
    }

    ContentBlock.ToolResultBlock executeValidatedTool(String runId,
                                                      ContentBlock.ToolCallBlock call,
                                                      AgentTool tool,
                                                      Map<String, Object> effectiveArgs,
                                                      String modifiedCanonicalJson,
                                                      AgentSession.PolicyState beforePolicy,
                                                      boolean requiresApproval,
                                                      EffectiveRunConfig runConfig,
                                                      AbortSignal signal,
                                                      Map<String, Object> inheritedAttributes,
                                                      Consumer<AgentEvent> emitter,
                                                      BatchResultLedger ledger,
                                                      long startNanos,
                                                      long approvalWaitMs) {
        long safeApprovalWaitMs = Math.max(0L, approvalWaitMs);
        String toolName = call.name();
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        Map<String, Map<String, Object>> projectedState =
                SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();

        // Finding 3 Check #1: verify policy right before invoking tool execution (after ApprovalResolved & projection I/O).
        String preExecPolicyError = verifyPolicyBeforeExecution(tool, beforePolicy, requiresApproval, policyStateSupplier);
        if (preExecPolicyError != null) {
            return ledger.commitAndEmit(runId, call, ToolResult.error(preExecPolicyError),
                    Math.max(safeApprovalWaitMs, elapsedMillis(startNanos)), safeApprovalWaitMs, 0L, false, emitter);
        }

        Map<String, Object> attrs = new LinkedHashMap<>();
        if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
            attrs.putAll(inheritedAttributes);
        }
        if (runConfig.toolAttributes() != null && !runConfig.toolAttributes().isEmpty()) {
            attrs.putAll(runConfig.toolAttributes());
        }
        attrs.put("projectedState", projectedState);
        attrs.put(ToolContext.ATTR_APPROVAL_WAIT_MS, safeApprovalWaitMs);
        attrs.put(ToolContext.ATTR_EAGER, Boolean.FALSE);

        Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : runConfig.toolTimeout();
        long execStartNanos = System.nanoTime();
        try (AbortSignal.Controller toolAbort = AbortSignal.createLinked(signal)) {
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

            execStartNanos = System.nanoTime();
            ToolResult result = invokeWithOptionalTimeout(
                    tool, toolContext, effectiveArgs, effectiveTimeout, toolAbort, signal,
                    beforePolicy, requiresApproval, policyStateSupplier);
            long executionMs = elapsedMillis(execStartNanos);
            if (modifiedCanonicalJson != null) {
                result = prependModifiedArgsNote(result, modifiedCanonicalJson);
            }
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, elapsedMillis(startNanos));
            // Commit completed tool's real ToolResult BEFORE checking signal.throwIfAborted() so we never discard completed work.
            ContentBlock.ToolResultBlock committed = ledger.commitAndEmit(
                    runId, call, result, totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
            signal.throwIfAborted();
            return committed;
        } catch (AbortSignal.AbortedException aborted) {
            if (signal.isAborted()) {
                throw aborted;
            }
            long executionMs = elapsedMillis(execStartNanos);
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, elapsedMillis(startNanos));
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                    totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
        } catch (Exception ex) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            long executionMs = elapsedMillis(execStartNanos);
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, elapsedMillis(startNanos));
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Tool execution failed: " + ex.getMessage()),
                    totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    static String serializeCanonicalArgs(Map<String, Object> parsedArgs) throws Exception {
        return MAPPER.writeValueAsString(parsedArgs);
    }

    private static ToolResult prependModifiedArgsNote(ToolResult rawResult, String canonicalArgsJson) {
        ToolResult result = rawResult != null ? rawResult : ToolResult.ok("");
        List<ContentBlock> updated = new ArrayList<>(result.content().size() + 1);
        updated.add(new ContentBlock.TextBlock("[Approved with user-modified arguments: " + canonicalArgsJson + "]"));
        updated.addAll(result.content());
        return new ToolResult(updated, result.isError(), result.stateNamespace(), result.stateDelta(), result.details());
    }

    private ApprovalDecision invokeApprovalWithTimeout(ApprovalDecision.Handler handler,
                                                       ApprovalDecision.Request request,
                                                       Duration timeout,
                                                       AbortSignal parentSignal) {
        parentSignal.throwIfAborted();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            Thread caller = Thread.currentThread();
            ReentrantLock interruptGate = new ReentrantLock();
            boolean[] active = {true};
            boolean[] interruptedByAbort = {false};
            try (AutoCloseable reg = parentSignal.onAbort(() -> {
                interruptGate.lock();
                try {
                    if (active[0]) {
                        interruptedByAbort[0] = true;
                        caller.interrupt();
                    }
                } finally {
                    interruptGate.unlock();
                }
            })) {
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
            } finally {
                interruptGate.lock();
                try {
                    active[0] = false;
                    if (interruptedByAbort[0]) {
                        Thread.interrupted();
                    }
                } finally {
                    interruptGate.unlock();
                }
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
            try (AutoCloseable abortReg = parentSignal.onAbort(() -> {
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
                return ApprovalDecision.reject("Approval handler failed: " + (cause != null ? cause.getMessage() : ee.getMessage()));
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

    private ToolResult invokeWithOptionalTimeout(AgentTool tool,
                                                 ToolContext toolContext,
                                                 Map<String, Object> parsedArgs,
                                                 Duration effectiveTimeout,
                                                 AbortSignal.Controller toolAbort,
                                                 AbortSignal parentSignal,
                                                 AgentSession.PolicyState initialPolicy,
                                                 boolean approvedForInitialGeneration,
                                                 Supplier<AgentSession.PolicyState> policyStateSupplier) {
        parentSignal.throwIfAborted();
        if (effectiveTimeout == null || effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            Thread caller = Thread.currentThread();
            ReentrantLock interruptGate = new ReentrantLock();
            boolean[] active = {true};
            boolean[] interruptedByAbort = {false};
            try (AutoCloseable reg = parentSignal.onAbort(() -> {
                interruptGate.lock();
                try {
                    if (active[0]) {
                        interruptedByAbort[0] = true;
                        caller.interrupt();
                    }
                } finally {
                    interruptGate.unlock();
                }
            })) {
                // Do NOT discard a returned ToolResult on abort; caller commits it first and checks abort after.
                return invokeToolChain(
                        new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                        initialPolicy,
                        approvedForInitialGeneration,
                        policyStateSupplier);
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (RuntimeException re) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                throw re;
            } catch (Exception ex) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                throw new RuntimeException(ex);
            } finally {
                interruptGate.lock();
                try {
                    active[0] = false;
                    if (interruptedByAbort[0]) {
                        Thread.interrupted();
                    }
                } finally {
                    interruptGate.unlock();
                }
            }
        }

        String toolName = tool.spec().name();
        CompletableFuture<ToolResult> completion = new CompletableFuture<>();
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicReference<Future<?>> workerFutureRef = new AtomicReference<>();

        try (AutoCloseable abortReg = parentSignal.onAbort(() -> {
            toolAbort.abort(parentSignal.reason());
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            if (done.compareAndSet(false, true)) {
                completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
            }
        })) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            long timeoutNanos = effectiveTimeout.toNanos();
            long deadlineNanos = System.nanoTime() + timeoutNanos;
            Executor delayed = CompletableFuture.delayedExecutor(timeoutNanos, TimeUnit.NANOSECONDS);
            delayed.execute(() -> {
                if (!done.get() && done.compareAndSet(false, true)) {
                    if (parentSignal.isAborted()) {
                        toolAbort.abort(parentSignal.reason());
                        Future<?> wf = workerFutureRef.get();
                        if (wf != null) {
                            wf.cancel(true);
                        }
                        completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
                        return;
                    }
                    String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                    toolAbort.abort(timeoutMsg);
                    Future<?> wf = workerFutureRef.get();
                    if (wf != null) {
                        wf.cancel(true);
                    }
                    completion.complete(ToolResult.error(timeoutMsg));
                }
            });

            final Future<?> submitted;
            try {
                submitted = runtime.toolExecutor().submit(() -> {
                    try {
                        if (done.get()) {
                            return;
                        }
                        if (parentSignal.isAborted()) {
                            if (done.compareAndSet(false, true)) {
                                completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
                            }
                            return;
                        }

                        ToolResult result = invokeToolChain(
                                new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                                initialPolicy,
                                approvedForInitialGeneration,
                                policyStateSupplier);
                        if (done.compareAndSet(false, true)) {
                            completion.complete(result != null ? result : ToolResult.ok(""));
                        }
                    } catch (Throwable ex) {
                        if (done.compareAndSet(false, true)) {
                            completion.completeExceptionally(ex);
                        }
                    } finally {
                        if (parentSignal.isAborted() || toolAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                    }
                });
            } catch (RejectedExecutionException rejected) {
                if (done.compareAndSet(false, true)) {
                    if (parentSignal.isAborted()) {
                        throw new AbortSignal.AbortedException(parentSignal.reason());
                    }
                    return ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage());
                }
                return completion.getNow(ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage()));
            }
            workerFutureRef.set(submitted);
            if (parentSignal.isAborted() || toolAbort.signal().isAborted()) {
                submitted.cancel(true);
            }
            long graceNanos = TimeUnit.SECONDS.toNanos(2);
            long remainingNanos = Math.max(1L, (deadlineNanos + graceNanos) - System.nanoTime());
            try {
                return completion.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException te) {
                if (done.compareAndSet(false, true)) {
                    if (parentSignal.isAborted()) {
                        toolAbort.abort(parentSignal.reason());
                        submitted.cancel(true);
                        throw new AbortSignal.AbortedException(parentSignal.reason());
                    }
                    String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                    toolAbort.abort(timeoutMsg);
                    submitted.cancel(true);
                    return ToolResult.error(timeoutMsg);
                }
                return completion.get(graceNanos, TimeUnit.NANOSECONDS);
            }
        } catch (TimeoutException te) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
            toolAbort.abort(timeoutMsg);
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            return ToolResult.error(timeoutMsg);
        } catch (CancellationException ce) {
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' cancelled");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof AbortSignal.AbortedException aborted) {
                throw aborted;
            }
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        } catch (InterruptedException ie) {
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            Thread.currentThread().interrupt();
            return ToolResult.error("Tool '" + toolName + "' interrupted");
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    String verifyPolicyBeforeExecution(AgentTool tool,
                                       AgentSession.PolicyState initialPolicy,
                                       boolean approvedForInitialGeneration,
                                       Supplier<AgentSession.PolicyState> policyStateSupplier) {
        AgentSession.PolicyState current = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        if (current.generation() == initialPolicy.generation()) {
            return null;
        }
        if (approvedForInitialGeneration) {
            return "Permission policy changed before tool execution; tool '" + tool.spec().name() + "' blocked.";
        }
        if (current.policy().evaluate(tool) == PermissionPolicy.Decision.ALLOW) {
            return null;
        }
        return "Permission policy changed before tool execution; tool '" + tool.spec().name() + "' blocked.";
    }

    ToolResult invokeToolChain(ToolInterceptor.Invocation invocation,
                               AgentSession.PolicyState initialPolicy,
                               boolean approvedForInitialGeneration,
                               Supplier<AgentSession.PolicyState> policyStateSupplier) {
        ToolInterceptor.Chain terminal = inv -> {
            // Finding 3 Check #2: verify policy right before inv.tool().execute(...) after queue wait & interceptors.
            String blockedMsg = verifyPolicyBeforeExecution(
                    inv.tool(), initialPolicy, approvedForInitialGeneration, policyStateSupplier);
            if (blockedMsg != null) {
                return ToolResult.error(blockedMsg);
            }
            return inv.tool().execute(inv.context(), inv.arguments());
        };
        List<ToolInterceptor> interceptors = runtime.toolInterceptors();
        ToolInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolInterceptor.Chain next = chain;
            chain = inv -> interceptor.intercept(inv, next);
        }
        return chain.proceed(invocation);
    }

    static Map<String, Object> parseArgsStrict(String json) throws Exception {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        JsonNode node = MAPPER.readTree(json);
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Arguments must be a JSON object");
        }
        return MAPPER.convertValue(node, MAP_TYPE);
    }
}
