package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class RuntimeEvents {

    private static final Logger LOG = LoggerFactory.getLogger(AgentRuntime.class);

    private final ModelSpec modelSpec;
    private final List<BiConsumer<EventContext, AgentEvent>> eventListeners;
    private final CopyOnWriteArrayList<BiConsumer<EventContext, AgentEvent>> dynamicEventListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<RunControlPlane.Command.Inject>> injectListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<String>> humanTurnListeners =
            new CopyOnWriteArrayList<>();

    RuntimeEvents(List<BiConsumer<EventContext, AgentEvent>> eventListeners, ModelSpec modelSpec) {
        this.eventListeners = List.copyOf(eventListeners);
        this.modelSpec = modelSpec;
    }

    List<BiConsumer<EventContext, AgentEvent>> staticListeners() {
        return eventListeners;
    }

    AutoCloseable addEventListener(BiConsumer<EventContext, AgentEvent> listener) {
        Objects.requireNonNull(listener, "listener");
        dynamicEventListeners.add(listener);
        return () -> dynamicEventListeners.remove(listener);
    }

    AutoCloseable addInjectListener(Consumer<RunControlPlane.Command.Inject> listener) {
        Objects.requireNonNull(listener, "listener");
        injectListeners.add(listener);
        return () -> injectListeners.remove(listener);
    }

    AutoCloseable addHumanTurnListener(Consumer<String> listener) {
        Objects.requireNonNull(listener, "listener");
        humanTurnListeners.add(listener);
        return () -> humanTurnListeners.remove(listener);
    }

    void recordHumanUserTurn(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        for (Consumer<String> listener : humanTurnListeners) {
            try {
                listener.accept(sessionId);
            } catch (RuntimeException ex) {
                LOG.error("Human turn listener failed for session " + sessionId, ex);
            }
        }
    }

    void emitRuntimeEvent(String sessionId, Principal principal, AgentEvent event) {
        Objects.requireNonNull(event, "event");
        if (!hasEventListeners()) {
            return;
        }
        EventContext ctx = new EventContext(
                sessionId != null ? sessionId : event.sessionId(),
                principal != null ? principal : Principal.anonymous(),
                modelSpec
        );
        notifyEventListeners(ctx, event);
    }

    boolean hasEventListeners() {
        return !eventListeners.isEmpty() || !dynamicEventListeners.isEmpty();
    }

    void notifyEventListeners(EventContext context, AgentEvent event) {
        for (int i = 0, n = eventListeners.size(); i < n; i++) {
            notifySingleRuntimeListener(eventListeners.get(i), context, event);
        }
        for (BiConsumer<EventContext, AgentEvent> listener : dynamicEventListeners) {
            notifySingleRuntimeListener(listener, context, event);
        }
    }

    private void notifySingleRuntimeListener(BiConsumer<EventContext, AgentEvent> listener,
                                             EventContext context,
                                             AgentEvent event) {
        try {
            listener.accept(context, event);
        } catch (RuntimeException ex) {
            LOG.error("Runtime listener failed handling " + event.getClass().getSimpleName()
                    + " for session " + context.sessionId(), ex);
        }
    }

    void notifyInjectListeners(RunControlPlane.Command.Inject inject) {
        for (Consumer<RunControlPlane.Command.Inject> listener : injectListeners) {
            try {
                listener.accept(inject);
            } catch (RuntimeException ex) {
                LOG.error("Inject listener failed for session " + inject.sessionId(), ex);
            }
        }
    }
}
