package dev.openhusky.core.runtime;

import dev.openhusky.core.context.ContextPipeline;

import java.time.Duration;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Package-private resolved per-run configuration merging {@link RunOptions} overrides on top of
 * {@link AgentRuntime} and {@link AgentSession} defaults.
 */
record EffectiveRunConfig(
        Supplier<AgentSession.ModelBinding> modelBindingSupplier,
        Supplier<AgentSession.PolicyState> policyStateSupplier,
        Double temperature,
        Integer maxOutputTokens,
        String systemPromptOverride,
        Function<AgentRuntime.SessionContext, String> systemPromptSupplierOverride,
        ContextPipeline contextPipeline,
        int maxStepsPerTurn,
        int maxTotalTokensPerRun,
        Duration maxRunDuration,
        Duration toolTimeout,
        Duration approvalTimeout,
        ConcurrentRunPolicy concurrentRunPolicy,
        ApprovalMode approvalMode,
        PendingApprovalPolicy pendingApprovalPolicy,
        boolean eagerToolExecution,
        Map<String, Object> toolAttributes
) {
    static EffectiveRunConfig resolve(
            AgentRuntime runtime,
            RunOptions options,
            Supplier<AgentSession.ModelBinding> modelBindingSupplier,
            Supplier<AgentSession.PolicyState> policyStateSupplier
    ) {
        RunOptions opts = options != null ? options : RunOptions.empty();
        ContextPipeline basePipeline = opts.contextPipeline() != null
                ? opts.contextPipeline()
                : runtime.contextPipeline();
        ContextPipeline effectivePipeline = opts.maxRecentTurns() != null
                ? basePipeline.withMaxRecentTurns(opts.maxRecentTurns())
                : basePipeline;

        return new EffectiveRunConfig(
                modelBindingSupplier,
                policyStateSupplier,
                opts.temperature() != null ? opts.temperature() : runtime.temperature(),
                opts.maxOutputTokens() != null ? opts.maxOutputTokens() : runtime.maxOutputTokens(),
                opts.systemPrompt(),
                opts.systemPromptSupplier(),
                effectivePipeline,
                opts.maxStepsPerTurn() != null ? opts.maxStepsPerTurn() : runtime.maxStepsPerTurn(),
                opts.maxTotalTokensPerRun() != null ? opts.maxTotalTokensPerRun() : runtime.maxTotalTokensPerRun(),
                opts.maxRunDuration() != null ? opts.maxRunDuration() : runtime.maxRunDuration(),
                opts.toolTimeout() != null ? opts.toolTimeout() : runtime.toolTimeout(),
                opts.approvalTimeout() != null ? opts.approvalTimeout() : runtime.approvalTimeout(),
                opts.concurrentRunPolicy() != null ? opts.concurrentRunPolicy() : runtime.concurrentRunPolicy(),
                opts.approvalMode() != null ? opts.approvalMode() : runtime.approvalMode(),
                opts.pendingApprovalPolicy() != null ? opts.pendingApprovalPolicy() : runtime.pendingApprovalPolicy(),
                opts.eagerToolExecution() != null ? opts.eagerToolExecution() : runtime.eagerToolExecution(),
                opts.toolAttributes()
        );
    }

    String resolveSystemPrompt(AgentRuntime runtime, AgentRuntime.SessionContext ctx) {
        if (systemPromptSupplierOverride != null) {
            String supplied = systemPromptSupplierOverride.apply(ctx);
            return supplied != null ? supplied : "";
        }
        if (systemPromptOverride != null) {
            return systemPromptOverride;
        }
        if (runtime.systemPromptSupplier() != null) {
            String supplied = runtime.systemPromptSupplier().apply(ctx);
            return supplied != null ? supplied : "";
        }
        return runtime.systemPrompt();
    }
}
