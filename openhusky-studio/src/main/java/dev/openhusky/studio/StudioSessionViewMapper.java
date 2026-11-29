package dev.openhusky.studio;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Stateless read-side mapper and projector for Studio sessions: converts {@link SessionEntry}
 * branches and {@link SessionProjection}s into UI-ready summary/detail DTOs, branch token stats,
 * and encoded entry payloads.
 */
final class StudioSessionViewMapper {

    private record BranchStats(int messageCount, TokenUsage usage, int contextTokens) {}

    private final SessionStore store;
    private final StudioProfiles profiles;
    private final StudioModelRegistry modelRegistry;
    private final Predicate<String> isRunning;

    StudioSessionViewMapper(
            SessionStore store,
            StudioProfiles profiles,
            StudioModelRegistry modelRegistry,
            Predicate<String> isRunning
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.profiles = Objects.requireNonNull(profiles, "profiles");
        this.modelRegistry = Objects.requireNonNull(modelRegistry, "modelRegistry");
        this.isRunning = Objects.requireNonNull(isRunning, "isRunning");
    }

    StudioSessionManager.SessionSummaryDto toSummaryDto(
            SessionSummary summary,
            StudioSessionManager.ManagedSession managed
    ) {
        List<SessionEntry> branch = store.getActiveBranch(summary.id());
        Optional<SessionHeader> headerOpt = store.getHeader(summary.id());

        String profileId = managed != null
                ? managed.profileId
                : headerOpt.map(StudioSessionViewMapper::extractProfileId).orElse(resolveProfileId(summary.agentId()));
        StudioProfiles.ProfileDescriptor profile = profiles.find(profileId)
                .orElseGet(() -> profiles.require(StudioProfiles.CODING_OPS));

        SessionProjection projection = SessionProjector.project(branch);
        String modelId = managed != null ? managed.modelId : resolveModelFromProjection(projection).spec().id();
        ReasoningEffort effort = managed != null ? managed.reasoningEffort : resolveEffortFromProjection(projection);
        StudioPermissionMode permMode = managed != null
                ? managed.permissionMode
                : resolvePermissionFromBranch(branch, profile.defaultPermissionMode());

        String title = (summary.title() != null && !summary.title().isBlank())
                ? summary.title()
                : projection.title();

        return buildSummaryDto(
                summary.id(),
                title,
                profile.id(),
                modelId,
                effort,
                permMode,
                managed,
                summary.entryCount(),
                branch,
                summary.parentSessionId(),
                headerOpt.map(SessionHeader::parentEntryId).orElse(null),
                summary.leafEntryId(),
                summary.createdAt(),
                summary.updatedAt()
        );
    }

    StudioSessionManager.SessionSummaryDto toSummaryDto(
            SessionHeader header,
            StudioSessionManager.ManagedSession managed
    ) {
        List<SessionEntry> branch = store.getActiveBranch(header.id());
        List<SessionEntry> allEntries = store.getAllEntries(header.id());
        SessionProjection projection = SessionProjector.project(branch);
        Instant updatedAt = branch.isEmpty() ? header.createdAt() : branch.getLast().timestamp();
        String leaf = store.currentLeafId(header.id()).orElse(null);

        return buildSummaryDto(
                header.id(),
                projection.title(),
                managed.profileId,
                managed.modelId,
                managed.reasoningEffort,
                managed.permissionMode,
                managed,
                allEntries.size(),
                branch,
                header.parentSessionId(),
                header.parentEntryId(),
                leaf,
                header.createdAt(),
                updatedAt
        );
    }

    StudioSessionManager.SessionDetailDto toDetailDto(
            SessionHeader header,
            List<SessionEntry> branch,
            StudioSessionManager.ManagedSession managed
    ) {
        SessionProjection projection = SessionProjector.project(branch);
        List<SessionEntry> allEntries = store.getAllEntries(header.id());
        Instant updatedAt = branch.isEmpty() ? header.createdAt() : branch.getLast().timestamp();
        String leaf = store.currentLeafId(header.id()).orElse(null);
        List<StudioSessionManager.PendingApprovalDto> approvals = managed == null
                ? List.of()
                : List.copyOf(managed.pendingApprovals.values());
        String status = resolveStatus(header.id(), approvals);
        BranchStats stats = computeBranchStats(branch);

        List<Map<String, Object>> encodedEntries = new ArrayList<>(branch.size());
        for (SessionEntry entry : branch) {
            encodedEntries.add(encodeEntryForUi(entry));
        }

        return new StudioSessionManager.SessionDetailDto(
                header.id(),
                projection.title(),
                managed.profileId,
                managed.modelId,
                managed.reasoningEffort.name(),
                managed.permissionMode.id(),
                status,
                approvals,
                allEntries.size(),
                stats.messageCount(),
                header.parentSessionId(),
                header.parentEntryId(),
                leaf,
                header.createdAt().toString(),
                updatedAt.toString(),
                StudioSessionManager.UsageDto.from(stats.usage()),
                stats.contextTokens(),
                encodedEntries,
                projection.state()
        );
    }

