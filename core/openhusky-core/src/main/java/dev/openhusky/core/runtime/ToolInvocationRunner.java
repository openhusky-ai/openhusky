package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.HandoffCommitSpec;
import dev.openhusky.core.durable.JournalCommitResult;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.interaction.InteractionCodec;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver;
import dev.openhusky.core.policy.ToolArgumentRequest;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.StaleSessionWriteException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Single-tool execution runner handling strict argument parsing, HITL approval delegation via
 * {@link ToolApprovalGate}, policy TOCTOU checks, optional execution timeouts via
 * {@link AbortableTaskExecutor}, and the {@link ToolInterceptor} chain.
 */
final class ToolInvocationRunner {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ToolApprovalGate approvalGate;

    ToolInvocationRunner(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.approvalGate = new ToolApprovalGate(runtime, sessionId);
    }

    record SuspendRequest(
            ContentBlock.ToolCallBlock call,
            String reason,
            String policyFingerprint,
            boolean controlled,
            String canonicalArgumentsJson
    ) {}

    record ArgPolicyCheckContext(
            boolean controlled,
            String activeProfileId,
            ArgPolicyMetadata.FrozenArgsSnapshot approvedSnapshot
    ) {}

    record InteractionSuspendRequest(
            ContentBlock.ToolCallBlock call,
            InteractionTool tool,
            InteractionPlan plan,
            String planJson,
            String effectiveArgsJson,
            String effectiveArgsDigest,
            String approvalId,
            String policyFingerprint,
            String activeProfileId
    ) {}

    /** Internal typed control-flow signal escaping interceptors and timeout wrappers without becoming FAILED. */
    static final class InteractionSuspendSignal extends RuntimeException {
        final InteractionSuspendRequest request;

        InteractionSuspendSignal(InteractionSuspendRequest request) {
            super(null, null, false, false);
            this.request = request;
        }
    }

    record SingleToolOutcome(
            ContentBlock.ToolResultBlock resultBlock,
            SuspendRequest suspendRequest,
            boolean handoffProfileAlreadyCommitted,
            InteractionSuspendRequest interactionSuspendRequest
    ) {
        SingleToolOutcome(ContentBlock.ToolResultBlock resultBlock, SuspendRequest suspendRequest) {
            this(resultBlock, suspendRequest, false, null);
        }

        SingleToolOutcome(ContentBlock.ToolResultBlock resultBlock, SuspendRequest suspendRequest,
                          boolean handoffProfileAlreadyCommitted) {
            this(resultBlock, suspendRequest, handoffProfileAlreadyCommitted, null);
        }

        static SingleToolOutcome suspendedInteraction(InteractionSuspendRequest req) {
            return new SingleToolOutcome(null, null, false, req);
        }

        boolean isSuspended() {
            return suspendRequest != null;
        }

        boolean isInteractionSuspended() {
            return interactionSuspendRequest != null;
        }
    }

    static boolean isDurableEscapeException(Throwable t) {
        return t instanceof DurableInfrastructureException
                || t instanceof StaleTurnOwnershipException
                || t instanceof StaleSessionWriteException
                || t instanceof ToolUnknownEffectException
                || t instanceof DurableSessionConflictException
                || t instanceof InteractionSuspendSignal;
    }

    enum DispatchLifecycle {
        INIT,
        DISPATCHING,
        DISPATCHED,
        TIMED_OUT_BEFORE_DISPATCH,
        TIMED_OUT_UNCERTAIN
    }

    static final class DurableDispatchState {
        private final AtomicReference<DispatchLifecycle> lifecycle = new AtomicReference<>(DispatchLifecycle.INIT);
        volatile boolean markedUnknownFailToModel;
        volatile String effectiveArgsJson;
        volatile String effectiveArgsDigest;
        final ToolInvocationId invocationId;
        final ToolRecoveryPolicy policySnapshot;
        final boolean skipWriteAhead;
        final boolean retryApproved;
        final String approvalId;

        DurableDispatchState(ToolInvocationId invocationId,
                             ToolRecoveryPolicy policySnapshot,
                             boolean skipWriteAhead,
                             boolean retryApproved,
                             String approvalId) {
            this.invocationId = invocationId;
            this.policySnapshot = policySnapshot;
            this.skipWriteAhead = skipWriteAhead;
            this.retryApproved = retryApproved;
            this.approvalId = approvalId;
        }

        boolean tryBeginDispatch() {
            return lifecycle.compareAndSet(DispatchLifecycle.INIT, DispatchLifecycle.DISPATCHING);
        }

        boolean completeDispatch() {
            return lifecycle.compareAndSet(DispatchLifecycle.DISPATCHING, DispatchLifecycle.DISPATCHED);
        }

        /**
         * Atomically coordinates timeout/cancellation with write-ahead dispatch (P0-2):
         * returns {@code false} if timeout won strictly before write-ahead began (guaranteeing
         * the worker will never dispatch or execute the tool), or {@code true} if write-ahead was
         * already in flight or completed (forcing uncertain/UNKNOWN handling rather than FAILED).
         */
        boolean markTimedOutOrCancelled() {
            while (true) {
                DispatchLifecycle cur = lifecycle.get();
                if (cur == DispatchLifecycle.INIT) {
                    if (lifecycle.compareAndSet(DispatchLifecycle.INIT, DispatchLifecycle.TIMED_OUT_BEFORE_DISPATCH)) {
                        return false;
                    }
                } else if (cur == DispatchLifecycle.TIMED_OUT_BEFORE_DISPATCH) {
                    return false;
                } else if (cur == DispatchLifecycle.DISPATCHING || cur == DispatchLifecycle.DISPATCHED) {
                    if (lifecycle.compareAndSet(cur, DispatchLifecycle.TIMED_OUT_UNCERTAIN)) {
                        return true;
                    }
                } else {
                    return true;
                }
            }
        }

        boolean isTimedOut() {
            DispatchLifecycle cur = lifecycle.get();
            return cur == DispatchLifecycle.TIMED_OUT_BEFORE_DISPATCH
                    || cur == DispatchLifecycle.TIMED_OUT_UNCERTAIN;
        }

        boolean isTimedOutUncertain() {
            return lifecycle.get() == DispatchLifecycle.TIMED_OUT_UNCERTAIN;
        }
    }

    void clearSessionApprovedTools() {
        approvalGate.clearSessionApprovedTools();
    }

    void recordLocalSessionApproval(String toolName, long policyGeneration) {
        approvalGate.recordLocalSessionApproval(toolName, policyGeneration);
    }

    static PermissionPolicy.Decision evaluatePermission(PermissionPolicy policy, AgentTool tool) {
        if (policy == null) {
            return PermissionPolicy.Decision.ALLOW;
        }
        if (tool == null) {
            return PermissionPolicy.Decision.DENY;
        }
        if (tool instanceof HandoffTool) {
            return policy.evaluateExplicitRule(tool.spec().name())
                    .orElse(PermissionPolicy.Decision.ALLOW);
        }
        if (tool instanceof ToolSearchTool) {
            return policy.evaluateExplicitRule(tool.spec().name())
                    .map(d -> d == PermissionPolicy.Decision.ALLOW
                            ? PermissionPolicy.Decision.ALLOW
                            : PermissionPolicy.Decision.DENY)
                    .orElse(PermissionPolicy.Decision.ALLOW);
        }
        return policy.evaluate(tool);
    }

