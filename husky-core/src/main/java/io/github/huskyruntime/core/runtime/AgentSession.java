package io.github.huskyruntime.core.runtime;

import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionProjector;
import io.github.huskyruntime.session.SessionStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Stateful session handle exposing the Control Track ({@code prompt}, {@code steer}, {@code followUp},
 * {@code abort}, {@code fork}, {@code setModel}, {@code setReasoningEffort}, {@code compactNow})
 * and subscribing to the unified {@link AgentEvent} stream.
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
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile ModelSpec activeModel;
    private volatile LlmClient activeLlmClient;
    private volatile ReasoningEffort activeReasoningEffort;
    private volatile PermissionPolicy activePermissionPolicy;

    AgentSession(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.principal = principal == null ? Principal.anonymous() : principal;
        this.activeModel = runtime.modelSpec();
        this.activeLlmClient = runtime.llmClient();
        this.activeReasoningEffort = runtime.reasoningEffort();
        this.activePermissionPolicy = runtime.permissionPolicy();
        this.loop = new AgentLoop(runtime, sessionId, this.principal);
    }

    public String sessionId() {
        return sessionId;
    }

    public Principal principal() {
        return principal;
    }

    public ModelSpec activeModel() {
        return activeModel;
    }

    public ReasoningEffort activeReasoningEffort() {
        return activeReasoningEffort;
    }

    LlmClient activeLlmClient() {
        return activeLlmClient;
    }

    public void setModel(ModelSpec model) {
        this.activeModel = Objects.requireNonNull(model, "model");
        persistAndEmitModelChange(this.activeModel, this.activeReasoningEffort);
    }

    public void setModel(ModelSpec model, LlmClient client) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        this.activeModel = model;
        this.activeLlmClient = client;
        persistAndEmitModelChange(this.activeModel, this.activeReasoningEffort);
    }

    public void setReasoningEffort(ReasoningEffort effort) {
        this.activeReasoningEffort = effort != null ? effort : ReasoningEffort.NONE;
        persistAndEmitModelChange(this.activeModel, this.activeReasoningEffort);
    }

    public PermissionPolicy activePermissionPolicy() {
        return activePermissionPolicy;
    }

    public void setPermissionPolicy(PermissionPolicy policy) {
        setPermissionPolicy(policy, "custom");
    }

    public void setPermissionPolicy(PermissionPolicy policy, String modeName) {
        Objects.requireNonNull(policy, "policy");
        String effectiveModeName = (modeName == null || modeName.isBlank()) ? "custom" : modeName.trim();
        this.activePermissionPolicy = policy;
        this.loop.clearSessionApprovedTools();
        AgentEvent.PermissionPolicyChanged event = new AgentEvent.PermissionPolicyChanged(
                sessionId, null, effectiveModeName, Instant.now());
        for (Consumer<AgentEvent> subscriber : subscribers) {
            subscriber.accept(event);
        }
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
        return prompt(Message.UserMessage.of(userPrompt), perRunListener);
    }

    public RunResult prompt(Message.UserMessage userMessage) {
        return prompt(userMessage, null);
    }

    public RunResult prompt(Message.UserMessage userMessage, Consumer<AgentEvent> perRunListener) {
        return promptWithParentSignal(userMessage, AbortSignal.none(), Map.of(), perRunListener);
    }

    /**
     * Hierarchical delegation entry point used by {@code SubagentTool}: links the session's
     * active {@link AbortSignal} to {@code parentSignal} and propagates {@code inheritedAttributes}
     * into child {@code ToolContext.attributes()}.
     */
    public RunResult promptWithParentSignal(Message.UserMessage userMessage,
                                            AbortSignal parentSignal,
                                            Map<String, Object> inheritedAttributes,
                                            Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userMessage, "userMessage");
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Session '" + sessionId + "' already has an active run; use steer() or followUp()");
        }
        try (AbortSignal.Controller controller = AbortSignal.createLinked(parentSignal)) {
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
                return loop.run(
                        userMessage,
                        this::activeModel,
                        this::activeLlmClient,
                        this::activeReasoningEffort,
                        this::activePermissionPolicy,
                        steeringQueue,
                        followUpQueue,
                        controller.signal(),
                        inheritedAttributes,
                        broadcast
                );
            } finally {
                activeAbort.compareAndSet(controller, null);
            }
        } finally {
            running.set(false);
        }
    }

    /**
     * Manually triggers context compaction on the active branch, persisting a non-destructive
     * {@link SessionEntry.CompactionEntry} with its exact {@code firstKeptEntryId}.
     *
     * @return {@code true} if compaction ran and persisted a summary, {@code false} otherwise.
     */
    public boolean compactNow() {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Session '" + sessionId + "' already has an active run; use steer() or followUp()");
        }
        try {
            SessionStore store = runtime.sessionStore();
            List<SessionEntry> branch = store.getActiveBranch(sessionId);
            ContextPipeline.PreparedContext prepared = runtime.contextPipeline()
                    .prepareBranch(branch, activeModel, true);
            if (!prepared.compacted()) {
                return false;
            }
            String parentId = store.currentLeafId(sessionId).orElse(null);
            store.append(sessionId, new SessionEntry.CompactionEntry(
                    UUID.randomUUID().toString(),
                    parentId,
                    Instant.now(),
                    prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                    prepared.firstKeptEntryId(),
                    prepared.messagesBefore(),
                    Map.of("messagesAfter", prepared.messagesAfter())
            ));
            AgentEvent.CompactionApplied event = new AgentEvent.CompactionApplied(
                    sessionId, null, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now());
            for (Consumer<AgentEvent> subscriber : subscribers) {
                subscriber.accept(event);
            }
            return true;
        } finally {
            running.set(false);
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

    private void persistAndEmitModelChange(ModelSpec model, ReasoningEffort effort) {
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.ModelChangeEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                model.provider(),
                model.id(),
                effort.name()
        ));
        AgentEvent.ModelChanged event = new AgentEvent.ModelChanged(
                sessionId, null, model.provider(), model.id(), effort.name(), Instant.now());
        for (Consumer<AgentEvent> subscriber : subscribers) {
            subscriber.accept(event);
        }
    }
}
