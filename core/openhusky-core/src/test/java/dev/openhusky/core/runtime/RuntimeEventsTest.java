package dev.openhusky.core.runtime;

import dev.openhusky.core.cluster.RunControlPlane.Command.Inject;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeEventsTest {

    @Test
    void staticListenersPrecedeDynamicListenersAndOnlyStaticListenersAreCopied() throws Exception {
        List<String> calls = new ArrayList<>();
        AgentEvent event = new AgentEvent.RunError("s", "run", "test", null, Instant.now());
        try (AgentRuntime runtime = AgentRuntime.builder().eventListener(e -> calls.add("static")).build()) {
            runtime.addEventListener((ctx, e) -> {
                calls.add("throwing");
                throw new IllegalStateException("listener");
            });
            try (AutoCloseable registration = runtime.addEventListener((ctx, e) -> {
                assertSame(event, e);
                assertEquals("s", ctx.sessionId());
                assertEquals(Principal.anonymous(), ctx.principal());
                calls.add("dynamic");
            }); AgentRuntime copy = runtime.toBuilder().build()) {
                assertEquals(1, runtime.eventListeners().size());
                runtime.emitRuntimeEvent(null, null, event);
                copy.emitRuntimeEvent(null, null, event);
            }
            runtime.emitRuntimeEvent(null, null, event);
            assertEquals(List.of("static", "throwing", "dynamic", "static", "static", "throwing"), calls);
        }
    }

    @Test
    void injectAndHumanObserversAreIndependentAndOnlySeeEligibleNotifications() throws Exception {
        List<String> calls = new ArrayList<>();
        try (AgentRuntime runtime = AgentRuntime.builder().build()) {
            runtime.sessionStore().create(SessionHeader.builder("s").build());
            runtime.addInjectListener(cmd -> { throw new IllegalArgumentException("inject"); });
            runtime.addHumanTurnListener(id -> { throw new IllegalStateException("human"); });
            Inject inject = new Inject("cmd", "s", "text", "EXTERNAL", Map.of(), false, "user", Instant.now());
            try (AutoCloseable inputs = runtime.addInjectListener(cmd -> calls.add(cmd.commandId()));
                 AutoCloseable turns = runtime.addHumanTurnListener(calls::add)) {
                runtime.recordHumanUserTurn(" ");
                runtime.deliverInject("s", null, inject, false);
                runtime.deliverInject("s", null, inject, false);
                runtime.recordHumanUserTurn("s");
            }
            runtime.recordHumanUserTurn("s");
            runtime.deliverInject("s", null,
                    new Inject("next", "s", "text", "EXTERNAL", Map.of(), false, "user", Instant.now()), false);
            assertEquals(List.of("cmd", "s"), calls);
        }
    }

    @Test
    void onlyRuntimeEventSubscriptionsEnableEventDispatch() throws Exception {
        var events = new RuntimeEvents(List.of(), null);
        events.addHumanTurnListener(id -> fail());
        events.addInjectListener(cmd -> fail());
        assertFalse(events.hasEventListeners());
        try (var registration = events.addEventListener((ctx, event) -> fail())) {
            assertTrue(events.hasEventListeners());
        }
        assertFalse(events.hasEventListeners());
    }
}
