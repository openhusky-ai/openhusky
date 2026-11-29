package dev.openhusky.examples.ecommerce;

import dev.openhusky.ai.model.StopReason;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EcommerceGuideExampleTest {

    @Test
    void runsEndToEndEcommerceFlowWithStateDeltaAndApproval() {
        List<AgentEvent> events = new ArrayList<>();
        RunResult result = EcommerceGuideExample.runDemo((req, sig) -> ApprovalDecision.approveOnce(), events::add);

        assertEquals(StopReason.END_TURN, result.stopReason());
        assertTrue(result.finalText().contains("ORD-20261128-001"));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.StateDelta sd && "cart".equals(sd.namespace())));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalRequested ar && "create_order".equals(ar.toolName())));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalResolved ar && ar.approved()));
    }
}
