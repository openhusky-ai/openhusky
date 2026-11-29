package io.github.huskyruntime.examples.ecommerce;

import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.runtime.RunResult;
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
