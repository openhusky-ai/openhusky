package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Package-private resolved per-run configuration merging {@link RunOptions} overrides on top of
 * {@link AgentRuntime} and {@link AgentSession} defaults.
 */
record EffectiveRunConfig(
        Supplier<AgentSession.ModelBinding> modelBindingSupplier,
        Supplier<AgentSession.PolicyState> policyStateSupplier,
        Supplier<AgentSession.ModelBinding> sessionModelBindingSupplier,
        Supplier<AgentSession.PolicyState> sessionPolicyStateSupplier,
        ModelSpec runOptionsModel,
        LlmClient runOptionsLlmClient,
        ReasoningEffort runOptionsReasoningEffort,
        PermissionPolicy runOptionsPermissionPolicy,
        Double temperature,
        Integer maxOutputTokens,
        String systemPromptOverride,
        Function<AgentRuntime.SessionContext, String> systemPromptSupplierOverride,
        ContextStrategy contextStrategy,
        Integer maxRecentTurnsOverride,
        int maxStepsPerTurn,
        int maxTotalTokensPerRun,
        Duration maxRunDuration,
        Duration toolTimeout,
        Duration approvalTimeout,
        ConcurrentRunPolicy concurrentRunPolicy,
        ApprovalMode approvalMode,
        PendingApprovalPolicy pendingApprovalPolicy,
        boolean eagerToolExecution,
        Map<String, Object> toolAttributes,
        List<AgentTool> extraTools,
        List<ToolProvider> toolProviders,
        Predicate<AgentTool> toolFilter,
        List<ServerTool> serverTools,
        List<InputGuardrail> inputGuardrails,
        List<OutputStreamGuardrail> outputStreamGuardrails
) {
    static EffectiveRunConfig resolve(
            AgentRuntime runtime,
            RunOptions options,
            Supplier<AgentSession.ModelBinding> modelBindingSupplier,
            Supplier<AgentSession.PolicyState> policyStateSupplier
    ) {
        return resolve(runtime, options, modelBindingSupplier, policyStateSupplier,
                modelBindingSupplier, policyStateSupplier);
    }

    static EffectiveRunConfig resolve(
            AgentRuntime runtime,
            RunOptions options,
            Supplier<AgentSession.ModelBinding> modelBindingSupplier,
            Supplier<AgentSession.PolicyState> policyStateSupplier,
            Supplier<AgentSession.ModelBinding> sessionModelBindingSupplier,
            Supplier<AgentSession.PolicyState> sessionPolicyStateSupplier
    ) {
        RunOptions opts = options != null ? options : RunOptions.empty();
        ContextStrategy effectiveStrategy = opts.contextStrategy() != null
                ? opts.contextStrategy()
                : runtime.contextStrategy();

        return new EffectiveRunConfig(
                modelBindingSupplier,
                policyStateSupplier,
                sessionModelBindingSupplier,
                sessionPolicyStateSupplier,
                opts.model(),
                opts.llmClient(),
                opts.reasoningEffort(),
                opts.permissionPolicy(),
                opts.temperature() != null ? opts.temperature() : runtime.temperature(),
                opts.maxOutputTokens() != null ? opts.maxOutputTokens() : runtime.maxOutputTokens(),
                opts.systemPrompt(),
                opts.systemPromptSupplier(),
                effectiveStrategy,
                opts.maxRecentTurns(),
                opts.maxStepsPerTurn() != null ? opts.maxStepsPerTurn() : runtime.maxStepsPerTurn(),
                opts.maxTotalTokensPerRun() != null ? opts.maxTotalTokensPerRun() : runtime.maxTotalTokensPerRun(),
                opts.maxRunDuration() != null ? opts.maxRunDuration() : runtime.maxRunDuration(),
                opts.toolTimeout() != null ? opts.toolTimeout() : runtime.toolTimeout(),
                opts.approvalTimeout() != null ? opts.approvalTimeout() : runtime.approvalTimeout(),
                opts.concurrentRunPolicy() != null ? opts.concurrentRunPolicy() : runtime.concurrentRunPolicy(),
                opts.approvalMode() != null ? opts.approvalMode() : runtime.approvalMode(),
                opts.pendingApprovalPolicy() != null ? opts.pendingApprovalPolicy() : runtime.pendingApprovalPolicy(),
                opts.eagerToolExecution() != null ? opts.eagerToolExecution() : runtime.eagerToolExecution(),
                opts.toolAttributes(),
                opts.extraTools(),
                opts.toolProviders(),
                opts.toolFilter(),
                opts.serverTools() != null ? opts.serverTools() : runtime.serverTools(),
                concatLists(runtime.inputGuardrails(), opts.inputGuardrails()),
                concatLists(runtime.outputStreamGuardrails(), opts.outputStreamGuardrails())
        );
    }

    EffectiveRunConfig withOverrides(Supplier<AgentSession.ModelBinding> stepBindingSupplier,
                                     Supplier<AgentSession.PolicyState> stepPolicySupplier) {
        return new EffectiveRunConfig(
                stepBindingSupplier,
                stepPolicySupplier,
                sessionModelBindingSupplier,
                sessionPolicyStateSupplier,
                runOptionsModel,
                runOptionsLlmClient,
                runOptionsReasoningEffort,
                runOptionsPermissionPolicy,
                temperature,
                maxOutputTokens,
                systemPromptOverride,
                systemPromptSupplierOverride,
                contextStrategy,
                maxRecentTurnsOverride,
                maxStepsPerTurn,
                maxTotalTokensPerRun,
                maxRunDuration,
                toolTimeout,
                approvalTimeout,
                concurrentRunPolicy,
                approvalMode,
                pendingApprovalPolicy,
                eagerToolExecution,
                toolAttributes,
                extraTools,
                toolProviders,
                toolFilter,
                serverTools,
                inputGuardrails,
                outputStreamGuardrails
        );
    }

    private static <T> List<T> concatLists(List<T> baseline, List<T> additive) {
        if (baseline.isEmpty() && additive.isEmpty()) {
            return List.of();
        }
        if (additive.isEmpty()) {
            return baseline;
        }
        if (baseline.isEmpty()) {
            return additive;
        }
        List<T> merged = new ArrayList<>(baseline.size() + additive.size());
        merged.addAll(baseline);
        merged.addAll(additive);
        return List.copyOf(merged);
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
