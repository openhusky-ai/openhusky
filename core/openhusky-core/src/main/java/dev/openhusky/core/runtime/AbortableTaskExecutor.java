package dev.openhusky.core.runtime;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;

/**
 * Package-private concurrency helper unifying abort-aware current-thread interruption and
 * single-layer timed task execution with dispatch-time timeout watchdogs across tool runners.
 */
final class AbortableTaskExecutor {

    static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);

    private static final ScheduledThreadPoolExecutor TIMEOUT_SCHEDULER = createTimeoutScheduler();
    private static final ExecutorService TIMEOUT_DISPATCH_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-task-timeout-");

    private static ScheduledThreadPoolExecutor createTimeoutScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-task-timeout-watchdog");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    static int pendingTimeoutWatchdogCount() {
        return TIMEOUT_SCHEDULER.getQueue().size();
    }

    private AbortableTaskExecutor() {}

    @FunctionalInterface
    interface InterruptibleAction<T> {
        T run() throws Exception;
    }

    /**
     * Maps terminal task states into a domain result {@code T}. Every callback is guarded by the
     * handle's {@code done} CAS so at most one terminal outcome wins.
     */
    interface OutcomeMapper<R, T> {
        T onSuccess(R result, long executionMs);

        /**
         * Maps a non-abort, non-{@link Error} worker failure into a terminal result {@code T},
         * or rethrows to propagate the failure out of {@link TimedTaskHandle#await(AbortSignal)}.
         */
        T onWorkerFailure(Throwable failure, long executionMs) throws Throwable;

        T onTimeout(String timeoutMessage, long elapsedMs);

        T onRejected(RejectedExecutionException rejected);
    }

    /**
     * Signals that the thread waiting inside {@link TimedTaskHandle#await(AbortSignal)} was
     * interrupted (without parent abort) after restoring the thread's interrupt status.
     */
    static final class TaskInterruptedException extends RuntimeException {
        TaskInterruptedException(String message, InterruptedException cause) {
            super(message, cause);
        }
    }

    static boolean hasPositiveTimeout(Duration timeout) {
        return timeout != null && !timeout.isZero() && !timeout.isNegative();
    }

    static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    /**
     * Executes {@code action} synchronously on the calling thread while registering an abort
     * callback that interrupts the caller. On exit, guarantees that any abort-induced interrupt
     * flag is cleared before returning so subsequent ledger/session operations never fail with a
     * stale interrupt flag.
     */
    static <T> T runInterruptibleOnCurrentThread(AbortSignal parentSignal, InterruptibleAction<T> action) {
        Thread caller = Thread.currentThread();
        ReentrantLock interruptGate = new ReentrantLock();
        boolean[] active = {true};
        boolean[] interruptedByAbort = {false};
        try (AutoCloseable ignored = parentSignal.onAbort(() -> {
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
            return action.run();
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

    /**
     * Submits a single-layer task onto {@code executor} with an optional dispatch-time timeout
     * watchdog and linked child {@link AbortSignal.Controller}. Never nests executor submissions.
     */
    static <R, T> TimedTaskHandle<T> submitTimedTask(ExecutorService executor,
                                                     String toolName,
                                                     Duration timeout,
                                                     AbortSignal parentSignal,
                                                     AbortSignal.Controller childAbort,
                                                     BooleanSupplier externallyCancelled,
                                                     String interruptedAwaitMessage,
                                                     InterruptibleAction<R> work,
                                                     OutcomeMapper<R, T> outcomeMapper) {
        BooleanSupplier cancelCheck = externallyCancelled != null ? externallyCancelled : () -> false;
        TimedTaskHandle<T> handle = new TimedTaskHandle<>(
                toolName, timeout, parentSignal, childAbort, cancelCheck,
                interruptedAwaitMessage, outcomeMapper::onTimeout);
        handle.submit(executor, work, outcomeMapper);
        return handle;
    }

    static final class TimedTaskHandle<T> {
        private final String toolName;
        private final Duration timeout;
        private final boolean hasPositiveTimeout;
        private final AbortSignal parentSignal;
        private final AbortSignal.Controller childAbort;
        private final BooleanSupplier externallyCancelled;
        private final String interruptedAwaitMessage;
        private final BiFunction<String, Long, T> onTimeout;

        private final CompletableFuture<T> completion = new CompletableFuture<>();
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final AtomicReference<Future<?>> workerFuture = new AtomicReference<>();
        private final AtomicReference<ScheduledFuture<?>> timeoutFuture = new AtomicReference<>();
        private final long dispatchNanos;
        private final long deadlineNanos;
        private volatile boolean cancelled;

        private TimedTaskHandle(String toolName,
                                Duration timeout,
                                AbortSignal parentSignal,
                                AbortSignal.Controller childAbort,
                                BooleanSupplier externallyCancelled,
                                String interruptedAwaitMessage,
                                BiFunction<String, Long, T> onTimeout) {
            this.toolName = toolName;
            this.timeout = timeout;
            this.hasPositiveTimeout = hasPositiveTimeout(timeout);
            this.parentSignal = parentSignal;
            this.childAbort = childAbort;
            this.externallyCancelled = externallyCancelled;
            this.interruptedAwaitMessage = interruptedAwaitMessage;
            this.onTimeout = onTimeout;
            this.dispatchNanos = System.nanoTime();
            this.deadlineNanos = this.hasPositiveTimeout ? this.dispatchNanos + timeout.toNanos() : 0L;
        }

        private <R> void submit(ExecutorService executor,
                                InterruptibleAction<R> work,
                                OutcomeMapper<R, T> typedMapper) {

            if (hasPositiveTimeout) {
                // Register cancelable timeout watchdog at dispatch time so tasks queued on bounded pools
                // still time out promptly, and completed tasks are immediately evicted from the timer queue.
                ScheduledFuture<?> scheduled = TIMEOUT_SCHEDULER.schedule(() -> {
                    timeoutFuture.set(null);
                    if (done.get()) {
                        return;
                    }
                    TIMEOUT_DISPATCH_EXECUTOR.execute(() -> {
                        if (!done.get() && done.compareAndSet(false, true)) {
                            if (isCancelledOrAborted()) {
                                String reason = abortOrCancelReason();
                                abortChildAndCancelWorker(reason);
                                completion.completeExceptionally(new AbortSignal.AbortedException(reason));
                                return;
                            }
                            String timeoutMsg = timeoutMessage();
                            abortChildAndCancelWorker(timeoutMsg);
                            try {
                                completion.complete(typedMapper.onTimeout(timeoutMsg, elapsedMillis(dispatchNanos)));
                            } catch (Throwable ex) {
                                completion.completeExceptionally(ex);
                            }
                        }
                    });
                }, timeout.toNanos(), TimeUnit.NANOSECONDS);
                timeoutFuture.set(scheduled);
                if (done.get() || cancelled) {
                    cancelTimeoutWatchdog();
                }
            }

            final Future<?> submitted;
            try {
                submitted = executor.submit(() -> {
                    long execStartNanos = System.nanoTime();
                    try {
                        if (done.get() || cancelled || externallyCancelled.getAsBoolean()) {
                            return;
                        }
                        if (parentSignal.isAborted()) {
                            if (done.compareAndSet(false, true)) {
                                cancelTimeoutWatchdog();
                                completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
                            }
                            return;
                        }

                        execStartNanos = System.nanoTime();
                        R result = work.run();
                        long executionMs = elapsedMillis(execStartNanos);
                        // Clear interrupt before committing/mapping so completed work is preserved on concurrent abort.
                        if (parentSignal.isAborted() || childAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        if (done.compareAndSet(false, true)) {
                            cancelTimeoutWatchdog();
                            try {
                                completion.complete(typedMapper.onSuccess(result, executionMs));
                            } catch (Throwable commitEx) {
                                completion.completeExceptionally(commitEx);
                            }
                        }
                    } catch (Throwable ex) {
                        long executionMs = elapsedMillis(execStartNanos);
                        if (parentSignal.isAborted() || childAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        if (done.compareAndSet(false, true)) {
                            cancelTimeoutWatchdog();
                            if (isCancelledOrAborted()) {
                                if (ex instanceof AbortSignal.AbortedException ae) {
                                    completion.completeExceptionally(ae);
                                } else {
                                    completion.completeExceptionally(new AbortSignal.AbortedException(abortOrCancelReason()));
                                }
                            } else if (ex instanceof Error err) {
                                completion.completeExceptionally(err);
                            } else {
                                try {
                                    completion.complete(typedMapper.onWorkerFailure(ex, executionMs));
                                } catch (Throwable mappedEx) {
                                    completion.completeExceptionally(mappedEx);
                                }
                            }
                        }
                    } finally {
                        cancelTimeoutWatchdog();
                        if (parentSignal.isAborted() || childAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                        childAbort.close();
                    }
                });
            } catch (RejectedExecutionException rejected) {
                cancelTimeoutWatchdog();
                if (done.compareAndSet(false, true)) {
                    if (isCancelledOrAborted()) {
                        completion.completeExceptionally(new AbortSignal.AbortedException(abortOrCancelReason()));
                    } else {
                        try {
                            completion.complete(typedMapper.onRejected(rejected));
                        } catch (Throwable commitEx) {
                            completion.completeExceptionally(commitEx);
                        }
                    }
                }
                childAbort.close();
                return;
            } catch (Throwable t) {
                cancelTimeoutWatchdog();
                childAbort.close();
                throw t;
            }

            workerFuture.set(submitted);
            if (isCancelledOrAborted() || childAbort.signal().isAborted()) {
                cancelTimeoutWatchdog();
                submitted.cancel(true);
            }
        }

        /**
         * Propagates a parent abort to the child signal and worker future, and fails the
         * completion future if not yet done — deliberately leaving {@code done} untouched so a
         * worker that just finished normal execution can still commit its real result to the ledger.
         */
        void abortFromParent(String reason) {
            cancelTimeoutWatchdog();
            abortChildAndCancelWorker(reason);
            completion.completeExceptionally(new AbortSignal.AbortedException(reason != null ? reason : "Aborted"));
        }

        /**
         * Permanently cancels this task (used by eager cancellation/discard), claiming {@code done}
         * so no later completion can supersede cancellation.
         */
        void cancel(String reason) {
            String effectiveReason = reason != null ? reason : "Cancelled";
            cancelled = true;
            cancelTimeoutWatchdog();
            abortChildAndCancelWorker(effectiveReason);
            if (done.compareAndSet(false, true)) {
                completion.completeExceptionally(new CancellationException(effectiveReason));
            }
            childAbort.close();
        }

        void close() {
            cancelTimeoutWatchdog();
            childAbort.close();
        }

        /**
         * Awaits the task result, honoring {@code waitSignal}, the dispatch-time deadline plus a
         * 2-second grace window fallback, and standard exception unwrapping.
         */
        T await(AbortSignal waitSignal) {
            try (AutoCloseable ignored = waitSignal.onAbort(() -> abortFromParent(waitSignal.reason()))) {
                if (waitSignal.isAborted()) {
                    abortFromParent(waitSignal.reason());
                }
                if (!hasPositiveTimeout) {
                    return completion.get();
                }
                long remainingNanos = Math.max(1L, (deadlineNanos + GRACE_NANOS) - System.nanoTime());
                try {
                    return completion.get(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException te) {
                    if (done.compareAndSet(false, true)) {
                        if (waitSignal.isAborted()) {
                            abortChildAndCancelWorker(waitSignal.reason());
                            throw new AbortSignal.AbortedException(waitSignal.reason());
                        }
                        String timeoutMsg = timeoutMessage();
                        abortChildAndCancelWorker(timeoutMsg);
                        T fallback = onTimeout.apply(timeoutMsg, elapsedMillis(dispatchNanos));
                        completion.complete(fallback);
                        return fallback;
                    }
                    return completion.get(GRACE_NANOS, TimeUnit.NANOSECONDS);
                }
            } catch (TimeoutException te) {
                if (waitSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(waitSignal.reason());
                }
                String timeoutMsg = timeoutMessage();
                abortChildAndCancelWorker(timeoutMsg);
                return onTimeout.apply(timeoutMsg, elapsedMillis(dispatchNanos));
            } catch (CancellationException ce) {
                cancelWorkerFuture();
                if (waitSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(waitSignal.reason());
                }
                throw ce;
            } catch (InterruptedException ie) {
                cancelWorkerFuture();
                if (waitSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(waitSignal.reason());
                }
                Thread.currentThread().interrupt();
                throw new TaskInterruptedException(interruptedAwaitMessage, ie);
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof AbortSignal.AbortedException aborted) {
                    throw aborted;
                }
                if (waitSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(waitSignal.reason());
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
                cancelTimeoutWatchdog();
                childAbort.close();
            }
        }

        private void cancelTimeoutWatchdog() {
            ScheduledFuture<?> tf = timeoutFuture.getAndSet(null);
            if (tf != null) {
                tf.cancel(false);
            }
        }

        private boolean isCancelledOrAborted() {
            return cancelled || externallyCancelled.getAsBoolean() || parentSignal.isAborted();
        }

        private String abortOrCancelReason() {
            return parentSignal.isAborted() ? parentSignal.reason() : "Cancelled";
        }

        private String timeoutMessage() {
            return "Tool '" + toolName + "' timed out after " + timeout;
        }

        private void abortChildAndCancelWorker(String reason) {
            childAbort.abort(reason);
            cancelWorkerFuture();
        }

        private void cancelWorkerFuture() {
            Future<?> wf = workerFuture.get();
            if (wf != null) {
                wf.cancel(true);
            }
        }
    }
}
