package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Stateful session handle exposing the Control Track ({@code prompt}, {@code steer}, {@code followUp},
 * {@code abort}, {@code fork}, {@code setModel}, {@code setReasoningEffort}, {@code compactNow})
 * and subscribing to the unified {@link AgentEvent} stream.
 */
public final class AgentSession {

    private static final Logger LOG = LoggerFactory.getLogger(AgentSession.class);

    /**
     * Atomic snapshot coupling {@code (model, client, reasoningEffort)} so step execution
     * never observes a torn pair during live model hot-switches.
     */
    public record ModelBinding(
            ModelSpec model,
            LlmClient client,
            ReasoningEffort reasoningEffort
    ) {
        public ModelBinding {
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(client, "client");
            reasoningEffort = reasoningEffort != null ? reasoningEffort : ReasoningEffort.NONE;
        }
    }

    private record BindingState(ModelBinding binding, EventContext eventContext) {}

    /**
     * Monotonically versioned permission policy snapshot used to detect mid-approval policy switches.
     */
    record PolicyState(long generation, PermissionPolicy policy) {
        PolicyState {
            Objects.requireNonNull(policy, "policy");
        }
    }

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final AgentLoop loop;
    private final Queue<String> steeringQueue = new ConcurrentLinkedQueue<>();
    private final Queue<String> followUpQueue = new ConcurrentLinkedQueue<>();
    private final List<Consumer<AgentEvent>> subscribers = new CopyOnWriteArrayList<>();
    private final AtomicReference<AbortSignal.Controller> activeAbort = new AtomicReference<>();
    private final AtomicReference<BindingState> bindingState;
    private final AtomicReference<PolicyState> policyState;

    AgentSession(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.sessionId = SessionHeader.requireSafeSessionId(sessionId);
        this.principal = principal == null ? Principal.anonymous() : principal;
        runtime.sessionStore().getHeader(this.sessionId).ifPresent(this::verifyAccess);
        ModelBinding initialBinding = new ModelBinding(
                runtime.modelSpec(),
                runtime.llmClient(),
                runtime.reasoningEffort()
        );
        this.bindingState = new AtomicReference<>(new BindingState(
                initialBinding,
                new EventContext(this.sessionId, this.principal, runtime.modelSpec())
        ));
        this.policyState = new AtomicReference<>(new PolicyState(0L, runtime.permissionPolicy()));
        this.loop = new AgentLoop(runtime, sessionId, this.principal);
    }

    public String sessionId() {
        return sessionId;
    }

    public Principal principal() {
        return principal;
    }

    public ModelBinding modelBinding() {
        return bindingState.get().binding();
    }

    public ModelSpec activeModel() {
        return bindingState.get().binding().model();
    }

    public ReasoningEffort activeReasoningEffort() {
        return bindingState.get().binding().reasoningEffort();
    }

    LlmClient activeLlmClient() {
        return bindingState.get().binding().client();
    }

    /**
     * Switches to another model on the SAME provider and wire protocol, retaining the current
     * {@link LlmClient} and {@link ReasoningEffort}. Throws {@link IllegalArgumentException} if
     * either the provider or wire protocol differs (use {@link #setModel(ModelSpec, LlmClient)}
     * or {@link #setModel(ModelSpec, LlmClient, ReasoningEffort)} instead).
     */
    public void setModel(ModelSpec model) {
        Objects.requireNonNull(model, "model");
        ensureSessionAuthorizedAndCreated();
        BindingState updated = bindingState.updateAndGet(current -> {
            ModelBinding prev = current.binding();
            if (prev.model().protocol() != model.protocol()
                    || !Objects.equals(prev.model().provider(), model.provider())) {
                throw new IllegalArgumentException(
                        "Cannot switch model from provider '" + prev.model().provider()
                                + "' (" + prev.model().protocol() + ") to provider '"
                                + model.provider() + "' (" + model.protocol()
                                + ") without supplying a matching LlmClient via setModel(model, client) or setModel(model, client, effort)");
            }
            return new BindingState(
                    new ModelBinding(model, prev.client(), prev.reasoningEffort()),
                    new EventContext(sessionId, principal, model)
            );
        });
        persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
    }

