package dev.openhusky.agui;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Container-agnostic execution bridge connecting {@link AgUiRunInput}, {@link AgentRuntime},
 * {@link AgUiEventMapper}, and {@link AgUiApprovalBroker}.
 */
public final class AgUiRunner {

    private final AgentRuntime runtime;
    private final boolean emitInitialStateSnapshot;
    private final Function<AgUiRunInput, Principal> principalResolver;
    private final BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver;
    private final AgUiApprovalBroker approvalBroker;
    private final ConcurrentHashMap<String, AgentSession> activeSessions = new ConcurrentHashMap<>();

    private AgUiRunner(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.emitInitialStateSnapshot = builder.emitInitialStateSnapshot;
        this.principalResolver = builder.principalResolver != null
                ? builder.principalResolver
                : ignored -> Principal.anonymous();
        this.sessionResolver = builder.sessionResolver != null
                ? builder.sessionResolver
                : (input, principal) -> this.runtime.openSession(input.effectiveThreadId(), principal);
        this.approvalBroker = builder.approvalBroker;
    }

    public static Builder builder(AgentRuntime runtime) {
        return new Builder(runtime);
    }

    public AgentRuntime runtime() {
        return runtime;
    }

    public AgUiApprovalBroker approvalBroker() {
        return approvalBroker;
    }

    /**
     * Executes a single AG-UI run synchronously on the calling thread (designed for JDK 21 virtual threads),
     * streaming mapped {@link AgUiEvent}s to {@code sink}.
     */
    public RunResult run(AgUiRunInput input, AbortSignal signal, Consumer<AgUiEvent> sink) {
        return run(input, null, signal, sink);
    }

    /**
     * Executes a single AG-UI run using an explicitly authenticated {@link Principal}
     * (bypassing {@code Builder.principalResolver} when non-null), streaming mapped {@link AgUiEvent}s to {@code sink}.
     */
    public RunResult run(
            AgUiRunInput input,
            Principal authenticatedPrincipal,
            AbortSignal signal,
            Consumer<AgUiEvent> sink
    ) {
        return run(input, authenticatedPrincipal, RunOptions.empty(), signal, sink);
    }

    /**
     * Executes a single AG-UI run using an explicitly authenticated {@link Principal} and per-run
     * {@link RunOptions}, auto-injecting {@link AgUiContextKeys} into {@code ToolContext.attributes()},
     * and streaming mapped {@link AgUiEvent}s to {@code sink}.
     *
     * @throws ConcurrentRunException if {@code input.effectiveThreadId()} already has an active run
     */
    public RunResult run(
            AgUiRunInput input,
            Principal authenticatedPrincipal,
            RunOptions runOptions,
            AbortSignal signal,
            Consumer<AgUiEvent> sink
    ) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(sink, "sink");
        RunOptions effectiveRunOptions = runOptions != null ? runOptions : RunOptions.empty();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        Message.UserMessage userMessage = input.extractLatestUserMessage()
                .orElseThrow(() -> new IllegalArgumentException("AgUiRunInput must contain a user message"));
        String threadId = input.effectiveThreadId();
        String runId = input.effectiveRunId();

        Principal principal = authenticatedPrincipal != null
                ? authenticatedPrincipal
                : principalResolver.apply(input);
        if (principal == null) {
            principal = Principal.anonymous();
        }

        AgentSession session = Objects.requireNonNull(
                sessionResolver.apply(input, principal),
                "sessionResolver returned null session");
        if (!runtime.sessionAccessPolicy().permits(session.principal(), principal)) {
            throw new SessionAccessDeniedException(threadId, runtime.sessionAccessPolicy());
        }
        AgentSession existingActive = activeSessions.putIfAbsent(threadId, session);
        if (existingActive != null) {
            if (!runtime.sessionAccessPolicy().permits(existingActive.principal(), principal)) {
                throw new SessionAccessDeniedException(threadId, runtime.sessionAccessPolicy());
            }
            throw new ConcurrentRunException("Thread '" + threadId + "' already has an active run");
        }

        Map<String, Object> inheritedAttributes = new LinkedHashMap<>();
        inheritedAttributes.put(AgUiContextKeys.THREAD_ID, threadId);
        inheritedAttributes.put(AgUiContextKeys.RUN_ID, runId);
        inheritedAttributes.put(AgUiContextKeys.STATE, input.state());
        inheritedAttributes.put(AgUiContextKeys.CONTEXT, input.context());

