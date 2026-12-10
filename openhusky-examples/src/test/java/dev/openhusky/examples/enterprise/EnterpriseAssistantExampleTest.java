package dev.openhusky.examples.enterprise;

import dev.openhusky.ai.model.StopReason;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.plan.PlanToolkit;
import dev.openhusky.core.runtime.RunTerminationReason;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EnterpriseAssistantExampleTest {

    @Test
    void runsEnterpriseAssistantEndToEndOffline() {
        List<AgentEvent> events = new ArrayList<>();
        EnterpriseAssistantExample.DemoSummary summary = EnterpriseAssistantExample.runDemo(events::add);

        assertEquals(StopReason.END_TURN, summary.runResult().stopReason());
        assertEquals(RunTerminationReason.COMPLETED, summary.runResult().terminationReason());

        // Guardrail 1: Input PII redacted before persistence & LLM
        assertTrue(summary.sanitizedPromptText().contains("[REDACTED:EMAIL]"));
        assertTrue(summary.sanitizedPromptText().contains("[REDACTED:PHONE]"));
        assertFalse(summary.sanitizedPromptText().contains("ops-alice@acme.example"));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.GuardrailTriggered gt
                && gt.direction() == GuardrailDirection.INPUT
                && gt.action() == GuardrailAction.MODIFY));

        // Guardrail 2: Split streaming keyword masked before reaching final output
        assertTrue(summary.runResult().finalText().contains("[MASKED_SECRET]"));
        assertFalse(summary.runResult().finalText().contains("INTERNAL_SECRET_99"));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.GuardrailTriggered gt
                && gt.direction() == GuardrailDirection.OUTPUT
                && gt.action() == GuardrailAction.MODIFY));

        // Quota accounting
        assertEquals(0, summary.quotaSnapshot().activeRuns());
        assertTrue(summary.quotaSnapshot().requestsInLastMinute() >= 1);
        assertTrue(summary.quotaSnapshot().tokensInLastMinute() > 0);

        // Artifact spill + ArtifactToolkit read_artifact slice
        assertEquals(1, summary.storedArtifacts().size());
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tf
                && "read_artifact".equals(tf.toolName())
                && !tf.isError()
                && tf.outputPreview().contains("DR_VERIFIED_MIDDLE_SLICE_OK")));

        // Dynamic ToolProvider saw plan state & ToolContextKey
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished tf
                && "region_health_check".equals(tf.toolName())
                && !tf.isError()
                && tf.outputPreview().contains("eu-central-1")
                && tf.outputPreview().contains("\"planRevision\":1")));

        // MemoryToolkit stored & recalled preference
        assertEquals(1, summary.storedMemories().size());
        assertEquals("preferred.region", summary.storedMemories().get(0).key());

        // KnowledgeToolkit structured citations
        assertEquals(2, summary.extractedCitations().size());
        assertEquals("dr-01", summary.extractedCitations().get(0).id());

        // PlanToolkit persisted plan state
        assertTrue(summary.finalSessionState().containsKey(PlanToolkit.STATE_NAMESPACE));
        assertEquals(2, ((Number) summary.finalSessionState().get(PlanToolkit.STATE_NAMESPACE).get("revision")).intValue());
    }
}
