package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.tool.Principal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Package-private concurrency coordinator for {@link InputGuardrail.ExecutionMode#PARALLEL_TRIPWIRE}.
 *
 * <p>Implements Staged Commit (withholding {@code UserMessage} persistence until all parallel
 * guardrails pass), an {@link EagerToolDispatcher} holdback/release/discard gate, an optional FIFO
 * output buffer gate ({@code flushLock -> lock} hierarchy, never holding {@code lock} across I/O
 * or callbacks), and an end-of-step settlement barrier reusable across {@code ContextOverflowException}
 * emergency compaction retries.</p>
 */
final class ParallelGuardrailGate implements AutoCloseable {

    enum State {
        PENDING,
        PASSED,
        BLOCKED,
        FAILED,
        CANCELLED
    }

    record BlockOutcome(
            String guardrailName,
            InputGuardrail.Result.Block block,
            boolean retractPrevious
    ) {}

    record Settlement(
            State state,
            BlockOutcome blockOutcome,
            Throwable failure
    ) {
        boolean passed() { return state == State.PASSED; }
        boolean blocked() { return state == State.BLOCKED; }
        boolean failed() { return state == State.FAILED; }
    }

    private final Message.UserMessage stagedMessage;
    private final InputGuardrail.Source source;
    private final boolean bufferOutput;
    private final Runnable onCommitSideEffect;
    private final AbortSignal.Controller tripwireAbortCtrl;

    /**
     * Lock ordering invariant: ALWAYS acquire {@code flushLock} before {@code lock} when both are needed.
     * NEVER invoke event emitters, eager tool dispatchers, or abort controllers while holding {@code lock}.
     */
    private final ReentrantLock flushLock = new ReentrantLock();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition settled = lock.newCondition();

    private State state = State.PENDING;
    private int remainingCount;
    private final List<AgentEvent> bufferedEvents = new ArrayList<>();
    private final List<ContentBlock.ToolCallBlock> heldToolCalls = new ArrayList<>();
    private boolean emittedAnyDeltaToClient;
    private boolean committed;

    private AbortSignal.Controller attachedStepAbortCtrl;
    private EagerToolDispatcher attachedEagerDispatcher;
    private Consumer<AgentEvent> attachedEmitter;

    private String blockedGuardrailName;
    private InputGuardrail.Result.Block blockResult;
    private Throwable failureCause;

    private ParallelGuardrailGate(
            Message.UserMessage stagedMessage,
            InputGuardrail.Source source,
            boolean bufferOutput,
            Runnable onCommitSideEffect,
            AbortSignal runSignal,
            int guardrailCount
    ) {
        this.stagedMessage = Objects.requireNonNull(stagedMessage, "stagedMessage");
        this.source = Objects.requireNonNull(source, "source");
        this.bufferOutput = bufferOutput;
        this.onCommitSideEffect = onCommitSideEffect;
        this.tripwireAbortCtrl = AbortSignal.createLinked(runSignal != null ? runSignal : AbortSignal.none());
        this.remainingCount = guardrailCount;
    }

    static ParallelGuardrailGate launch(
            ExecutorService executor,
            List<InputGuardrail> parallelGuardrails,
            String sessionId,
            String runId,
            int turnIndex,
            Principal principal,
            InputGuardrail.Source source,
            Message.UserMessage stagedMessage,
            Map<String, Map<String, Object>> sessionState,
            Map<String, Object> attributes,
            boolean bufferOutput,
            Runnable onCommitSideEffect,
            AbortSignal runSignal
    ) {
        ParallelGuardrailGate gate = new ParallelGuardrailGate(
                stagedMessage, source, bufferOutput, onCommitSideEffect, runSignal, parallelGuardrails.size());

        InputGuardrail.Context ctx = new InputGuardrail.Context(
                sessionId, runId, turnIndex, principal, source, stagedMessage,
                sessionState, attributes, gate.tripwireAbortCtrl.signal());

        for (InputGuardrail guardrail : parallelGuardrails) {
            try {
                executor.execute(() -> gate.runSingleGuardrail(guardrail, ctx));
            } catch (RejectedExecutionException rex) {
                gate.onFailed(rex);
                break;
            }
        }
        return gate;
    }

    Message.UserMessage stagedMessage() {
        return stagedMessage;
    }

    InputGuardrail.Source source() {
        return source;
    }

    boolean isBlocked() {
        lock.lock();
        try {
            return state == State.BLOCKED;
        } finally {
            lock.unlock();
        }
    }

    boolean isFailed() {
        lock.lock();
        try {
            return state == State.FAILED;
        } finally {
            lock.unlock();
        }
    }

    boolean hasEmittedAnyDeltaToClient() {
        lock.lock();
        try {
            return emittedAnyDeltaToClient;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Attaches the active step's abort controller, eager dispatcher, and event sink.
     * Safe to invoke again on emergency compaction retry with a fresh step controller and dispatcher.
     */
    void attachStep(AbortSignal.Controller stepAbortCtrl,
                    EagerToolDispatcher eagerDispatcher,
                    Consumer<AgentEvent> emitter) {
        boolean shouldAbortNow = false;
        String abortReason = null;
        lock.lock();
        try {
            this.attachedStepAbortCtrl = stepAbortCtrl;
            this.attachedEagerDispatcher = eagerDispatcher;
            this.attachedEmitter = emitter;
            if (state == State.BLOCKED) {
                shouldAbortNow = true;
                abortReason = "Parallel input guardrail blocked: " + (blockResult != null ? blockResult.code() : "BLOCKED");
            } else if (state == State.FAILED) {
                shouldAbortNow = true;
                abortReason = "Parallel input guardrail failed";
            }
        } finally {
            lock.unlock();
        }
        if (shouldAbortNow && stepAbortCtrl != null) {
            stepAbortCtrl.abort(abortReason);
        }
        if (shouldAbortNow && eagerDispatcher != null) {
            eagerDispatcher.cancelAndDiscard();
        }
    }

    /**
     * Clears buffered events and held tool calls when an LLM attempt resets on {@code RetryScheduled}.
     */
    void resetForRetry() {
        flushLock.lock();
        try {
            lock.lock();
            try {
                bufferedEvents.clear();
                heldToolCalls.clear();
            } finally {
                lock.unlock();
            }
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * Routes a streaming delta event through the output buffer gate while guaranteeing strict FIFO ordering.
     */
    void emitStreamEvent(AgentEvent event) {
        if (event == null) {
            return;
        }
        boolean isClientDelta = isDeltaEvent(event);
        if (!bufferOutput) {
            Consumer<AgentEvent> emitter;
            lock.lock();
            try {
                if (state == State.BLOCKED || state == State.FAILED || state == State.CANCELLED) {
                    return;
                }
                if (isClientDelta) {
                    emittedAnyDeltaToClient = true;
                }
                emitter = attachedEmitter;
            } finally {
                lock.unlock();
            }
            AgentLoop.emit(emitter, event);
            return;
        }

        flushLock.lock();
        try {
            Consumer<AgentEvent> emitter;
            List<AgentEvent> pendingToFlush = null;
            lock.lock();
            try {
                if (state == State.PENDING) {
                    bufferedEvents.add(event);
                    return;
                }
                if (state == State.BLOCKED || state == State.FAILED || state == State.CANCELLED) {
                    return;
                }
                // state == PASSED
                if (!bufferedEvents.isEmpty()) {
                    pendingToFlush = new ArrayList<>(bufferedEvents);
                    bufferedEvents.clear();
                    for (AgentEvent buffered : pendingToFlush) {
                        if (isDeltaEvent(buffered)) {
                            emittedAnyDeltaToClient = true;
                            break;
                        }
                    }
                }
                if (isClientDelta) {
                    emittedAnyDeltaToClient = true;
                }
                emitter = attachedEmitter;
            } finally {
                lock.unlock();
            }
            if (pendingToFlush != null) {
                for (AgentEvent buffered : pendingToFlush) {
                    AgentLoop.emit(emitter, buffered);
                }
            }
            AgentLoop.emit(emitter, event);
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * Routes a {@code StreamEvent.ToolCallEnd} through the eager tool execution gate.
     */
    void onToolCallEnd(ContentBlock.ToolCallBlock toolCall) {
        if (toolCall == null) {
            return;
        }
        EagerToolDispatcher dispatcher = null;
        lock.lock();
        try {
            if (state == State.PENDING) {
                heldToolCalls.add(toolCall);
                return;
            }
            if (state == State.PASSED) {
                dispatcher = attachedEagerDispatcher;
            }
            // BLOCKED / FAILED / CANCELLED -> discard
        } finally {
            lock.unlock();
        }
        if (dispatcher != null) {
            dispatcher.onToolCallEnd(toolCall);
        }
    }

    /**
     * Cancels in-flight parallel tripwires when an {@code OutputStreamGuardrail} blocks first.
     * Prevents unverified staged input from ever being committed.
     */
    void cancelBecauseOutputBlocked() {
        cancelPending();
        tripwireAbortCtrl.abort("Output guardrail blocked before parallel input guardrails settled");
    }

    private boolean cancelPending() {
        lock.lock();
        try {
            if (state != State.PENDING) return false;
            state = State.CANCELLED;
            bufferedEvents.clear();
            heldToolCalls.clear();
            settled.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Blocks the step thread until all parallel tripwires settle, waking immediately if {@code runSignal} aborts.
     */
    Settlement awaitSettled(AbortSignal runSignal) {
        AbortSignal effectiveRunSignal = runSignal != null ? runSignal : AbortSignal.none();
        AutoCloseable abortHook = effectiveRunSignal.onAbort(() -> {
            lock.lock();
            try {
                settled.signalAll();
            } finally {
                lock.unlock();
            }
        });
        try {
            lock.lock();
            try {
                while (state == State.PENDING) {
                    if (effectiveRunSignal.isAborted()) {
                        throw new AbortSignal.AbortedException(effectiveRunSignal.reason());
                    }
                    try {
                        settled.await();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new AbortSignal.AbortedException("Interrupted while awaiting parallel input guardrails");
                    }
                }
                if (effectiveRunSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveRunSignal.reason());
                }
                if (state == State.BLOCKED) {
                    return new Settlement(
                            State.BLOCKED,
                            new BlockOutcome(blockedGuardrailName, blockResult, emittedAnyDeltaToClient),
                            null);
                }
                if (state == State.FAILED) {
                    return new Settlement(State.FAILED, null, failureCause);
                }
                if (state == State.CANCELLED) {
                    return new Settlement(State.CANCELLED, null, null);
                }
            } finally {
                lock.unlock();
            }
        } finally {
            try {
                abortHook.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }

        // state == PASSED: ensure all buffered events & held eager tools are completely flushed before returning.
        flushBufferedAndReleaseTools();
        return new Settlement(State.PASSED, null, null);
    }

    /**
     * Atomically checks and marks staged commit as performed (idempotent).
     * Returns {@code true} on the first call, invoking any deferred side-effect callback (e.g. SteeringApplied/ContextInjected).
     */
    boolean markCommittedAndRunSideEffect() {
        boolean first;
        lock.lock();
        try {
            if (committed || state != State.PASSED) {
                return false;
            }
            committed = true;
            first = true;
        } finally {
            lock.unlock();
        }
        if (first && onCommitSideEffect != null) {
            onCommitSideEffect.run();
        }
        return first;
    }

    BlockOutcome currentBlockOutcome() {
        lock.lock();
        try {
            if (state != State.BLOCKED) {
                return null;
            }
            return new BlockOutcome(blockedGuardrailName, blockResult, emittedAnyDeltaToClient);
        } finally {
            lock.unlock();
        }
    }

    Throwable currentFailure() {
        lock.lock();
        try {
            return state == State.FAILED ? failureCause : null;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        try {
            if (cancelPending()) {
                tripwireAbortCtrl.abort("Turn exited before parallel input guardrails settled");
            }
        } finally {
            tripwireAbortCtrl.close();
        }
    }

    private void runSingleGuardrail(InputGuardrail guardrail, InputGuardrail.Context ctx) {
        if (tripwireAbortCtrl.signal().isAborted()) {
            return;
        }
        lock.lock();
        try {
            if (state != State.PENDING) {
                return;
            }
        } finally {
            lock.unlock();
        }

        try {
            InputGuardrail.Result result = guardrail.evaluate(ctx);
            if (result == null) {
                onFailed(new IllegalStateException("InputGuardrail '" + guardrail.name() + "' returned null"));
                return;
            }
            if (result instanceof InputGuardrail.Result.Allow) {
                onOnePassed();
            } else if (result instanceof InputGuardrail.Result.Modify) {
                onFailed(new IllegalStateException(
                        "PARALLEL_TRIPWIRE InputGuardrail '" + guardrail.name()
                                + "' cannot return Result.Modify; use ExecutionMode.BLOCKING for content rewriting"));
            } else if (result instanceof InputGuardrail.Result.Block block) {
                onBlocked(guardrail.name(), block);
            } else {
                onFailed(new IllegalStateException("Unhandled InputGuardrail.Result: " + result));
            }
        } catch (AbortSignal.AbortedException aborted) {
            if (tripwireAbortCtrl.signal().isAborted()) {
                return;
            }
            onFailed(aborted);
        } catch (Throwable t) {
            onFailed(t);
        }
    }

    private void onOnePassed() {
        boolean allPassed = false;
        lock.lock();
        try {
            if (state != State.PENDING) {
                return;
            }
            remainingCount--;
            if (remainingCount <= 0) {
                state = State.PASSED;
                allPassed = true;
                settled.signalAll();
            }
        } finally {
            lock.unlock();
        }
        if (allPassed) {
            flushBufferedAndReleaseTools();
        }
    }

    private void onBlocked(String guardrailName, InputGuardrail.Result.Block block) {
        AbortSignal.Controller stepAbort;
        EagerToolDispatcher eagerDispatcher;
        lock.lock();
        try {
            if (state != State.PENDING) {
                return;
            }
            state = State.BLOCKED;
            blockedGuardrailName = guardrailName != null ? guardrailName : "";
            blockResult = block;
            bufferedEvents.clear();
            heldToolCalls.clear();
            stepAbort = attachedStepAbortCtrl;
            eagerDispatcher = attachedEagerDispatcher;
            settled.signalAll();
        } finally {
            lock.unlock();
        }
        tripwireAbortCtrl.abort("Parallel input guardrail blocked: " + block.code());
        if (stepAbort != null) {
            stepAbort.abort("Parallel input guardrail blocked: " + block.code());
        }
        if (eagerDispatcher != null) {
            eagerDispatcher.cancelAndDiscard();
        }
    }

    private void onFailed(Throwable cause) {
        AbortSignal.Controller stepAbort;
        EagerToolDispatcher eagerDispatcher;
        lock.lock();
        try {
            if (state != State.PENDING) {
                return;
            }
            state = State.FAILED;
            failureCause = cause;
            bufferedEvents.clear();
            heldToolCalls.clear();
            stepAbort = attachedStepAbortCtrl;
            eagerDispatcher = attachedEagerDispatcher;
            settled.signalAll();
        } finally {
            lock.unlock();
        }
        tripwireAbortCtrl.abort("Parallel input guardrail failed");
        if (stepAbort != null) {
            stepAbort.abort("Parallel input guardrail failed");
        }
        if (eagerDispatcher != null) {
            eagerDispatcher.cancelAndDiscard();
        }
    }

    private void flushBufferedAndReleaseTools() {
        List<ContentBlock.ToolCallBlock> toRelease = null;
        EagerToolDispatcher dispatcher = null;
        flushLock.lock();
        try {
            List<AgentEvent> toFlush = null;
            Consumer<AgentEvent> emitter = null;
            lock.lock();
            try {
                if (state != State.PASSED) {
                    return;
                }
                if (!bufferedEvents.isEmpty()) {
                    toFlush = new ArrayList<>(bufferedEvents);
                    bufferedEvents.clear();
                    for (AgentEvent e : toFlush) {
                        if (isDeltaEvent(e)) {
                            emittedAnyDeltaToClient = true;
                            break;
                        }
                    }
                    emitter = attachedEmitter;
                }
                if (!heldToolCalls.isEmpty()) {
                    toRelease = new ArrayList<>(heldToolCalls);
                    heldToolCalls.clear();
                    dispatcher = attachedEagerDispatcher;
                }
            } finally {
                lock.unlock();
            }
            if (toFlush != null) {
                for (AgentEvent e : toFlush) {
                    AgentLoop.emit(emitter, e);
                }
            }
        } finally {
            flushLock.unlock();
        }
        if (toRelease != null && dispatcher != null) {
            for (ContentBlock.ToolCallBlock call : toRelease) {
                dispatcher.onToolCallEnd(call);
            }
        }
    }

    private static boolean isDeltaEvent(AgentEvent event) {
        return event instanceof AgentEvent.TextDelta
                || event instanceof AgentEvent.ThinkingDelta
                || event instanceof AgentEvent.ToolCallDelta;
    }
}
