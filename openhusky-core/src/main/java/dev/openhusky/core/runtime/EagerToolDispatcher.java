package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * {@link PermissionPolicy.Decision#ALLOW} tools onto {@code runtime.toolExecutor()} with a buffered
 * progress sink and isolated child {@link AbortSignal}. Never emits {@link AgentEvent}s or writes to
 * {@code SessionStore} before post-{@code StepFinished} reconciliation in {@link ToolBatchExecutor}.</p>
 */
final class EagerToolDispatcher {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final String runId;
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;
    private final EffectiveRunConfig runConfig;
    private final Map<String, Map<String, Object>> projectedState;
    private final AbortSignal runSignal;
    private final BooleanSupplier steeringPending;
    private final Map<String, Object> inheritedAttributes;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, EagerTask> tasksByCallId = new LinkedHashMap<>();
    private boolean discarded;

    EagerToolDispatcher(AgentRuntime runtime,
                        String sessionId,
                        String runId,
                        Principal principal,
                        ToolInvocationRunner toolRunner,
                        EffectiveRunConfig runConfig,
                        Map<String, Map<String, Object>> projectedState,
                        AbortSignal runSignal,
                        BooleanSupplier steeringPending,
                        Map<String, Object> inheritedAttributes) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.runId = runId;
        this.principal = principal;
        this.toolRunner = toolRunner;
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

        AgentTool tool = runtime.tools().get(call.name());
        if (tool == null || tool.executionMode() != ToolExecutionMode.PARALLEL_SAFE) {
            return;
        }

        AgentSession.PolicyState policyState = AgentLoop.effectivePolicyState(
                runtime, runConfig.policyStateSupplier());
        if (policyState.policy().evaluate(tool) != PermissionPolicy.Decision.ALLOW) {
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
            if (discarded || tasksByCallId.containsKey(call.id()) || runSignal.isAborted()) {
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
        if (currentPolicy.policy().evaluate(task.tool()) != PermissionPolicy.Decision.ALLOW) {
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
        private final boolean hasPositiveTimeout;
        private final AbortSignal.Controller toolAbort;
        private final CompletableFuture<EagerOutcome> completion = new CompletableFuture<>();
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final AtomicReference<Future<?>> workerFutureRef = new AtomicReference<>();

        private final ReentrantLock progressLock = new ReentrantLock();
        private final List<BufferedProgress> bufferedProgress = new ArrayList<>();
        private Consumer<AgentEvent> attachedEmitter;
        private volatile boolean cancelled;
        private volatile long deadlineNanos;

        EagerTask(ContentBlock.ToolCallBlock call,
                  AgentTool tool,
                  AgentSession.PolicyState initialPolicy,
                  Map<String, Object> parsedArgs) {
            this.call = call;
            this.tool = tool;
            this.initialPolicy = initialPolicy;
            this.parsedArgs = parsedArgs;
            this.effectiveTimeout = tool.timeout() != null ? tool.timeout() : runConfig.toolTimeout();
            this.hasPositiveTimeout = effectiveTimeout != null
                    && !effectiveTimeout.isZero()
                    && !effectiveTimeout.isNegative();
            this.toolAbort = AbortSignal.createLinked(runSignal);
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
            Map<String, Object> attrs = new LinkedHashMap<>();
            if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
                attrs.putAll(inheritedAttributes);
            }
            if (runConfig.toolAttributes() != null && !runConfig.toolAttributes().isEmpty()) {
                attrs.putAll(runConfig.toolAttributes());
            }
            attrs.put("projectedState", projectedState);
            attrs.put(ToolContext.ATTR_APPROVAL_WAIT_MS, 0L);
            attrs.put(ToolContext.ATTR_EAGER, Boolean.TRUE);

            ToolContext toolContext = new ToolContext(
                    sessionId,
                    runId,
                    call.id(),
                    principal,
                    toolAbort.signal(),
                    this::onProgress,
                    attrs
            );

            long dispatchNanos = System.nanoTime();
            if (hasPositiveTimeout) {
                long timeoutNanos = effectiveTimeout.toNanos();
                deadlineNanos = dispatchNanos + timeoutNanos;
                Executor delayed = CompletableFuture.delayedExecutor(timeoutNanos, TimeUnit.NANOSECONDS);
                delayed.execute(() -> {
                    if (!done.get() && done.compareAndSet(false, true)) {
                        if (cancelled || runSignal.isAborted()) {
                            toolAbort.abort(runSignal.isAborted() ? runSignal.reason() : "Cancelled");
                            cancelWorkerFuture();
                            completion.completeExceptionally(new AbortSignal.AbortedException(
                                    runSignal.isAborted() ? runSignal.reason() : "Cancelled"));
                            return;
                        }
                        String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                        toolAbort.abort(timeoutMsg);
                        cancelWorkerFuture();
                        long elapsedMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dispatchNanos));
                        completion.complete(new EagerOutcome(ToolResult.error(timeoutMsg), elapsedMs));
                    }
                });
            }

            final Future<?> submitted;
            try {
                submitted = runtime.toolExecutor().submit(() -> {
                    long execStartNanos = System.nanoTime();
                    try {
                        if (done.get() || cancelled) {
                            return;
                        }
                        if (runSignal.isAborted()) {
                            if (done.compareAndSet(false, true)) {
                                completion.completeExceptionally(new AbortSignal.AbortedException(runSignal.reason()));
                            }
                            return;
                        }
                        ToolResult result = toolRunner.invokeToolChain(
                                new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                                initialPolicy,
                                false,
                                runConfig.policyStateSupplier());
                        long execMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - execStartNanos));
                        if (runSignal.isAborted() || toolAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        if (done.compareAndSet(false, true)) {
                            completion.complete(new EagerOutcome(result != null ? result : ToolResult.ok(""), execMs));
                        }
                    } catch (AbortSignal.AbortedException aborted) {
                        long execMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - execStartNanos));
                        if (runSignal.isAborted() || toolAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        if (done.compareAndSet(false, true)) {
                            if (runSignal.isAborted() || cancelled) {
                                completion.completeExceptionally(aborted);
                            } else {
                                completion.complete(new EagerOutcome(
                                        ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                                        execMs));
                            }
                        }
                    } catch (Throwable ex) {
                        long execMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - execStartNanos));
                        if (runSignal.isAborted() || toolAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        if (done.compareAndSet(false, true)) {
                            if (runSignal.isAborted() || cancelled) {
                                completion.completeExceptionally(new AbortSignal.AbortedException(
                                        runSignal.isAborted() ? runSignal.reason() : "Cancelled"));
                            } else if (ex instanceof Error err) {
                                completion.completeExceptionally(err);
                            } else {
                                completion.complete(new EagerOutcome(
                                        ToolResult.error("Tool execution failed: " + ex.getMessage()),
                                        execMs));
                            }
                        }
                    } finally {
                        if (runSignal.isAborted() || toolAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        toolAbort.close();
                    }
                });
            } catch (RejectedExecutionException rejected) {
                if (done.compareAndSet(false, true)) {
                    if (runSignal.isAborted() || cancelled) {
                        completion.completeExceptionally(new AbortSignal.AbortedException(
                                runSignal.isAborted() ? runSignal.reason() : "Cancelled"));
                    } else {
                        completion.complete(new EagerOutcome(
                                ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage()),
                                0L));
                    }
                }
                toolAbort.close();
                return;
            }
            workerFutureRef.set(submitted);
            if (cancelled || runSignal.isAborted() || toolAbort.signal().isAborted()) {
                submitted.cancel(true);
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
            String toolName = tool.spec().name();
            long graceNanos = TimeUnit.SECONDS.toNanos(2);
            try (AutoCloseable abortReg = signal.onAbort(() -> {
                String reason = signal.reason();
                toolAbort.abort(reason);
                cancelWorkerFuture();
                completion.completeExceptionally(new AbortSignal.AbortedException(
                        reason != null ? reason : "Aborted"));
            })) {
                if (signal.isAborted()) {
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                if (!hasPositiveTimeout) {
                    return completion.get();
                }
                long remainingNanos = Math.max(1L, (deadlineNanos + graceNanos) - System.nanoTime());
                try {
                    return completion.get(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException te) {
                    if (done.compareAndSet(false, true)) {
                        if (signal.isAborted()) {
                            toolAbort.abort(signal.reason());
                            cancelWorkerFuture();
                            throw new AbortSignal.AbortedException(signal.reason());
                        }
                        String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                        toolAbort.abort(timeoutMsg);
                        cancelWorkerFuture();
                        EagerOutcome timeoutOutcome = new EagerOutcome(
                                ToolResult.error(timeoutMsg), Math.max(0L, effectiveTimeout.toMillis()));
                        completion.complete(timeoutOutcome);
                        return timeoutOutcome;
                    }
                    return completion.get(graceNanos, TimeUnit.NANOSECONDS);
                }
            } catch (TimeoutException te) {
                if (signal.isAborted()) {
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                toolAbort.abort(timeoutMsg);
                cancelWorkerFuture();
                return new EagerOutcome(ToolResult.error(timeoutMsg), Math.max(0L, effectiveTimeout.toMillis()));
            } catch (CancellationException ce) {
                if (signal.isAborted()) {
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                throw ce;
            } catch (InterruptedException ie) {
                if (signal.isAborted()) {
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while awaiting eager tool execution", ie);
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof AbortSignal.AbortedException ae) {
                    throw ae;
                }
                if (signal.isAborted()) {
                    throw new AbortSignal.AbortedException(signal.reason());
                }
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new RuntimeException(cause);
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            } finally {
                toolAbort.close();
            }
        }

        void cancel(String reason) {
            cancelled = true;
            progressLock.lock();
            try {
                bufferedProgress.clear();
                attachedEmitter = null;
            } finally {
                progressLock.unlock();
            }
            toolAbort.abort(reason != null ? reason : "Cancelled");
            cancelWorkerFuture();
            if (done.compareAndSet(false, true)) {
                completion.completeExceptionally(new CancellationException(reason != null ? reason : "Cancelled"));
            }
            toolAbort.close();
        }

        private void cancelWorkerFuture() {
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
        }
    }
}
