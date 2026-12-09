package dev.openhusky.devui;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiSessionProjector;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.knowledge.Citation;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure read-side projection deriving all five DevUI business-agent debug views
 * (Trace Waterfall Gantt, Step-by-Step State Diff, Context/Compaction &amp; Branch Tree,
 * Handoff Timeline, and unified HITL Pending Approvals) directly from {@link SessionEntry}s
 * with zero OpenTelemetry collector setup.
 */
public final class DevUiSessionInspector {

    private static final int MAX_PREVIEW_CHARS = 120;

    private DevUiSessionInspector() {}

    public static DevUiDtos.SessionDetailDto inspect(
            String agentName,
            AgentRuntime runtime,
            AgUiApprovalBroker approvalBroker,
            String sessionId,
            SessionHeader header,
            List<SessionEntry> activeBranch,
            List<SessionEntry> allEntries,
            String currentLeafId
    ) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(sessionId, "sessionId");

        List<SessionEntry> branch = activeBranch == null ? List.of() : activeBranch;
        List<SessionEntry> treeEntries = allEntries == null ? branch : allEntries;

        SessionProjection projection = SessionProjector.project(branch);
        String title = projection.title();
        if (title == null || title.isBlank()) {
            title = AgUiSessionProjector.deriveTitle(branch).orElse(sessionId);
        }

        String defaultModelId = runtime.modelSpec() != null ? runtime.modelSpec().id() : "";
        String activeModelId = projection.activeModel() != null && projection.activeModel().modelId() != null
                ? projection.activeModel().modelId()
                : defaultModelId;
        String activeProfileId = projection.activeProfileId() != null
                ? projection.activeProfileId()
                : runtime.defaultProfileId();

        List<Map<String, Object>> messages = AgUiSessionProjector.toMessages(branch);
        List<DevUiDtos.WaterfallSpanDto> waterfall = buildWaterfall(
                branch, defaultModelId, runtime.defaultProfileId());

        StateHistoryResult stateHistory = buildStateHistory(branch);
        DevUiDtos.ContextInspectorDto contextInspector = buildContextInspector(runtime, branch);
        List<DevUiDtos.BranchTreeNodeDto> branchTree = buildBranchTree(branch, treeEntries, currentLeafId);
        List<DevUiDtos.HandoffTimelineDto> handoffs = buildHandoffTimeline(branch);
        List<DevUiDtos.PendingApprovalDto> pendingApprovals = buildPendingApprovals(
                sessionId, approvalBroker, projection);

