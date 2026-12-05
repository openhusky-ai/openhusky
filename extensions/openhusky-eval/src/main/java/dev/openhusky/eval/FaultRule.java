package dev.openhusky.eval;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Deterministic chaos fault rule evaluated by {@link FaultInjector} before tool replay or execution.
 */
public record FaultRule(
        String toolNamePattern,
        int targetCallIndex,
        Action action
) {
    /** Wildcard matching any tool name. */
    public static final String ANY_TOOL = "*";
    /** Matches every invocation index of the matched tool. */
    public static final int ANY_CALL_INDEX = -1;

    /**
     * Chaos action executed when a {@link FaultRule} matches.
     * Returning a non-empty {@link Optional} short-circuits tool execution with that {@link ToolResult};
     * returning {@link Optional#empty()} allows execution/replay to proceed (e.g. after injecting delay).
     */
    @FunctionalInterface
    public interface Action {
        Optional<ToolResult> apply(ToolInterceptor.Invocation invocation, int callIndex);
    }

    public FaultRule {
        toolNamePattern = (toolNamePattern == null || toolNamePattern.isBlank()) ? ANY_TOOL : toolNamePattern.trim();
        action = Objects.requireNonNull(action, "action");
    }

    public boolean matches(String toolName, int callIndex) {
        boolean nameMatches = ANY_TOOL.equals(toolNamePattern) || toolNamePattern.equals(toolName);
        boolean indexMatches = targetCallIndex == ANY_CALL_INDEX || targetCallIndex == callIndex;
        return nameMatches && indexMatches;
    }

    public static FaultRule delay(String toolName, Duration duration) {
        return delay(toolName, ANY_CALL_INDEX, duration);
    }

    public static FaultRule delay(String toolName, int callIndex, Duration duration) {
        Objects.requireNonNull(duration, "duration");
        long millis = Math.max(0L, duration.toMillis());
        return new FaultRule(toolName, callIndex, (invocation, idx) -> {
            awaitCooperatively(millis, invocation.context().abortSignal());
            return Optional.empty();
        });
    }

    public static FaultRule returnError(String toolName, String message) {
        return returnError(toolName, ANY_CALL_INDEX, message);
    }

    public static FaultRule returnError(String toolName, int callIndex, String message) {
        String msg = message != null ? message : "Injected chaos fault";
        return new FaultRule(toolName, callIndex, (invocation, idx) -> Optional.of(ToolResult.error(msg)));
    }

    public static FaultRule throwException(String toolName, Supplier<? extends RuntimeException> exceptionSupplier) {
        return throwException(toolName, ANY_CALL_INDEX, exceptionSupplier);
    }

    public static FaultRule throwException(
            String toolName,
            int callIndex,
            Supplier<? extends RuntimeException> exceptionSupplier
    ) {
        Objects.requireNonNull(exceptionSupplier, "exceptionSupplier");
        return new FaultRule(toolName, callIndex, (invocation, idx) -> {
            RuntimeException ex = exceptionSupplier.get();
            throw ex != null ? ex : new IllegalStateException("Injected chaos exception");
        });
    }

    public static FaultRule abort(String toolName, AbortSignal.Controller controller, String reason) {
        return abort(toolName, ANY_CALL_INDEX, controller, reason);
    }

    public static FaultRule abort(String toolName, int callIndex, AbortSignal.Controller controller, String reason) {
        Objects.requireNonNull(controller, "controller");
        String msg = (reason == null || reason.isBlank()) ? "Injected chaos abort" : reason;
        return new FaultRule(toolName, callIndex, (invocation, idx) -> {
            controller.abort(msg);
            invocation.context().abortSignal().throwIfAborted();
            throw new AbortSignal.AbortedException(msg);
        });
    }

    public static FaultRule custom(String toolName, int callIndex, Action action) {
        return new FaultRule(toolName, callIndex, action);
    }

    static void awaitCooperatively(long millis, AbortSignal signal) {
        if (signal != null) {
            signal.throwIfAborted();
        }
        if (millis <= 0L) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AutoCloseable reg = signal != null ? signal.onAbort(latch::countDown) : null;
        try {
            if (signal != null) {
                signal.throwIfAborted();
            }
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (reg != null) {
                try {
                    reg.close();
                } catch (Exception ignored) {
                    // Best-effort abort listener cleanup.
                }
            }
        }
        if (signal != null) {
            signal.throwIfAborted();
        }
    }
}
