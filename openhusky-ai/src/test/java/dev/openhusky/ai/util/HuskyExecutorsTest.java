package dev.openhusky.ai.util;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HuskyExecutorsTest {

    @Test
    void runtimeDetectionMatchesJdkFeatureVersion() {
        boolean expected = Runtime.version().feature() >= 21;
        assertEquals(expected, HuskyExecutors.isVirtualThreadsSupported());
        assertFalse(HuskyExecutors.isVirtual(null));
    }

    @Test
    void newVirtualOrCachedExecutorRunsTasksWithExpectedThreadCharacteristics() throws Exception {
        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            Future<Boolean> isVt = executor.submit(() -> HuskyExecutors.isVirtual(Thread.currentThread()));
            Future<Boolean> isDaemon = executor.submit(() -> Thread.currentThread().isDaemon());
            assertEquals(HuskyExecutors.isVirtualThreadsSupported(), isVt.get(5, TimeUnit.SECONDS));
            assertTrue(isDaemon.get(5, TimeUnit.SECONDS));
        } finally {
            HuskyExecutors.close(executor);
        }
        assertTrue(executor.isTerminated());
    }

    @Test
    void namedExecutorAndThreadFactoryUsePrefixAndStartCounter() throws Exception {
        ThreadFactory factory = HuskyExecutors.newThreadFactory("husky-test-", 10L);
        AtomicReference<String> t1Name = new AtomicReference<>();
        AtomicReference<String> t2Name = new AtomicReference<>();
        AtomicBoolean t1Vt = new AtomicBoolean();
        AtomicBoolean t1Daemon = new AtomicBoolean();

        Thread t1 = factory.newThread(() -> {
            t1Name.set(Thread.currentThread().getName());
            t1Vt.set(HuskyExecutors.isVirtual(Thread.currentThread()));
            t1Daemon.set(Thread.currentThread().isDaemon());
        });
        Thread t2 = factory.newThread(() -> t2Name.set(Thread.currentThread().getName()));
        t1.start();
        t2.start();
        t1.join(5000);
        t2.join(5000);

        assertEquals("husky-test-10", t1Name.get());
        assertEquals("husky-test-11", t2Name.get());
        assertEquals(HuskyExecutors.isVirtualThreadsSupported(), t1Vt.get());
        assertTrue(t1Daemon.get());

        ExecutorService namedExecutor = HuskyExecutors.newVirtualOrCachedExecutor("husky-named-");
        try {
            Future<String> nameFuture = namedExecutor.submit(() -> Thread.currentThread().getName());
            assertTrue(nameFuture.get(5, TimeUnit.SECONDS).startsWith("husky-named-"));
        } finally {
            HuskyExecutors.close(namedExecutor);
        }
        assertTrue(namedExecutor.isTerminated());
    }

    @Test
    void startThreadUnnamedAndNamedExecuteWithExpectedCharacteristics() throws Exception {
        AtomicBoolean unnamedVt = new AtomicBoolean();
        AtomicBoolean unnamedDaemon = new AtomicBoolean();
        Thread unnamed = HuskyExecutors.startThread(() -> {
            unnamedVt.set(HuskyExecutors.isVirtual(Thread.currentThread()));
            unnamedDaemon.set(Thread.currentThread().isDaemon());
        });
        unnamed.join(5000);
        assertEquals(HuskyExecutors.isVirtualThreadsSupported(), unnamedVt.get());
        assertTrue(unnamedDaemon.get());

        AtomicReference<String> namedName = new AtomicReference<>();
        AtomicBoolean namedVt = new AtomicBoolean();
        AtomicBoolean namedDaemon = new AtomicBoolean();
        Thread named = HuskyExecutors.startThread("husky-single", () -> {
            namedName.set(Thread.currentThread().getName());
            namedVt.set(HuskyExecutors.isVirtual(Thread.currentThread()));
            namedDaemon.set(Thread.currentThread().isDaemon());
        });
        named.join(5000);
        assertEquals("husky-single", namedName.get());
        assertEquals(HuskyExecutors.isVirtualThreadsSupported(), namedVt.get());
        assertTrue(namedDaemon.get());
    }

    @Test
    void closeHandlesNullIdleRunningAndInterruptedWaiter() throws Exception {
        assertDoesNotThrow(() -> HuskyExecutors.close(null));

        ExecutorService running = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interruptedInTask = new CountDownLatch(1);
        running.submit(() -> {
            started.countDown();
            try {
                Thread.sleep(60_000L);
            } catch (InterruptedException e) {
                interruptedInTask.countDown();
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        AtomicBoolean callerInterruptPreserved = new AtomicBoolean(false);
        CountDownLatch closingStarted = new CountDownLatch(1);
        Thread closer = new Thread(() -> {
            closingStarted.countDown();
            HuskyExecutors.close(running);
            callerInterruptPreserved.set(Thread.currentThread().isInterrupted());
            // Clear interrupt flag on this test thread before exiting
            Thread.interrupted();
        });
        closer.start();
        assertTrue(closingStarted.await(5, TimeUnit.SECONDS));
        Thread.sleep(50L);
        closer.interrupt();
        closer.join(5000);

        assertFalse(closer.isAlive());
        assertTrue(running.isTerminated());
        assertTrue(interruptedInTask.await(5, TimeUnit.SECONDS));
        assertTrue(callerInterruptPreserved.get());
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
