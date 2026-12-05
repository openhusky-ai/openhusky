package dev.openhusky.eval;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Deterministic fault injector evaluated before tool replay/execution for CI chaos testing
 * (delayed responses, abort races, synthetic tool errors, and exceptions).
 */
public final class FaultInjector {

    private static final FaultInjector NONE = new FaultInjector(List.of());

    private final List<FaultRule> rules;

    private FaultInjector(List<FaultRule> rules) {
        this.rules = List.copyOf(rules);
    }

    public static FaultInjector none() {
        return NONE;
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<FaultRule> rules() {
        return rules;
    }

    /**
     * Evaluates matching rules in order. Stops immediately if a rule returns a short-circuit
     * {@link ToolResult} or throws an exception.
     */
    public Optional<ToolResult> apply(ToolInterceptor.Invocation invocation, int callIndex) {
        if (rules.isEmpty()) {
            return Optional.empty();
        }
        String toolName = invocation.tool().spec().name();
        for (FaultRule rule : rules) {
            if (rule.matches(toolName, callIndex)) {
                Optional<ToolResult> shortCircuit = rule.action().apply(invocation, callIndex);
                if (shortCircuit != null && shortCircuit.isPresent()) {
                    return shortCircuit;
                }
            }
        }
        return Optional.empty();
    }

    public static final class Builder {
        private final List<FaultRule> rules = new ArrayList<>();

        private Builder() {}

        public Builder rule(FaultRule rule) {
            rules.add(Objects.requireNonNull(rule, "rule"));
            return this;
        }

        public Builder delay(String toolName, Duration duration) {
            return rule(FaultRule.delay(toolName, duration));
        }

        public Builder delay(String toolName, int callIndex, Duration duration) {
            return rule(FaultRule.delay(toolName, callIndex, duration));
        }

        public Builder returnError(String toolName, String message) {
            return rule(FaultRule.returnError(toolName, message));
        }

        public Builder returnError(String toolName, int callIndex, String message) {
            return rule(FaultRule.returnError(toolName, callIndex, message));
        }

        public Builder throwException(String toolName, Supplier<? extends RuntimeException> exceptionSupplier) {
            return rule(FaultRule.throwException(toolName, exceptionSupplier));
        }

        public Builder throwException(String toolName, int callIndex, Supplier<? extends RuntimeException> exceptionSupplier) {
            return rule(FaultRule.throwException(toolName, callIndex, exceptionSupplier));
        }

        public Builder abort(String toolName, AbortSignal.Controller controller, String reason) {
            return rule(FaultRule.abort(toolName, controller, reason));
        }

        public Builder abort(String toolName, int callIndex, AbortSignal.Controller controller, String reason) {
            return rule(FaultRule.abort(toolName, callIndex, controller, reason));
        }

        public Builder custom(String toolName, int callIndex, FaultRule.Action action) {
            return rule(FaultRule.custom(toolName, callIndex, action));
        }

        public FaultInjector build() {
            return new FaultInjector(rules);
        }
    }
}
