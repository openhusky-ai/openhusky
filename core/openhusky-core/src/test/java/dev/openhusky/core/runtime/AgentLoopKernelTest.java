package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AgentLoopKernelTest {
    private record Paused() implements Exit {}

    @Test
    void committedReplyBypassesLimitAndCommittedLateInputIsClearedOnlyAfterTransition() {
        try (var runtime = AgentRuntime.builder().maxStepsPerTurn(1).build();
             var controller = AbortSignal.create()) {
            var loop = new AgentLoop(runtime, "session", Principal.anonymous(), () -> 0L);
            var frame = frame(runtime, controller);
            frame.stepInTurn = 1;
            frame.reply = new Reply("saved", Message.AssistantMessage.text("saved"), StopReason.END_TURN, false);
            frame.lateInputCommitted = true;
            var host = new RecoveryHost() {
                @Override public void commitNext(TurnFrame f, Phase next) {
                    assertEquals(Phase.CALL_MODEL, next);
                    assertNotNull(f.reply);
                    assertTrue(f.lateInputCommitted);
                }
            };
            assertEquals(new End(RunTerminationReason.MAX_STEPS, StopReason.MAX_TOKENS),
                    loop.runTurn(frame, Phase.CALL_MODEL, host));
            assertEquals(List.of(Phase.CALL_MODEL, Phase.CALL_MODEL), host.visited);
            assertNull(frame.reply);
            assertFalse(frame.lateInputCommitted);
        }
    }

    @Test
    void hostCanClaimInjectionAfterSteeringAndReturnItsOwnExit() {
        try (var runtime = AgentRuntime.builder().build(); var controller = AbortSignal.create()) {
            var loop = new AgentLoop(runtime, "session", Principal.anonymous(), () -> 0L);
            var frame = frame(runtime, controller);
            frame.batch = new BatchFacts(List.of(new ContentBlock.ToolCallBlock("id", "tool", "{}")),
                    Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("id", "tool", "ok", false)),
                    0, true, null);
            var input = new TurnInput(Message.UserMessage.of("extra"), InputGuardrail.Source.CONTEXT_INJECT,
                    List.of("command"), 0);
            var pause = new Paused();
            var host = new RecoveryHost() {
                @Override public TurnInput claim(InputGuardrail.Source source, TurnFrame f) {
                    assertEquals(input.source(), source);
                    assertTrue(f.batch.steered());
                    return input;
                }
                @Override public Exit accept(TurnInput claimed, TurnFrame f) {
                    assertSame(input, claimed);
                    return pause;
                }
            };
            assertSame(pause, loop.runTurn(frame, Phase.ROUTE_AFTER_TOOLS, host));
            assertEquals(List.of(Phase.ROUTE_AFTER_TOOLS), host.visited);
        }
    }

    private TurnFrame frame(AgentRuntime runtime, AbortSignal.Controller controller) {
        var config = EffectiveRunConfig.resolve(runtime, RunOptions.empty(), () -> fail(), () -> fail());
        return new TurnFrame("run", RunWindowState.load(runtime.sessionStore(), "session", () -> 0L),
                config, controller, event -> fail(), 1L, null, null, Instant::now);
    }

    private static class RecoveryHost implements TurnExecutionHost {
        final List<Phase> visited = new ArrayList<>();

        @Override public Exit enter(Phase phase, TurnFrame f) {
            visited.add(phase);
            return null;
        }
        @Override public Exit afterThrottle(TurnFrame f) { return fail(); }
        @Override public TurnInput claim(InputGuardrail.Source source, TurnFrame f) { return fail(); }
        @Override public Exit accept(TurnInput input, TurnFrame f) { return fail(); }
        @Override public ModelStepExecutor.ModelStepResult invoke(TurnFrame f, AgentSession.ModelBinding binding) {
            return fail();
        }
        @Override public Exit recordModel(TurnFrame f, ModelStepExecutor.ModelStepResult result,
                                          ModelDisposition disposition) { return fail(); }
        @Override public Route onText(TurnFrame f) { return fail(); }
        @Override public Exit executeBatch(TurnFrame f) { return fail(); }
        @Override public ResolvedToolCatalog endTurnCatalog(TurnFrame f) { return fail(); }
        @Override public void commitNext(TurnFrame f, Phase next) { fail(); }
    }
}
