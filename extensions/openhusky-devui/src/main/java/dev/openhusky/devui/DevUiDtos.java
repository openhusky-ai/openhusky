package dev.openhusky.devui;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable transport-agnostic JSON DTO records returned by {@link DevUiApiService} and {@link DevUiSessionInspector}.
 */
public final class DevUiDtos {

    private DevUiDtos() {}

    public record ProfileInfoDto(
            String id,
            String displayName,
            String description,
            boolean sticky,
            List<String> handoffTargets
    ) {
        public ProfileInfoDto {
            handoffTargets = handoffTargets == null ? List.of() : List.copyOf(handoffTargets);
        }
    }

    public record ToolInfoDto(
            String name,
            String description,
            boolean readOnly,
            String executionMode
    ) {}

    public record AgentInfoDto(
            String name,
            String modelId,
            String provider,
            int contextWindow,
            String approvalMode,
            String defaultProfileId,
            List<ProfileInfoDto> profiles,
            List<ToolInfoDto> tools
    ) {
        public AgentInfoDto {
            profiles = profiles == null ? List.of() : List.copyOf(profiles);
            tools = tools == null ? List.of() : List.copyOf(tools);
        }
    }

    public record MetaDto(
            String name,
            String version,
            String defaultAgent,
            boolean readOnly,
            Map<String, Boolean> capabilities,
            List<AgentInfoDto> agents
    ) {
        public MetaDto {
            capabilities = capabilities == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(capabilities));
            agents = agents == null ? List.of() : List.copyOf(agents);
        }
    }

    public record SessionSummaryDto(
            String sessionId,
            String title,
            String tenantId,
            String principalId,
            Instant createdAt,
            Instant updatedAt,
            int entryCount,
            String parentSessionId,
            String forkedFromEntryId
    ) {}

    public record WaterfallSpanDto(
            String id,
            String kind,
            String label,
            long startOffsetMs,
            long endOffsetMs,
            long durationMs,
            Long ttftMs,
            Long generationMs,
            String entryId,
            String modelId,
            String profileId,
            String stopReason,
            Integer sentRequestTokens,
            Map<String, Integer> usage,
            String toolCallId,
            String toolName,
            String argumentsJson,
            Boolean isError,
            Boolean approvalModified,
            Integer citationsCount,
            Map<String, Object> metadata
    ) {
        public WaterfallSpanDto {
            usage = usage == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(usage));
            metadata = metadata == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record StateFieldDiffDto(
            String key,
            String op,
            Object oldValue,
            Object newValue
    ) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record StatePatchDiffDto(
            String entryId,
            Instant timestamp,
            String namespace,
            Map<String, Object> patch,
            Map<String, Object> before,
            Map<String, Object> after,
            List<StateFieldDiffDto> diffs
    ) {
        public StatePatchDiffDto {
            patch = freezeMap(patch);
            before = freezeMap(before);
            after = freezeMap(after);
            diffs = diffs == null ? List.of() : List.copyOf(diffs);
        }
    }

    public record CompactionSummaryDto(
            String id,
            Instant timestamp,
            String summary,
            String firstKeptEntryId,
            int tokensBefore
    ) {}

    public record ContextEntrySummaryDto(
            String id,
            String entryType,
            Instant timestamp,
            String preview,
            boolean archived
    ) {}

    public record ContextInspectorDto(
            int contextTokensEstimate,
            int modelContextWindow,
            int activeWindowCount,
            int archivedCount,
            String latestCompactionEntryId,
            String firstKeptEntryId,
            List<CompactionSummaryDto> compactions,
            List<ContextEntrySummaryDto> entries
    ) {
        public ContextInspectorDto {
            compactions = compactions == null ? List.of() : List.copyOf(compactions);
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    public record BranchTreeNodeDto(
            String id,
            String parentId,
            String entryType,
            Instant timestamp,
            String label,
            boolean onActiveBranch,
            boolean isLeaf,
            boolean canRewind
    ) {}

    public record HandoffTimelineDto(
            String entryId,
            Instant timestamp,
            String previousProfileId,
            String profileId,
            String reason,
            boolean sticky
    ) {}

    public record PendingApprovalDto(
            String approvalId,
            String mode,
            String runId,
            String toolCallId,
            String toolName,
            String argumentsJson,
            String reason,
            boolean editableArguments
    ) {}

    public record SessionDetailDto(
            String agentName,
            String sessionId,
            String title,
            String modelId,
            String activeProfileId,
            String approvalMode,
            String currentLeafId,
            List<Map<String, Object>> messages,
            Map<String, Map<String, Object>> projectedState,
            boolean hasPlan,
            List<WaterfallSpanDto> traceWaterfall,
            List<StatePatchDiffDto> stateHistory,
            ContextInspectorDto contextInspector,
            List<BranchTreeNodeDto> branchTree,
            List<HandoffTimelineDto> handoffTimeline,
            List<PendingApprovalDto> pendingApprovals
    ) {
        public SessionDetailDto {
            messages = messages == null ? List.of() : List.copyOf(messages);
            projectedState = freezeNestedMap(projectedState);
            traceWaterfall = traceWaterfall == null ? List.of() : List.copyOf(traceWaterfall);
            stateHistory = stateHistory == null ? List.of() : List.copyOf(stateHistory);
            branchTree = branchTree == null ? List.of() : List.copyOf(branchTree);
            handoffTimeline = handoffTimeline == null ? List.of() : List.copyOf(handoffTimeline);
            pendingApprovals = pendingApprovals == null ? List.of() : List.copyOf(pendingApprovals);
        }
    }

    public record ExportPayload(
            String filename,
            String contentType,
            String content
    ) {
        public ExportPayload {
            Objects.requireNonNull(filename, "filename");
            Objects.requireNonNull(contentType, "contentType");
            Objects.requireNonNull(content, "content");
        }
    }

    static Map<String, Object> freezeMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    static Map<String, Map<String, Object>> freezeNestedMap(Map<String, Map<String, Object>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), freezeMap(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
