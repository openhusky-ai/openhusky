package dev.openhusky.core.runtime;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AbortableTaskExecutorTest {

    private static AbortableTaskExecutor.OutcomeMapper<String, String> stringMapper(
            AtomicReference<String> timeoutThreadName) {
        return new AbortableTaskExecutor.OutcomeMapper<String, String>() {
            @Override
            public String onSuccess(String result, long executionMs) {
                return "OK:" + result;
            }

            @Override
            public String onWorkerFailure(Throwable failure, long executionMs) {
                return "ERR:" + failure.getMessage();
            }

            @Override
            public String onTimeout(String timeoutMessage, long elapsedMs) {
                if (timeoutThreadName != null) {
                    timeoutThreadName.set(Thread.currentThread().getName());
                }
                return "TIMEOUT:" + timeoutMessage;
            }

            @Override
            public String onRejected(RejectedExecutionException rejected) {
                return "REJECTED";
            }
        };
    }

    @Test
    void fastTasksImmediatelyCancelWatchdogAndDrainTimerQueue() {
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("test-abortable-fast-");
        try {
            int baseline = AbortableTaskExecutor.pendingTimeoutWatchdogCount();
            for (int i = 0; i < 200; i++) {
                int idx = i;
                AbortSignal.Controller child = AbortSignal.create();
                AbortableTaskExecutor.TimedTaskHandle<String> handle = AbortableTaskExecutor.submitTimedTask(
                        exec,
                        "fast_tool_" + idx,
                        Duration.ofMinutes(2),
                        AbortSignal.none(),
                        child,
                        null,
                        "interrupted",
                        () -> "val-" + idx,
                        stringMapper(null));
                assertEquals("OK:val-" + idx, handle.await(AbortSignal.none()));
            }
            assertEquals(baseline, AbortableTaskExecutor.pendingTimeoutWatchdogCount(),
                    "Completed fast tasks must not leave 2-minute watchdogs lingering in the timer queue");
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void failedCancelledAndAbortedTasksImmediatelyCancelWatchdog() throws Exception {
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("test-abortable-cleanup-");
        try {
            int baseline = AbortableTaskExecutor.pendingTimeoutWatchdogCount();

            // 1. Failing worker
            AbortableTaskExecutor.TimedTaskHandle<String> failHandle = AbortableTaskExecutor.submitTimedTask(
                    exec, "fail_tool", Duration.ofMinutes(2), AbortSignal.none(), AbortSignal.create(),
                    null, "interrupted", () -> {
                        throw new IllegalStateException("boom");
                    }, stringMapper(null));
            assertEquals("ERR:boom", failHandle.await(AbortSignal.none()));

            // 2. Explicitly cancelled handle (without await)
            CountDownLatch started = new CountDownLatch(1);
            AbortableTaskExecutor.TimedTaskHandle<String> cancelHandle = AbortableTaskExecutor.submitTimedTask(
                    exec, "cancel_tool", Duration.ofMinutes(2), AbortSignal.none(), AbortSignal.create(),
                    null, "interrupted", () -> {
                        started.countDown();
                        Thread.sleep(60_000);
                        return "never";
                    }, stringMapper(null));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            cancelHandle.cancel("discarded");

            // 3. Parent-aborted task
            AbortSignal.Controller parent = AbortSignal.create();
            CountDownLatch started2 = new CountDownLatch(1);
            AbortableTaskExecutor.TimedTaskHandle<String> abortHandle = AbortableTaskExecutor.submitTimedTask(
                    exec, "abort_tool", Duration.ofMinutes(2), parent.signal(), AbortSignal.createLinked(parent.signal()),
                    null, "interrupted", () -> {
                        started2.countDown();
                        Thread.sleep(60_000);
                        return "never";
                    }, stringMapper(null));
            assertTrue(started2.await(2, TimeUnit.SECONDS));
            parent.abort("user cancelled");
            assertThrows(AbortSignal.AbortedException.class, () -> abortHandle.await(parent.signal()));

            assertEquals(baseline, AbortableTaskExecutor.pendingTimeoutWatchdogCount(),
                    "Failed, cancelled, and aborted tasks must remove their watchdogs immediately");
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void hangingTaskTimesOutOffCommonPoolAndDoesNotBlockScheduler() throws Exception {
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("test-abortable-hang-");
        try {
            AtomicReference<String> timeoutThread1 = new AtomicReference<>();
            AtomicReference<String> timeoutThread2 = new AtomicReference<>();
            CountDownLatch blockFirstCallback = new CountDownLatch(1);
            CountDownLatch firstCallbackEntered = new CountDownLatch(1);

            AbortableTaskExecutor.OutcomeMapper<String, String> blockingTimeoutMapper =
                    new AbortableTaskExecutor.OutcomeMapper<String, String>() {
                        @Override public String onSuccess(String r, long ms) { return r; }
                        @Override public String onWorkerFailure(Throwable f, long ms) { return "ERR"; }
                        @Override public String onRejected(RejectedExecutionException r) { return "REJ"; }

                        @Override
                        public String onTimeout(String timeoutMessage, long elapsedMs) {
                            timeoutThread1.set(Thread.currentThread().getName());
                            firstCallbackEntered.countDown();
                            try {
                                blockFirstCallback.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            return "TIMEOUT1";
                        }
                    };

            AbortableTaskExecutor.TimedTaskHandle<String> h1 = AbortableTaskExecutor.submitTimedTask(
                    exec, "slow_cb_tool", Duration.ofMillis(60), AbortSignal.none(), AbortSignal.create(),
                    null, "interrupted", () -> {
                        Thread.sleep(60_000);
                        return "never";
                    }, blockingTimeoutMapper);

            AbortableTaskExecutor.TimedTaskHandle<String> h2 = AbortableTaskExecutor.submitTimedTask(
                    exec, "second_hang_tool", Duration.ofMillis(120), AbortSignal.none(), AbortSignal.create(),
                    null, "interrupted", () -> {
                        Thread.sleep(60_000);
                        return "never";
                    }, stringMapper(timeoutThread2));

            assertTrue(firstCallbackEntered.await(2, TimeUnit.SECONDS));

            // Second timeout must still fire promptly even while first timeout callback is blocked!
            long start = System.nanoTime();
            String res2 = h2.await(AbortSignal.none());
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(res2.startsWith("TIMEOUT:"), "Expected timeout outcome, got: " + res2);
            assertTrue(elapsedMs < 2_000, "Second timeout should not be blocked by first timeout callback");

            blockFirstCallback.countDown();
            assertEquals("TIMEOUT1", h1.await(AbortSignal.none()));

            for (String threadName : new String[]{timeoutThread1.get(), timeoutThread2.get()}) {
                assertNotNull(threadName);
                assertFalse(threadName.contains("ForkJoinPool.commonPool"),
                        "Timeout callback must NOT run on ForkJoinPool.commonPool: " + threadName);
                assertNotEquals("openhusky-task-timeout-watchdog", threadName,
                        "Timeout callback must NOT block the scheduler thread directly");
                assertTrue(threadName.startsWith("openhusky-task-timeout-"),
                        "Expected HuskyExecutors timeout dispatch thread, got: " + threadName);
            }
            assertFalse(ForkJoinPool.commonPool().hasQueuedSubmissions());
        } finally {
            HuskyExecutors.close(exec);
        }
    }
}