    static PermissionPolicy.ArgumentEvaluation evaluatePermissionWithArguments(PermissionPolicy policy,
                                                                               AgentTool tool,
                                                                               ToolArgumentRequest request) {
        if (policy == null) {
            return new PermissionPolicy.ArgumentEvaluation(PermissionPolicy.Decision.ALLOW, false, null, false, null, 0L);
        }
        if (tool == null) {
            return new PermissionPolicy.ArgumentEvaluation(PermissionPolicy.Decision.DENY, false, null, false, "Unknown tool", 0L);
        }
        PermissionPolicy.Decision base = evaluatePermission(policy, tool);
        PermissionPolicy.ArgumentEvaluation eval =
                policy.evaluateWithArguments(tool.spec().name(), base, request);
        // RFC-032 & RFC-034 §2.4: synthetic search_tools NEVER enters approval; REQUIRE_APPROVAL maps to DENY.
        if (tool instanceof ToolSearchTool && eval.decision() == PermissionPolicy.Decision.REQUIRE_APPROVAL) {
            return new PermissionPolicy.ArgumentEvaluation(
                    PermissionPolicy.Decision.DENY, eval.controlled(), eval.ruleId(), eval.policyError(),
                    eval.ruleId() != null
                            ? "Permission denied for tool '" + tool.spec().name() + "' by argument policy (rule=" + eval.ruleId() + ")."
                            : "Permission denied for tool: " + tool.spec().name(),
                    eval.durationNanos());
        }
        return eval;
    }

    static ToolArgumentPolicyObserver.Reason reasonFor(PermissionPolicy.ArgumentEvaluation eval) {
        if (eval.policyError()) {
            return ToolArgumentPolicyObserver.Reason.POLICY_ERROR;
        }
        return switch (eval.decision()) {
            case ALLOW -> eval.controlled()
                    ? ToolArgumentPolicyObserver.Reason.RULE_ALLOW
                    : ToolArgumentPolicyObserver.Reason.NONE;
            case REQUIRE_APPROVAL -> eval.ruleId() != null
                    ? ToolArgumentPolicyObserver.Reason.RULE_REQUIRE_APPROVAL
                    : ToolArgumentPolicyObserver.Reason.BASE_REQUIRE_APPROVAL;
            case DENY -> eval.ruleId() != null
                    ? ToolArgumentPolicyObserver.Reason.RULE_DENY
                    : ToolArgumentPolicyObserver.Reason.BASE_DENY;
        };
    }

    SingleToolOutcome executeSingleTool(String runId,
                                        RunWindowState windowState,
                                        ContentBlock.ToolCallBlock call,
                                        StepProjectionSnapshot stepSnapshot,
                                        ResolvedToolCatalog toolCatalog,
                                        EffectiveRunConfig runConfig,
                                        AbortSignal signal,
                                        Map<String, Object> inheritedAttributes,
                                        Consumer<AgentEvent> emitter,
                                        BatchResultLedger ledger,
                                        long fencingToken) {
        return executeSingleTool(runId, windowState, call, stepSnapshot, toolCatalog, runConfig,
                signal, inheritedAttributes, emitter, ledger, fencingToken, null, 0);
    }

    SingleToolOutcome executeSingleTool(String runId,
                                        RunWindowState windowState,
                                        ContentBlock.ToolCallBlock call,
                                        StepProjectionSnapshot stepSnapshot,
                                        ResolvedToolCatalog toolCatalog,
                                        EffectiveRunConfig runConfig,
                                        AbortSignal signal,
                                        Map<String, Object> inheritedAttributes,
                                        Consumer<AgentEvent> emitter,
                                        BatchResultLedger ledger,
                                        long fencingToken,
                                        String activeProfileId,
                                        int handoffCount) {
        return executeSingleTool(runId, windowState, null, call, stepSnapshot, toolCatalog, runConfig,
                signal, inheritedAttributes, emitter, ledger, fencingToken, activeProfileId, handoffCount, null);
    }

