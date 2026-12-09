package dev.openhusky.agui;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgUiEventMapperTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void fullLifecycleWithStreamingToolCallMaintainsValidBracketing() {
        AgUiEventMapper mapper = new AgUiEventMapper("thread-1", null);

        List<AgUiEvent> runStart = mapper.map(new AgentEvent.RunStarted("thread-1", "run-42", T0, Map.of()));
        assertEquals(1, runStart.size());
        AgUiEvent.RunStarted rs = assertInstanceOf(AgUiEvent.RunStarted.class, runStart.get(0));
        assertEquals("thread-1", rs.threadId());
        assertEquals("run-42", rs.runId());

        // TurnStarted is a no-op
        assertTrue(mapper.map(new AgentEvent.TurnStarted("thread-1", "run-42", 1, "hi", T0)).isEmpty());

        List<AgUiEvent> step1 = mapper.map(new AgentEvent.StepStarted("thread-1", "run-42", 1, T0));
        assertEquals(List.of(AgUiEventType.STEP_STARTED), types(step1));
        assertEquals("step-1", ((AgUiEvent.StepStarted) step1.get(0)).stepName());

        // ThinkingDelta opens REASONING_START + REASONING_MESSAGE_START + REASONING_MESSAGE_CONTENT
        List<AgUiEvent> think1 = mapper.map(new AgentEvent.ThinkingDelta("thread-1", "run-42", "hmm ", T0));
        assertEquals(List.of(
                AgUiEventType.REASONING_START,
                AgUiEventType.REASONING_MESSAGE_START,
                AgUiEventType.REASONING_MESSAGE_CONTENT
        ), types(think1));
        String reasoningId = ((AgUiEvent.ReasoningStart) think1.get(0)).messageId();
        assertEquals("reasoning", ((AgUiEvent.ReasoningMessageStart) think1.get(1)).role());

        List<AgUiEvent> think2 = mapper.map(new AgentEvent.ThinkingDelta("thread-1", "run-42", "ok", T0));
        assertEquals(List.of(AgUiEventType.REASONING_MESSAGE_CONTENT), types(think2));
        assertEquals(reasoningId, ((AgUiEvent.ReasoningMessageContent) think2.get(0)).messageId());

        // TextDelta closes reasoning and opens text message
        List<AgUiEvent> text1 = mapper.map(new AgentEvent.TextDelta("thread-1", "run-42", "Checking ", T0));
        assertEquals(List.of(
                AgUiEventType.REASONING_MESSAGE_END,
                AgUiEventType.REASONING_END,
                AgUiEventType.TEXT_MESSAGE_START,
                AgUiEventType.TEXT_MESSAGE_CONTENT
        ), types(text1));
        String assistantMsgId = ((AgUiEvent.TextMessageStart) text1.get(2)).messageId();
        assertEquals("assistant", ((AgUiEvent.TextMessageStart) text1.get(2)).role());

        // ToolCallDelta closes text and opens TOOL_CALL_START with parentMessageId
        List<AgUiEvent> tcDelta1 = mapper.map(new AgentEvent.ToolCallDelta("thread-1", "run-42", "call-1", "weather", "", T0));
        assertEquals(List.of(
                AgUiEventType.TEXT_MESSAGE_END,
                AgUiEventType.TOOL_CALL_START
        ), types(tcDelta1));
        AgUiEvent.ToolCallStart tcStart = (AgUiEvent.ToolCallStart) tcDelta1.get(1);
        assertEquals("call-1", tcStart.toolCallId());
        assertEquals("weather", tcStart.toolCallName());
        assertEquals(assistantMsgId, tcStart.parentMessageId());

        List<AgUiEvent> tcDelta2 = mapper.map(new AgentEvent.ToolCallDelta("thread-1", "run-42", "call-1", "weather", "{\"city\":\"NYC\"}", T0));
        assertEquals(List.of(AgUiEventType.TOOL_CALL_ARGS), types(tcDelta2));

        // ToolCallStarted for already-streamed callId MUST NOT duplicate TOOL_CALL_START / TOOL_CALL_ARGS
        List<AgUiEvent> tcStarted = mapper.map(new AgentEvent.ToolCallStarted("thread-1", "run-42", "call-1", "weather", "{\"city\":\"NYC\"}", T0));
        assertEquals(List.of(AgUiEventType.TOOL_CALL_END), types(tcStarted));

        // ToolCallFinished emits TOOL_CALL_RESULT with metadata
        List<AgUiEvent> tcFinished = mapper.map(new AgentEvent.ToolCallFinished(
                "thread-1", "run-42", "call-1", "weather", "72F sunny", false, 15L, Map.of("unit", "F"),
                0L, 15L, false, T0));
        assertEquals(List.of(AgUiEventType.TOOL_CALL_RESULT), types(tcFinished));
        AgUiEvent.ToolCallResult result = (AgUiEvent.ToolCallResult) tcFinished.get(0);
        assertEquals("call-1", result.toolCallId());
        assertEquals("72F sunny", result.content());
        assertEquals("tool", result.role());
        assertEquals("weather", result.metadata().get("toolName"));
        assertEquals(false, result.metadata().get("isError"));
        assertEquals(15L, result.metadata().get("durationMs"));
        assertEquals(Map.of("unit", "F"), result.metadata().get("details"));

        // Step 2 closes step 1
        List<AgUiEvent> step2 = mapper.map(new AgentEvent.StepStarted("thread-1", "run-42", 2, T0));
        assertEquals(List.of(AgUiEventType.STEP_FINISHED, AgUiEventType.STEP_STARTED), types(step2));
        assertEquals("step-2", ((AgUiEvent.StepStarted) step2.get(1)).stepName());

        List<AgUiEvent> finalText = mapper.map(new AgentEvent.TextDelta("thread-1", "run-42", "It is 72F.", T0));
        assertEquals(List.of(AgUiEventType.TEXT_MESSAGE_START, AgUiEventType.TEXT_MESSAGE_CONTENT), types(finalText));

        assertTrue(mapper.map(new AgentEvent.TurnFinished("thread-1", "run-42", 1, Message.AssistantMessage.text("It is 72F."), TokenUsage.ZERO, T0)).isEmpty());

        assertTrue(mapper.map(new AgentEvent.StepFinished(
                "thread-1", "run-42", 2, new TokenUsage(10, 20, 2, 1), 0L, 0L, 0L, T0)).isEmpty());

        List<AgUiEvent> finished = mapper.map(new AgentEvent.RunFinished(
                "thread-1", "run-42", StopReason.END_TURN, RunTerminationReason.COMPLETED,
                new TokenUsage(10, 20, 2, 1), 0L, null, T0));
        assertEquals(List.of(
                AgUiEventType.TEXT_MESSAGE_END,
                AgUiEventType.STEP_FINISHED,
                AgUiEventType.RUN_FINISHED
        ), types(finished));
        AgUiEvent.StepFinished sf = (AgUiEvent.StepFinished) finished.get(1);
        assertEquals(33, sf.metadata().get("contextTokens"));
        AgUiEvent.RunFinished rf = (AgUiEvent.RunFinished) finished.get(2);
        assertEquals("success", rf.outcome());
        assertEquals(33, rf.usage().get("totalTokens"));
        assertEquals("COMPLETED", rf.metadata().get("terminationReason"));
        assertEquals(33, rf.metadata().get("contextTokens"));
    }

    @Test
    void nonStreamingToolCallEmitsStartArgsAndEnd() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        mapper.map(new AgentEvent.StepStarted("t1", "r1", 1, T0));

        List<AgUiEvent> started = mapper.map(new AgentEvent.ToolCallStarted(
                "t1", "r1", "call-99", "calc", "{\"x\":1}", T0));
        assertEquals(List.of(
                AgUiEventType.TOOL_CALL_START,
                AgUiEventType.TOOL_CALL_ARGS,
                AgUiEventType.TOOL_CALL_END
        ), types(started));
        AgUiEvent.ToolCallStart tcs = (AgUiEvent.ToolCallStart) started.get(0);
        assertNull(tcs.parentMessageId());
        assertEquals("{\"x\":1}", ((AgUiEvent.ToolCallArgs) started.get(1)).delta());
    }

    @Test
    void stateDeltaMapsNullToRemoveAndEscapesRfc6901Pointers() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("a/b~c", "val1");
        patch.put("removedKey", null);

        List<AgUiEvent> events = mapper.map(new AgentEvent.StateDelta("t1", "r1", "ns/1~2", patch, T0));
        assertEquals(1, events.size());
        AgUiEvent.StateDelta sd = assertInstanceOf(AgUiEvent.StateDelta.class, events.get(0));
        assertEquals(List.of(
                JsonPatchOp.add("/ns~11~02/a~1b~0c", "val1"),
                JsonPatchOp.remove("/ns~11~02/removedKey")
        ), sd.delta());
    }

    @Test
    void runErrorClosesAllOpenBlocksAndMapsCustomEvents() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        mapper.map(new AgentEvent.StepStarted("t1", "r1", 1, T0));
        mapper.map(new AgentEvent.ThinkingDelta("t1", "r1", "thinking", T0));
        mapper.map(new AgentEvent.ToolCallDelta("t1", "r1", "c1", "t", "{", T0));

        List<AgUiEvent> errEvents = mapper.map(new AgentEvent.RunError(
                "t1", "r1", "boom", new IllegalStateException("boom"), T0));
        assertEquals(List.of(
                AgUiEventType.TOOL_CALL_END,
                AgUiEventType.STEP_FINISHED,
                AgUiEventType.RUN_ERROR
        ), types(errEvents));
        AgUiEvent.RunError err = (AgUiEvent.RunError) errEvents.get(2);
        assertEquals("boom", err.message());
        assertEquals(IllegalStateException.class.getName(), err.code());

        List<AgUiEvent> abortedFinish = mapper.map(new AgentEvent.RunFinished(
                "t1", "r1", StopReason.ABORTED, RunTerminationReason.ABORTED, TokenUsage.ZERO, 0L, null, T0));
        assertEquals("aborted", ((AgUiEvent.RunFinished) abortedFinish.get(0)).outcome());

        // Custom Husky events
        assertCustom(mapper.map(new AgentEvent.ApprovalRequested("t1", "r1", "a1", "c1", "rm", "{}", "unsafe", T0)),
                "openhusky:approval_requested");
        assertCustom(mapper.map(new AgentEvent.ApprovalResolved("t1", "r1", "a1", "rm", true, null, false, null, T0)),
                "openhusky:approval_resolved");
        assertCustom(mapper.map(new AgentEvent.ToolCallProgress("t1", "r1", "c1", "rm", "50%", T0)),
                "openhusky:tool_progress");
        assertCustom(mapper.map(new AgentEvent.SteeringApplied("t1", "r1", "stop", 2, T0)),
                "openhusky:steering_applied");
        assertCustom(mapper.map(new AgentEvent.CompactionApplied("t1", "r1", 20, 6, T0)),
                "openhusky:compaction_applied");
        assertCustom(mapper.map(new AgentEvent.ModelChanged("t1", "r1", "openai", "gpt-5", "HIGH", T0)),
                "openhusky:model_changed");
        List<AgUiEvent> policyChanged = mapper.map(
                new AgentEvent.PermissionPolicyChanged("t1", "r1", "read_only", T0));
        assertCustom(policyChanged, "openhusky:permission_policy_changed");
        assertEquals(Map.of("modeName", "read_only"), ((AgUiEvent.Custom) policyChanged.get(0)).value());
        assertCustom(mapper.map(new AgentEvent.DoomLoopDetected("t1", "r1", "search", 3, "BREAK", T0)),
                "openhusky:doom_loop_detected");
    }

    @Test
    void mapsWakeupAndBackgroundMetadataEventsWithoutDisruptingBracketing() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        mapper.map(new AgentEvent.RunStarted("t1", "r1", T0, Map.of()));
        mapper.map(new AgentEvent.StepStarted("t1", "r1", 1, T0));

        List<AgUiEvent> textStart = mapper.map(new AgentEvent.TextDelta("t1", "r1", "Hello ", T0));
        assertEquals(List.of(AgUiEventType.TEXT_MESSAGE_START, AgUiEventType.TEXT_MESSAGE_CONTENT), types(textStart));
        String messageId = ((AgUiEvent.TextMessageStart) textStart.get(0)).messageId();

        // ContextInjected while step and text are open MUST NOT close text or step
        List<AgUiEvent> injected = mapper.map(new AgentEvent.ContextInjected(
                "t1", "internal-run", "SUBAGENT", "worker completed", 2, T0));
        assertCustom(injected, "openhusky:context_injected");
        @SuppressWarnings("unchecked")
        Map<String, Object> injVal = (Map<String, Object>) ((AgUiEvent.Custom) injected.get(0)).value();
        assertEquals("SUBAGENT", injVal.get("source"));
        assertEquals("worker completed", injVal.get("textPreview"));
        assertEquals(2, injVal.get("injectedCount"));
        assertEquals("r1", injVal.get("runId"));

        // BackgroundTaskUpdated while step and text are open MUST NOT close text or step
        List<AgUiEvent> bgTask = mapper.map(new AgentEvent.BackgroundTaskUpdated(
                "t1", "task-1", "child-sess-1", "researcher", "COMPLETED", "found 3 papers", T0));
        assertCustom(bgTask, "openhusky:background_task_updated");
        @SuppressWarnings("unchecked")
        Map<String, Object> bgVal = (Map<String, Object>) ((AgUiEvent.Custom) bgTask.get(0)).value();
        assertEquals("task-1", bgVal.get("taskId"));
        assertEquals("child-sess-1", bgVal.get("childSessionId"));
        assertEquals("researcher", bgVal.get("subagentName"));
        assertEquals("COMPLETED", bgVal.get("status"));
        assertEquals("found 3 papers", bgVal.get("summary"));

        // ScheduleUpdated with non-null nextRunAt
        Instant nextRun = Instant.parse("2026-01-01T01:00:00Z");
        List<AgUiEvent> schedActive = mapper.map(new AgentEvent.ScheduleUpdated(
                "t1", "sched-1", "CRON", "ACTIVE", nextRun, T0));
        assertCustom(schedActive, "openhusky:schedule_updated");
        @SuppressWarnings("unchecked")
        Map<String, Object> schedActiveVal = (Map<String, Object>) ((AgUiEvent.Custom) schedActive.get(0)).value();
        assertEquals("sched-1", schedActiveVal.get("scheduleId"));
        assertEquals("CRON", schedActiveVal.get("kind"));
        assertEquals("ACTIVE", schedActiveVal.get("status"));
        assertEquals(nextRun.toString(), schedActiveVal.get("nextRunAt"));

        // ScheduleUpdated with null nextRunAt omits nextRunAt key
        List<AgUiEvent> schedDone = mapper.map(new AgentEvent.ScheduleUpdated(
                "t1", "sched-1", "ONCE_DELAY", "COMPLETED", null, T0));
        assertCustom(schedDone, "openhusky:schedule_updated");
        @SuppressWarnings("unchecked")
        Map<String, Object> schedDoneVal = (Map<String, Object>) ((AgUiEvent.Custom) schedDone.get(0)).value();
        assertEquals("sched-1", schedDoneVal.get("scheduleId"));
        assertEquals("ONCE_DELAY", schedDoneVal.get("kind"));
        assertEquals("COMPLETED", schedDoneVal.get("status"));
        assertFalse(schedDoneVal.containsKey("nextRunAt"));

        // Subsequent text delta continues the SAME open message without reopening TEXT_MESSAGE_START
        List<AgUiEvent> textCont = mapper.map(new AgentEvent.TextDelta("t1", "r1", "world", T0));
        assertEquals(List.of(AgUiEventType.TEXT_MESSAGE_CONTENT), types(textCont));
        assertEquals(messageId, ((AgUiEvent.TextMessageContent) textCont.get(0)).messageId());

        // RunFinished cleanly closes the still-open text and step
        List<AgUiEvent> finished = mapper.map(new AgentEvent.RunFinished(
                "t1", "r1", StopReason.END_TURN, RunTerminationReason.COMPLETED, TokenUsage.ZERO, 5L, null, T0));
        assertEquals(List.of(
                AgUiEventType.TEXT_MESSAGE_END,
                AgUiEventType.STEP_FINISHED,
                AgUiEventType.RUN_FINISHED
        ), types(finished));
    }

    @Test
    void toolCallFinishedPropagatesKnowledgeCitationsInToolCallResultMetadata() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        mapper.map(new AgentEvent.RunStarted("t1", "r1", T0, Map.of()));
        mapper.map(new AgentEvent.StepStarted("t1", "r1", 1, T0));
        mapper.map(new AgentEvent.ToolCallStarted("t1", "r1", "c1", "search_knowledge", "{\"query\":\"refund\"}", T0));

        Map<String, Object> citation = Map.of(
                "id", "doc-1#p2",
                "title", "Refund Policy",
                "sourceUri", "https://docs.example.com/refunds",
                "snippet", "Full refund within 30 days",
                "score", 0.92
        );
        List<AgUiEvent> mapped = mapper.map(new AgentEvent.ToolCallFinished(
                "t1", "r1", "c1", "search_knowledge", "[1] Refund Policy",
                false, 12L, Map.of("query", "refund", "resultCount", 1, "citations", List.of(citation)),
                0L, 12L, false, T0));

        AgUiEvent.ToolCallResult tcr = mapped.stream()
                .filter(AgUiEvent.ToolCallResult.class::isInstance)
                .map(AgUiEvent.ToolCallResult.class::cast)
                .findFirst()
                .orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) tcr.metadata().get("details");
        assertNotNull(details);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> citations = (List<Map<String, Object>>) details.get("citations");
        assertEquals(1, citations.size());
        assertEquals("doc-1#p2", citations.get(0).get("id"));
        assertEquals("Refund Policy", citations.get(0).get("title"));
    }

    @Test
    void mapsAgentHandoffWithoutClosingStreamAndMapsPlanStateDeltaToJsonPatch() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        mapper.map(new AgentEvent.RunStarted("t1", "r1", T0, Map.of()));
        mapper.map(new AgentEvent.StepStarted("t1", "r1", 1, T0));

        // AgentHandoff emits CUSTOM "openhusky:agent_handoff" and leaves run/step open
        List<AgUiEvent> handoffMapped = mapper.map(new AgentEvent.AgentHandoff(
                "t1", "r1", "triage", "billing", "Customer asked for refund", true, 1, T0));
        assertCustom(handoffMapped, "openhusky:agent_handoff");
        @SuppressWarnings("unchecked")
        Map<String, Object> hv = (Map<String, Object>) ((AgUiEvent.Custom) handoffMapped.get(0)).value();
        assertEquals("triage", hv.get("fromProfile"));
        assertEquals("billing", hv.get("toProfile"));
        assertEquals("Customer asked for refund", hv.get("reason"));
        assertEquals(true, hv.get("sticky"));
        assertEquals(1, hv.get("handoffCount"));

        // Plan StateDelta maps to RFC 6902 JSON Patch under /plan/*
        Map<String, Object> planPatch = new LinkedHashMap<>();
        planPatch.put("goal", "Refund order");
        planPatch.put("revision", 1);
        List<AgUiEvent> planMapped = mapper.map(new AgentEvent.StateDelta("t1", "r1", "plan", planPatch, T0));
        AgUiEvent.StateDelta sd = assertInstanceOf(AgUiEvent.StateDelta.class, planMapped.get(0));
        assertEquals(List.of(
                JsonPatchOp.add("/plan/goal", "Refund order"),
                JsonPatchOp.add("/plan/revision", 1)
        ), sd.delta());

        // Stream continues and finishes cleanly with STEP_FINISHED -> RUN_FINISHED
        List<AgUiEvent> finished = mapper.map(new AgentEvent.RunFinished(
                "t1", "r1", StopReason.END_TURN, RunTerminationReason.COMPLETED, TokenUsage.ZERO, 10L, null, T0));
        assertEquals(List.of(AgUiEventType.STEP_FINISHED, AgUiEventType.RUN_FINISHED), types(finished));
    }

    private static void assertCustom(List<AgUiEvent> events, String expectedName) {
        assertEquals(1, events.size());
        AgUiEvent.Custom custom = assertInstanceOf(AgUiEvent.Custom.class, events.get(0));
        assertEquals(expectedName, custom.name());
    }

    private static List<AgUiEventType> types(List<AgUiEvent> events) {
        return events.stream().map(AgUiEvent::type).toList();
    }
}