    private StudioSessionManager.SessionSummaryDto buildSummaryDto(
            String id,
            String title,
            String profileId,
            String modelId,
            ReasoningEffort effort,
            StudioPermissionMode permMode,
            StudioSessionManager.ManagedSession managed,
            int entryCount,
            List<SessionEntry> branch,
            String parentSessionId,
            String parentEntryId,
            String leafEntryId,
            Instant createdAt,
            Instant updatedAt
    ) {
        List<StudioSessionManager.PendingApprovalDto> approvals = managed == null
                ? List.of()
                : List.copyOf(managed.pendingApprovals.values());
        String status = resolveStatus(id, approvals);
        BranchStats stats = computeBranchStats(branch);

        return new StudioSessionManager.SessionSummaryDto(
                id,
                title,
                profileId,
                modelId,
                effort.name(),
                permMode.id(),
                status,
                approvals,
                entryCount,
                stats.messageCount(),
                parentSessionId,
                parentEntryId,
                leafEntryId,
                createdAt != null ? createdAt.toString() : null,
                updatedAt != null ? updatedAt.toString() : null,
                StudioSessionManager.UsageDto.from(stats.usage()),
                stats.contextTokens()
        );
    }

    private String resolveStatus(String sessionId, List<StudioSessionManager.PendingApprovalDto> approvals) {
        if (!isRunning.test(sessionId)) {
            return "IDLE";
        }
        return approvals.isEmpty() ? "RUNNING" : "WAITING_APPROVAL";
    }

    StudioModelRegistry.RegisteredModel resolveModelFromProjection(SessionProjection projection) {
        if (projection.activeModel() != null) {
            Optional<StudioModelRegistry.RegisteredModel> found = modelRegistry.find(projection.activeModel().modelId());
            if (found.isPresent()) {
                return found.get();
            }
        }
        return modelRegistry.defaultModel();
    }

    static ReasoningEffort resolveEffortFromProjection(SessionProjection projection) {
        if (projection.activeModel() != null) {
            return parseEffort(projection.activeModel().reasoningEffort(), ReasoningEffort.NONE);
        }
        return ReasoningEffort.NONE;
    }

