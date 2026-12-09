package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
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
        return policy.evaluate(tool);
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
        signal.throwIfAborted();
        long startNanos = System.nanoTime();
        String toolName = call.name();
        AgentLoop.emit(emitter, new AgentEvent.ToolCallStarted(
                sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));
        signal.throwIfAborted();

        AgentTool tool = toolCatalog.get(toolName);
        if (tool == null) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(runId, call, ToolResult.error("Unknown tool: " + toolName),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        AgentSession.PolicyState beforePolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        PermissionPolicy.Decision decision = evaluatePermission(beforePolicy.policy(), tool);
        if (decision == PermissionPolicy.Decision.DENY) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(runId, call, ToolResult.error("Permission denied for tool: " + toolName),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = parseArgsStrict(call.argumentsJson());
        } catch (Exception ex) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(runId, call,
                            ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        if (tool instanceof HandoffTool && handoffCount >= runtime.maxHandoffsPerRun()) {
            return new SingleToolOutcome(
                    ledger.commitAndEmit(
                            runId,
                            call,
                            ToolResult.error("Handoff limit reached (" + runtime.maxHandoffsPerRun()
                                    + " handoffs in this run). Continue answering directly without transferring."),
                            AbortableTaskExecutor.elapsedMillis(startNanos), 0L, 0L, false, emitter),
                    null);
        }

        Map<String, Object> effectiveArgs = parsedArgs;
        String modifiedCanonicalJson = null;
        long approvalWaitMs = 0L;

        boolean requiresApproval = decision == PermissionPolicy.Decision.REQUIRE_APPROVAL;
        if (requiresApproval) {
            ToolApprovalGate.ApprovalOutcome approvalOutcome = approvalGate.evaluateApproval(
                    runId, windowState, call, tool, parsedArgs, beforePolicy, stepSnapshot, runConfig, signal,
                    emitter, ledger, fencingToken, startNanos);
            if (!approvalOutcome.proceed()) {
                return approvalOutcome.terminalOutcome();
            }
            effectiveArgs = approvalOutcome.effectiveArgs();
            modifiedCanonicalJson = approvalOutcome.modifiedCanonicalJson();
            approvalWaitMs = approvalOutcome.approvalWaitMs();
        }

        ContentBlock.ToolResultBlock resultBlock = executeValidatedTool(
                runId, call, tool, effectiveArgs, modifiedCanonicalJson, beforePolicy,
                requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger,
                startNanos, approvalWaitMs, activeProfileId, handoffCount);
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
        return executeValidatedTool(runId, call, tool, effectiveArgs, modifiedCanonicalJson, beforePolicy,
                requiresApproval, runConfig, signal, inheritedAttributes, emitter, ledger,
                startNanos, approvalWaitMs, null, 0);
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
                                                      long approvalWaitMs,
                                                      String activeProfileId,
                                                      int handoffCount) {
        long safeApprovalWaitMs = Math.max(0L, approvalWaitMs);
        String toolName = call.name();
        Supplier<AgentSession.PolicyState> policyStateSupplier = runConfig.policyStateSupplier();
        Map<String, Map<String, Object>> projectedState = ledger.snapshotProjectedState();

        // Finding 3 Check #1: verify policy right before invoking tool execution (after ApprovalResolved).
        String preExecPolicyError = verifyPolicyBeforeExecution(tool, beforePolicy, requiresApproval, policyStateSupplier);
        if (preExecPolicyError != null) {
            return ledger.commitAndEmit(runId, call, ToolResult.error(preExecPolicyError),
                    Math.max(safeApprovalWaitMs, AbortableTaskExecutor.elapsedMillis(startNanos)),
                    safeApprovalWaitMs, 0L, false, emitter);
        }

        Map<String, Object> attrs = buildToolAttributes(
                inheritedAttributes, runConfig.toolAttributes(), projectedState, safeApprovalWaitMs, false);
        if (tool instanceof HandoffTool) {
            if (activeProfileId != null) {
                attrs.put(ToolContext.ATTR_INTERNAL_ACTIVE_PROFILE_ID, activeProfileId);
            }
            attrs.put(ToolContext.ATTR_INTERNAL_HANDOFF_COUNT, handoffCount + 1);
        }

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
                    projectedState
            );

            execStartNanos = System.nanoTime();
            ToolResult result = invokeWithOptionalTimeout(
                    tool, toolContext, effectiveArgs, effectiveTimeout, toolAbort, signal,
                    beforePolicy, requiresApproval, policyStateSupplier);
            long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
            if (modifiedCanonicalJson != null) {
                result = prependModifiedArgsNote(result, modifiedCanonicalJson);
            }
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
            // Commit completed tool's real ToolResult BEFORE checking signal.throwIfAborted() so we never discard completed work.
            ContentBlock.ToolResultBlock committed = ledger.commitAndEmit(
                    runId, call, result, totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
            signal.throwIfAborted();
            return committed;
        } catch (AbortSignal.AbortedException aborted) {
            if (signal.isAborted()) {
                throw aborted;
            }
            long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                    totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
        } catch (Exception ex) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            long executionMs = AbortableTaskExecutor.elapsedMillis(execStartNanos);
            long totalDurationMs = Math.max(safeApprovalWaitMs + executionMs, AbortableTaskExecutor.elapsedMillis(startNanos));
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Tool execution failed: " + ex.getMessage()),
                    totalDurationMs, safeApprovalWaitMs, executionMs, false, emitter);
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
        if (!AbortableTaskExecutor.hasPositiveTimeout(effectiveTimeout)) {
            // Do NOT discard a returned ToolResult on abort; caller commits it first and checks abort after.
            return AbortableTaskExecutor.runInterruptibleOnCurrentThread(parentSignal, () ->
                    invokeToolChain(
                            new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                            initialPolicy,
                            approvedForInitialGeneration,
                            policyStateSupplier));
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
                        policyStateSupplier),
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
                        return ToolResult.error(timeoutMessage);
                    }

                    @Override
                    public ToolResult onRejected(RejectedExecutionException rejected) {
                        return ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage());
                    }
                });
        try {
            return handle.await(parentSignal);
        } catch (CancellationException ce) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' cancelled");
        } catch (AbortableTaskExecutor.TaskInterruptedException tie) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' interrupted");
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
        if (evaluatePermission(current.policy(), tool) == PermissionPolicy.Decision.ALLOW) {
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