        return new DevUiDtos.SessionDetailDto(
                agentName,
                sessionId,
                title,
                activeModelId,
                activeProfileId,
                runtime.approvalMode().name(),
                currentLeafId,
                messages,
                projection.state(),
                projection.state().containsKey("plan"),
                waterfall,
                stateHistory.history(),
                contextInspector,
                branchTree,
                handoffs,
                pendingApprovals
        );
    }

    private record PendingCallRef(String entryId, long assistantTsMs, ContentBlock.ToolCallBlock block) {}

    private static List<DevUiDtos.WaterfallSpanDto> buildWaterfall(
            List<SessionEntry> branch,
            String defaultModelId,
            String defaultProfileId
    ) {
        if (branch.isEmpty()) {
            return List.of();
        }
        long branchStartMs = branch.get(0).timestamp().toEpochMilli();
        String currentModelId = defaultModelId;
        String currentProfileId = defaultProfileId;

        List<DevUiDtos.WaterfallSpanDto> spans = new ArrayList<>();
        Map<String, PendingCallRef> pendingCalls = new LinkedHashMap<>();
        Map<String, Long> approvalStartById = new HashMap<>();

        // Track turns from each real user message through the last entry before next user message
        String currentTurnId = null;
        long currentTurnStartOffset = 0L;
        long currentTurnEndOffset = 0L;
        String currentTurnLabel = null;
        int turnCounter = 0;
        int stepCounter = 0;
        long prevTsMs = branchStartMs;

        for (SessionEntry entry : branch) {
            long tsMs = entry.timestamp().toEpochMilli();
            long offsetMs = Math.max(0L, tsMs - branchStartMs);
            if (currentTurnId != null) {
                currentTurnEndOffset = Math.max(currentTurnEndOffset, offsetMs);
            }

            if (entry instanceof SessionEntry.ModelChangeEntry mc) {
                currentModelId = mc.modelId();
                spans.add(new DevUiDtos.WaterfallSpanDto(
                        "mc-" + mc.id(),
                        "model_change",
                        "Model -> " + mc.modelId(),
                        offsetMs,
                        offsetMs,
                        0L,
                        null, null,
                        mc.id(),
                        mc.modelId(),
                        currentProfileId,
                        null, null, null, null, null, null, null, null, null,
                        Map.of("providerId", mc.providerId() != null ? mc.providerId() : "")
                ));
            } else if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
                currentProfileId = pc.profileId();
                String label = (pc.previousProfileId() != null ? pc.previousProfileId() : "root")
                        + " -> " + (pc.profileId() != null ? pc.profileId() : "root");
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("sticky", pc.sticky());
                if (pc.reason() != null) {
                    meta.put("reason", pc.reason());
                }
                spans.add(new DevUiDtos.WaterfallSpanDto(
                        "handoff-" + pc.id(),
                        "handoff",
                        "Handoff: " + label,
                        offsetMs,
                        offsetMs,
                        0L,
                        null, null,
                        pc.id(),
                        currentModelId,
                        currentProfileId,
                        null, null, null, null, null, null, null, null, null,
                        meta
                ));
            } else if (entry instanceof SessionEntry.CompactionEntry ce) {
                spans.add(new DevUiDtos.WaterfallSpanDto(
                        "compact-" + ce.id(),
                        "compaction",
                        "Compaction (before=" + ce.tokensBefore() + " tok)",
                        offsetMs,
                        offsetMs,
                        0L,
                        null, null,
                        ce.id(),
                        currentModelId,
                        currentProfileId,
                        null, null, null, null, null, null, null, null, null,
                        Map.of("tokensBefore", ce.tokensBefore(),
                               "firstKeptEntryId", ce.firstKeptEntryId() != null ? ce.firstKeptEntryId() : "")
                ));
            } else if (entry instanceof SessionEntry.StatePatchEntry sp) {
                spans.add(new DevUiDtos.WaterfallSpanDto(
                        "state-" + sp.id(),
                        "state_patch",
                        "StatePatch[" + sp.namespace() + "] (" + sp.patch().size() + " keys)",
                        offsetMs,
                        offsetMs,
                        0L,
                        null, null,
                        sp.id(),
                        currentModelId,
                        currentProfileId,
                        null, null, null, null, null, null, null, null, null,
                        Map.of("namespace", sp.namespace(), "keys", List.copyOf(sp.patch().keySet()))
                ));
            } else if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
                if (SessionEntry.PendingApprovalEntry.STATUS_PENDING.equals(pa.status())) {
                    approvalStartById.put(pa.approvalId(), tsMs);
                } else {
                    Long startedMs = approvalStartById.remove(pa.approvalId());
                    long waitMs = startedMs != null ? Math.max(0L, tsMs - startedMs) : 0L;
                    long waitStartOffset = startedMs != null ? Math.max(0L, startedMs - branchStartMs) : offsetMs;
                    spans.add(new DevUiDtos.WaterfallSpanDto(
                            "approval-" + pa.id(),
                            "approval_wait",
                            "HITL " + pa.status() + ": " + pa.pendingToolName(),
                            waitStartOffset,
                            Math.max(waitStartOffset, offsetMs),
                            waitMs,
                            null, null,
                            pa.id(),
                            currentModelId,
                            currentProfileId,
                            null, null, null,
                            pa.pendingToolCallId(),
                            pa.pendingToolName(),
                            pa.pendingToolArgumentsJson(),
                            null, null, null,
                            Map.of("approvalId", pa.approvalId(), "status", pa.status())
                    ));
                }
            } else if (entry instanceof SessionEntry.MessageEntry me) {
                Message msg = me.message();
                if (msg instanceof Message.UserMessage um && isRealUserTurn(um)) {
                    if (currentTurnId != null) {
                        spans.add(buildTurnSpan(
                                currentTurnId, currentTurnLabel, currentTurnStartOffset, currentTurnEndOffset,
                                currentModelId, currentProfileId));
                    }
                    turnCounter++;
                    currentTurnId = "turn-" + turnCounter + "-" + me.id();
                    currentTurnStartOffset = offsetMs;
                    currentTurnEndOffset = offsetMs;
                    currentTurnLabel = "Turn " + turnCounter + ": " + truncate(um.plainText(), 48);
                } else if (msg instanceof Message.AssistantMessage am) {
                    stepCounter++;
                    long ttftMs = longMeta(am.metadata(), "ttftMs");
                    long genMs = longMeta(am.metadata(), "generationMs");
                    long durMs = longMeta(am.metadata(), "durationMs");
                    if (durMs <= 0L) {
                        durMs = Math.max(0L, tsMs - prevTsMs);
                    }
                    long endOffset = offsetMs;
                    long startOffset = Math.max(0L, endOffset - durMs);
                    if (endOffset < startOffset) {
                        endOffset = startOffset;
                    }
                    Integer sentReqTokens = intMetaOrNull(am.metadata(), "sentRequestTokens");
                    Map<String, Integer> usageMap = toUsageMap(am.usage());

                    spans.add(new DevUiDtos.WaterfallSpanDto(
                            "step-" + me.id(),
                            "llm_step",
                            "LLM Step #" + stepCounter + " (" + (currentModelId.isBlank() ? "model" : currentModelId) + ")",
                            startOffset,
                            endOffset,
                            durMs,
                            ttftMs,
                            genMs,
                            me.id(),
                            currentModelId,
                            currentProfileId,
                            am.stopReason() != null ? am.stopReason().name() : null,
                            sentReqTokens,
                            usageMap,
                            null, null, null, null, null, null,
                            Map.of("stepNumber", stepCounter)
                    ));

                    pendingCalls.clear();
                    for (ContentBlock.ToolCallBlock tc : am.toolCalls()) {
                        pendingCalls.put(tc.id(), new PendingCallRef(me.id(), tsMs, tc));
                    }
                    if (currentTurnId != null) {
                        currentTurnEndOffset = Math.max(currentTurnEndOffset, endOffset);
                    }
                } else if (msg instanceof Message.ToolMessage tm) {
                    Map<?, ?> toolDetails = asMap(tm.metadata().get("toolDetails"));
                    Map<?, ?> approvalMods = asMap(tm.metadata().get("approvalModifications"));
                    for (ContentBlock.ToolResultBlock rb : tm.toolResults()) {
                        PendingCallRef ref = pendingCalls.remove(rb.toolCallId());
                        long callDurMs = ref != null ? Math.max(0L, tsMs - ref.assistantTsMs()) : 0L;
                        long callEndOffset = offsetMs;
                        long callStartOffset = Math.max(0L, callEndOffset - callDurMs);
                        String toolName = !rb.toolName().isBlank()
                                ? rb.toolName()
                                : (ref != null ? ref.block().name() : "unknown");
                        String argsJson = ref != null ? ref.block().argumentsJson() : "{}";
                        boolean modified = approvalMods != null && approvalMods.containsKey(rb.toolCallId());
                        int citationsCount = 0;
                        if (toolDetails != null && toolDetails.get(rb.toolCallId()) instanceof Map<?, ?> rawDet) {
                            Map<String, Object> detCopy = new LinkedHashMap<>();
                            rawDet.forEach((k, v) -> {
                                if (k != null) detCopy.put(String.valueOf(k), v);
                            });
                            citationsCount = Citation.extractFromDetails(detCopy).size();
                        }

                        spans.add(new DevUiDtos.WaterfallSpanDto(
                                "tool-" + me.id() + "-" + rb.toolCallId(),
                                "tool_call",
                                "Tool: " + toolName,
                                callStartOffset,
                                callEndOffset,
                                callDurMs,
                                null, null,
                                me.id(),
                                currentModelId,
                                currentProfileId,
                                null, null, null,
                                rb.toolCallId(),
                                toolName,
                                argsJson,
                                rb.isError(),
                                modified,
                                citationsCount,
                                Map.of()
                        ));
                    }
                    if (currentTurnId != null) {
                        currentTurnEndOffset = Math.max(currentTurnEndOffset, offsetMs);
                    }
                }
            }
            prevTsMs = tsMs;
        }

        // Flush any still-pending approval wait markers
        for (Map.Entry<String, Long> pendingWait : approvalStartById.entrySet()) {
            long startOffset = Math.max(0L, pendingWait.getValue() - branchStartMs);
            spans.add(new DevUiDtos.WaterfallSpanDto(
                    "approval-open-" + pendingWait.getKey(),
                    "approval_wait",
                    "HITL PENDING (" + pendingWait.getKey() + ")",
                    startOffset,
                    startOffset,
                    0L,
                    null, null, null, currentModelId, currentProfileId,
                    null, null, null, null, null, null, null, null, null,
                    Map.of("approvalId", pendingWait.getKey(), "status", "PENDING")
            ));
        }

        if (currentTurnId != null) {
            spans.add(buildTurnSpan(
                    currentTurnId, currentTurnLabel, currentTurnStartOffset, currentTurnEndOffset,
                    currentModelId, currentProfileId));
        }

        return List.copyOf(spans);
    }

    private static DevUiDtos.WaterfallSpanDto buildTurnSpan(
            String id, String label, long startOffset, long endOffset, String modelId, String profileId
    ) {
        long safeEnd = Math.max(startOffset, endOffset);
        return new DevUiDtos.WaterfallSpanDto(
                id,
                "turn",
                label,
                startOffset,
                safeEnd,
                safeEnd - startOffset,
                null, null, null,
                modelId,
                profileId,
                null, null, null, null, null, null, null, null, null,
                Map.of()
        );
    }

    private record StateHistoryResult(List<DevUiDtos.StatePatchDiffDto> history) {}

    private static StateHistoryResult buildStateHistory(List<SessionEntry> branch) {
        BranchSnapshot snapshot = BranchSnapshot.EMPTY;
        List<DevUiDtos.StatePatchDiffDto> diffs = new ArrayList<>();

        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.StatePatchEntry sp) {
                Map<String, Object> beforeNs = snapshot.state().getOrDefault(sp.namespace(), Map.of());
                snapshot = snapshot.apply(sp);
                Map<String, Object> afterNs = snapshot.state().getOrDefault(sp.namespace(), Map.of());

                List<DevUiDtos.StateFieldDiffDto> fieldDiffs = new ArrayList<>();
                for (Map.Entry<String, Object> kv : sp.patch().entrySet()) {
                    String key = kv.getKey();
                    Object patchVal = kv.getValue();
                    boolean existed = beforeNs.containsKey(key);
                    Object oldVal = beforeNs.get(key);
                    if (patchVal == null) {
                        fieldDiffs.add(new DevUiDtos.StateFieldDiffDto(key, "REMOVE", oldVal, null));
                    } else if (!existed) {
                        fieldDiffs.add(new DevUiDtos.StateFieldDiffDto(key, "ADD", null, afterNs.get(key)));
                    } else {
                        fieldDiffs.add(new DevUiDtos.StateFieldDiffDto(key, "REPLACE", oldVal, afterNs.get(key)));
                    }
                }

                diffs.add(new DevUiDtos.StatePatchDiffDto(
                        sp.id(),
                        sp.timestamp(),
                        sp.namespace(),
                        sp.patch(),
                        beforeNs,
                        afterNs,
                        fieldDiffs
                ));
            } else {
                snapshot = snapshot.apply(entry);
            }
        }
        return new StateHistoryResult(List.copyOf(diffs));
    }

    private static DevUiDtos.ContextInspectorDto buildContextInspector(
            AgentRuntime runtime,
            List<SessionEntry> branch
    ) {
        List<DevUiDtos.CompactionSummaryDto> compactions = new ArrayList<>();
        int latestCompactionIdx = -1;
        SessionEntry.CompactionEntry latestCompaction = null;
        for (int i = 0; i < branch.size(); i++) {
            if (branch.get(i) instanceof SessionEntry.CompactionEntry ce) {
                latestCompactionIdx = i;
                latestCompaction = ce;
                compactions.add(new DevUiDtos.CompactionSummaryDto(
                        ce.id(), ce.timestamp(), ce.summary(), ce.firstKeptEntryId(), ce.tokensBefore()));
            }
        }

        int activeStartIdx = 0;
        if (latestCompaction != null) {
            String firstKeptId = latestCompaction.firstKeptEntryId();
            if (firstKeptId != null && !firstKeptId.isBlank()) {
                int foundIdx = -1;
                for (int i = 0; i < branch.size(); i++) {
                    if (firstKeptId.equals(branch.get(i).id())) {
                        foundIdx = i;
                        break;
                    }
                }
                activeStartIdx = foundIdx >= 0 ? foundIdx : latestCompactionIdx;
            } else {
                activeStartIdx = latestCompactionIdx;
            }
        }

        int activeCount = 0;
        int archivedCount = 0;
        List<DevUiDtos.ContextEntrySummaryDto> entrySummaries = new ArrayList<>(branch.size());
        for (int i = 0; i < branch.size(); i++) {
            SessionEntry entry = branch.get(i);
            boolean isLatestAnchor = (i == latestCompactionIdx);
            boolean archived = latestCompaction != null && !isLatestAnchor && i < activeStartIdx;
            if (archived) {
                archivedCount++;
            } else {
                activeCount++;
            }
            entrySummaries.add(new DevUiDtos.ContextEntrySummaryDto(
                    entry.id(),
                    entryTypeOf(entry),
                    entry.timestamp(),
                    describeEntry(entry),
                    archived
            ));
        }

        int estimateTokens = ContextPipeline.estimateBranchContextTokens(branch);
        int contextWindow = runtime.modelSpec() != null ? runtime.modelSpec().contextWindow() : 0;

        return new DevUiDtos.ContextInspectorDto(
                estimateTokens,
                contextWindow,
                activeCount,
                archivedCount,
                latestCompaction != null ? latestCompaction.id() : null,
                latestCompaction != null ? latestCompaction.firstKeptEntryId() : null,
                compactions,
                entrySummaries
        );
    }

    private static List<DevUiDtos.BranchTreeNodeDto> buildBranchTree(
            List<SessionEntry> activeBranch,
            List<SessionEntry> allEntries,
            String currentLeafId
    ) {
        Set<String> activeIds = new HashSet<>(activeBranch.size());
        for (SessionEntry entry : activeBranch) {
            activeIds.add(entry.id());
        }
        List<DevUiDtos.BranchTreeNodeDto> nodes = new ArrayList<>(allEntries.size());
        for (SessionEntry entry : allEntries) {
            nodes.add(new DevUiDtos.BranchTreeNodeDto(
                    entry.id(),
                    entry.parentId(),
                    entryTypeOf(entry),
                    entry.timestamp(),
                    describeEntry(entry),
                    activeIds.contains(entry.id()),
                    entry.id().equals(currentLeafId),
                    true
            ));
        }
        return List.copyOf(nodes);
    }

    private static List<DevUiDtos.HandoffTimelineDto> buildHandoffTimeline(List<SessionEntry> branch) {
        List<DevUiDtos.HandoffTimelineDto> timeline = new ArrayList<>();
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
                timeline.add(new DevUiDtos.HandoffTimelineDto(
                        pc.id(),
                        pc.timestamp(),
                        pc.previousProfileId(),
                        pc.profileId(),
                        pc.reason(),
                        pc.sticky()
                ));
            }
        }
        return List.copyOf(timeline);
    }

    private static List<DevUiDtos.PendingApprovalDto> buildPendingApprovals(
            String sessionId,
            AgUiApprovalBroker approvalBroker,
            SessionProjection projection
    ) {
        List<DevUiDtos.PendingApprovalDto> result = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();

        if (approvalBroker != null) {
            for (ApprovalDecision.Request req : approvalBroker.pendingForSession(sessionId)) {
                seenIds.add(req.approvalId());
                result.add(new DevUiDtos.PendingApprovalDto(
                        req.approvalId(),
                        "BLOCKING",
                        req.runId(),
                        req.toolCallId(),
                        req.toolName(),
                        serializeArgs(req.arguments()),
                        req.reason(),
                        true
                ));
            }
        }

        projection.activePendingApproval().ifPresent(pa -> {
            if (SessionEntry.PendingApprovalEntry.STATUS_PENDING.equals(pa.status())
                    && !seenIds.contains(pa.approvalId())) {
                result.add(new DevUiDtos.PendingApprovalDto(
                        pa.approvalId(),
                        "SUSPEND",
                        pa.runId(),
                        pa.pendingToolCallId(),
                        pa.pendingToolName(),
                        pa.pendingToolArgumentsJson(),
                        pa.reason(),
                        true
                ));
            }
        });

        return List.copyOf(result);
    }

    private static String serializeArgs(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "{}";
        }
        try {
            return ProviderConfig.sharedObjectMapper().writeValueAsString(arguments);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    private static String entryTypeOf(SessionEntry entry) {
        if (entry instanceof SessionEntry.MessageEntry me) {
            Message msg = me.message();
            if (msg instanceof Message.UserMessage) return "user";
            if (msg instanceof Message.AssistantMessage) return "assistant";
            if (msg instanceof Message.ToolMessage) return "tool";
            if (msg instanceof Message.SystemMessage) return "system";
            return "message";
        }
        if (entry instanceof SessionEntry.CompactionEntry) return "compaction";
        if (entry instanceof SessionEntry.StatePatchEntry) return "state_patch";
        if (entry instanceof SessionEntry.ModelChangeEntry) return "model_change";
        if (entry instanceof SessionEntry.ProfileChangeEntry) return "profile_change";
        if (entry instanceof SessionEntry.SessionInfoEntry) return "session_info";
        if (entry instanceof SessionEntry.ApprovalGrantEntry) return "approval_grant";
        if (entry instanceof SessionEntry.PendingApprovalEntry) return "pending_approval";
        if (entry instanceof SessionEntry.CustomEntry) return "custom";
        return "entry";
    }

    private static String describeEntry(SessionEntry entry) {
        if (entry instanceof SessionEntry.MessageEntry me) {
            Message msg = me.message();
            if (msg instanceof Message.UserMessage um) {
                return "User: " + truncate(um.plainText(), MAX_PREVIEW_CHARS);
            }
            if (msg instanceof Message.AssistantMessage am) {
                String txt = am.plainText();
                if (!txt.isBlank()) {
                    return "Assistant: " + truncate(txt, MAX_PREVIEW_CHARS);
                }
                return "Assistant (" + am.toolCalls().size() + " tool call(s))";
            }
            if (msg instanceof Message.ToolMessage tm) {
                List<ContentBlock.ToolResultBlock> results = tm.toolResults();
                if (!results.isEmpty()) {
                    return "Tool[" + results.get(0).toolName() + "]: " + truncate(results.get(0).plainText(), 80);
                }
                return "ToolMessage";
            }
            return "SystemMessage";
        }
        if (entry instanceof SessionEntry.CompactionEntry ce) {
            return "Compaction (" + ce.tokensBefore() + " tokens): " + truncate(ce.summary(), 80);
        }
        if (entry instanceof SessionEntry.StatePatchEntry sp) {
            return "StatePatch[" + sp.namespace() + "] " + sp.patch().keySet();
        }
        if (entry instanceof SessionEntry.ModelChangeEntry mc) {
            return "Model -> " + mc.modelId();
        }
        if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
            return "Handoff -> " + (pc.profileId() != null ? pc.profileId() : "root");
        }
        if (entry instanceof SessionEntry.SessionInfoEntry si) {
            return "SessionInfo: " + (si.title() != null ? si.title() : "");
        }
        if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
            return "HITL[" + pa.status() + "] " + pa.pendingToolName();
        }
        if (entry instanceof SessionEntry.ApprovalGrantEntry ag) {
            return ag.cleared() ? "ApprovalGrant CLEARED" : "ApprovalGrant: " + ag.toolName();
        }
        if (entry instanceof SessionEntry.CustomEntry ce) {
            return "Custom[" + ce.type() + "]";
        }
        return entry.getClass().getSimpleName();
    }

    private static boolean isRealUserTurn(Message.UserMessage um) {
        Map<String, Object> meta = um.metadata();
        if (meta == null || meta.isEmpty()) {
            return true;
        }
        return !Boolean.TRUE.equals(meta.get("steering"))
                && !Boolean.TRUE.equals(meta.get("structuredOutputRetry"))
                && meta.get("compactionEntryId") == null;
    }

    private static long longMeta(Map<String, Object> meta, String key) {
        if (meta == null) return 0L;
        Object val = meta.get(key);
        return val instanceof Number n ? Math.max(0L, n.longValue()) : 0L;
    }

    private static Integer intMetaOrNull(Map<String, Object> meta, String key) {
        if (meta == null) return null;
        Object val = meta.get(key);
        return val instanceof Number n ? n.intValue() : null;
    }

    private static Map<String, Integer> toUsageMap(TokenUsage usage) {
        if (usage == null) {
            return null;
        }
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("inputTokens", usage.inputTokens());
        map.put("outputTokens", usage.outputTokens());
        map.put("cacheReadTokens", usage.cacheReadTokens());
        map.put("cacheWriteTokens", usage.cacheWriteTokens());
        map.put("totalTokens", usage.totalTokens());
        return map;
    }

    private static Map<?, ?> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? m : null;
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String collapsed = text.trim().replace('\n', ' ').replace('\r', ' ');
        if (collapsed.length() <= maxChars) {
            return collapsed;
        }
        return collapsed.substring(0, maxChars - 3) + "...";
    }
}
