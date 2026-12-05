package dev.openhusky.ai.provider;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cooperative cancellation token propagated across HTTP streams, agent steps, and running tools.
 */
public final class AbortSignal {

    private static final AbortSignal NEVER = new AbortSignal();

    private final AtomicBoolean aborted = new AtomicBoolean(false);
    private final AtomicReference<Instant> abortedAt = new AtomicReference<>();
    private final AtomicReference<String> reason = new AtomicReference<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static AbortSignal none() {
        return NEVER;
    }

    public static Controller create() {
        return new Controller(new AbortSignal(), null);
    }

    /**
     * Creates a child {@link AbortSignal} whose {@link Controller} automatically aborts when {@code parent}
     * aborts, without propagating child aborts back to {@code parent}.
     * Call {@link Controller#close()} when the child scope ends to detach the listener from {@code parent}.
     */
    public static Controller createLinked(AbortSignal parent) {
        AbortSignal child = new AbortSignal();
        if (parent == null || parent == NEVER) {
            return new Controller(child, null);
        }
        AutoCloseable registration = parent.onAbort(() -> child.trigger(parent.reason()));
        return new Controller(child, registration);
    }

    public boolean isAborted() {
        return aborted.get();
    }

    public String reason() {
        return reason.get();
    }

    /**
     * Returns the exact {@link Instant} when this signal first transitioned to aborted,
     * or {@link Optional#empty()} if it has not been aborted.
     */
    public Optional<Instant> abortedAt() {
        return Optional.ofNullable(abortedAt.get());
    }

    public void throwIfAborted() {
        if (isAborted() || Thread.currentThread().isInterrupted()) {
            throw new AbortedException(reason.get() != null ? reason.get() : "Aborted");
        }
    }

    public AutoCloseable onAbort(Runnable callback) {
        if (this == NEVER || callback == null) {
            return () -> {};
        }
        if (aborted.get()) {
            callback.run();
            return () -> {};
        }
        listeners.add(callback);
        if (aborted.get() && listeners.remove(callback)) {
            callback.run();
        }
        return () -> listeners.remove(callback);
    }

    private void trigger(String abortReason) {
        if (this == NEVER) {
            return;
        }
        if (abortedAt.compareAndSet(null, Instant.now())) {
            reason.set(abortReason != null ? abortReason : "Aborted");
            aborted.set(true);
            for (Runnable listener : listeners) {
                try {
                    listener.run();
                } catch (Exception ignored) {
                    // Best-effort abort callback.
                }
            }
            listeners.clear();
        }
    }

    public static final class Controller implements AutoCloseable {
        private final AbortSignal signal;
        private final AtomicReference<AutoCloseable> parentRegistration;

        private Controller(AbortSignal signal, AutoCloseable parentRegistration) {
            this.signal = signal;
            this.parentRegistration = new AtomicReference<>(parentRegistration);
        }

        public AbortSignal signal() {
            return signal;
        }

        public void abort(String reason) {
            signal.trigger(reason);
        }

        public void abort() {
            signal.trigger("Aborted");
        }

        @Override
        public void close() {
            AutoCloseable reg = parentRegistration.getAndSet(null);
            if (reg != null) {
                try {
                    reg.close();
                } catch (Exception ignored) {
                    // Best-effort parent listener detachment.
                }
            }
        }
    }

    public static final class AbortedException extends RuntimeException {
        public AbortedException(String message) {
            super(message);
        }
    }
}
