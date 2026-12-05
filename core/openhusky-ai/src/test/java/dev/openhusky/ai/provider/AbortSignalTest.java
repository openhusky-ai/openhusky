package dev.openhusky.ai.provider;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AbortSignalTest {

    @Test
    void linkedChildCancelsWhenParentAborts() {
        AbortSignal.Controller parent = AbortSignal.create();
        try (AbortSignal.Controller child = AbortSignal.createLinked(parent.signal())) {
            assertFalse(child.signal().isAborted());

            parent.abort("user cancelled");

            assertTrue(parent.signal().isAborted());
            assertTrue(child.signal().isAborted());
            assertEquals("user cancelled", child.signal().reason());
            assertThrows(AbortSignal.AbortedException.class, () -> child.signal().throwIfAborted());
        }
    }

    @Test
    void childAbortDoesNotCancelParent() {
        AbortSignal.Controller parent = AbortSignal.create();
        try (AbortSignal.Controller child = AbortSignal.createLinked(parent.signal())) {
            child.abort("tool timed out");

            assertTrue(child.signal().isAborted());
            assertEquals("tool timed out", child.signal().reason());
            assertFalse(parent.signal().isAborted());
            assertNull(parent.signal().reason());
        }
    }

    @Test
    void closeDetachesParentListenerWithoutAbortingChild() {
        AbortSignal.Controller parent = AbortSignal.create();
        AbortSignal.Controller child = AbortSignal.createLinked(parent.signal());

        child.close();
        child.close(); // idempotent

        assertFalse(child.signal().isAborted());

        parent.abort("late parent cancel");

        assertTrue(parent.signal().isAborted());
        assertFalse(child.signal().isAborted(), "Closed linked child must not receive parent abort");
    }

    @Test
    void alreadyAbortedParentAbortsNewLinkedChildImmediately() {
        AbortSignal.Controller parent = AbortSignal.create();
        parent.abort("already stopped");

        AtomicInteger callbackCount = new AtomicInteger();
        try (AbortSignal.Controller child = AbortSignal.createLinked(parent.signal())) {
            assertTrue(child.signal().isAborted());
            assertEquals("already stopped", child.signal().reason());
            child.signal().onAbort(callbackCount::incrementAndGet);
            assertEquals(1, callbackCount.get());
        }
    }

    @Test
    void createLinkedWithNullOrNoneParentWorksCleanly() {
        try (AbortSignal.Controller fromNull = AbortSignal.createLinked(null);
             AbortSignal.Controller fromNone = AbortSignal.createLinked(AbortSignal.none())) {
            assertFalse(fromNull.signal().isAborted());
            assertFalse(fromNone.signal().isAborted());

            fromNone.abort("local");
            assertTrue(fromNone.signal().isAborted());
            assertFalse(AbortSignal.none().isAborted());
            assertTrue(AbortSignal.none().abortedAt().isEmpty());
        }
    }

    @Test
    void recordsExactAbortedAtTimestampOnlyOnFirstAbort() throws Exception {
        AbortSignal.Controller controller = AbortSignal.create();
        AbortSignal signal = controller.signal();

        assertTrue(signal.abortedAt().isEmpty());
        AtomicReference<Instant> observedInListener = new AtomicReference<>();
        signal.onAbort(() -> observedInListener.set(signal.abortedAt().orElse(null)));

        Instant before = Instant.now();
        controller.abort("first");
        Instant after = Instant.now();

        Instant firstAbortedAt = signal.abortedAt().orElseThrow();
        assertFalse(firstAbortedAt.isBefore(before));
        assertFalse(firstAbortedAt.isAfter(after));
        assertEquals(firstAbortedAt, observedInListener.get());

        Thread.sleep(5);
        controller.abort("second");
        assertEquals(firstAbortedAt, signal.abortedAt().orElseThrow(),
                "Subsequent abort calls must not overwrite the initial abortedAt timestamp");
        assertEquals("first", signal.reason());
    }
}