    SingleToolOutcome executeSingleTool(String runId,
                                        RunWindowState windowState,
                                        String assistantMessageEntryId,
                                        ContentBlock.ToolCallBlock call,
                                        StepProjectionSnapshot stepSnapshot,
                                        ResolvedToolCatalog toolCatalog,
                                        EffectiveRunConfig runConfig,
                                        AbortSignal signal,
                                        Map<String, Object> inheritedAttributes,
                                        Consumer<AgentEvent> emitter,
                                        BatchResultLedger ledger,
                                        long fencingToken,
                                        String activeProfileId,
                                        int handoffCount,
                                        DurableToolContext durableCtx) {
        signal.throwIfAborted();
        long startNanos = System.nanoTime();
        String toolName = call.name();
        AgentTool tool = toolCatalog.get(toolName);
        AgentLoop.emit(emitter, new AgentEvent.ToolCallStarted(
                sessionId, runId, call.id(), toolName, tool instanceof InteractionTool ? "{}" : call.argumentsJson(), Instant.now()));
        signal.throwIfAborted();
        if (tool == null) {
            return new SingleToolOutcome(
                    commitPreDispatchError(runId, windowState, call, null,
                            ToolResult.error("Unknown tool: " + toolName),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                    null);
        }

        if (tool instanceof InteractionTool && (durableCtx == null || !durableCtx.interactionsAllowed())) {
            return new SingleToolOutcome(
                    commitPreDispatchError(runId, windowState, call, tool,
                            ToolResult.error(InteractionErrorCodes.UNSUPPORTED
                                    + ": InteractionTool '" + toolName
                                    + "' is only supported in authenticated Durable Turn mode with interactions enabled"),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                    null);
        }

        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        AgentSession.PolicyState beforePolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        PermissionPolicy.Decision decision = evaluatePermission(beforePolicy.policy(), tool);
        if (decision == PermissionPolicy.Decision.DENY) {
            return new SingleToolOutcome(
                    commitPreDispatchError(runId, windowState, call, tool,
                            ToolResult.error("Permission denied for tool: " + toolName),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                    null);
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = parseArgsStrict(call.argumentsJson());
        } catch (Exception ex) {
            return new SingleToolOutcome(
                    commitPreDispatchError(runId, windowState, call, tool,
                            ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + DurableErrorSanitizer.toolFailureMessage(ex)),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                    null);
        }

        if (tool instanceof HandoffTool && handoffCount >= runtime.maxHandoffsPerRun()) {
            return new SingleToolOutcome(
                    commitPreDispatchError(runId, windowState, call, tool,
                            ToolResult.error("Handoff limit reached (" + runtime.maxHandoffsPerRun()
                                    + " handoffs in this run). Continue answering directly without transferring."),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                    null);
        }

        Map<String, Object> effectiveArgs = parsedArgs;
        String modifiedCanonicalJson = null;
        long approvalWaitMs = 0L;
        boolean controlled = beforePolicy.policy().matchesArgumentPolicy(toolName);
        ArgPolicyMetadata.FrozenArgsSnapshot effectiveSnapshot = null;
        String approvalReason = null;
        Map<String, Map<String, Object>> projectedState = controlled ? ledger.snapshotProjectedState() : Map.of();

        if (controlled) {
            try {
                effectiveSnapshot = ArgPolicyMetadata.canonicalizeAndSnapshot(parsedArgs);
            } catch (Exception ex) {
                runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                        ToolArgumentPolicyObserver.Stage.PRE_APPROVAL,
                        ToolArgumentPolicyObserver.Reason.NON_SERIALIZABLE_ARGS, null, 0L);
                return new SingleToolOutcome(
                        commitPreDispatchError(runId, windowState, call, tool,
                                ToolResult.error("Permission denied: tool arguments cannot be safely normalized."),
                                AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                        null);
            }
            ToolArgumentRequest argReq = new ToolArgumentRequest(
                    toolName, effectiveSnapshot.frozenArgs(), principal, sessionId, runId,
                    activeProfileId, tool.readOnly(), projectedState);
            PermissionPolicy.ArgumentEvaluation argEval =
                    evaluatePermissionWithArguments(beforePolicy.policy(), tool, argReq);
            runtime.observeArgumentPolicy(argEval.decision(), ToolArgumentPolicyObserver.Stage.PRE_APPROVAL,
                    reasonFor(argEval), argEval.ruleId(), argEval.durationNanos());
            decision = argEval.decision();
            approvalReason = argEval.reason();
            if (decision == PermissionPolicy.Decision.DENY) {
                return new SingleToolOutcome(
                        commitPreDispatchError(runId, windowState, call, tool,
                                ToolResult.error(argEval.reason() != null ? argEval.reason() : "Permission denied for tool: " + toolName),
                                AbortableTaskExecutor.elapsedMillis(startNanos), 0L, emitter, ledger, durableCtx),
                        null);
            }
            effectiveArgs = effectiveSnapshot.frozenArgs();
        }

        boolean requiresApproval = decision == PermissionPolicy.Decision.REQUIRE_APPROVAL;
        if (requiresApproval) {
            ToolApprovalGate.ApprovalOutcome approvalOutcome = approvalGate.evaluateApproval(
                    runId, windowState, call, tool, effectiveArgs, beforePolicy, stepSnapshot, runConfig, signal,
                    emitter, ledger, fencingToken, startNanos,
                    controlled, effectiveSnapshot, approvalReason, principal, activeProfileId, projectedState);
            if (!approvalOutcome.proceed()) {
                SingleToolOutcome term = approvalOutcome.terminalOutcome();
                if (durableCtx != null && !term.isSuspended() && term.resultBlock() != null) {
                    recordPreCommittedRejectionIfDurable(call, tool, term.resultBlock(), durableCtx);
                }
                return term;
            }
            effectiveArgs = approvalOutcome.effectiveArgs();
            modifiedCanonicalJson = approvalOutcome.modifiedCanonicalJson();
            approvalWaitMs = approvalOutcome.approvalWaitMs();
            if (approvalOutcome.effectiveSnapshot() != null) {
                effectiveSnapshot = approvalOutcome.effectiveSnapshot();
            }
        }

        ArgPolicyCheckContext checkCtx = new ArgPolicyCheckContext(
                controlled, activeProfileId, effectiveSnapshot);

        return executeValidatedToolOutcome(
                runId, windowState, assistantMessageEntryId, call, tool, effectiveArgs, modifiedCanonicalJson,
                beforePolicy, requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger,
                startNanos, approvalWaitMs, activeProfileId, handoffCount, durableCtx, toolCatalog, checkCtx);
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
        return executeValidatedTool(runId, null, null, call, tool, effectiveArgs, modifiedCanonicalJson, beforePolicy,
                requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger,
                startNanos, approvalWaitMs, null, 0, null, null);
    }

    ContentBlock.ToolResultBlock executeValidatedTool(String runId,
                                                      RunWindowState windowState,
                                                      String assistantMessageEntryId,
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
                                                      long approvalWaitMs,
                                                      String activeProfileId,
                                                      int handoffCount,
                                                      DurableToolContext durableCtx,
                                                      ResolvedToolCatalog toolCatalog) {
        return executeValidatedToolOutcome(
                runId, windowState, assistantMessageEntryId, call, tool, effectiveArgs, modifiedCanonicalJson,
                beforePolicy, requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger,
                startNanos, approvalWaitMs, activeProfileId, handoffCount, durableCtx, toolCatalog).resultBlock();
    }

    SingleToolOutcome executeValidatedToolOutcome(String runId,
                                                  RunWindowState windowState,
                                                  String assistantMessageEntryId,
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
                                                  long approvalWaitMs,
                                                  String activeProfileId,
                                                  int handoffCount,
                                                  DurableToolContext durableCtx,
                                                  ResolvedToolCatalog toolCatalog) {
        return executeValidatedToolOutcome(
                runId, windowState, assistantMessageEntryId, call, tool, effectiveArgs, modifiedCanonicalJson,
                beforePolicy, requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger,
                startNanos, approvalWaitMs, activeProfileId, handoffCount, durableCtx, toolCatalog, null);
    }

    SingleToolOutcome executeValidatedToolOutcome(String runId,
                                                  RunWindowState windowState,
                                                  String assistantMessageEntryId,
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
                                                  long approvalWaitMs,
                                                  String activeProfileId,
                                                  int handoffCount,
                                                  DurableToolContext durableCtx,
                                                  ResolvedToolCatalog toolCatalog,
                                                  ArgPolicyCheckContext checkCtx) {
        long safeApprovalWaitMs = Math.max(0L, approvalWaitMs);
        String toolName = call.name();
        String effectiveAssistantEntryId = assistantMessageEntryId != null
                ? assistantMessageEntryId
                : (durableCtx != null ? durableCtx.assistantMessageEntryId() : null);
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        Map<String, Map<String, Object>> projectedState = ledger.snapshotProjectedState();

        // Finding 3 Check #1: verify policy right before invoking tool execution (after ApprovalResolved).
        String preExecPolicyError = verifyPolicyBeforeExecution(
                tool, beforePolicy, requiresApproval, policyStateSupplier, checkCtx);
        if (preExecPolicyError != null) {
            return new SingleToolOutcome(
                    commitPreDispatchError(runId, windowState, call, tool, ToolResult.error(preExecPolicyError),
                            Math.max(safeApprovalWaitMs, AbortableTaskExecutor.elapsedMillis(startNanos)),
                            safeApprovalWaitMs, emitter, ledger, durableCtx),
                    null);
        }

        Map<String, Object> attrs = buildToolAttributes(
                inheritedAttributes, runConfig.toolAttributes(), projectedState, safeApprovalWaitMs, false);
        if (tool instanceof HandoffTool) {
            if (activeProfileId != null) {
                attrs.put(ToolContext.ATTR_INTERNAL_ACTIVE_PROFILE_ID, activeProfileId);
            }
            attrs.put(ToolContext.ATTR_INTERNAL_HANDOFF_COUNT, handoffCount + 1);
        }

        DurableDispatchState dispatchState = createDispatchState(durableCtx, call, tool, modifiedCanonicalJson);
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
                    attrs,
                    projectedState,
                    effectiveAssistantEntryId
            );

            execStartNanos = System.nanoTime();
            ToolResult result;
            try {
                result = invokeWithOptionalTimeout(
                        tool, toolContext, effectiveArgs, effectiveTimeout, toolAbort, signal,
                        beforePolicy, requiresApproval, policyStateSupplier, durableCtx, dispatchState, checkCtx);
            } catch (InteractionSuspendSignal suspendSignal) {
                return SingleToolOutcome.suspendedInteraction(suspendSignal.request);
            }
            long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
            if (modifiedCanonicalJson != null) {
                result = prependModifiedArgsNote(result, modifiedCanonicalJson);
            }
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
            // Commit completed tool's real ToolResult BEFORE checking signal.throwIfAborted() so we never discard completed work.
            boolean handoffCommitted = false;
            ContentBlock.ToolResultBlock committed;
            if (durableCtx != null) {
                if (dispatchState != null && dispatchState.markedUnknownFailToModel) {
                    committed = ledger.commitExternallyPersistedAndEmit(
                            runId, call, result, totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
                } else {
                    JournalCommitResult jcr = persistDurableToolFinished(
                            windowState, call, tool, effectiveArgs, modifiedCanonicalJson, result,
                            activeProfileId, durableCtx, dispatchState, toolCatalog);
                    handoffCommitted = jcr.committedProfileChange() != null;
                    committed = ledger.commitExternallyPersistedAndEmit(
                            runId, call, result, totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
                }
            } else {
                committed = ledger.commitAndEmit(
                        runId, call, result, totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
            }
            signal.throwIfAborted();
            return new SingleToolOutcome(committed, null, handoffCommitted);
        } catch (AbortSignal.AbortedException aborted) {
            boolean uncertain = dispatchState != null && dispatchState.markTimedOutOrCancelled();
            if (signal.isAborted()) {
                throw aborted;
            }
            if (durableCtx != null && uncertain
                    && dispatchState.policySnapshot != ToolRecoveryPolicy.AUTO_RETRY) {
                return handleDispatchedUncertainInterrupt(
                        runId, call, toolName, "Tool '" + toolName + "' aborted: " + DurableErrorSanitizer.toolFailureMessage(aborted),
                        startNanos, execStartNanos, safeApprovalWaitMs, emitter, ledger, durableCtx, dispatchState);
            }
            long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
            ToolResult err = ToolResult.error("Tool '" + toolName + "' aborted: " + DurableErrorSanitizer.toolFailureMessage(aborted));
            ContentBlock.ToolResultBlock block = commitFailedExecutionResult(
                    runId, windowState, call, tool, effectiveArgs, modifiedCanonicalJson, err,
                    totalDurationMs, safeApprovalWaitMs, executionMs, emitter, ledger, durableCtx, dispatchState);
            return new SingleToolOutcome(block, null);
        } catch (Exception ex) {
            // RFC-028 §6.2: DurableInfrastructureException, StaleTurnOwnershipException, ToolUnknownEffectException,
            // DurableSessionConflictException (and StaleSessionWriteException in durable mode) MUST escape unwrapped!
            if (isDurableEscapeException(ex) && (durableCtx != null || !(ex instanceof StaleSessionWriteException))) {
                throw (RuntimeException) ex;
            }
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
            ToolResult err = ToolResult.error("Tool execution failed: " + DurableErrorSanitizer.toolFailureMessage(ex));
            ContentBlock.ToolResultBlock block = commitFailedExecutionResult(
                    runId, windowState, call, tool, effectiveArgs, modifiedCanonicalJson, err,
                    totalDurationMs, safeApprovalWaitMs, executionMs, emitter, ledger, durableCtx, dispatchState);
            return new SingleToolOutcome(block, null);
        }
    }

    DurableDispatchState createDispatchState(DurableToolContext durableCtx,
                                             ContentBlock.ToolCallBlock call,
                                             AgentTool tool,
                                             String modifiedCanonicalJson) {
        if (durableCtx == null) {
            return null;
        }
        ToolInvocationId invId = durableCtx.invocationIdFor(call.id());
        ToolRecoveryPolicy policySnapshot = tool != null ? tool.recoveryPolicy() : ToolRecoveryPolicy.AUTO_RETRY;
        boolean retryApproved = durableCtx.isRetryApproved(call.id());
        String approvalId = durableCtx.activeApprovalId();
        // RFC-028 §6.1: Skip pre-execution DISPATCHED ONLY for trusted readOnly && AUTO_RETRY without approval/modification.
        boolean skipWriteAhead = !retryApproved
                && tool != null
                && tool.readOnly()
                && policySnapshot == ToolRecoveryPolicy.AUTO_RETRY
                && modifiedCanonicalJson == null
                && approvalId == null;
        return new DurableDispatchState(invId, policySnapshot, skipWriteAhead, retryApproved, approvalId);
    }

    JournalCommitResult persistDurableToolFinished(RunWindowState windowState,
                                                   ContentBlock.ToolCallBlock call,
                                                   AgentTool tool,
                                                   Map<String, Object> fallbackArgs,
                                                   String modifiedCanonicalJson,
                                                   ToolResult result,
                                                   String activeProfileId,
                                                   DurableToolContext durableCtx,
                                                   DurableDispatchState dispatchState,
                                                   ResolvedToolCatalog toolCatalog) {
        ToolInvocationId invId = dispatchState != null
                ? dispatchState.invocationId
                : durableCtx.invocationIdFor(call.id());
        ToolRecoveryPolicy policySnapshot = dispatchState != null
                ? dispatchState.policySnapshot
                : (tool != null ? tool.recoveryPolicy() : ToolRecoveryPolicy.AUTO_RETRY);
        String argsJson = dispatchState != null && dispatchState.effectiveArgsJson != null
                ? dispatchState.effectiveArgsJson
                : safeSerializeArgs(fallbackArgs, call.argumentsJson());
        String argsDigest = dispatchState != null && dispatchState.effectiveArgsDigest != null
                ? dispatchState.effectiveArgsDigest
                : ToolInvocationId.sha256LowerHex(argsJson);
        String approvalId = dispatchState != null ? dispatchState.approvalId : durableCtx.activeApprovalId();

        JournalResultPayload payload = JournalResultPayload.fromToolResult(result, modifiedCanonicalJson);
        JournalEntryStatus termStatus = result.isError() ? JournalEntryStatus.FAILED : JournalEntryStatus.COMPLETED;

        HandoffCommitSpec handoffSpec = null;
        if (tool instanceof HandoffTool ht && !result.isError()) {
            String reason = HandoffTool.extractReason(fallbackArgs);
            List<ContentBlock.ToolCallBlock> remaining = durableCtx.remainingCallsAfter(call.id());
            List<HandoffCommitSpec.SkippedToolSpec> skippedSpecs = new ArrayList<>(remaining.size());
            String skipMsg = "Skipped because conversation was handed off to '" + ht.targetProfileId() + "'.";
            for (ContentBlock.ToolCallBlock rem : remaining) {
                AgentTool remTool = toolCatalog != null ? toolCatalog.get(rem.name()) : null;
                ToolRecoveryPolicy remPolicy = remTool != null
                        ? remTool.recoveryPolicy()
                        : ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION;
                String remArgs = rem.argumentsJson() != null ? rem.argumentsJson() : "{}";
                ToolInvocationId remInvId = durableCtx.invocationIdFor(rem.id());
                skippedSpecs.add(new HandoffCommitSpec.SkippedToolSpec(
                        remInvId,
                        durableCtx.stepIndex(),
                        rem.name(),
                        remArgs,
                        ToolInvocationId.sha256LowerHex(remArgs),
                        remInvId.durableIdempotencyKey(sessionId),
                        remPolicy,
                        skipMsg
                ));
            }
            handoffSpec = new HandoffCommitSpec(
                    ht.targetProfileId(),
                    activeProfileId,
                    reason,
                    ht.targetProfile().sticky(),
                    skippedSpecs
            );
        }

        JournalCommitResult committed = durableCtx.journal().recordFinishedAtomic(
                sessionId,
                durableCtx.ownership(),
                invId,
                durableCtx.stepIndex(),
                call.name(),
                approvalId,
                argsJson,
                argsDigest,
                policySnapshot,
                termStatus,
                payload,
                handoffSpec,
                null
        );
        // RFC-028 §6.2: Synchronize RunWindowState STRICTLY post-commit!
        if (windowState != null) {
            if (committed.committedStatePatch() != null) {
                windowState.recordExternallyCommittedEntry(committed.committedStatePatch());
            }
            if (committed.committedProfileChange() != null) {
                windowState.recordExternallyCommittedEntry(committed.committedProfileChange());
            }
        }
        return committed;
    }

    private ContentBlock.ToolResultBlock commitPreDispatchError(String runId,
                                                                RunWindowState windowState,
                                                                ContentBlock.ToolCallBlock call,
                                                                AgentTool tool,
                                                                ToolResult errResult,
                                                                long totalDurationMs,
                                                                long approvalWaitMs,
                                                                Consumer<AgentEvent> emitter,
                                                                BatchResultLedger ledger,
                                                                DurableToolContext durableCtx) {
        if (durableCtx != null) {
            String argsJson = call.argumentsJson() != null ? call.argumentsJson() : "";
            ToolInvocationId invId = durableCtx.invocationIdFor(call.id());
            ToolRecoveryPolicy policySnapshot = tool != null ? tool.recoveryPolicy() : ToolRecoveryPolicy.AUTO_RETRY;
            durableCtx.journal().recordFinishedAtomic(
                    sessionId,
                    durableCtx.ownership(),
                    invId,
                    durableCtx.stepIndex(),
                    call.name(),
                    durableCtx.activeApprovalId(),
                    argsJson,
                    ToolInvocationId.sha256LowerHex(argsJson),
                    policySnapshot,
                    JournalEntryStatus.FAILED,
                    JournalResultPayload.fromToolResult(errResult, null),
                    null,
                    null
            );
            return ledger.commitExternallyPersistedAndEmit(
                    runId, call, errResult, totalDurationMs, approvalWaitMs, 0L, false, emitter);
        }
        return ledger.commitAndEmit(runId, call, errResult, totalDurationMs, approvalWaitMs, 0L, false, emitter);
    }

    private void recordPreCommittedRejectionIfDurable(ContentBlock.ToolCallBlock call,
                                                      AgentTool tool,
                                                      ContentBlock.ToolResultBlock resultBlock,
                                                      DurableToolContext durableCtx) {
        String argsJson = call.argumentsJson() != null ? call.argumentsJson() : "";
        ToolInvocationId invId = durableCtx.invocationIdFor(call.id());
        ToolResult res = new ToolResult(resultBlock.content(), resultBlock.isError(), null, Map.of(), Map.of());
        durableCtx.journal().recordFinishedAtomic(
                sessionId,
                durableCtx.ownership(),
                invId,
                durableCtx.stepIndex(),
                call.name(),
                durableCtx.activeApprovalId(),
                argsJson,
                ToolInvocationId.sha256LowerHex(argsJson),
                tool != null ? tool.recoveryPolicy() : ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                resultBlock.isError() ? JournalEntryStatus.FAILED : JournalEntryStatus.COMPLETED,
                JournalResultPayload.fromToolResult(res, null),
                null,
                null
        );
    }

    private ContentBlock.ToolResultBlock commitFailedExecutionResult(String runId,
                                                                     RunWindowState windowState,
                                                                     ContentBlock.ToolCallBlock call,
                                                                     AgentTool tool,
                                                                     Map<String, Object> effectiveArgs,
                                                                     String modifiedCanonicalJson,
                                                                     ToolResult errResult,
                                                                     long totalDurationMs,
                                                                     long approvalWaitMs,
                                                                     long executionMs,
                                                                     Consumer<AgentEvent> emitter,
                                                                     BatchResultLedger ledger,
                                                                     DurableToolContext durableCtx,
                                                                     DurableDispatchState dispatchState) {
        if (durableCtx != null) {
            persistDurableToolFinished(
                    windowState, call, tool, effectiveArgs, modifiedCanonicalJson, errResult,
                    null, durableCtx, dispatchState, null);
            return ledger.commitExternallyPersistedAndEmit(
                    runId, call, errResult, totalDurationMs, approvalWaitMs, executionMs, false, emitter);
        }
        return ledger.commitAndEmit(
                runId, call, errResult, totalDurationMs, approvalWaitMs, executionMs, false, emitter);
    }

    private SingleToolOutcome handleDispatchedUncertainInterrupt(String runId,
                                                                 ContentBlock.ToolCallBlock call,
                                                                 String toolName,
                                                                 String reasonMessage,
                                                                 long startNanos,
                                                                 long execStartNanos,
                                                                 long safeApprovalWaitMs,
                                                                 Consumer<AgentEvent> emitter,
                                                                 BatchResultLedger ledger,
                                                                 DurableToolContext durableCtx,
                                                                 DurableDispatchState dispatchState) {
        ToolResult uncertainResult = markDispatchedUnknownOrThrow(toolName, reasonMessage, durableCtx, dispatchState);
        long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
        long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
        ContentBlock.ToolResultBlock committed = ledger.commitExternallyPersistedAndEmit(
                runId, call, uncertainResult, totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
        return new SingleToolOutcome(committed, null);
    }

    ToolResult markDispatchedUnknownOrThrow(String toolName,
                                            String reasonMessage,
                                            DurableToolContext durableCtx,
                                            DurableDispatchState dispatchState) {
        String idemKey = dispatchState.invocationId.durableIdempotencyKey(sessionId);
        Instant now = Instant.now();
        UnknownEffectInfo info = new UnknownEffectInfo(dispatchState.invocationId, sessionId, durableCtx.stepIndex(),
                toolName, idemKey, dispatchState.effectiveArgsJson, dispatchState.effectiveArgsDigest,
                dispatchState.approvalId, dispatchState.policySnapshot, JournalEntryStatus.UNKNOWN, now, now);
        if (!durableCtx.journal().recordOrMarkUnknown(durableCtx.ownership(), info, null)) {
            throw new DurableSessionConflictException(sessionId, "Tool invocation already finalized: " + info.invocationId());
        }
        reasonMessage = DurableErrorSanitizer.sanitizeOrFallback(reasonMessage, "Tool interrupted");
        if (dispatchState.policySnapshot == ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION) {
            throw new ToolUnknownEffectException(info, reasonMessage);
        }
        dispatchState.markedUnknownFailToModel = true;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("openhusky.uncertainEffect", Boolean.TRUE);
        details.put("durableIdempotencyKey", idemKey);
        return ToolResult.error(
                "Tool '" + toolName + "' interrupted with uncertain external effect (idempotencyKey="
                        + idemKey + "): " + reasonMessage,
                details);
    }

    private ToolResult invokeWithOptionalTimeout(AgentTool tool,
                                                 ToolContext toolContext,
                                                 Map<String, Object> parsedArgs,
                                                 Duration effectiveTimeout,
                                                 AbortSignal.Controller toolAbort,
                                                 AbortSignal parentSignal,
                                                 AgentSession.PolicyState initialPolicy,
                                                 boolean approvedForInitialGeneration,
                                                 Supplier<AgentSession.PolicyState> policyStateSupplier,
                                                 DurableToolContext durableCtx,
                                                 DurableDispatchState dispatchState,
                                                 ArgPolicyCheckContext checkCtx) {
        parentSignal.throwIfAborted();
        if (!AbortableTaskExecutor.hasPositiveTimeout(effectiveTimeout)) {
            // Do NOT discard a returned ToolResult on abort; caller commits it first and checks abort after.
            return AbortableTaskExecutor.runInterruptibleOnCurrentThread(parentSignal, () ->
                    invokeToolChain(
                            new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                            initialPolicy,
                            approvedForInitialGeneration,
                            policyStateSupplier,
                            durableCtx,
                            dispatchState,
                            checkCtx));
        }

        String toolName = tool.spec().name();
        AbortableTaskExecutor.TimedTaskHandle<ToolResult> handle = AbortableTaskExecutor.submitTimedTask(
                runtime.toolExecutor(),
                toolName,
                effectiveTimeout,
                parentSignal,
                toolAbort,
                null,
                "Tool '" + toolName + "' interrupted",
                () -> invokeToolChain(
                        new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                        initialPolicy,
                        approvedForInitialGeneration,
                        policyStateSupplier,
                        durableCtx,
                        dispatchState,
                        checkCtx),
                new AbortableTaskExecutor.OutcomeMapper<ToolResult, ToolResult>() {
                    @Override
                    public ToolResult onSuccess(ToolResult result, long executionMs) {
                        return result != null ? result : ToolResult.ok("");
                    }

                    @Override
                    public ToolResult onWorkerFailure(Throwable failure, long executionMs) throws Throwable {
                        throw failure;
                    }

                    @Override
                    public ToolResult onTimeout(String timeoutMessage, long elapsedMs) {
                        boolean uncertain = dispatchState != null && dispatchState.markTimedOutOrCancelled();
                        if (durableCtx != null && uncertain
                                && dispatchState.policySnapshot != ToolRecoveryPolicy.AUTO_RETRY
                                && !parentSignal.isAborted()) {
                            return markDispatchedUnknownOrThrow(toolName, timeoutMessage, durableCtx, dispatchState);
                        }
                        return ToolResult.error(timeoutMessage);
                    }

                    @Override
                    public ToolResult onRejected(RejectedExecutionException rejected) {
                        return ToolResult.error("Tool '" + toolName + "' rejected by executor: " + DurableErrorSanitizer.toolFailureMessage(rejected));
                    }
                });
        try {
            return handle.await(parentSignal);
        } catch (CancellationException ce) {
            boolean uncertain = dispatchState != null && dispatchState.markTimedOutOrCancelled();
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            if (durableCtx != null && uncertain
                    && dispatchState.policySnapshot != ToolRecoveryPolicy.AUTO_RETRY) {
                return markDispatchedUnknownOrThrow(
                        toolName, "Tool '" + toolName + "' cancelled", durableCtx, dispatchState);
            }
            return ToolResult.error("Tool '" + toolName + "' cancelled");
        } catch (AbortableTaskExecutor.TaskInterruptedException tie) {
            boolean uncertain = dispatchState != null && dispatchState.markTimedOutOrCancelled();
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            if (durableCtx != null && uncertain
                    && dispatchState.policySnapshot != ToolRecoveryPolicy.AUTO_RETRY) {
                return markDispatchedUnknownOrThrow(
                        toolName, "Tool '" + toolName + "' interrupted", durableCtx, dispatchState);
            }
            return ToolResult.error("Tool '" + toolName + "' interrupted");
        }
    }

    String verifyPolicyBeforeExecution(AgentTool tool,
                                       AgentSession.PolicyState initialPolicy,
                                       boolean approvedForInitialGeneration,
                                       Supplier<AgentSession.PolicyState> policyStateSupplier) {
        return verifyPolicyBeforeExecution(tool, initialPolicy, approvedForInitialGeneration, policyStateSupplier, null);
    }

    String verifyPolicyBeforeExecution(AgentTool tool,
                                       AgentSession.PolicyState initialPolicy,
                                       boolean approvedForInitialGeneration,
                                       Supplier<AgentSession.PolicyState> policyStateSupplier,
                                       ArgPolicyCheckContext checkCtx) {
        AgentSession.PolicyState current = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        boolean controlled = (checkCtx != null && checkCtx.controlled())
                || (tool != null && current.policy().matchesArgumentPolicy(tool.spec().name()))
                || (tool != null && initialPolicy.policy().matchesArgumentPolicy(tool.spec().name()));
        if (current.generation() == initialPolicy.generation()
                && (!controlled || current.policy().fingerprint().equals(initialPolicy.policy().fingerprint()))) {
            return null;
        }
        if (approvedForInitialGeneration) {
            if (controlled) {
                runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                        ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                        ToolArgumentPolicyObserver.Reason.POLICY_CHANGED, null, 0L);
            }
            return "Permission policy changed before tool execution; tool '" + tool.spec().name() + "' blocked.";
        }
        if (controlled) {
            // Re-check with arguments at terminal end of interceptor chain if generation changed.
            return null;
        }
        if (evaluatePermission(current.policy(), tool) == PermissionPolicy.Decision.ALLOW) {
            return null;
        }
        return "Permission policy changed before tool execution; tool '" + tool.spec().name() + "' blocked.";
    }

    ToolResult invokeToolChain(ToolInterceptor.Invocation invocation,
                               AgentSession.PolicyState initialPolicy,
                               boolean approvedForInitialGeneration,
                               Supplier<AgentSession.PolicyState> policyStateSupplier) {
        return invokeToolChain(invocation, initialPolicy, approvedForInitialGeneration, policyStateSupplier, null, null, null);
    }

    ToolResult invokeToolChain(ToolInterceptor.Invocation invocation,
                               AgentSession.PolicyState initialPolicy,
                               boolean approvedForInitialGeneration,
                               Supplier<AgentSession.PolicyState> policyStateSupplier,
                               DurableToolContext durableCtx,
                               DurableDispatchState dispatchState) {
        return invokeToolChain(invocation, initialPolicy, approvedForInitialGeneration, policyStateSupplier,
                durableCtx, dispatchState, null);
    }

    ToolResult invokeToolChain(ToolInterceptor.Invocation invocation,
                               AgentSession.PolicyState initialPolicy,
                               boolean approvedForInitialGeneration,
                               Supplier<AgentSession.PolicyState> policyStateSupplier,
                               DurableToolContext durableCtx,
                               DurableDispatchState dispatchState,
                               ArgPolicyCheckContext checkCtx) {
        ToolInterceptor.Chain terminal = inv -> {
            // Finding 3 Check #2: verify policy right before prepare / write-ahead DISPATCHED / execute.
            String blockedMsg = verifyPolicyBeforeExecution(
                    inv.tool(), initialPolicy, approvedForInitialGeneration, policyStateSupplier, checkCtx);
            if (blockedMsg != null) {
                return ToolResult.error(blockedMsg);
            }

            AgentSession.PolicyState currentPolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
            String actualToolName = inv.tool().spec().name();
            boolean initiallyControlled = checkCtx != null && checkCtx.controlled();
            boolean currentlyControlled = currentPolicy.policy().matchesArgumentPolicy(actualToolName)
                    || initialPolicy.policy().matchesArgumentPolicy(actualToolName);
            boolean controlledTerminal = initiallyControlled || currentlyControlled;

            Map<String, Object> effectiveArgs = inv.arguments();
            ArgPolicyMetadata.FrozenArgsSnapshot terminalSnapshot = null;
            if (controlledTerminal) {
                // 同名实现也可能调用不同的后端，本次授权只绑定解析出的工具和原调用身份。
                if (inv.tool() != invocation.tool()) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                            ToolArgumentPolicyObserver.Reason.CONTEXT_MISMATCH, null, 0L);
                    return ToolResult.error("Tool execution blocked because the selected tool changed.");
                }
                ToolContext original = invocation.context();
                if (!original.principal().equals(inv.context().principal())
                        || !original.sessionId().equals(inv.context().sessionId())
                        || !original.runId().equals(inv.context().runId())
                        || !original.toolCallId().equals(inv.context().toolCallId())) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                            ToolArgumentPolicyObserver.Reason.PRINCIPAL_MISMATCH, null, 0L);
                    return ToolResult.error("Tool execution blocked because the call identity changed.");
                }
                if (approvedForInitialGeneration && (!currentPolicy.policy().fingerprint().equals(initialPolicy.policy().fingerprint())
                        || currentPolicy.generation() != initialPolicy.generation())) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                            ToolArgumentPolicyObserver.Reason.POLICY_CHANGED, null, 0L);
                    return ToolResult.error("Permission policy changed before tool execution.");
                }
                // RFC-034 §3.5: Strictly canonicalize & isolate snapshot BEFORE prepare/write-ahead. NEVER fall back to "{}".
                try {
                    terminalSnapshot = ArgPolicyMetadata.canonicalizeAndSnapshot(inv.arguments());
                } catch (Exception ex) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                            ToolArgumentPolicyObserver.Reason.NON_SERIALIZABLE_ARGS, null, 0L);
                    return ToolResult.error("Permission denied: tool arguments cannot be safely normalized.");
                }
                if (approvedForInitialGeneration && initiallyControlled && checkCtx.approvedSnapshot() != null
                        && !terminalSnapshot.digest().equals(checkCtx.approvedSnapshot().digest())) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                            ToolArgumentPolicyObserver.Reason.INTERCEPTOR_MODIFIED, null, 0L);
                    return ToolResult.error(
                            "Tool execution blocked because approved call arguments changed; please start a new call.");
                }
                String reqSessionId = original.sessionId();
                String reqRunId = original.runId();
                String reqProfileId = checkCtx != null ? checkCtx.activeProfileId() : null;
                Map<String, Map<String, Object>> reqState = original.state();
                ToolArgumentRequest terminalReq = new ToolArgumentRequest(
                        actualToolName, terminalSnapshot.frozenArgs(), inv.context().principal(),
                        reqSessionId, reqRunId, reqProfileId, inv.tool().readOnly(), reqState);
                PermissionPolicy.ArgumentEvaluation terminalEval =
                        evaluatePermissionWithArguments(currentPolicy.policy(), inv.tool(), terminalReq);
                if (terminalEval.decision() == PermissionPolicy.Decision.DENY) {
                    runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY,
                            ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                            reasonFor(terminalEval), terminalEval.ruleId(), terminalEval.durationNanos());
                    return ToolResult.error(terminalEval.reason() != null
                            ? terminalEval.reason() : "Permission denied for tool: " + actualToolName);
                }
                if (terminalEval.decision() == PermissionPolicy.Decision.REQUIRE_APPROVAL) {
                    if (!approvedForInitialGeneration || !initiallyControlled || checkCtx.approvedSnapshot() == null) {
                        runtime.observeArgumentPolicy(PermissionPolicy.Decision.REQUIRE_APPROVAL,
                                ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                                ToolArgumentPolicyObserver.Reason.INTERCEPTOR_REQUIRES_APPROVAL,
                                terminalEval.ruleId(), terminalEval.durationNanos());
                        return ToolResult.error(
                                "Tool execution blocked because modified arguments require one-time approval; please start a new call.");
                    }
                }
                runtime.observeArgumentPolicy(terminalEval.decision(),
                        ToolArgumentPolicyObserver.Stage.PRE_DISPATCH,
                        reasonFor(terminalEval), terminalEval.ruleId(), terminalEval.durationNanos());
                effectiveArgs = terminalSnapshot.frozenArgs();
            }

            // RFC-033 §4.1.1: Identify InteractionTool strictly at terminal end of interceptor chain!
            if (inv.tool() instanceof InteractionTool it) {
                if (durableCtx == null || !durableCtx.interactionsAllowed()) {
                    return ToolResult.error(InteractionErrorCodes.UNSUPPORTED
                            + ": InteractionTool '" + it.spec().name()
                            + "' requires authenticated Durable Turn mode with interactions enabled");
                }
                if (inv.context().abortSignal().isAborted()) {
                    String reason = inv.context().abortSignal().reason();
                    throw new AbortSignal.AbortedException(
                            reason != null ? reason : "Tool invocation aborted before prepare");
                }
                // Snapshot canonical JSON & digest strictly BEFORE prepare() so post-prepare mutations cannot affect it.
                String canonicalArgs = terminalSnapshot != null
                        ? terminalSnapshot.canonicalJson() : safeSerializeArgs(effectiveArgs, "{}");
                String argsDigest = terminalSnapshot != null
                        ? terminalSnapshot.digest() : ToolInvocationId.sha256LowerHex(canonicalArgs);
                String policyFp = currentPolicy.policy().fingerprint();
                InteractionPlan plan = it.prepare(inv.context(), effectiveArgs);
                if (plan == null) {
                    return ToolResult.error("InteractionTool '" + it.spec().name() + "' prepare() returned null plan");
                }
                if (plan.kind() != it.kind()) {
                    return ToolResult.error("InteractionTool '" + it.spec().name()
                            + "' plan kind (" + plan.kind() + ") does not match declared kind (" + it.kind() + ")");
                }
                String planJson;
                if (plan instanceof InteractionPlan.Question q) {
                    planJson = InteractionCodec.encodeQuestionPlan(q);
                } else if (plan instanceof InteractionPlan.ExternalJob job) {
                    if (it.adapterId() == null || !it.adapterId().trim().equals(job.adapterId())) {
                        return ToolResult.error("InteractionTool '" + it.spec().name()
                                + "' plan adapterId does not match registered binding");
                    }
                    if (runtime.interactionConfig().adapter(job.adapterId()) == null) {
                        return ToolResult.error("External job adapter '" + job.adapterId() + "' is not registered");
                    }
                    planJson = InteractionCodec.encodeExternalJobPlan(job);
                } else {
                    throw new IllegalStateException("Unhandled InteractionPlan: " + plan);
                }
                String approvalId = dispatchState != null ? dispatchState.approvalId : durableCtx.activeApprovalId();
                ContentBlock.ToolCallBlock origCall = new ContentBlock.ToolCallBlock(
                        inv.context().toolCallId(), it.spec().name(), canonicalArgs);
                throw new InteractionSuspendSignal(new InteractionSuspendRequest(
                        origCall, it, plan, planJson, canonicalArgs, argsDigest,
                        approvalId, policyFp, durableCtx.activeProfileId()));
            }
            // RFC-028 §6.1 & P0-2: Innermost terminal atomic write-ahead DISPATCHED / CAS RETRY_APPROVED -> DISPATCHED
            // strictly after ToolInterceptor withArguments(...) transforms and final permission check!
            if (durableCtx != null && dispatchState != null) {
                String canonicalArgs = terminalSnapshot != null
                        ? terminalSnapshot.canonicalJson() : safeSerializeArgs(effectiveArgs, "{}");
                String argsDigest = terminalSnapshot != null
                        ? terminalSnapshot.digest() : ToolInvocationId.sha256LowerHex(canonicalArgs);
                dispatchState.effectiveArgsJson = canonicalArgs;
                dispatchState.effectiveArgsDigest = argsDigest;
                if (dispatchState.retryApproved || !dispatchState.skipWriteAhead) {
                    if (inv.context().abortSignal().isAborted()) {
                        dispatchState.markTimedOutOrCancelled();
                        throw new AbortSignal.AbortedException(inv.context().abortSignal().reason());
                    }
                    if (!dispatchState.tryBeginDispatch()) {
                        throw new AbortSignal.AbortedException("Tool timed out before write-ahead dispatch");
                    }
                    if (dispatchState.retryApproved) {
                        boolean claimed = durableCtx.journal().casRetryApprovedToDispatched(
                                sessionId,
                                durableCtx.ownership(),
                                dispatchState.invocationId,
                                inv.tool().spec().name(),
                                argsDigest,
                                null
                        );
                        if (!claimed) {
                            throw new DurableSessionConflictException(sessionId,
                                    "Atomic CAS RETRY_APPROVED -> DISPATCHED failed for " + dispatchState.invocationId
                                            + " (toolName or effectiveArgsDigest mismatch)");
                        }
                    } else {
                        durableCtx.journal().recordDispatched(
                                sessionId,
                                durableCtx.ownership(),
                                dispatchState.invocationId,
                                durableCtx.stepIndex(),
                                inv.tool().spec().name(),
                                dispatchState.approvalId,
                                canonicalArgs,
                                argsDigest,
                                dispatchState.policySnapshot,
                                null
                        );
                    }
                    if (!dispatchState.completeDispatch()) {
                        throw new AbortSignal.AbortedException("Tool timed out during write-ahead dispatch");
                    }
                }
            }
            if (inv.context().abortSignal().isAborted()
                    || (dispatchState != null && dispatchState.isTimedOut())) {
                String reason = inv.context().abortSignal().reason();
                throw new AbortSignal.AbortedException(
                        reason != null ? reason : "Tool invocation timed out or cancelled before execution");
            }
            return inv.tool().execute(inv.context(), effectiveArgs);
        };
        List<ToolInterceptor> interceptors = runtime.toolInterceptors();
        ToolInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolInterceptor.Chain next = chain;
            chain = inv -> interceptor.intercept(inv, next);
        }
        ToolResult result = chain.proceed(invocation);
        if (result == null || !result.isError()) {
            return result;
        }
        // 适配器可能已将异常转换为工具错误，保留原有的多模态内容和格式。
        List<ContentBlock> content = result.content().stream()
                .map(block -> block instanceof ContentBlock.TextBlock text
                        ? new ContentBlock.TextBlock(DurableErrorSanitizer.redactCredentials(text.text())) : block)
                .toList();
        return new ToolResult(content, true, result.stateNamespace(), result.stateDelta(),
                DurableErrorSanitizer.sanitizeDetails(result.details()));
    }

    static String safeSerializeArgs(Map<String, Object> args, String fallback) {
        if (args == null) {
            return fallback != null ? fallback : "{}";
        }
        try {
            return dev.openhusky.core.durable.DurableJsonCodec.encodeCanonicalJson(args);
        } catch (Exception ignored) {
            return fallback != null ? fallback : "{}";
        }
    }

    static Map<String, Object> buildToolAttributes(Map<String, Object> inheritedAttributes,
                                                   Map<String, Object> runToolAttributes,
                                                   Map<String, Map<String, Object>> projectedState,
                                                   long approvalWaitMs,
                                                   boolean eager) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
            attrs.putAll(inheritedAttributes);
        }
        if (runToolAttributes != null && !runToolAttributes.isEmpty()) {
            for (Map.Entry<String, Object> entry : runToolAttributes.entrySet()) {
                String key = entry.getKey();
                if (key != null && !ToolContext.isReservedAttributeKey(key) && entry.getValue() != null) {
                    attrs.put(key, entry.getValue());
                }
            }
        }
        attrs.put(ToolContext.ATTR_PROJECTED_STATE, projectedState);
        attrs.put(ToolContext.ATTR_APPROVAL_WAIT_MS, approvalWaitMs);
        attrs.put(ToolContext.ATTR_EAGER, eager ? Boolean.TRUE : Boolean.FALSE);
        return attrs;
    }

    static Map<String, Object> buildResolutionAttributes(Map<String, Object> inheritedAttributes,
                                                         Map<String, Object> runToolAttributes) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
            for (Map.Entry<String, Object> entry : inheritedAttributes.entrySet()) {
                String key = entry.getKey();
                if (key == null || entry.getValue() == null) {
                    continue;
                }
                if (ToolContext.ATTR_PROJECTED_STATE.equals(key)
                        || ToolContext.ATTR_APPROVAL_WAIT_MS.equals(key)
                        || ToolContext.ATTR_EAGER.equals(key)
                        || key.startsWith(ToolContext.RESERVED_ATTR_PREFIX)
                        || key.startsWith(ToolContext.RESERVED_INTERNAL_ATTR_PREFIX)) {
                    continue;
                }
                attrs.put(key, entry.getValue());
            }
        }
        if (runToolAttributes != null && !runToolAttributes.isEmpty()) {
            for (Map.Entry<String, Object> entry : runToolAttributes.entrySet()) {
                String key = entry.getKey();
                if (key != null && !ToolContext.isReservedAttributeKey(key) && entry.getValue() != null) {
                    attrs.put(key, entry.getValue());
                }
            }
        }
        return attrs;
    }

    static String serializeCanonicalArgs(Map<String, Object> parsedArgs) throws Exception {
        return MAPPER.writeValueAsString(parsedArgs);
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

    private static ToolResult prependModifiedArgsNote(ToolResult rawResult, String canonicalArgsJson) {
        ToolResult result = rawResult != null ? rawResult : ToolResult.ok("");
        List<ContentBlock> updated = new ArrayList<>(result.content().size() + 1);
        updated.add(new ContentBlock.TextBlock("[Approved with user-modified arguments: " + canonicalArgsJson + "]"));
        updated.addAll(result.content());
        return new ToolResult(updated, result.isError(), result.stateNamespace(), result.stateDelta(), result.details());
    }
}
