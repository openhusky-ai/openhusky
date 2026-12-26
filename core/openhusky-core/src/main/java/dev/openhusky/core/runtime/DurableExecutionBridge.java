package dev.openhusky.core.runtime;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.InteractionParkSpec;
import dev.openhusky.core.durable.InteractionRecord;
import dev.openhusky.core.durable.JournalEntry;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver.Stage;
import dev.openhusky.core.tool.Principal;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Narrow public execution bridge exposing the 11-phase durable continuation engine to
 * {@code dev.openhusky.core.durable.DurableTurnRuntime} (and external durable orchestrators such
 * as Temporal / MQ workers) while keeping {@link AgentLoop}, {@link ToolBatchExecutor},
 * {@link ToolInvocationRunner}, {@link BatchResultLedger}, {@link RunWindowState}, and
 * {@link ApprovalCheckpointRecovery} strictly package-private (RFC-028 §3.1, §3.3).
 */
public final class DurableExecutionBridge {

    private final AgentRuntime runtime;

    DurableExecutionBridge(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    /**
     * Legacy factory. Prefer {@link AgentRuntime#durableExecutionBridge()} for new integrations.
     * Both methods create a new bridge for the supplied runtime.
     */
    public static DurableExecutionBridge forRuntime(AgentRuntime runtime) {
        return new DurableExecutionBridge(runtime);
    }

    /**
     * Executes or resumes a single claimed durable turn under the caller's authoritative
     * {@link DurableOwnership} and session lease.
     */
    public ExecutionOutcome executeTurn(ExecutionRequest request) {
        Objects.requireNonNull(request, "request");
        return new DurableTurnHost(runtime).execute(request);
    }

    public boolean permitsInteraction(TurnRecord turn, Principal owner, RunOptions options,
                                      InteractionRecord row, JournalEntry entry, ApprovalStore approvals) {
        return permitsInteraction(turn, owner, options, row, entry, approvals, Stage.INTERACTION_DISPATCH);
    }

    public boolean permitsInteraction(TurnRecord turn, Principal owner, RunOptions options,
                                      InteractionRecord row, JournalEntry entry, ApprovalStore approvals, Stage stage) {
        return new DurableTurnHost(runtime).permitsInteraction(turn, owner, options, row, entry, approvals, stage);
    }

    /**
     * Per-claim execution parameters for {@link #executeTurn(ExecutionRequest)}.
     */
    public record ExecutionRequest(
            TurnRecord turn,
            DurableOwnership ownership,
            Principal principal,
            RunOptions runOptions,
            TurnStore turnStore,
            ToolExecutionJournal journal,
            ApprovalStore approvalStore,
            AbortSignal abortSignal,
            Supplier<AbortCause> abortCauseSupplier,
            BooleanSupplier yieldRequested,
            Supplier<Instant> nowSupplier,
            Consumer<AgentEvent> eventListener,
            Consumer<TurnRecord> onCheckpointUpdated,
            int maxCleanupAttempts,
            Consumer<InteractionRecord> onInteractionResolved,
            Supplier<RunOptions> cleanupOptions
    ) {
        public static final int DEFAULT_MAX_CLEANUP_ATTEMPTS = 3;

        public ExecutionRequest {
            turn = Objects.requireNonNull(turn, "turn");
            ownership = Objects.requireNonNull(ownership, "ownership");
            if (!turn.executionIncarnation().equals(ownership.executionIncarnation())) {
                throw new StaleTurnOwnershipException(turn.turnId(), ownership, "Turn incarnation changed: " + turn.turnId());
            }
            principal = principal != null ? principal : Principal.anonymous();
            runOptions = runOptions != null ? runOptions : RunOptions.empty();
            turnStore = Objects.requireNonNull(turnStore, "turnStore");
            journal = Objects.requireNonNull(journal, "journal");
            approvalStore = Objects.requireNonNull(approvalStore, "approvalStore");
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
            abortCauseSupplier = abortCauseSupplier != null ? abortCauseSupplier : () -> null;
            yieldRequested = yieldRequested != null ? yieldRequested : () -> false;
            nowSupplier = nowSupplier != null ? nowSupplier : () -> null;
            if (maxCleanupAttempts <= 0) {
                maxCleanupAttempts = DEFAULT_MAX_CLEANUP_ATTEMPTS;
            }
        }

        public ExecutionRequest(TurnRecord turn, DurableOwnership ownership, Principal principal,
                                RunOptions runOptions, TurnStore turnStore, ToolExecutionJournal journal,
                                ApprovalStore approvalStore, AbortSignal abortSignal, Supplier<AbortCause> abortCauseSupplier,
                                BooleanSupplier yieldRequested, Supplier<Instant> nowSupplier,
                                Consumer<AgentEvent> eventListener, Consumer<TurnRecord> onCheckpointUpdated,
                                int maxCleanupAttempts) {
            this(turn, ownership, principal, runOptions, turnStore, journal, approvalStore,
                    abortSignal, abortCauseSupplier, yieldRequested, nowSupplier,
                    eventListener, onCheckpointUpdated, maxCleanupAttempts, null, null);
        }

        public ExecutionRequest(
                TurnRecord turn,
                DurableOwnership ownership,
                Principal principal,
                RunOptions runOptions,
                TurnStore turnStore,
                ToolExecutionJournal journal,
                ApprovalStore approvalStore,
                AbortSignal abortSignal,
                Supplier<AbortCause> abortCauseSupplier,
                BooleanSupplier yieldRequested,
                Supplier<Instant> nowSupplier,
                Consumer<AgentEvent> eventListener,
                Consumer<TurnRecord> onCheckpointUpdated
        ) {
            this(turn, ownership, principal, runOptions, turnStore, journal, approvalStore,
                    abortSignal, abortCauseSupplier, yieldRequested, nowSupplier,
                    eventListener, onCheckpointUpdated, DEFAULT_MAX_CLEANUP_ATTEMPTS);
        }
    }

    public enum OutcomeKind {
        COMPLETED,
        SUSPENDED_WAITING_APPROVAL,
        SUSPENDED_WAITING_INTERACTION,
        SUSPENDED_UNKNOWN_EFFECT,
        YIELDED,
        CANCELLED,
        FAILED_PERMANENT,
        FAILED_TRANSIENT,
        SESSION_QUARANTINED,
        LEASE_LOST,
        FORCED_SHUTDOWN
    }

    /**
     * Result of a single worker execution attempt on a durable turn, telling the caller how to
     * finalize, suspend, yield, retry, or halt without terminal writes.
     */
    public record ExecutionOutcome(
            OutcomeKind kind,
            ContinuationCheckpoint checkpoint,
            RunTerminationReason terminationReason,
            String finalOutputText,
            PendingApprovalInfo pendingApproval,
            UnknownEffectInfo unknownEffect,
            String errorCode,
            String errorMessage,
            Duration retryAfter,
            String quarantineReason,
            InteractionParkSpec pendingInteraction
    ) {
        public ExecutionOutcome {
            kind = Objects.requireNonNull(kind, "kind");
        }

        public ExecutionOutcome(
                OutcomeKind kind,
                ContinuationCheckpoint checkpoint,
                RunTerminationReason terminationReason,
                String finalOutputText,
                PendingApprovalInfo pendingApproval,
                UnknownEffectInfo unknownEffect,
                String errorCode,
                String errorMessage,
                Duration retryAfter,
                String quarantineReason
        ) {
            this(kind, checkpoint, terminationReason, finalOutputText, pendingApproval,
                    unknownEffect, errorCode, errorMessage, retryAfter, quarantineReason, null);
        }

        public static ExecutionOutcome completed(
                ContinuationCheckpoint checkpoint,
                RunTerminationReason terminationReason,
                String finalOutputText
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.COMPLETED, checkpoint, terminationReason, finalOutputText,
                    null, null, null, null, null, null, null);
        }

        public static ExecutionOutcome suspendedApproval(
                ContinuationCheckpoint checkpoint,
                PendingApprovalInfo pendingApproval
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.SUSPENDED_WAITING_APPROVAL, checkpoint,
                    RunTerminationReason.SUSPENDED_WAITING_APPROVAL, null,
                    pendingApproval, null, null, null, null, null, null);
        }

