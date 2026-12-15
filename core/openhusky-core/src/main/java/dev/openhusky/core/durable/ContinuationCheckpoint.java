package dev.openhusky.core.durable;

import dev.openhusky.core.runtime.RunTerminationReason;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable persisted continuation state for a durable turn (RFC-028 §5.1).
 */
public record ContinuationCheckpoint(
        ContinuationPhase phase,
        int turnIndex,
        int totalSteps,
        int stepInTurn,
        boolean activeStepInProgress,
        int handoffCount,
        String activeProfileId,
        String effectiveModelId,
        String effectiveProviderId,
        String lastCommittedEntryId,
        String activeAssistantEntryId,
        String activeApprovalId,
        String unknownToolCallId,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        double totalCostUsd,
        Instant deadlineAt,
        GuardrailDecision guardrailDecision,
        RunTerminationReason pendingTerminationReason,
        String pendingFinalOutputText,
        String pendingErrorCode,
        String pendingErrorMessage,
        String activeHandoffTargetProfileId,
        int cleanupAttempts,
        List<String> blockedCommandIds
) {
    public ContinuationCheckpoint {
        phase = Objects.requireNonNull(phase, "phase");
        blockedCommandIds = List.copyOf(blockedCommandIds);
        if (turnIndex <= 0) {
            turnIndex = 1;
        }
        if (totalSteps < 0) {
            totalSteps = 0;
        }
        if (stepInTurn < 0) {
            stepInTurn = 0;
        }
        if (handoffCount < 0) {
            handoffCount = 0;
        }
        guardrailDecision = guardrailDecision == null ? GuardrailDecision.NONE : guardrailDecision;
        if (cleanupAttempts < 0) {
            cleanupAttempts = 0;
        }
    }

    public ContinuationCheckpoint(
            ContinuationPhase phase,
            int turnIndex,
            int totalSteps,
            int stepInTurn,
            boolean activeStepInProgress,
            int handoffCount,
            String activeProfileId,
            String effectiveModelId,
            String effectiveProviderId,
            String lastCommittedEntryId,
            String activeAssistantEntryId,
            String activeApprovalId,
            String unknownToolCallId,
            long inputTokens,
            long outputTokens,
            long totalTokens,
            double totalCostUsd,
            Instant deadlineAt,
            GuardrailDecision guardrailDecision,
            RunTerminationReason pendingTerminationReason,
            String pendingFinalOutputText,
            String pendingErrorCode,
            String pendingErrorMessage,
            String activeHandoffTargetProfileId
    ) {
        this(phase, turnIndex, totalSteps, stepInTurn, activeStepInProgress, handoffCount,
                activeProfileId, effectiveModelId, effectiveProviderId,
                lastCommittedEntryId, activeAssistantEntryId, activeApprovalId, unknownToolCallId,
                inputTokens, outputTokens, totalTokens, totalCostUsd, deadlineAt,
                guardrailDecision, pendingTerminationReason, pendingFinalOutputText,
                pendingErrorCode, pendingErrorMessage, activeHandoffTargetProfileId, 0);
    }

    public ContinuationCheckpoint(
            ContinuationPhase phase,
            int turnIndex,
            int totalSteps,
            int stepInTurn,
            boolean activeStepInProgress,
            int handoffCount,
            String activeProfileId,
            String effectiveModelId,
            String effectiveProviderId,
            String lastCommittedEntryId,
            String activeAssistantEntryId,
            String activeApprovalId,
            String unknownToolCallId,
            long inputTokens,
            long outputTokens,
            long totalTokens,
            double totalCostUsd,
            Instant deadlineAt,
            GuardrailDecision guardrailDecision,
            RunTerminationReason pendingTerminationReason,
            String pendingFinalOutputText,
            String pendingErrorCode,
            String pendingErrorMessage,
            String activeHandoffTargetProfileId,
            int cleanupAttempts
    ) {
        this(phase, turnIndex, totalSteps, stepInTurn, activeStepInProgress, handoffCount,
                activeProfileId, effectiveModelId, effectiveProviderId,
                lastCommittedEntryId, activeAssistantEntryId, activeApprovalId, unknownToolCallId,
                inputTokens, outputTokens, totalTokens, totalCostUsd, deadlineAt,
                guardrailDecision, pendingTerminationReason, pendingFinalOutputText,
                pendingErrorCode, pendingErrorMessage, activeHandoffTargetProfileId, cleanupAttempts, List.of());
    }

    public static ContinuationCheckpoint initial(String profileId, String modelId, String providerId) {
        return new ContinuationCheckpoint(
                ContinuationPhase.PROCESS_INPUT_PENDING,
                1,
                0,
                0,
                false,
                0,
                profileId,
                modelId,
                providerId,
                null,
                null,
                null,
                null,
                0L,
                0L,
                0L,
                0.0d,
                null,
                GuardrailDecision.NONE,
                null,
                null,
                null,
                null,
                null,
                0
        );
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static final class Builder {
        private ContinuationPhase phase;
        private int turnIndex;
        private int totalSteps;
        private int stepInTurn;
        private boolean activeStepInProgress;
        private int handoffCount;
        private String activeProfileId;
        private String effectiveModelId;
        private String effectiveProviderId;
        private String lastCommittedEntryId;
        private String activeAssistantEntryId;
        private String activeApprovalId;
        private String unknownToolCallId;
        private long inputTokens;
        private long outputTokens;
        private long totalTokens;
        private double totalCostUsd;
        private Instant deadlineAt;
        private GuardrailDecision guardrailDecision;
        private RunTerminationReason pendingTerminationReason;
        private String pendingFinalOutputText;
        private String pendingErrorCode;
        private String pendingErrorMessage;
        private String activeHandoffTargetProfileId;
        private int cleanupAttempts;
        private List<String> blockedCommandIds;

        private Builder(ContinuationCheckpoint src) {
            this.phase = src.phase;
            this.turnIndex = src.turnIndex;
            this.totalSteps = src.totalSteps;
            this.stepInTurn = src.stepInTurn;
            this.activeStepInProgress = src.activeStepInProgress;
            this.handoffCount = src.handoffCount;
            this.activeProfileId = src.activeProfileId;
            this.effectiveModelId = src.effectiveModelId;
            this.effectiveProviderId = src.effectiveProviderId;
            this.lastCommittedEntryId = src.lastCommittedEntryId;
            this.activeAssistantEntryId = src.activeAssistantEntryId;
            this.activeApprovalId = src.activeApprovalId;
            this.unknownToolCallId = src.unknownToolCallId;
            this.inputTokens = src.inputTokens;
            this.outputTokens = src.outputTokens;
            this.totalTokens = src.totalTokens;
            this.totalCostUsd = src.totalCostUsd;
            this.deadlineAt = src.deadlineAt;
            this.guardrailDecision = src.guardrailDecision;
            this.pendingTerminationReason = src.pendingTerminationReason;
            this.pendingFinalOutputText = src.pendingFinalOutputText;
            this.pendingErrorCode = src.pendingErrorCode;
            this.pendingErrorMessage = src.pendingErrorMessage;
            this.activeHandoffTargetProfileId = src.activeHandoffTargetProfileId;
            this.cleanupAttempts = src.cleanupAttempts;
            this.blockedCommandIds = src.blockedCommandIds;
        }

        public Builder phase(ContinuationPhase phase) { this.phase = phase; return this; }
        public Builder turnIndex(int turnIndex) { this.turnIndex = turnIndex; return this; }
        public Builder totalSteps(int totalSteps) { this.totalSteps = totalSteps; return this; }
        public Builder stepInTurn(int stepInTurn) { this.stepInTurn = stepInTurn; return this; }
        public Builder activeStepInProgress(boolean activeStepInProgress) { this.activeStepInProgress = activeStepInProgress; return this; }
        public Builder handoffCount(int handoffCount) { this.handoffCount = handoffCount; return this; }
        public Builder activeProfileId(String activeProfileId) { this.activeProfileId = activeProfileId; return this; }
        public Builder effectiveModelId(String effectiveModelId) { this.effectiveModelId = effectiveModelId; return this; }
        public Builder effectiveProviderId(String effectiveProviderId) { this.effectiveProviderId = effectiveProviderId; return this; }
        public Builder lastCommittedEntryId(String lastCommittedEntryId) { this.lastCommittedEntryId = lastCommittedEntryId; return this; }
        public Builder activeAssistantEntryId(String activeAssistantEntryId) { this.activeAssistantEntryId = activeAssistantEntryId; return this; }
        public Builder activeApprovalId(String activeApprovalId) { this.activeApprovalId = activeApprovalId; return this; }
        public Builder unknownToolCallId(String unknownToolCallId) { this.unknownToolCallId = unknownToolCallId; return this; }
        public Builder inputTokens(long inputTokens) { this.inputTokens = inputTokens; return this; }
        public Builder outputTokens(long outputTokens) { this.outputTokens = outputTokens; return this; }
        public Builder totalTokens(long totalTokens) { this.totalTokens = totalTokens; return this; }
        public Builder totalCostUsd(double totalCostUsd) { this.totalCostUsd = totalCostUsd; return this; }
        public Builder deadlineAt(Instant deadlineAt) { this.deadlineAt = deadlineAt; return this; }
        public Builder guardrailDecision(GuardrailDecision guardrailDecision) { this.guardrailDecision = guardrailDecision; return this; }
        public Builder pendingTerminationReason(RunTerminationReason pendingTerminationReason) { this.pendingTerminationReason = pendingTerminationReason; return this; }
        public Builder pendingFinalOutputText(String pendingFinalOutputText) { this.pendingFinalOutputText = pendingFinalOutputText; return this; }
        public Builder pendingErrorCode(String pendingErrorCode) { this.pendingErrorCode = pendingErrorCode; return this; }
        public Builder pendingErrorMessage(String pendingErrorMessage) { this.pendingErrorMessage = pendingErrorMessage; return this; }
        public Builder activeHandoffTargetProfileId(String activeHandoffTargetProfileId) { this.activeHandoffTargetProfileId = activeHandoffTargetProfileId; return this; }
        public Builder cleanupAttempts(int cleanupAttempts) { this.cleanupAttempts = cleanupAttempts; return this; }

        public Builder blockedCommandIds(List<String> ids) { this.blockedCommandIds = ids; return this; }

        public ContinuationCheckpoint build() {
            return new ContinuationCheckpoint(
                    phase, turnIndex, totalSteps, stepInTurn, activeStepInProgress, handoffCount,
                    activeProfileId, effectiveModelId, effectiveProviderId,
                    lastCommittedEntryId, activeAssistantEntryId, activeApprovalId, unknownToolCallId,
                    inputTokens, outputTokens, totalTokens, totalCostUsd, deadlineAt,
                    guardrailDecision, pendingTerminationReason, pendingFinalOutputText,
                    pendingErrorCode, pendingErrorMessage, activeHandoffTargetProfileId, cleanupAttempts, blockedCommandIds
            );
        }
    }
}
