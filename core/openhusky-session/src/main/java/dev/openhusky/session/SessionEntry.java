package dev.openhusky.session;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable append-only session tree node.
 * Every entry points to its {@code parentId}, enabling non-destructive compaction, fork, and rewind.
 */
public sealed interface SessionEntry permits
        SessionEntry.MessageEntry,
        SessionEntry.CompactionEntry,
        SessionEntry.StatePatchEntry,
        SessionEntry.ModelChangeEntry,
        SessionEntry.ProfileChangeEntry,
        SessionEntry.SessionInfoEntry,
        SessionEntry.CustomEntry,
        SessionEntry.ApprovalGrantEntry,
        SessionEntry.PendingApprovalEntry {

    String id();

    String parentId();

    Instant timestamp();

    private static Map<String, Object> unmodifiableMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    private static Map<String, String> unmodifiableStringMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    private static Map<String, Map<String, Object>> unmodifiableNestedMap(Map<String, Map<String, Object>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), unmodifiableMap(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    record MessageEntry(
            String id,
            String parentId,
            Instant timestamp,
            Message message
    ) implements SessionEntry {
        public MessageEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            message = Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Non-destructive compaction anchor: historical entries before {@code firstKeptEntryId} remain intact
     * for audit/replay/fork, while {@link SessionProjector} starts model history from this summary.
     *
     * <p>{@code baseSnapshot} is strictly required and captures the exact folded non-message branch state
     * strictly before {@code firstKeptEntryId} (or strictly before this compaction entry when
     * {@code firstKeptEntryId} is null or absent), making every active window self-contained.</p>
     */
    record CompactionEntry(
            String id,
            String parentId,
            Instant timestamp,
            String summary,
            String firstKeptEntryId,
            int tokensBefore,
            Map<String, Object> metadata,
            BranchSnapshot baseSnapshot
    ) implements SessionEntry {
        public CompactionEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            summary = Objects.requireNonNull(summary, "summary");
            metadata = unmodifiableMap(metadata);
            baseSnapshot = Objects.requireNonNull(baseSnapshot, "baseSnapshot");
        }
    }

    /**
     * Durable shared domain/UI state patch (aligned with AG-UI STATE_DELTA, e.g. shopping cart updates).
     * A {@code null} value for a key deletes that key during state folding.
     *
     * <p>Optional execution provenance ({@code turnId}, {@code invocationId}, {@code executionIncarnation})
     * tags state patches committed by a durable turn tool execution for unambiguous recovery and audit (RFC-028).</p>
     */
    record StatePatchEntry(
            String id,
            String parentId,
            Instant timestamp,
            String namespace,
            Map<String, Object> patch,
            String turnId,
            String invocationId,
            String executionIncarnation
    ) implements SessionEntry {
        public StatePatchEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            namespace = (namespace == null || namespace.isBlank()) ? "default" : namespace;
            patch = unmodifiableMap(patch);
            turnId = (turnId == null || turnId.isBlank()) ? null : turnId.trim();
            invocationId = (invocationId == null || invocationId.isBlank()) ? null : invocationId.trim();
            executionIncarnation = (executionIncarnation == null || executionIncarnation.isBlank())
                    ? null : executionIncarnation.trim();
        }

        public StatePatchEntry(
                String id,
                String parentId,
                Instant timestamp,
                String namespace,
                Map<String, Object> patch,
                String turnId,
                String invocationId
        ) {
            this(id, parentId, timestamp, namespace, patch, turnId, invocationId, null);
        }

        public StatePatchEntry(
                String id,
                String parentId,
                Instant timestamp,
                String namespace,
                Map<String, Object> patch
        ) {
            this(id, parentId, timestamp, namespace, patch, null, null, null);
        }
    }

    /**
     * Records an active model or reasoning effort change on the branch so restarts restore it cleanly.
     */
    record ModelChangeEntry(
            String id,
            String parentId,
            Instant timestamp,
            String providerId,
            String modelId,
            String reasoningEffort
    ) implements SessionEntry {
        public ModelChangeEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            modelId = Objects.requireNonNull(modelId, "modelId");
        }
    }

    /**
     * Records an active {@code AgentProfile} transition on the session branch so restarts,
     * branch rewinds, and multi-Pod HITL resumes restore the exact active persona.
     *
     * <p>{@code profileId} is non-blank for transfers to a named profile, or {@code null}
     * strictly when explicitly resetting back to the runtime's unnamed root configuration
     * (e.g., when a non-sticky profile expires on the next user turn and no
     * {@code defaultProfileId} is configured).</p>
     */
    record ProfileChangeEntry(
            String id,
            String parentId,
            Instant timestamp,
            String profileId,
            String previousProfileId,
            String reason,
            boolean sticky
    ) implements SessionEntry {
        public ProfileChangeEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            profileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
            previousProfileId = (previousProfileId == null || previousProfileId.isBlank())
                    ? null : previousProfileId.trim();
            reason = (reason == null || reason.isBlank()) ? null : reason;
        }
    }

    /**
     * Append-only update to session display title and metadata (latest entry on branch wins).
     */
    record SessionInfoEntry(
            String id,
            String parentId,
            Instant timestamp,
            String title,
            Map<String, Object> metadata
    ) implements SessionEntry {
        public SessionInfoEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            metadata = unmodifiableMap(metadata);
        }
    }

    /**
     * Extension/plugin entry or branch summary. When {@code modelVisible == true},
     * {@link SessionProjector} projects it into a {@link Message.UserMessage} in the model context.
     */
    record CustomEntry(
            String id,
            String parentId,
            Instant timestamp,
            String type,
            Map<String, Object> payload,
            boolean modelVisible
    ) implements SessionEntry {
        public CustomEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            type = Objects.requireNonNull(type, "type");
            payload = unmodifiableMap(payload);
        }

        public CustomEntry(
                String id,
                String parentId,
                Instant timestamp,
                String type,
                Map<String, Object> payload
        ) {
            this(id, parentId, timestamp, type, payload, false);
        }
    }

    /**
     * Durable session-scoped approval grant persisted when a user chooses {@code APPROVE_SESSION}
     * (or clears prior grants on policy switch when {@code cleared == true}).
     */
    record ApprovalGrantEntry(
            String id,
            String parentId,
            Instant timestamp,
            String toolName,
            String policyFingerprint,
            boolean cleared
    ) implements SessionEntry {
        public ApprovalGrantEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            policyFingerprint = policyFingerprint == null ? "" : policyFingerprint;
            if (!cleared && (toolName == null || toolName.isBlank())) {
                throw new IllegalArgumentException("toolName must not be blank when cleared is false");
            }
        }
    }

    /**
     * Durable checkpoint for Archetype B suspended HITL tool approvals.
     *
     * <p><strong>Security invariant:</strong> MUST NEVER store API keys, bearer tokens,
     * {@code LlmClient} instances, or raw credentials. Only non-sensitive routing hints
     * ({@code modelId}, {@code providerId}, {@code policyFingerprint}) and tool-batch checkpoint
     * state are persisted.</p>
     */
    record PendingApprovalEntry(
            String id,
            String parentId,
            Instant timestamp,
            String approvalId,
            String runId,
            int turnIndex,
            int stepIndex,
            int stepInTurn,
            String status,
            String assistantMessageEntryId,
            String pendingToolCallId,
            String pendingToolName,
            String pendingToolArgumentsJson,
            String reason,
            List<ContentBlock.ToolCallBlock> remainingToolCalls,
            List<ContentBlock.ToolResultBlock> completedResults,
            Map<String, Map<String, Object>> completedToolDetails,
            Map<String, String> completedApprovalModifications,
            String modelId,
            String providerId,
            String policyFingerprint,
            Map<String, Object> metadata
    ) implements SessionEntry {

        public static final String STATUS_PENDING = "PENDING";
        public static final String STATUS_RESOLVED = "RESOLVED";
        public static final String STATUS_SUPERSEDED = "SUPERSEDED";
        public static final String STATUS_CANCELLED = "CANCELLED";

        public PendingApprovalEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            approvalId = Objects.requireNonNull(approvalId, "approvalId");
            stepInTurn = stepInTurn <= 0 ? ((turnIndex <= 1 && stepIndex > 0) ? stepIndex : 1) : stepInTurn;
            status = (status == null || status.isBlank()) ? STATUS_PENDING : status;
            pendingToolCallId = Objects.requireNonNull(pendingToolCallId, "pendingToolCallId");
            pendingToolName = Objects.requireNonNull(pendingToolName, "pendingToolName");
            remainingToolCalls = remainingToolCalls == null ? List.of() : List.copyOf(remainingToolCalls);
            completedResults = completedResults == null ? List.of() : List.copyOf(completedResults);
            completedToolDetails = unmodifiableNestedMap(completedToolDetails);
            completedApprovalModifications = unmodifiableStringMap(completedApprovalModifications);
            metadata = unmodifiableMap(metadata);
        }

        public PendingApprovalEntry(
                String id,
                String parentId,
                Instant timestamp,
                String approvalId,
                String runId,
                int turnIndex,
                int stepIndex,
                String status,
                String assistantMessageEntryId,
                String pendingToolCallId,
                String pendingToolName,
                String pendingToolArgumentsJson,
                String reason,
                List<ContentBlock.ToolCallBlock> remainingToolCalls,
                List<ContentBlock.ToolResultBlock> completedResults,
                Map<String, Map<String, Object>> completedToolDetails,
                Map<String, String> completedApprovalModifications,
                String modelId,
                String providerId,
                String policyFingerprint,
                Map<String, Object> metadata
        ) {
            this(
                    id,
                    parentId,
                    timestamp,
                    approvalId,
                    runId,
                    turnIndex,
                    stepIndex,
                    (turnIndex <= 1 && stepIndex > 0) ? stepIndex : 1,
                    status,
                    assistantMessageEntryId,
                    pendingToolCallId,
                    pendingToolName,
                    pendingToolArgumentsJson,
                    reason,
                    remainingToolCalls,
                    completedResults,
                    completedToolDetails,
                    completedApprovalModifications,
                    modelId,
                    providerId,
                    policyFingerprint,
                    metadata
            );
        }
    }
}