        public static ExecutionOutcome suspendedInteraction(
                ContinuationCheckpoint checkpoint,
                InteractionParkSpec pendingInteraction
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.SUSPENDED_WAITING_INTERACTION, checkpoint,
                    RunTerminationReason.SUSPENDED_WAITING_APPROVAL, null,
                    null, null, null, null, null, null, pendingInteraction);
        }

        public static ExecutionOutcome suspendedUnknownEffect(
                ContinuationCheckpoint checkpoint,
                UnknownEffectInfo unknownEffect
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.SUSPENDED_UNKNOWN_EFFECT, checkpoint, null, null,
                    null, unknownEffect, null, null, null, null, null);
        }

        public static ExecutionOutcome yielded(ContinuationCheckpoint checkpoint) {
            return new ExecutionOutcome(
                    OutcomeKind.YIELDED, checkpoint, RunTerminationReason.ABORTED, null,
                    null, null, null, null, null, null);
        }

        public static ExecutionOutcome cancelled(ContinuationCheckpoint checkpoint, String cancelReason) {
            return new ExecutionOutcome(
                    OutcomeKind.CANCELLED, checkpoint, RunTerminationReason.ABORTED, null,
                    null, null, null, cancelReason, null, null);
        }

        public static ExecutionOutcome failedPermanent(
                ContinuationCheckpoint checkpoint,
                String errorCode,
                String errorMessage
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.FAILED_PERMANENT, checkpoint, RunTerminationReason.ERROR, null,
                    null, null, errorCode, errorMessage, null, null);
        }

        public static ExecutionOutcome failedTransient(
                ContinuationCheckpoint checkpoint,
                String errorCode,
                String errorMessage,
                Duration retryAfter
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.FAILED_TRANSIENT, checkpoint, RunTerminationReason.ERROR, null,
                    null, null, errorCode, errorMessage, retryAfter, null);
        }

        public static ExecutionOutcome sessionQuarantined(
                ContinuationCheckpoint checkpoint,
                String quarantineReason,
                String errorCode,
                String errorMessage
        ) {
            return new ExecutionOutcome(
                    OutcomeKind.SESSION_QUARANTINED, checkpoint, RunTerminationReason.ERROR, null,
                    null, null, errorCode, errorMessage, null, quarantineReason);
        }

        public static ExecutionOutcome leaseLost(String reason) {
            return new ExecutionOutcome(
                    OutcomeKind.LEASE_LOST, null, RunTerminationReason.ABORTED, null,
                    null, null, "LEASE_LOST", reason, null, null);
        }

        public static ExecutionOutcome forcedShutdown(String reason) {
            return new ExecutionOutcome(
                    OutcomeKind.FORCED_SHUTDOWN, null, RunTerminationReason.ABORTED, null,
                    null, null, "FORCED_SHUTDOWN", reason, null, null);
        }
    }
}
