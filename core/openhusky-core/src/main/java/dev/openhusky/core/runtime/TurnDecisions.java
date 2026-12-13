package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.quota.QuotaPolicy.StepQuotaDecision;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class TurnDecisions {
    private static final Logger LOG = LoggerFactory.getLogger(TurnDecisions.class);
    private static final int MAX_THROTTLE_ITERATIONS = 16;

    private TurnDecisions() {}

    static RunTerminationReason budgetStop(long tokens, long limit, Instant deadline, Supplier<Instant> now) {
        if (limit > 0 && tokens >= limit) return RunTerminationReason.TOKEN_BUDGET_EXHAUSTED;
        if (deadline != null && !now.get().isBefore(deadline)) return RunTerminationReason.DURATION_BUDGET_EXHAUSTED;
        return null;
    }

    static RunTerminationReason stepStop(long tokens, long limit, Instant deadline, Supplier<Instant> now,
                                         int completedSteps, int maxSteps) {
        RunTerminationReason stop = budgetStop(tokens, limit, deadline, now);
        if (stop != null) return stop;
        return completedSteps >= maxSteps ? RunTerminationReason.MAX_STEPS : null;
    }

    static boolean canInject(long tokens, EffectiveRunConfig config, Instant deadline, Supplier<Instant> now,
                             int completedSteps) {
        return completedSteps < config.maxStepsPerTurn()
                && budgetStop(tokens, config.maxTotalTokensPerRun(), deadline, now) == null;
    }

    static RunTerminationReason textReason(boolean doomBroken, StopReason stop) {
        if (doomBroken) return RunTerminationReason.NO_PROGRESS;
        return stop == StopReason.MAX_TOKENS ? RunTerminationReason.MODEL_MAX_TOKENS : RunTerminationReason.COMPLETED;
    }

    static boolean allSuccessful(List<ContentBlock.ToolCallBlock> calls, List<ContentBlock.ToolResultBlock> results) {
        if (calls == null || calls.isEmpty() || results == null || results.size() != calls.size()) return false;
        for (var result : results) {
            if (result == null || result.isError()) return false;
        }
        return true;
    }

    static boolean allEndTurn(List<ContentBlock.ToolCallBlock> calls, ResolvedToolCatalog catalog) {
        for (var call : calls) {
            AgentTool tool = catalog.get(call.name());
            if (tool == null || !tool.endsTurnOnSuccess()) return false;
        }
        return true;
    }

    static QuotaPolicy.QuotaLease acquire(QuotaPolicy policy, String sessionId, String runId, Principal principal,
                                          String defaultTriggerSource, EffectiveRunConfig config,
                                          Map<String, Object> inheritedAttributes) {
        Map<String, Object> inherited = inheritedAttributes != null ? inheritedAttributes : Map.of();
        boolean isSubagent = Boolean.TRUE.equals(inherited.get(ToolContext.ATTR_INTERNAL_IS_SUBAGENT));
        String parentSessionId = inherited.get(ToolContext.ATTR_INTERNAL_PARENT_SESSION_ID) instanceof String s && !s.isBlank()
                ? s : null;
        String parentRunId = inherited.get(ToolContext.ATTR_INTERNAL_PARENT_RUN_ID) instanceof String s && !s.isBlank()
                ? s : null;
        String triggerSource = inherited.get(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE) instanceof String s && !s.isBlank()
                ? s : defaultTriggerSource;
        AgentSession.ModelBinding initialBinding = config.modelBindingSupplier().get();
        ModelSpec initialModel = initialBinding != null ? initialBinding.model() : null;
        Map<String, Object> safeAttrs = ToolInvocationRunner.buildResolutionAttributes(
                inherited, config.toolAttributes());
        QuotaPolicy.RunQuotaRequest request = new QuotaPolicy.RunQuotaRequest(
                sessionId, runId, principal, initialModel, isSubagent,
                parentSessionId, parentRunId, triggerSource, safeAttrs);
        var lease = policy.acquireRun(request);
        if (lease == null) throw new IllegalStateException("QuotaPolicy.acquireRun returned null");
        return lease;
    }

    static void release(QuotaPolicy policy, QuotaPolicy.QuotaLease lease, QuotaPolicy.RunUsageSummary summary) {
        try {
            policy.releaseRun(lease, summary);
        } catch (Throwable t) {
            LOG.error("QuotaPolicy.releaseRun failed for run " + lease.runId(), t);
        }
    }

    static QuotaPolicy.StepQuotaRequest stepRequest(EffectiveRunConfig config, RunWindowState window,
                                                     AgentSession.ModelBinding binding, Message.UserMessage staged,
                                                     int turn, int step, TokenUsage usage, double cost) {
        ModelSpec model = binding != null ? binding.model() : null;
        TokenEstimator estimator = config.contextStrategy() instanceof ContextPipeline pipeline
                ? pipeline.tokenEstimator() : HeuristicTokenEstimator.DEFAULT;
        int input = estimator.estimateMessages(window.projection().messages());
        if (staged != null) input += estimator.estimateMessage(staged);
        int output = config.maxOutputTokens() != null ? config.maxOutputTokens()
                : (model != null ? model.maxOutputTokens() : 0);
        return new QuotaPolicy.StepQuotaRequest(turn, step, model, input, output, usage, cost);
    }

    // 放行返回 null。等待后的中止、让出和预算检查由各自的执行路径决定。
    static <T> T checkQuota(QuotaPolicy policy, QuotaPolicy.QuotaLease lease, QuotaPolicy.StepQuotaRequest request,
                            Instant deadline, Supplier<Instant> now, AbortSignal signal, Supplier<T> afterThrottle,
                            Supplier<T> expired, Function<StepQuotaDecision.Deny, T> denied) {
        for (int waits = 0; ; waits++) {
            StepQuotaDecision decision = policy.checkBeforeStep(lease, request);
            if (decision == null) throw new IllegalStateException("QuotaPolicy.checkBeforeStep returned null");
            if (decision instanceof StepQuotaDecision.Allow) return null;
            if (decision instanceof StepQuotaDecision.Deny deny) return denied.apply(deny);
            if (!(decision instanceof StepQuotaDecision.Throttle throttle)) {
                throw new IllegalStateException("Unhandled StepQuotaDecision: " + decision);
            }
            Duration delay = throttle.delay();
            if (waits >= MAX_THROTTLE_ITERATIONS) {
                return denied.apply(StepQuotaDecision.deny(
                        "THROTTLE_EXHAUSTED", "Step quota throttle limit exceeded", delay));
            }
            if (deadline != null) {
                Duration remaining = Duration.between(now.get(), deadline);
                if (remaining.isZero() || remaining.isNegative()) return expired.get();
                if (delay.compareTo(remaining) > 0) delay = remaining;
            }
            if (!delay.isZero()) awaitAbortableDelay(delay, signal);
            T stop = afterThrottle.get();
            if (stop != null) return stop;
        }
    }

    private static void awaitAbortableDelay(Duration delay, AbortSignal signal) {
        signal.throwIfAborted();
        long nanos = delay.toNanos();
        if (nanos <= 0L) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AutoCloseable hook = signal.onAbort(latch::countDown);
        try {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            latch.await(nanos, TimeUnit.NANOSECONDS);
            signal.throwIfAborted();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AbortSignal.AbortedException("Interrupted during quota throttle wait");
        } finally {
            try {
                hook.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
    }

    record InputEvaluation(Message.UserMessage message, String guardrailName, InputGuardrail.Result.Block block) {
        boolean blocked() { return block != null; }
    }

    static InputEvaluation evaluateInput(String sessionId, String runId, int turnIndex, Principal principal,
                                         InputGuardrail.Source source, Message.UserMessage message,
                                         EffectiveRunConfig config, RunWindowState window, Map<String, Object> inherited,
                                         AbortSignal signal, Consumer<AgentEvent> emitter, boolean blockingOnly,
                                         BinaryOperator<Message.UserMessage> mergeMetadata) {
        Message.UserMessage effective = message;
        Map<String, Map<String, Object>> state = null;
        Map<String, Object> attrs = null;
        for (InputGuardrail guard : config.inputGuardrails()) {
            if (blockingOnly && guard.executionMode() != InputGuardrail.ExecutionMode.BLOCKING) continue;
            if (state == null) {
                state = window.projection().state();
                attrs = ToolInvocationRunner.buildResolutionAttributes(inherited, config.toolAttributes());
            }
            var context = new InputGuardrail.Context(sessionId, runId, turnIndex, principal, source,
                    effective, state, attrs, signal);
            var result = guard.evaluate(context);
            if (result == null) throw new IllegalStateException("InputGuardrail '" + guard.name() + "' returned null");
            if (result instanceof InputGuardrail.Result.Allow) continue;
            if (result instanceof InputGuardrail.Result.Modify mod) {
                effective = mergeMetadata.apply(effective, mod.sanitizedMessage());
                AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(sessionId, runId, GuardrailDirection.INPUT,
                        guard.name(), mod.code(), mod.reason(), GuardrailAction.MODIFY, false, Instant.now()));
                continue;
            }
            if (result instanceof InputGuardrail.Result.Block block) {
                String name = guard.name();
                emitBlock(sessionId, runId, emitter, name, block, false);
                return new InputEvaluation(null, name, block);
            }
            throw new IllegalStateException("Unhandled InputGuardrail.Result: " + result);
        }
        return new InputEvaluation(effective, null, null);
    }

    static void emitBlock(String sessionId, String runId, Consumer<AgentEvent> emitter, String name,
                          InputGuardrail.Result.Block block, boolean retract) {
        AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(sessionId, runId, GuardrailDirection.INPUT,
                name, block.code(), block.reason(), GuardrailAction.BLOCK, retract, Instant.now()));
    }

    record BlockHistory(boolean redact, boolean persistRefusal, String fallback) {}

    static BlockHistory blockHistory(InputGuardrail.Result.Block block) {
        String fallback = block.fallbackMessage().isEmpty() ? null : block.fallbackMessage();
        return switch (block.historyPolicy()) {
            case OMIT -> new BlockHistory(false, false, fallback);
            case PERSIST_REDACTED -> new BlockHistory(true, true, fallback);
            case PERSIST_REFUSAL_ONLY -> new BlockHistory(false, true, fallback);
        };
    }
}