        AgUiEventMapper mapper = new AgUiEventMapper(threadId, runId);
        try (AutoCloseable abortRegistration = effectiveSignal.onAbort(() -> {
            session.abort(effectiveSignal.reason());
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveSignal.reason());
            }
        })) {
            return session.promptWithParentSignal(
                    userMessage,
                    effectiveRunOptions,
                    effectiveSignal,
                    inheritedAttributes,
                    agentEvent -> {
                        List<AgUiEvent> events = mapper.map(agentEvent);
                        for (AgUiEvent agUiEvent : events) {
                            sink.accept(agUiEvent);
                            if (emitInitialStateSnapshot && agUiEvent instanceof AgUiEvent.RunStarted) {
                                Map<String, Map<String, Object>> projected = session.projectedState();
                                if (projected != null && !projected.isEmpty()) {
                                    Map<String, Object> snapshot = new LinkedHashMap<>(projected);
                                    sink.accept(new AgUiEvent.StateSnapshot(snapshot, agUiEvent.timestamp(), Map.of()));
                                }
                            }
                        }
                    });
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed during AG-UI run execution", ex);
        } finally {
            activeSessions.remove(threadId, session);
        }
    }

    /**
     * Returns {@code true} when {@code threadId} currently has an active run in progress.
     */
    public boolean isRunning(String threadId) {
        return threadId != null && !threadId.isBlank() && activeSessions.containsKey(threadId);
    }

    /**
     * Sends a mid-run steering instruction to an active {@code threadId}.
     */
    public boolean steer(String threadId, String instruction) {
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            return false;
        }
        AgentSession session = activeSessions.get(threadId);
        if (session == null) {
            return false;
        }
        session.steer(instruction);
        return true;
    }

    /**
     * Sends a mid-run steering instruction to an active {@code threadId} after verifying
     * {@code principal} is permitted by {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean steer(String threadId, String instruction, Principal principal) {
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            return false;
        }
        AgentSession session = activeSessions.get(threadId);
        if (session == null) {
            return false;
        }
        verifyControlAccess(threadId, session.principal(), principal);
        session.steer(instruction);
        return true;
    }

    /**
     * Cooperatively aborts an active {@code threadId}.
     */
    public boolean abort(String threadId, String reason) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        AgentSession session = activeSessions.get(threadId);
        if (session == null) {
            return false;
        }
        session.abort(reason);
        if (approvalBroker != null) {
            approvalBroker.cancelForSession(threadId, reason);
        }
        return true;
    }

    /**
     * Cooperatively aborts an active {@code threadId} after verifying {@code principal}
     * is permitted by {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean abort(String threadId, String reason, Principal principal) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        AgentSession session = activeSessions.get(threadId);
        if (session == null) {
            return false;
        }
        verifyControlAccess(threadId, session.principal(), principal);
        session.abort(reason);
        if (approvalBroker != null) {
            approvalBroker.cancelForSession(threadId, reason);
        }
        return true;
    }

    /**
     * Cooperatively aborts all active runs and cancels any pending HITL approvals (e.g. during graceful shutdown).
     */
    public int abortAll(String reason) {
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Server shutting down";
        int aborted = 0;
        for (Map.Entry<String, AgentSession> entry : activeSessions.entrySet()) {
            entry.getValue().abort(effectiveReason);
            aborted++;
        }
        if (approvalBroker != null) {
            approvalBroker.cancelAll(effectiveReason);
        }
        return aborted;
    }

    /**
     * Resolves a pending HITL approval request via the configured {@link AgUiApprovalBroker}.
     */
    public boolean approve(String approvalId, ApprovalDecision decision) {
        if (approvalBroker == null || approvalId == null || approvalId.isBlank() || decision == null) {
            return false;
        }
        return approvalBroker.resolve(approvalId, decision);
    }

    /**
     * Resolves a pending HITL approval request after verifying {@code principal} is permitted
     * to access the owning session under {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean approve(String approvalId, ApprovalDecision decision, Principal principal) {
        if (approvalBroker == null || approvalId == null || approvalId.isBlank() || decision == null) {
            return false;
        }
        Optional<String> sessionIdOpt = approvalBroker.sessionIdFor(approvalId);
        if (sessionIdOpt.isEmpty()) {
            return false;
        }
        String sessionId = sessionIdOpt.get();
        AgentSession active = activeSessions.get(sessionId);
        if (active != null) {
            verifyControlAccess(sessionId, active.principal(), principal);
        } else {
            Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
            if (header.isPresent() && !runtime.sessionAccessPolicy().permits(header.get(), principal)) {
                throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
            }
        }
        return approvalBroker.resolve(approvalId, decision);
    }

    private void verifyControlAccess(String sessionId, Principal owner, Principal caller) {
        if (!runtime.sessionAccessPolicy().permits(owner, caller)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
    }

    public static final class Builder {
        private final AgentRuntime runtime;
        private boolean emitInitialStateSnapshot = true;
        private Function<AgUiRunInput, Principal> principalResolver;
        private BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver;
        private AgUiApprovalBroker approvalBroker;

        private Builder(AgentRuntime runtime) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
        }

        public Builder emitInitialStateSnapshot(boolean emitInitialStateSnapshot) {
            this.emitInitialStateSnapshot = emitInitialStateSnapshot;
            return this;
        }

        public Builder principalResolver(Function<AgUiRunInput, Principal> principalResolver) {
            this.principalResolver = principalResolver;
            return this;
        }

        public Builder sessionResolver(BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver) {
            this.sessionResolver = sessionResolver;
            return this;
        }

        public Builder approvalBroker(AgUiApprovalBroker approvalBroker) {
            this.approvalBroker = approvalBroker;
            return this;
        }

        public AgUiRunner build() {
            return new AgUiRunner(this);
        }
    }
}