    /**
     * Atomically switches both {@link ModelSpec} and {@link LlmClient}, preserving the current
     * {@link ReasoningEffort}.
     */
    public void setModel(ModelSpec model, LlmClient client) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        ensureSessionAuthorizedAndCreated();
        BindingState updated = bindingState.updateAndGet(current -> new BindingState(
                new ModelBinding(model, client, current.binding().reasoningEffort()),
                new EventContext(sessionId, principal, model)
        ));
        persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
    }

    /**
     * Atomically switches {@link ModelSpec}, {@link LlmClient}, and {@link ReasoningEffort} together
     * in a single update and persists a single {@link SessionEntry.ModelChangeEntry}.
     */
    public void setModel(ModelSpec model, LlmClient client, ReasoningEffort effort) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        ensureSessionAuthorizedAndCreated();
        ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
        ModelBinding updated = new ModelBinding(model, client, effectiveEffort);
        bindingState.set(new BindingState(updated, new EventContext(sessionId, principal, model)));
        persistAndEmitModelChange(updated.model(), updated.reasoningEffort());
    }

    /**
     * Restores the in-memory {@link ModelSpec}, {@link LlmClient}, and {@link ReasoningEffort}
     * binding when rehydrating an existing persisted session handle (e.g., after a server restart
     * or branch rewind) without appending a duplicate {@link SessionEntry.ModelChangeEntry} to
     * {@link SessionStore} or emitting a {@link AgentEvent.ModelChanged} event.
     */
    public void restoreModelBinding(ModelSpec model, LlmClient client, ReasoningEffort effort) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        verifyAccessIfExists();
        ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
        ModelBinding restored = new ModelBinding(model, client, effectiveEffort);
        bindingState.set(new BindingState(restored, new EventContext(sessionId, principal, model)));
    }

    public void setReasoningEffort(ReasoningEffort effort) {
        ensureSessionAuthorizedAndCreated();
        ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
        BindingState updated = bindingState.updateAndGet(current -> new BindingState(
                new ModelBinding(current.binding().model(), current.binding().client(), effectiveEffort),
                current.eventContext()
        ));
        persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
    }

    public PermissionPolicy activePermissionPolicy() {
        return policyState.get().policy();
    }

    PolicyState currentPolicyState() {
        return policyState.get();
    }

    public void setPermissionPolicy(PermissionPolicy policy) {
        setPermissionPolicy(policy, "custom");
    }

    public void setPermissionPolicy(PermissionPolicy policy, String modeName) {
        Objects.requireNonNull(policy, "policy");
        String effectiveModeName = (modeName == null || modeName.isBlank()) ? "custom" : modeName.trim();
        policyState.updateAndGet(prev -> new PolicyState(prev.generation() + 1L, policy));
        this.loop.clearSessionApprovedTools();
        AgentEvent.PermissionPolicyChanged event = new AgentEvent.PermissionPolicyChanged(
                sessionId, null, effectiveModeName, Instant.now());
        broadcastToSubscribers(event);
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

    public <T> StructuredRunResult<T> promptStructured(String userPrompt, Class<T> responseType) {
        return promptStructured(userPrompt, responseType, StructuredOutputOptions.defaults(), null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         Class<T> responseType,
                                                         StructuredOutputOptions options) {
        return promptStructured(userPrompt, responseType, options, null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         Class<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userPrompt, "userPrompt");
        return promptStructured(Message.UserMessage.of(userPrompt), responseType, options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(Message.UserMessage userMessage,
                                                         Class<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(responseType, "responseType");
        return promptStructuredInternal(userMessage, responseType, options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt, TypeReference<T> responseType) {
        return promptStructured(userPrompt, responseType, StructuredOutputOptions.defaults(), null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         TypeReference<T> responseType,
                                                         StructuredOutputOptions options) {
        return promptStructured(userPrompt, responseType, options, null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         TypeReference<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userPrompt, "userPrompt");
        return promptStructured(Message.UserMessage.of(userPrompt), responseType, options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(Message.UserMessage userMessage,
                                                         TypeReference<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(responseType, "responseType");
        return promptStructuredInternal(userMessage, responseType.getType(), options, perRunListener);
    }

    private <T> StructuredRunResult<T> promptStructuredInternal(Message.UserMessage userMessage,
                                                                 Type targetType,
                                                                 StructuredOutputOptions options,
                                                                 Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userMessage, "userMessage");
        StructuredOutputOptions effectiveOptions = options != null ? options : StructuredOutputOptions.defaults();
        StructuredOutputCodec<T> codec = StructuredOutputCodec.forType(targetType, effectiveOptions);
        AgentLoop.StructuredOutputTask<T> task = new AgentLoop.StructuredOutputTask<>(
                codec, effectiveOptions.maxValidationRetries());

        AgentLoop.StructuredLoopOutcome<T> outcome = executeWithLease(
                AbortSignal.none(),
                perRunListener,
                (signal, broadcast) -> loop.runStructured(
                        userMessage,
                        this::modelBinding,
                        this::currentPolicyState,
                        steeringQueue,
                        followUpQueue,
                        signal,
                        Map.of(),
                        broadcast,
                        task
                ));

        RunResult runResult = outcome.runResult();
        if (outcome.hasValue()) {
            return new StructuredRunResult<>(outcome.value(), runResult);
        }
        String rawText = runResult.finalText();
        Throwable cause = outcome.validationError();
        if (runResult.terminationReason() != RunTerminationReason.COMPLETED) {
            String msg = "Structured output run terminated early (" + runResult.terminationReason() + ")"
                    + (cause != null && cause.getMessage() != null ? ": " + cause.getMessage() : "");
            throw new StructuredOutputException(msg, rawText, runResult, cause);
        }
        String detail = cause != null && cause.getMessage() != null ? cause.getMessage() : "unknown validation error";
        throw new StructuredOutputException(
                "Failed to produce valid structured output after "
                        + (effectiveOptions.maxValidationRetries() + 1) + " attempt(s): " + detail,
                rawText, runResult, cause);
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
        return executeWithLease(parentSignal, perRunListener, (signal, broadcast) -> loop.run(
                userMessage,
                this::modelBinding,
                this::currentPolicyState,
                steeringQueue,
                followUpQueue,
                signal,
                inheritedAttributes,
                broadcast
        ));
    }

    @FunctionalInterface
    private interface LoopInvocation<R> {
        R run(AbortSignal signal, Consumer<AgentEvent> broadcast);
    }

    private <R> R executeWithLease(AbortSignal parentSignal,
                                   Consumer<AgentEvent> perRunListener,
                                   LoopInvocation<R> invocation) {
        ensureSessionAuthorizedAndCreated();
        try (SessionExecutionCoordinator.Lease ignoredLease =
                     SessionExecutionCoordinator.acquire(runtime.sessionStore(), sessionId, "prompt");
             AbortSignal.Controller controller = AbortSignal.createLinked(parentSignal)) {
            activeAbort.set(controller);
            Consumer<AgentEvent> broadcast = event -> {
                if (perRunListener != null) {
                    notifyListener(perRunListener, event);
                }
                broadcastToSubscribers(event);
            };
            try {
                return invocation.run(controller.signal(), broadcast);
            } finally {
                activeAbort.compareAndSet(controller, null);
                steeringQueue.clear();
                followUpQueue.clear();
            }
        }
    }

    /**
     * Manually triggers context compaction on the active branch, persisting a non-destructive
     * {@link SessionEntry.CompactionEntry} with its exact {@code firstKeptEntryId}.
     *
     * @return {@code true} if compaction ran and persisted a summary, {@code false} otherwise.
     */
    public boolean compactNow() {
        return compactNow(AbortSignal.none());
    }

    /**
     * Manually triggers context compaction on the active branch with cooperative cancellation.
     */
    public boolean compactNow(AbortSignal signal) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        verifyAccessIfExists();
        try (SessionExecutionCoordinator.Lease ignoredLease =
                     SessionExecutionCoordinator.acquire(runtime.sessionStore(), sessionId, "compact")) {
            verifyAccessIfExists();
            SessionStore store = runtime.sessionStore();
            List<SessionEntry> branch = store.getActiveBranch(sessionId);
            ModelBinding binding = bindingState.get().binding();
            ContextPipeline.PreparedContext prepared = runtime.contextPipeline()
                    .prepareBranch(branch, binding.model(), binding.client(),
                            ContextPipeline.CompactionMode.MANUAL, effectiveSignal);
            effectiveSignal.throwIfAborted();
            if (!prepared.compacted()) {
                return false;
            }
            store.appendToLeaf(sessionId, parentId -> new SessionEntry.CompactionEntry(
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
            broadcastToSubscribers(event);
            return true;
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
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
        if (header.isEmpty()) {
            return List.of();
        }
        verifyAccess(header.get());
        return runtime.sessionStore().getActiveBranch(sessionId);
    }

    public void rewindTo(String entryId) {
        verifyAccessIfExists();
        try (SessionExecutionCoordinator.Lease ignoredLease =
                     SessionExecutionCoordinator.acquire(runtime.sessionStore(), sessionId, "rewind")) {
            verifyAccessIfExists();
            runtime.sessionStore().setLeaf(sessionId, entryId);
        }
    }

    public Map<String, Map<String, Object>> projectedState() {
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
        if (header.isEmpty()) {
            return Map.of();
        }
        verifyAccess(header.get());
        return SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();
    }

    public AgentSession fork(String fromEntryId, String newSessionId) {
        verifyAccessIfExists();
        String forkedId = runtime.sessionStore().fork(sessionId, fromEntryId, newSessionId);
        return runtime.openSession(forkedId, principal);
    }

    private void verifyAccess(SessionHeader header) {
        if (!runtime.sessionAccessPolicy().permits(header, principal)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
    }

    private void verifyAccessIfExists() {
        runtime.sessionStore().getHeader(sessionId).ifPresent(this::verifyAccess);
    }

    private void ensureSessionAuthorizedAndCreated() {
        SessionStore store = runtime.sessionStore();
        Optional<SessionHeader> existing = store.getHeader(sessionId);
        if (existing.isPresent()) {
            verifyAccess(existing.get());
            return;
        }
        SessionHeader header = SessionHeader.builder(sessionId)
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build();
        try {
            store.create(header);
        } catch (SessionException ex) {
            Optional<SessionHeader> raced = store.getHeader(sessionId);
            if (raced.isPresent()) {
                verifyAccess(raced.get());
                return;
            }
            throw ex;
        }
    }

    private void persistAndEmitModelChange(ModelSpec model, ReasoningEffort effort) {
        SessionStore store = runtime.sessionStore();
        store.appendToLeaf(sessionId, parentId -> new SessionEntry.ModelChangeEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                model.provider(),
                model.id(),
                effort.name()
        ));
        AgentEvent.ModelChanged event = new AgentEvent.ModelChanged(
                sessionId, null, model.provider(), model.id(), effort.name(), Instant.now());
        broadcastToSubscribers(event);
    }

    private void broadcastToSubscribers(AgentEvent event) {
        for (Consumer<AgentEvent> subscriber : subscribers) {
            notifyListener(subscriber, event);
        }
        List<BiConsumer<EventContext, AgentEvent>> runtimeListeners = runtime.eventListeners();
        if (!runtimeListeners.isEmpty()) {
            EventContext context = bindingState.get().eventContext();
            for (int i = 0, n = runtimeListeners.size(); i < n; i++) {
                notifyRuntimeListener(runtimeListeners.get(i), context, event);
            }
        }
    }

    private void notifyListener(Consumer<AgentEvent> listener, AgentEvent event) {
        try {
            listener.accept(event);
        } catch (RuntimeException ex) {
            LOG.warn("Event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), sessionId, ex.getMessage(), ex);
        }
    }

    private void notifyRuntimeListener(BiConsumer<EventContext, AgentEvent> listener,
                                       EventContext context,
                                       AgentEvent event) {
        try {
            listener.accept(context, event);
        } catch (RuntimeException ex) {
            LOG.warn("Runtime event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), sessionId, ex.getMessage(), ex);
        }
    }
}
