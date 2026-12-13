package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.quota.QuotaPolicy;

import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class TurnFrame {
    final String runId;
    final RunWindowState window;
    final EffectiveRunConfig config;
    final AbortSignal.Controller controller;
    final Consumer<AgentEvent> emitter;
    final long fencingToken;
    final QuotaPolicy.QuotaLease quotaLease;
    final Instant deadlineAt;
    final Supplier<Instant> now;

    int turnIndex = 1;
    int stepInTurn;
    int totalSteps;
    int handoffCount;
    long totalTokens;
    TokenUsage usage = TokenUsage.ZERO;
    TokenUsage turnUsage = TokenUsage.ZERO;
    double totalCostUsd;
    String activeProfileId;

    TurnInput initial;
    TurnInput steering;
    Message.UserMessage stagedInput;
    ParallelGuardrailGate gate;
    EagerToolDispatcher eager;
    ModelStepExecutor.ModelStepResult fresh;
    Reply reply;
    BatchFacts batch;
    boolean structured;
    boolean forceNoTools;
    boolean lateInputCommitted;

    TurnFrame(String runId, RunWindowState window, EffectiveRunConfig config, AbortSignal.Controller controller,
              Consumer<AgentEvent> emitter, long fencingToken, QuotaPolicy.QuotaLease quotaLease,
              Instant deadlineAt, Supplier<Instant> now) {
        this.runId = runId;
        this.window = window;
        this.config = config;
        this.controller = controller;
        this.emitter = emitter;
        this.fencingToken = fencingToken;
        this.quotaLease = quotaLease;
        this.deadlineAt = deadlineAt;
        this.now = now;
    }

    void clearStepState() {
        fresh = null;
        reply = null;
        batch = null;
        steering = null;
        lateInputCommitted = false;
    }

    void discardEager() {
        if (eager == null) return;
        eager.cancelAndDiscard();
        eager = null;
    }
}
