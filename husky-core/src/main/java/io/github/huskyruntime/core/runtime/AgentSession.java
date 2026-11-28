package io.github.huskyruntime.core.runtime;

import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionProjector;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Stateful session handle exposing the Control Track ({@code prompt}, {@code steer}, {@code followUp},
 * {@code abort}, {@code fork}) and subscribing to the unified {@link AgentEvent} stream.
 */
public final class AgentSession {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final AgentLoop loop;
    private final Queue<String> steeringQueue = new ConcurrentLinkedQueue<>();
    private final Queue<String> followUpQueue = new ConcurrentLinkedQueue<>();
    private final List<Consumer<AgentEvent>> subscribers = new CopyOnWriteArrayList<>();
    private final AtomicReference<AbortSignal.Controller> activeAbort = new AtomicReference<>();

    AgentSession(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.principal = principal == null ? Principal.anonymous() : principal;
        this.loop = new AgentLoop(runtime, sessionId, this.principal);
    }

    public String sessionId() {
        return sessionId;
    }

    public Principal principal() {
        return principal;
    }

    public AutoCloseable subscribe(Consumer<AgentEvent> listener) {
        Objects.requireNonNull(listener, "listener");
        subscribers.add(listener);
        return () -> subscribers.remove(listener);
    }

    public RunResult prompt(String userPrompt) {
        return prompt(userPrompt, null);
    }

    public RunResult prompt(String userPrompt, Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userPrompt, "userPrompt");
        AbortSignal.Controller controller = AbortSignal.create();
        activeAbort.set(controller);
        Consumer<AgentEvent> broadcast = event -> {
            if (perRunListener != null) {
                perRunListener.accept(event);
            }
            for (Consumer<AgentEvent> subscriber : subscribers) {
                subscriber.accept(event);
            }
        };
        try {
            return loop.run(userPrompt, steeringQueue, followUpQueue, controller.signal(), broadcast);
        } finally {
            activeAbort.compareAndSet(controller, null);
        }
    }

    /**
     * Mid-run course correction (pi-agent-core style): drained immediately at the next tool boundary,
     * skipping remaining queued tools cleanly without tearing down the session.
     */
    public void steer(String instruction) {
        if (instruction != null && !instruction.isBlank()) {
            steeringQueue.offer(instruction);
        }
    }

    /**
     * Queues a follow-up turn to execute automatically once the current turn finishes.
     */
    public void followUp(String nextPrompt) {
        if (nextPrompt != null && !nextPrompt.isBlank()) {
            followUpQueue.offer(nextPrompt);
        }
    }

    /**
     * Cooperatively cancels the currently active run via {@link AbortSignal}.
     */
    public void abort(String reason) {
        AbortSignal.Controller controller = activeAbort.get();
        if (controller != null) {
            controller.abort(reason);
        }
    }

    public List<SessionEntry> history() {
        return runtime.sessionStore().getActiveBranch(sessionId);
    }

    public void rewindTo(String entryId) {
        runtime.sessionStore().setLeaf(sessionId, entryId);
    }

    public Map<String, Map<String, Object>> projectedState() {
        return SessionProjector.project(history()).state();
    }

    public AgentSession fork(String fromEntryId, String newSessionId) {
        String forkedId = runtime.sessionStore().fork(sessionId, fromEntryId, newSessionId);
        return runtime.openSession(forkedId, principal);
    }
}
