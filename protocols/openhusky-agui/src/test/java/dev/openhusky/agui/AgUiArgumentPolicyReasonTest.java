package dev.openhusky.agui;

import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgUiArgumentPolicyReasonTest {

    @Test
    void agUiForwardsSafeReasonWithoutBusinessArgsOrMetadata() {
        String safeReason = "Tool 'refund' requires one-time approval (rule=refund-v1). Session approval is disabled; approval applies only to this call.";
        AgUiEventMapper mapper = new AgUiEventMapper("thread-1", "run-1");

        List<AgUiEvent> events = mapper.map(new AgentEvent.ApprovalRequested(
                "thread-1", "run-1", "apr-1", "tc-1", "refund",
                "{\"amountInCents\":50000}", safeReason, Instant.now()));
        AgUiEvent.Custom custom = events.stream()
                .filter(e -> e instanceof AgUiEvent.Custom c && "openhusky:approval_requested".equals(c.name()))
                .map(e -> (AgUiEvent.Custom) e)
                .findFirst()
                .orElseThrow();

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) custom.value();
        assertEquals(safeReason, payload.get("reason"));
        assertTrue(payload.get("reason").toString().contains("refund-v1"));
        assertTrue(payload.get("reason").toString().contains("one-time"));

        PendingApprovalInfo info = new PendingApprovalInfo(
                "apr-1", "run-1", "tc-1", "refund", "{\"amountInCents\":50000}", safeReason);
        RunResult result = new RunResult(
                "thread-1", "run-1", null, StopReason.TOOL_USE,
                RunTerminationReason.SUSPENDED_WAITING_APPROVAL,
                TokenUsage.ZERO, 1, 1, 5L, info, null);
        Map<String, Object> suspendPayload = AgUiHttpProtocol.buildSuspendApprovePayload("thread-1", result);
        @SuppressWarnings("unchecked")
        Map<String, Object> pendingMap = (Map<String, Object>) suspendPayload.get("pendingApproval");
        assertEquals(safeReason, pendingMap.get("reason"));
        assertFalse(pendingMap.containsKey("metadata"));
    }
}
