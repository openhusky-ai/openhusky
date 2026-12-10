package dev.openhusky.examples.multiagent;

import dev.openhusky.ai.model.StopReason;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.flow.FlowObserver;
import dev.openhusky.flow.FlowStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MultiAgentHandoffAndFlowExampleTest {

    @Test
    void executesSameSessionHandoffAndDeterministicFlowOffline() {
        MultiAgentHandoffAndFlowExample.DemoSummary summary = MultiAgentHandoffAndFlowExample.runDemo(null, null);

        // Part 1: Same-session handoff triage -> billing in 1 turn
        assertEquals(StopReason.END_TURN, summary.handoffRunResult().stopReason());
        assertEquals(1, summary.handoffRunResult().turnsExecuted());
        assertEquals("billing", summary.finalActiveProfileId());
        assertEquals(1, summary.profileChanges().size());
        assertEquals("triage", summary.profileChanges().get(0).previousProfileId());
        assertEquals("billing", summary.profileChanges().get(0).profileId());
        assertTrue(summary.handoffEvents().stream().anyMatch(e -> e instanceof AgentEvent.AgentHandoff h
                && "triage".equals(h.fromProfileId())
                && "billing".equals(h.toProfileId())
                && h.handoffCount() == 1));
        assertTrue(summary.handoffEvents().stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tf
                && "lookup_invoice".equals(tf.toolName())
                && !tf.isError()));

        // Part 2: openhusky-flow sequential + parallel + route + loop + FlowObserver
        assertEquals(FlowStatus.COMPLETED, summary.flowResult().status());
        assertTrue(summary.flowBlackboard().containsKey("billingSummary"));
        assertTrue(summary.flowBlackboard().containsKey("riskAssessment"));
        assertEquals("HIGH", summary.flowBlackboard().get("riskLevel"));
        assertEquals("true", summary.flowBlackboard().get("qualityPassed"));
        assertEquals(2, summary.loopIterationsExecuted());
        assertTrue(String.valueOf(summary.flowBlackboard().get("resolutionDraft")).startsWith("Draft v2:"));

        // Parallel branches executed in isolated derived child sessions
        assertEquals(2, summary.parallelChildSessionIds().size());
        assertTrue(summary.parallelChildSessionIds().stream().anyMatch(id -> id.contains("billing_analyst")));
        assertTrue(summary.parallelChildSessionIds().stream().anyMatch(id -> id.contains("risk_analyst")));

        // FlowObserver saw lifecycle events
        assertTrue(summary.flowEvents().stream().anyMatch(e -> e instanceof FlowObserver.FlowEvent.FlowStarted));
        assertTrue(summary.flowEvents().stream().anyMatch(e -> e instanceof FlowObserver.FlowEvent.FlowFinished ff
                && ff.status() == FlowStatus.COMPLETED));
    }
}