    static StudioPermissionMode resolvePermissionFromBranch(
            List<SessionEntry> branch,
            StudioPermissionMode fallback
    ) {
        StudioPermissionMode resolved = fallback;
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.CustomEntry ce
                    && StudioSessionManager.CUSTOM_PERMISSION_TYPE.equals(ce.type())) {
                Object modeObj = ce.payload().get("mode");
                if (modeObj instanceof String raw) {
                    try {
                        resolved = StudioPermissionMode.fromId(raw);
                    } catch (IllegalArgumentException ignored) {
                        // Ignore unknown stored mode
                    }
                }
            }
        }
        return resolved;
    }

    static BranchStats computeBranchStats(List<SessionEntry> branch) {
        int msgCount = 0;
        TokenUsage total = TokenUsage.ZERO;
        int lastCompactionIdx = -1;
        for (int i = 0; i < branch.size(); i++) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.CompactionEntry) {
                lastCompactionIdx = i;
            } else if (entry instanceof SessionEntry.MessageEntry me) {
                msgCount++;
                if (me.message() instanceof Message.AssistantMessage am && am.usage() != null) {
                    total = total.plus(am.usage());
                }
            }
        }

        // Current context window occupancy: use the latest provider-reported AssistantMessage usage
        // after the last CompactionEntry (+ estimated tokens of any subsequent trailing messages),
        // or fall back to projected active-window estimate immediately after compaction.
        int lastReportedIdx = -1;
        int lastReportedTokens = 0;
        for (int i = lastCompactionIdx + 1; i < branch.size(); i++) {
            if (branch.get(i) instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.AssistantMessage am
                    && am.usage() != null
                    && am.usage().totalTokens() > 0) {
                lastReportedIdx = i;
                lastReportedTokens = am.usage().totalTokens();
            }
        }

        int contextTokens;
        if (lastReportedIdx >= 0) {
            List<Message> trailing = new ArrayList<>();
            for (int i = lastReportedIdx + 1; i < branch.size(); i++) {
                if (branch.get(i) instanceof SessionEntry.MessageEntry me) {
                    trailing.add(me.message());
                }
            }
            contextTokens = lastReportedTokens + ContextPipeline.estimateTokens(trailing);
        } else {
            List<Message> projected = SessionProjector.project(branch).messages();
            contextTokens = ContextPipeline.estimateTokens(projected);
        }

        return new BranchStats(msgCount, total, contextTokens);
    }

    static Map<String, Object> encodeEntryForUi(SessionEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entry.id());
        map.put("parentId", entry.parentId());
        map.put("timestamp", entry.timestamp().toString());
        switch (entry) {
            case SessionEntry.MessageEntry me -> {
                map.put("entryType", "message");
                Message msg = me.message();
                map.put("role", switch (msg) {
                    case Message.SystemMessage ignored -> "system";
                    case Message.UserMessage ignored -> "user";
                    case Message.AssistantMessage ignored -> "assistant";
                    case Message.ToolMessage ignored -> "tool";
                });
                if (!msg.metadata().isEmpty()) {
                    map.put("metadata", msg.metadata());
                }
                List<Map<String, Object>> blocks = new ArrayList<>(msg.content().size());
                for (ContentBlock cb : msg.content()) {
                    blocks.add(encodeContentBlock(cb));
                }
                map.put("blocks", blocks);
                if (msg instanceof Message.AssistantMessage am) {
                    if (am.stopReason() != null) {
                        map.put("stopReason", am.stopReason().name());
                    }
                    if (am.usage() != null) {
                        map.put("usage", StudioSessionManager.UsageDto.from(am.usage()));
                    }
                }
            }
            case SessionEntry.CompactionEntry ce -> {
                map.put("entryType", "compaction");
                map.put("summary", ce.summary());
                map.put("firstKeptEntryId", ce.firstKeptEntryId());
                map.put("tokensBefore", ce.tokensBefore());
            }
            case SessionEntry.StatePatchEntry sp -> {
                map.put("entryType", "state_patch");
                map.put("namespace", sp.namespace());
                map.put("patch", sp.patch());
            }
            case SessionEntry.ModelChangeEntry mc -> {
                map.put("entryType", "model_change");
                map.put("providerId", mc.providerId());
                map.put("modelId", mc.modelId());
                map.put("reasoningEffort", mc.reasoningEffort());
            }
            case SessionEntry.SessionInfoEntry si -> {
                map.put("entryType", "session_info");
                map.put("title", si.title());
            }
            case SessionEntry.CustomEntry ce -> {
                map.put("entryType", "custom");
                map.put("type", ce.type());
                map.put("payload", ce.payload());
            }
        }
        return map;
    }

    static Map<String, Object> encodeContentBlock(ContentBlock cb) {
        Map<String, Object> map = new LinkedHashMap<>();
        switch (cb) {
            case ContentBlock.TextBlock tb -> {
                map.put("type", "text");
                map.put("text", tb.text());
            }
            case ContentBlock.ThinkingBlock th -> {
                map.put("type", "thinking");
                map.put("thinking", th.thinking());
            }
            case ContentBlock.ImageBlock img -> {
                map.put("type", "image");
                map.put("mediaType", img.mediaType());
                if (img.url() != null && !img.url().isBlank()) {
                    map.put("url", img.url());
                } else if (img.base64Data() != null && !img.base64Data().isBlank()) {
                    String mediaType = (img.mediaType() != null && !img.mediaType().isBlank())
                            ? img.mediaType()
                            : "image/png";
                    map.put("url", "data:" + mediaType + ";base64," + img.base64Data());
                }
            }
            case ContentBlock.ToolCallBlock tc -> {
                map.put("type", "tool_call");
                map.put("id", tc.id());
                map.put("name", tc.name());
                map.put("argumentsJson", tc.argumentsJson());
            }
            case ContentBlock.ToolResultBlock tr -> {
                map.put("type", "tool_result");
                map.put("toolCallId", tr.toolCallId());
                map.put("toolName", tr.toolName());
                map.put("content", tr.plainText());
                map.put("isError", tr.isError());
            }
        }
        return map;
    }

    String resolveProfileId(String requested) {
        if (requested == null || requested.isBlank()) {
            return StudioProfiles.CODING_OPS;
        }
        String trimmed = requested.trim();
        return profiles.find(trimmed).isPresent() ? trimmed : StudioProfiles.CODING_OPS;
    }

    static String extractProfileId(SessionHeader header) {
        Object raw = header.metadata().get(StudioSessionManager.META_PROFILE_ID);
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        if (header.agentId() != null && !header.agentId().isBlank()) {
            return header.agentId().trim();
        }
        return StudioProfiles.CODING_OPS;
    }

    static ReasoningEffort parseEffort(String raw, ReasoningEffort fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return ReasoningEffort.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
