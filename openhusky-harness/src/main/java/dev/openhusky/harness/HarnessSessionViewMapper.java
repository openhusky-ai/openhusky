package dev.openhusky.harness;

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
 * Stateless read-side mapper and projector for Harness sessions: converts {@link SessionEntry}
 * branches and {@link SessionProjection}s into UI-ready summary/detail DTOs, branch token stats,
 * and encoded entry payloads.
 */
final class HarnessSessionViewMapper {

    private record BranchStats(int messageCount, TokenUsage usage, int contextTokens) {}

    private final SessionStore store;
    private final HarnessProfiles profiles;
    private final HarnessModelRegistry modelRegistry;
    private final Predicate<String> isRunning;

    HarnessSessionViewMapper(
            SessionStore store,
            HarnessProfiles profiles,
            HarnessModelRegistry modelRegistry,
            Predicate<String> isRunning
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.profiles = Objects.requireNonNull(profiles, "profiles");
        this.modelRegistry = Objects.requireNonNull(modelRegistry, "modelRegistry");
        this.isRunning = Objects.requireNonNull(isRunning, "isRunning");
    }

    HarnessSessionManager.SessionSummaryDto toSummaryDto(
            SessionSummary summary,
            HarnessSessionManager.ManagedSession managed
    ) {
        List<SessionEntry> branch = store.getActiveBranch(summary.id());
        Optional<SessionHeader> headerOpt = store.getHeader(summary.id());

        String profileId = managed != null
                ? managed.profileId
                : headerOpt.map(HarnessSessionViewMapper::extractProfileId).orElse(resolveProfileId(summary.agentId()));
        HarnessProfiles.ProfileDescriptor profile = profiles.find(profileId)
                .orElseGet(() -> profiles.require(HarnessProfiles.CODING_OPS));

        SessionProjection projection = SessionProjector.project(branch);
        String modelId = managed != null ? managed.modelId : resolveModelFromProjection(projection).spec().id();
        ReasoningEffort effort = managed != null ? managed.reasoningEffort : resolveEffortFromProjection(projection);
        HarnessPermissionMode permMode = managed != null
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

    HarnessSessionManager.SessionSummaryDto toSummaryDto(
            SessionHeader header,
            HarnessSessionManager.ManagedSession managed
    ) {
        List<SessionEntry> branch = store.getActiveBranch(header.id());
        List<SessionEntry> allEntries = store.getAllEntries(header.id());
        SessionProjection projection = SessionProjector.project(branch);
        Instant updatedAt = branch.isEmpty() ? header.createdAt() : branch.get(branch.size() - 1).timestamp();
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

    HarnessSessionManager.SessionDetailDto toDetailDto(
            SessionHeader header,
            List<SessionEntry> branch,
            HarnessSessionManager.ManagedSession managed
    ) {
        SessionProjection projection = SessionProjector.project(branch);
        List<SessionEntry> allEntries = store.getAllEntries(header.id());
        Instant updatedAt = branch.isEmpty() ? header.createdAt() : branch.get(branch.size() - 1).timestamp();
        String leaf = store.currentLeafId(header.id()).orElse(null);
        List<HarnessSessionManager.PendingApprovalDto> approvals = managed == null
                ? List.of()
                : List.copyOf(managed.pendingApprovals.values());
        String status = resolveStatus(header.id(), approvals);
        BranchStats stats = computeBranchStats(branch);

        List<Map<String, Object>> encodedEntries = new ArrayList<>(branch.size());
        for (SessionEntry entry : branch) {
            encodedEntries.add(encodeEntryForUi(entry));
        }

        return new HarnessSessionManager.SessionDetailDto(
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
                HarnessSessionManager.UsageDto.from(stats.usage()),
                stats.contextTokens(),
                encodedEntries,
                projection.state()
        );
    }

    private HarnessSessionManager.SessionSummaryDto buildSummaryDto(
            String id,
            String title,
            String profileId,
            String modelId,
            ReasoningEffort effort,
            HarnessPermissionMode permMode,
            HarnessSessionManager.ManagedSession managed,
            int entryCount,
            List<SessionEntry> branch,
            String parentSessionId,
            String parentEntryId,
            String leafEntryId,
            Instant createdAt,
            Instant updatedAt
    ) {
        List<HarnessSessionManager.PendingApprovalDto> approvals = managed == null
                ? List.of()
                : List.copyOf(managed.pendingApprovals.values());
        String status = resolveStatus(id, approvals);
        BranchStats stats = computeBranchStats(branch);

        return new HarnessSessionManager.SessionSummaryDto(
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
                HarnessSessionManager.UsageDto.from(stats.usage()),
                stats.contextTokens()
        );
    }

    private String resolveStatus(String sessionId, List<HarnessSessionManager.PendingApprovalDto> approvals) {
        if (!isRunning.test(sessionId)) {
            return "IDLE";
        }
        return approvals.isEmpty() ? "RUNNING" : "WAITING_APPROVAL";
    }

    HarnessModelRegistry.RegisteredModel resolveModelFromProjection(SessionProjection projection) {
        if (projection.activeModel() != null) {
            Optional<HarnessModelRegistry.RegisteredModel> found = modelRegistry.find(projection.activeModel().modelId());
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

    static HarnessPermissionMode resolvePermissionFromBranch(
            List<SessionEntry> branch,
            HarnessPermissionMode fallback
    ) {
        HarnessPermissionMode resolved = fallback;
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.CustomEntry ce
                    && HarnessSessionManager.CUSTOM_PERMISSION_TYPE.equals(ce.type())) {
                Object modeObj = ce.payload().get("mode");
                if (modeObj instanceof String raw) {
                    try {
                        resolved = HarnessPermissionMode.fromId(raw);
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
        if (entry instanceof SessionEntry.MessageEntry me) {
            map.put("entryType", "message");
            Message msg = me.message();
            String role;
            if (msg instanceof Message.SystemMessage) {
                role = "system";
            } else if (msg instanceof Message.UserMessage) {
                role = "user";
            } else if (msg instanceof Message.AssistantMessage) {
                role = "assistant";
            } else if (msg instanceof Message.ToolMessage) {
                role = "tool";
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
            map.put("role", role);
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
                    map.put("usage", HarnessSessionManager.UsageDto.from(am.usage()));
                }
            }
        } else if (entry instanceof SessionEntry.CompactionEntry ce) {
            map.put("entryType", "compaction");
            map.put("summary", ce.summary());
            map.put("firstKeptEntryId", ce.firstKeptEntryId());
            map.put("tokensBefore", ce.tokensBefore());
        } else if (entry instanceof SessionEntry.StatePatchEntry sp) {
            map.put("entryType", "state_patch");
            map.put("namespace", sp.namespace());
            map.put("patch", sp.patch());
        } else if (entry instanceof SessionEntry.ModelChangeEntry mc) {
            map.put("entryType", "model_change");
            map.put("providerId", mc.providerId());
            map.put("modelId", mc.modelId());
            map.put("reasoningEffort", mc.reasoningEffort());
        } else if (entry instanceof SessionEntry.SessionInfoEntry si) {
            map.put("entryType", "session_info");
            map.put("title", si.title());
        } else if (entry instanceof SessionEntry.CustomEntry ce) {
            map.put("entryType", "custom");
            map.put("type", ce.type());
            map.put("payload", ce.payload());
        } else if (entry instanceof SessionEntry.ApprovalGrantEntry ag) {
            map.put("entryType", "approval_grant");
            map.put("toolName", ag.toolName());
            map.put("policyFingerprint", ag.policyFingerprint());
            map.put("cleared", ag.cleared());
        } else if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
            map.put("entryType", "pending_approval");
            map.put("approvalId", pa.approvalId());
            map.put("runId", pa.runId());
            map.put("status", pa.status());
            map.put("pendingToolCallId", pa.pendingToolCallId());
            map.put("pendingToolName", pa.pendingToolName());
            map.put("reason", pa.reason());
        } else {
            throw new IllegalStateException("Unhandled SessionEntry: " + entry);
        }
        return map;
    }

    static Map<String, Object> encodeContentBlock(ContentBlock cb) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (cb instanceof ContentBlock.TextBlock tb) {
            map.put("type", "text");
            map.put("text", tb.text());
        } else if (cb instanceof ContentBlock.ThinkingBlock th) {
            map.put("type", "thinking");
            map.put("thinking", th.thinking());
        } else if (cb instanceof ContentBlock.ImageBlock img) {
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
        } else if (cb instanceof ContentBlock.ToolCallBlock tc) {
            map.put("type", "tool_call");
            map.put("id", tc.id());
            map.put("name", tc.name());
            map.put("argumentsJson", tc.argumentsJson());
        } else if (cb instanceof ContentBlock.ToolResultBlock tr) {
            map.put("type", "tool_result");
            map.put("toolCallId", tr.toolCallId());
            map.put("toolName", tr.toolName());
            map.put("content", tr.plainText());
            map.put("isError", tr.isError());
        } else {
            throw new IllegalStateException("Unhandled ContentBlock: " + cb);
        }
        return map;
    }

    /**
     * Resolves any requested or legacy profile ID (such as removed {@code business-support})
     * to {@link HarnessProfiles#CODING_OPS} so OpenHusky Harness operates in Coding-only mode
     * while loading existing sessions gracefully.
     */
    String resolveProfileId(String requested) {
        if (requested != null && !requested.isBlank() && profiles.find(requested.trim()).isPresent()) {
            return requested.trim();
        }
        return HarnessProfiles.CODING_OPS;
    }

    /**
     * Extracts and normalizes the profile ID from an existing {@link SessionHeader},
     * gracefully mapping legacy {@code business-support} headers to {@link HarnessProfiles#CODING_OPS}.
     */
    static String extractProfileId(SessionHeader header) {
        Object raw = header.metadata().get(HarnessSessionManager.META_PROFILE_ID);
        if (raw instanceof String s && HarnessProfiles.CODING_OPS.equals(s.trim())) {
            return HarnessProfiles.CODING_OPS;
        }
        if (header.agentId() != null && HarnessProfiles.CODING_OPS.equals(header.agentId().trim())) {
            return HarnessProfiles.CODING_OPS;
        }
        return HarnessProfiles.CODING_OPS;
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
