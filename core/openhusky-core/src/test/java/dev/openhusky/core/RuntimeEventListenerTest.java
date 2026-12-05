package dev.openhusky.core;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeEventListenerTest {

    private static final ModelSpec MODEL_A = ModelSpec.custom("model-a", 32_000, 4_096);
    private static final ModelSpec MODEL_B = ModelSpec.custom("model-b", 64_000, 8_192);

    private record CapturedEvent(EventContext context, AgentEvent event) {}

    @Test
    void supportsOneArgAndTwoArgRegistrationAndPreservesInToBuilder() {
        LlmProvider echo = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("hello"), StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL_A.id());

        List<AgentEvent> oneArgEvents = new CopyOnWriteArrayList<>();
        List<CapturedEvent> twoArgEvents = new CopyOnWriteArrayList<>();

        AgentRuntime original = AgentRuntime.builder()
                .provider(echo)
                .model(MODEL_A)
                .eventListener(ev -> oneArgEvents.add(ev))
                .eventListener((ctx, ev) -> twoArgEvents.add(new CapturedEvent(ctx, ev)))
                .build();

        assertEquals(2, original.eventListeners().size());

        List<AgentEvent> rebuiltOnlyEvents = new CopyOnWriteArrayList<>();
        AgentRuntime rebuilt = original.toBuilder()
                .eventListener(ev -> rebuiltOnlyEvents.add(ev))
                .build();

        // Original remains immutable
        assertEquals(2, original.eventListeners().size());
        assertEquals(3, rebuilt.eventListeners().size());

        Principal alice = Principal.of("alice", "acme");
        AgentSession session = rebuilt.openSession("sess-1", alice);
        RunResult result = session.prompt("hi");
        assertEquals("hello", result.finalText());

        assertTrue(oneArgEvents.stream().anyMatch(AgentEvent.RunStarted.class::isInstance));
        assertTrue(oneArgEvents.stream().anyMatch(AgentEvent.RunFinished.class::isInstance));
        assertEquals(oneArgEvents.size(), twoArgEvents.size());
        assertEquals(oneArgEvents.size(), rebuiltOnlyEvents.size());

        for (CapturedEvent captured : twoArgEvents) {
            assertEquals("sess-1", captured.context().sessionId());
            assertEquals(alice, captured.context().principal());
            assertEquals(MODEL_A, captured.context().model());
        }
    }

    @Test
    void isolatesThrowingListenersWithoutCrashingRunOrBlockingSiblings() {
        LlmProvider echo = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("resilient"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());

        List<AgentEvent> healthyRuntimeEvents = new CopyOnWriteArrayList<>();
        List<AgentEvent> healthySessionEvents = new CopyOnWriteArrayList<>();

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(echo)
                .model(MODEL_A)
                .eventListener(ev -> {
                    throw new IllegalStateException("boom-1arg");
                })
                .eventListener((ctx, ev) -> {
                    throw new RuntimeException("boom-2arg");
                })
                .eventListener((ctx, ev) -> healthyRuntimeEvents.add(ev))
                .build();

        AgentSession session = runtime.openSession("sess-iso", Principal.anonymous());
        session.subscribe(ev -> {
            throw new IllegalArgumentException("boom-session-sub");
        });
        session.subscribe(healthySessionEvents::add);

        RunResult result = session.prompt("test isolation");
        assertEquals("resilient", result.finalText());
        assertTrue(healthyRuntimeEvents.stream().anyMatch(AgentEvent.RunStarted.class::isInstance));
        assertTrue(healthyRuntimeEvents.stream().anyMatch(AgentEvent.RunFinished.class::isInstance));
        assertEquals(healthyRuntimeEvents.size(), healthySessionEvents.size());
    }

    @Test
    void deliversSubagentEventsToChildRuntimeAndUpdatesContextOnModelChange() {
        InMemorySessionStore store = new InMemorySessionStore();

        LlmProvider childProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("child-done"), StopReason.END_TURN, new TokenUsage(5, 3, 0, 0), MODEL_A.id());

        List<CapturedEvent> childCaptured = new CopyOnWriteArrayList<>();
        AgentRuntime childRuntime = AgentRuntime.builder()
                .provider(childProvider)
                .model(MODEL_A)
                .sessionStore(store)
                .eventListener((ctx, ev) -> childCaptured.add(new CapturedEvent(ctx, ev)))
                .build();

        SubagentTool subagent = SubagentTool.builder("helper", "delegated helper", childRuntime).build();

        AtomicInteger step = new AtomicInteger();
        LlmProvider parentProvider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "helper", "{\"task\":\"subtask\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, req.model().id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("parent-done"), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };

        List<CapturedEvent> parentCaptured = new CopyOnWriteArrayList<>();
        AgentRuntime parentRuntime = AgentRuntime.builder()
                .provider(parentProvider)
                .model(MODEL_A)
                .sessionStore(store)
                .tool(subagent)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eventListener((ctx, ev) -> parentCaptured.add(new CapturedEvent(ctx, ev)))
                .build();

        Principal bob = Principal.of("bob", "tenant-x");
        AgentSession parentSession = parentRuntime.openSession("parent-sess", bob);
        RunResult firstRun = parentSession.prompt("delegate task");
        assertEquals("parent-done", firstRun.finalText());

        // Child runtime listener received child events with child sessionId and bob's principal
        assertTrue(childCaptured.stream().anyMatch(c -> c.event() instanceof AgentEvent.RunStarted));
        assertTrue(childCaptured.stream().anyMatch(c -> c.event() instanceof AgentEvent.RunFinished));
        assertTrue(childCaptured.stream().allMatch(c ->
                c.context().sessionId().startsWith("parent-sess-sub-")
                        && c.context().principal().equals(bob)
                        && c.context().model().equals(MODEL_A)));

        // Parent runtime listener received parent events including ToolCallFinished
        assertTrue(parentCaptured.stream().anyMatch(c -> c.event() instanceof AgentEvent.ToolCallFinished));

        parentCaptured.clear();
        parentSession.setModel(MODEL_B);
        parentSession.setPermissionPolicy(PermissionPolicy.readOnly(), "readonly");

        // ModelChanged & PermissionPolicyChanged flow to runtime listeners with updated EventContext.model()
        CapturedEvent modelChanged = parentCaptured.stream()
                .filter(c -> c.event() instanceof AgentEvent.ModelChanged)
                .findFirst()
                .orElseThrow();
        assertEquals(MODEL_B, modelChanged.context().model());
        assertEquals(MODEL_B.id(), ((AgentEvent.ModelChanged) modelChanged.event()).modelId());

        assertTrue(parentCaptured.stream().anyMatch(c ->
                c.event() instanceof AgentEvent.PermissionPolicyChanged
                        && c.context().model().equals(MODEL_B)));

        // Subsequent prompt carries MODEL_B in EventContext
        parentCaptured.clear();
        parentSession.prompt("after switch");
        assertFalse(parentCaptured.isEmpty());
        assertTrue(parentCaptured.stream().allMatch(c -> c.context().model().equals(MODEL_B)));
    }
}
