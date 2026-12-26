package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Package-private streaming eager tool dispatcher.
 *
 * <p>When {@code eagerToolExecution} is enabled, listens to {@code StreamEvent.ToolCallEnd} mid-stream
 * and immediately dispatches eligible {@link ToolExecutionMode#PARALLEL_SAFE} +
 * {@link PermissionPolicy.Decision#ALLOW} tools onto {@code runtime.toolExecutor()} via
 * {@link AbortableTaskExecutor} with a buffered progress sink and isolated child {@link AbortSignal}.
 * Never emits {@link AgentEvent}s or writes to {@code SessionStore} before post-{@code StepFinished}
 * reconciliation in {@link ToolBatchExecutor}.</p>
 */
final class EagerToolDispatcher {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final String runId;
    private final String assistantMessageEntryId;
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;
    private final ResolvedToolCatalog toolCatalog;
    private final EffectiveRunConfig runConfig;
    private final Map<String, Map<String, Object>> projectedState;
    private final AbortSignal runSignal;
    private final BooleanSupplier steeringPending;
    private final Map<String, Object> inheritedAttributes;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, EagerTask> tasksByCallId = new LinkedHashMap<>();
    private boolean discarded;
    private boolean seenHandoffCall;

    EagerToolDispatcher(AgentRuntime runtime,
                        String sessionId,
                        String runId,
                        String assistantMessageEntryId,
                        Principal principal,
                        ToolInvocationRunner toolRunner,
                        ResolvedToolCatalog toolCatalog,
                        EffectiveRunConfig runConfig,
                        Map<String, Map<String, Object>> projectedState,
                        AbortSignal runSignal,
                        BooleanSupplier steeringPending,
                        Map<String, Object> inheritedAttributes) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.runId = runId;
        this.assistantMessageEntryId = assistantMessageEntryId;
        this.principal = principal;
        this.toolRunner = toolRunner;
        this.toolCatalog = toolCatalog;
        this.runConfig = runConfig;
        this.projectedState = projectedState;
        this.runSignal = runSignal;
        this.steeringPending = steeringPending;
        this.inheritedAttributes = inheritedAttributes;
    }

    void onToolCallEnd(ContentBlock.ToolCallBlock call) {
        if (call == null || call.id() == null || call.id().isBlank()
                || call.name() == null || call.name().isBlank()) {
            return;
        }
        if (runSignal.isAborted() || steeringPending.getAsBoolean()) {
            return;
        }

        AgentTool tool = toolCatalog.get(call.name());
        if (tool instanceof HandoffTool) {
            lock.lock();
            try {
                seenHandoffCall = true;
            } finally {
                lock.unlock();
            }
            return;
        }
        if (tool == null || tool.executionMode() != ToolExecutionMode.PARALLEL_SAFE) {
            return;
        }

        AgentSession.PolicyState policyState = AgentLoop.effectivePolicyState(
                runtime, runConfig.policyStateSupplier());
        if (policyState.policy().matchesArgumentPolicy(call.name())) {
            return;
        }
        if (ToolInvocationRunner.evaluatePermission(policyState.policy(), tool) != PermissionPolicy.Decision.ALLOW) {
            return;
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = ToolInvocationRunner.parseArgsStrict(call.argumentsJson());
        } catch (Exception ignored) {
            // Defer malformed argument reporting to standard post-step batch execution.
            return;
        }

        EagerTask task;
        lock.lock();
        try {
            if (discarded || seenHandoffCall || tasksByCallId.containsKey(call.id()) || runSignal.isAborted()) {
                return;
            }
            task = new EagerTask(call, tool, policyState, parsedArgs);
            tasksByCallId.put(call.id(), task);
        } finally {
            lock.unlock();
        }

        task.start();
    }

    /**
     * Cancels and clears all tasks dispatched during a prior model attempt (for example when
     * a {@code StepInterceptor} or {@code RetryInterceptor} retries the step).
     */
    void resetForRetry() {
        List<EagerTask> toCancel;
        lock.lock();
        try {
            seenHandoffCall = false;
            if (tasksByCallId.isEmpty()) {
                return;
            }
            toCancel = new ArrayList<>(tasksByCallId.values());
            tasksByCallId.clear();
        } finally {
            lock.unlock();
        }
        for (EagerTask task : toCancel) {
            task.cancel("Model step retry");
        }
    }

    /**
     * Permanently cancels and discards all remaining eager tasks. Safe to call multiple times.
     */
    void cancelAndDiscard() {
        List<EagerTask> toCancel;
        lock.lock();
        try {
            discarded = true;
            if (tasksByCallId.isEmpty()) {
                return;
            }
            toCancel = new ArrayList<>(tasksByCallId.values());
            tasksByCallId.clear();
        } finally {
            lock.unlock();
        }
        for (EagerTask task : toCancel) {
            task.cancel(runSignal.isAborted() ? runSignal.reason() : "Eager execution discarded");
        }
    }

    /**
     * Claims an eagerly dispatched task matching {@code (id, name, argumentsJson)} iff current policy
     * is still {@link PermissionPolicy.Decision#ALLOW}. Unmatched or policy-changed tasks are cancelled.
     */
    EagerTask claimMatched(ContentBlock.ToolCallBlock call,
                           Supplier<AgentSession.PolicyState> policyStateSupplier) {
        if (call == null || call.id() == null) {
            return null;
        }
        EagerTask task;
        lock.lock();
        try {
            if (discarded) {
                return null;
            }
            task = tasksByCallId.remove(call.id());
        } finally {
            lock.unlock();
        }
        if (task == null) {
            return null;
        }
        if (!Objects.equals(task.call().name(), call.name())
                || !Objects.equals(task.call().argumentsJson(), call.argumentsJson())) {
            task.cancel("Finalized tool call mismatched eager snapshot");
            return null;
        }
        AgentSession.PolicyState currentPolicy = AgentLoop.effectivePolicyState(runtime, policyStateSupplier);
        if (currentPolicy.policy().matchesArgumentPolicy(call.name())) {
            task.cancel("Argument policy requires sequential evaluation");
            return null;
        }
        if (ToolInvocationRunner.evaluatePermission(currentPolicy.policy(), task.tool()) != PermissionPolicy.Decision.ALLOW) {
            task.cancel("Permission policy changed before reconciliation");
            return null;
        }
        return task;
    }

    /**
     * Cancels any remaining tasks that were not matched during post-step reconciliation.
     */
    void cancelRemaining() {
        List<EagerTask> remaining;
        lock.lock();
        try {
            if (tasksByCallId.isEmpty()) {
                return;
            }
            remaining = new ArrayList<>(tasksByCallId.values());
            tasksByCallId.clear();
        } finally {
            lock.unlock();
        }
        for (EagerTask task : remaining) {
            task.cancel("Unmatched eager tool call");
        }
    }

    private record BufferedProgress(String message, Instant timestamp) {}

    record EagerOutcome(ToolResult result, long executionMs) {}

    final class EagerTask {
        private final ContentBlock.ToolCallBlock call;
        private final AgentTool tool;
        private final AgentSession.PolicyState initialPolicy;
        private final Map<String, Object> parsedArgs;
        private final Duration effectiveTimeout;

        private final ReentrantLock progressLock = new ReentrantLock();
        private final List<BufferedProgress> bufferedProgress = new ArrayList<>();
        private final AtomicReference<String> cancelReason = new AtomicReference<>();
        private final AtomicReference<AbortableTaskExecutor.TimedTaskHandle<EagerOutcome>> handleRef =
                new AtomicReference<>();
        private Consumer<AgentEvent> attachedEmitter;
        private volatile boolean cancelled;

        EagerTask(ContentBlock.ToolCallBlock call,
                  AgentTool tool,
                  AgentSession.PolicyState initialPolicy,
                  Map<String, Object> parsedArgs) {
            this.call = call;
            this.tool = tool;
            this.initialPolicy = initialPolicy;
            this.parsedArgs = parsedArgs;
            this.effectiveTimeout = tool.timeout() != null ? tool.timeout() : runConfig.toolTimeout();
        }

        ContentBlock.ToolCallBlock call() {
            return call;
        }

        AgentTool tool() {
            return tool;
        }

        void start() {
            if (cancelled || runSignal.isAborted()) {
                cancel(runSignal.isAborted() ? runSignal.reason() : "Cancelled before start");
                return;
            }

            String toolName = tool.spec().name();
            Map<String, Object> attrs = ToolInvocationRunner.buildToolAttributes(
                    inheritedAttributes, runConfig.toolAttributes(), projectedState, 0L, true);
            AbortSignal.Controller toolAbort = AbortSignal.createLinked(runSignal);
            ToolContext toolContext = new ToolContext(
                    sessionId,
                    runId,
                    call.id(),
                    principal,
                    toolAbort.signal(),
                    this::onProgress,
                    attrs,
                    projectedState,
                    assistantMessageEntryId
            );

            AbortableTaskExecutor.TimedTaskHandle<EagerOutcome> handle = AbortableTaskExecutor.submitTimedTask(
                    runtime.toolExecutor(),
                    toolName,
                    effectiveTimeout,
                    runSignal,
                    toolAbort,
                    () -> cancelled,
                    "Interrupted while awaiting eager tool execution",
                    () -> toolRunner.invokeToolChain(
                            new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                            initialPolicy,
                            false,
                            runConfig.policyStateSupplier()),
                    new AbortableTaskExecutor.OutcomeMapper<ToolResult, EagerOutcome>() {
                        @Override
                        public EagerOutcome onSuccess(ToolResult result, long executionMs) {
                            return new EagerOutcome(result != null ? result : ToolResult.ok(""), executionMs);
                        }

                        @Override
                        public EagerOutcome onWorkerFailure(Throwable failure, long executionMs) {
                            String errorMsg = failure instanceof AbortSignal.AbortedException aborted
                                    ? "Tool '" + toolName + "' aborted: " + aborted.getMessage()
                                    : "Tool execution failed: " + failure.getMessage();
                            return new EagerOutcome(ToolResult.error(errorMsg), executionMs);
                        }

                        @Override
                        public EagerOutcome onTimeout(String timeoutMessage, long elapsedMs) {
                            return new EagerOutcome(ToolResult.error(timeoutMessage), elapsedMs);
                        }

                        @Override
                        public EagerOutcome onRejected(RejectedExecutionException rejected) {
                            return new EagerOutcome(
                                    ToolResult.error("Tool '" + toolName + "' rejected by executor: "
                                            + rejected.getMessage()),
                                    0L);
                        }
                    });

            handleRef.set(handle);
            if (cancelled || runSignal.isAborted()) {
                String reason = cancelReason.get();
                if (reason == null) {
                    reason = runSignal.isAborted() ? runSignal.reason() : "Cancelled";
                }
                handle.cancel(reason);
            }
        }

        private void onProgress(String msg) {
            if (msg == null || msg.isBlank()) {
                return;
            }
            Instant now = Instant.now();
            Consumer<AgentEvent> live;
            progressLock.lock();
            try {
                if (cancelled) {
                    return;
                }
                live = attachedEmitter;
                if (live == null) {
                    bufferedProgress.add(new BufferedProgress(msg, now));
                    return;
                }
            } finally {
                progressLock.unlock();
            }
            AgentLoop.emit(live, new AgentEvent.ToolCallProgress(
                    sessionId, runId, call.id(), tool.spec().name(), msg, now));
        }

        void attachAndReplayProgress(Consumer<AgentEvent> emitter) {
            List<BufferedProgress> toReplay;
            progressLock.lock();
            try {
                if (cancelled) {
                    return;
                }
                toReplay = new ArrayList<>(bufferedProgress);
                bufferedProgress.clear();
                attachedEmitter = emitter;
            } finally {
                progressLock.unlock();
            }
            String toolName = tool.spec().name();
            for (BufferedProgress bp : toReplay) {
                AgentLoop.emit(emitter, new AgentEvent.ToolCallProgress(
                        sessionId, runId, call.id(), toolName, bp.message(), bp.timestamp()));
            }
        }

        EagerOutcome await(AbortSignal signal) {
            signal.throwIfAborted();
            AbortableTaskExecutor.TimedTaskHandle<EagerOutcome> handle = handleRef.get();
            if (handle == null) {
                throw new CancellationException(cancelReason.get() != null ? cancelReason.get() : "Cancelled");
            }
            return handle.await(signal);
        }

        void cancel(String reason) {
            String effectiveReason = reason != null ? reason : "Cancelled";
            cancelReason.compareAndSet(null, effectiveReason);
            cancelled = true;
            progressLock.lock();
            try {
                bufferedProgress.clear();
                attachedEmitter = null;
            } finally {
                progressLock.unlock();
            }
            AbortableTaskExecutor.TimedTaskHandle<EagerOutcome> handle = handleRef.get();
            if (handle != null) {
                handle.cancel(effectiveReason);
            }
        }
    }
}
