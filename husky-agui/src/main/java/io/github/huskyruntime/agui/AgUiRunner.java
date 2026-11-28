package io.github.huskyruntime.agui;

import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.Principal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
                : AgUiRunner::defaultPrincipalResolver;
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
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(sink, "sink");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        Message.UserMessage userMessage = input.extractLatestUserMessage()
                .orElseThrow(() -> new IllegalArgumentException("AgUiRunInput must contain a user message"));
        String threadId = input.effectiveThreadId();
        String runId = input.effectiveRunId();

        Principal principal = principalResolver.apply(input);
        if (principal == null) {
            principal = Principal.anonymous();
        }

        AgentSession session = Objects.requireNonNull(
                sessionResolver.apply(input, principal),
                "sessionResolver returned null session");
        if (activeSessions.putIfAbsent(threadId, session) != null) {
            throw new IllegalStateException("Thread '" + threadId + "' already has an active run");
        }

        AgUiEventMapper mapper = new AgUiEventMapper(threadId, runId);
        try (AutoCloseable abortRegistration = effectiveSignal.onAbort(() -> {
            session.abort(effectiveSignal.reason());
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveSignal.reason());
            }
        })) {
            return session.promptWithParentSignal(userMessage, effectiveSignal, Map.of(), agentEvent -> {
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
     * Resolves a pending HITL approval request via the configured {@link AgUiApprovalBroker}.
     */
    public boolean approve(String approvalId, ApprovalDecision decision) {
        if (approvalBroker == null || approvalId == null || approvalId.isBlank() || decision == null) {
            return false;
        }
        return approvalBroker.resolve(approvalId, decision);
    }

    private static Principal defaultPrincipalResolver(AgUiRunInput input) {
        Object principalId = input.forwardedProps().get("principalId");
        if (principalId instanceof String id && !id.isBlank()) {
            Object tenantIdObj = input.forwardedProps().get("tenantId");
            String tenantId = (tenantIdObj instanceof String t && !t.isBlank()) ? t : "default";
            return new Principal(id, tenantId, Map.of());
        }
        return Principal.anonymous();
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
