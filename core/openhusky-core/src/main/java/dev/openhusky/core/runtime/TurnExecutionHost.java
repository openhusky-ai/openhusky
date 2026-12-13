package dev.openhusky.core.runtime;

import dev.openhusky.core.guardrail.InputGuardrail;

// Exit 为 null 表示继续，claim 和 onText 返回 null 分别表示无输入和普通文本。
interface TurnExecutionHost {
    Exit enter(Phase phase, TurnFrame frame);
    Exit afterThrottle(TurnFrame frame);
    TurnInput claim(InputGuardrail.Source source, TurnFrame frame);
    Exit accept(TurnInput input, TurnFrame frame);
    ModelStepExecutor.ModelStepResult invoke(TurnFrame frame, AgentSession.ModelBinding binding);
    Exit recordModel(TurnFrame frame, ModelStepExecutor.ModelStepResult result, ModelDisposition disposition);
    Route onText(TurnFrame frame);
    Exit executeBatch(TurnFrame frame);
    ResolvedToolCatalog endTurnCatalog(TurnFrame frame);
    void commitNext(TurnFrame frame, Phase next);
}
