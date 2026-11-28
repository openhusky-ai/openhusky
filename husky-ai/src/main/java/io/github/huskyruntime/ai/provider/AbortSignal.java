package io.github.huskyruntime.ai.provider;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cooperative cancellation token propagated across HTTP streams, agent steps, and running tools.
 */
public final class AbortSignal {

    private static final AbortSignal NEVER = new AbortSignal();

    private final AtomicBoolean aborted = new AtomicBoolean(false);
    private final AtomicReference<String> reason = new AtomicReference<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static AbortSignal none() {
        return NEVER;
    }

    public static Controller create() {
        return new Controller(new AbortSignal());
    }

    public boolean isAborted() {
        return aborted.get();
    }

    public String reason() {
        return reason.get();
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
        if (aborted.compareAndSet(false, true)) {
            reason.set(abortReason != null ? abortReason : "Aborted");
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

    public static final class Controller {
        private final AbortSignal signal;

        private Controller(AbortSignal signal) {
            this.signal = signal;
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
    }

    public static final class AbortedException extends RuntimeException {
        public AbortedException(String message) {
            super(message);
        }
    }
}
