package dev.openhusky.eval;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Imports an existing {@code openhusky-session} active branch ({@link SessionStore} / {@link SessionEntry})
 * into a seed {@link TrajectoryCassette}, preserving messages, tool calls/results, state patches,
 * compaction anchors, and model changes.
 */
public final class SessionTrajectoryImporter {

    private SessionTrajectoryImporter() {}

    public static TrajectoryCassette fromSessionStore(SessionStore store, String sessionId) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(sessionId, "sessionId");
        return fromBranch(sessionId, store.getActiveBranch(sessionId));
    }

    public static TrajectoryCassette fromBranch(String sessionId, List<SessionEntry> branch) {
        return fromBranch(sessionId, null, branch);
    }

    public static TrajectoryCassette fromBranch(String sessionId, String defaultModelId, List<SessionEntry> branch) {
        Objects.requireNonNull(sessionId, "sessionId");
        List<SessionEntry> entries = branch == null ? List.of() : branch;
        SessionProjection projection = SessionProjector.project(entries);

        Instant startedAt = entries.isEmpty() ? Instant.now() : entries.get(0).timestamp();
        Instant finishedAt = entries.isEmpty() ? startedAt : entries.get(entries.size() - 1).timestamp();
        long durationMs = Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());

        String activeModelId = defaultModelId != null && !defaultModelId.isBlank() ? defaultModelId : "imported-model";
        String activeProviderId = "imported";
        TokenUsage totalUsage = TokenUsage.ZERO;
        StopReason lastStopReason = StopReason.END_TURN;

        List<Message> runningMessages = new ArrayList<>();
        List<RecordedStep> steps = new ArrayList<>();
        List<RecordedToolCall> toolCalls = new ArrayList<>();
        List<RecordedLifecycleEvent> lifecycleEvents = new ArrayList<>();
        List<String> turnAssistantOutputs = new ArrayList<>();
        int stepIndex = 0;

        // Track pending tool calls from the latest AssistantMessage and state patches emitted before ToolMessage.
        Map<String, ContentBlock.ToolCallBlock> pendingToolCallsById = new LinkedHashMap<>();
        int pendingToolStepIndex = 0;
        List<SessionEntry.StatePatchEntry> pendingStatePatches = new ArrayList<>();

        for (SessionEntry entry : entries) {
            if (entry instanceof SessionEntry.ModelChangeEntry mc) {
                activeModelId = mc.modelId();
                if (mc.providerId() != null && !mc.providerId().isBlank()) {
                    activeProviderId = mc.providerId();
                }
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("providerId", activeProviderId);
                attrs.put("modelId", activeModelId);
                if (mc.reasoningEffort() != null) {
                    attrs.put("reasoningEffort", mc.reasoningEffort());
                }
                lifecycleEvents.add(new RecordedLifecycleEvent("ModelChanged", mc.timestamp(), attrs));
            } else if (entry instanceof SessionEntry.ProfileChangeEntry pc) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                if (pc.previousProfileId() != null) {
                    attrs.put("fromProfileId", pc.previousProfileId());
                }
                if (pc.profileId() != null) {
                    attrs.put("toProfileId", pc.profileId());
                }
                if (pc.reason() != null) {
                    attrs.put("reason", pc.reason());
                }
                attrs.put("sticky", pc.sticky());
                lifecycleEvents.add(new RecordedLifecycleEvent("AgentHandoff", pc.timestamp(), attrs));
            } else if (entry instanceof SessionEntry.CompactionEntry ce) {
                runningMessages.clear();
                runningMessages.add(Message.UserMessage.of(
                        "<compacted_history>\n" + ce.summary() + "\n</compacted_history>",
                        Map.of("compactionEntryId", ce.id())
                ));
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("tokensBefore", ce.tokensBefore());
                attrs.put("compactionEntryId", ce.id());
                lifecycleEvents.add(new RecordedLifecycleEvent("CompactionApplied", ce.timestamp(), attrs));
            } else if (entry instanceof SessionEntry.StatePatchEntry sp) {
                if (!pendingToolCallsById.isEmpty()) {
                    pendingStatePatches.add(sp);
                }
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("namespace", sp.namespace());
                attrs.put("patch", sp.patch());
                lifecycleEvents.add(new RecordedLifecycleEvent("StateDelta", sp.timestamp(), attrs));
            } else if (entry instanceof SessionEntry.MessageEntry me) {
                Message msg = me.message();
                if (msg instanceof Message.AssistantMessage am) {
                    stepIndex++;
                    ModelSpec spec = new ModelSpec(
                            activeModelId, activeProviderId, ModelSpec.Protocol.CUSTOM,
                            128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
                    RecordedRequest req = new RecordedRequest(
                            spec, "", List.copyOf(runningMessages), List.of(),
                            null, null, null, null, null, null);
                    StopReason sr = am.stopReason() != null ? am.stopReason() : StopReason.END_TURN;
                    lastStopReason = sr;
                    totalUsage = totalUsage.plus(am.usage());
                    ChatResponse resp = new ChatResponse(am, sr, am.usage(), activeModelId);
                    long ttftMs = longMeta(am.metadata(), "ttftMs");
                    long generationMs = longMeta(am.metadata(), "generationMs");
                    long stepDurMs = longMeta(am.metadata(), "durationMs");
                    steps.add(new RecordedStep(
                            stepIndex, me.timestamp(), stepDurMs, ttftMs, generationMs,
                            req, resp, null, null));

                    pendingToolCallsById.clear();
                    pendingStatePatches.clear();
                    pendingToolStepIndex = stepIndex;
                    for (ContentBlock.ToolCallBlock tc : am.toolCalls()) {
                        pendingToolCallsById.put(tc.id(), tc);
                    }
                    String assistantText = am.plainText();
                    if (!turnAssistantOutputs.isEmpty() && assistantText != null && !assistantText.isEmpty()) {
                        turnAssistantOutputs.set(turnAssistantOutputs.size() - 1, assistantText);
                    }
                    runningMessages.add(am);
                } else if (msg instanceof Message.ToolMessage tm) {
                    Map<String, Map<String, Object>> detailsByCallId = extractNestedMap(tm.metadata(), "toolDetails");
                    Map<String, String> modsByCallId = extractStringMap(tm.metadata(), "approvalModifications");
                    List<ContentBlock.ToolResultBlock> results = tm.toolResults();
                    for (int i = 0; i < results.size(); i++) {
                        ContentBlock.ToolResultBlock rb = results.get(i);
                        ContentBlock.ToolCallBlock call = pendingToolCallsById.remove(rb.toolCallId());
                        String rawArgs = call != null ? call.argumentsJson() : "{}";
                        String toolName = !rb.toolName().isBlank() ? rb.toolName() : (call != null ? call.name() : "unknown");
                        String modJson = modsByCallId.get(rb.toolCallId());
                        ApprovalOutcome approvalOutcome = modJson != null
                                ? ApprovalOutcome.APPROVED_MODIFIED
                                : ApprovalOutcome.AUTO_ALLOWED;
                        Map<String, Object> details = detailsByCallId.getOrDefault(rb.toolCallId(), Map.of());

                        // Attach matching state patch when unambiguous (single call or positional match).
                        String stateNs = null;
                        Map<String, Object> stateDelta = Map.of();
                        if (pendingStatePatches.size() == 1 && results.size() == 1) {
                            SessionEntry.StatePatchEntry sp = pendingStatePatches.get(0);
                            stateNs = sp.namespace();
                            stateDelta = sp.patch();
                        } else if (i < pendingStatePatches.size() && pendingStatePatches.size() == results.size()) {
                            SessionEntry.StatePatchEntry sp = pendingStatePatches.get(i);
                            stateNs = sp.namespace();
                            stateDelta = sp.patch();
                        }

                        ToolResult toolResult = new ToolResult(
                                rb.content(), rb.isError(), stateNs, stateDelta, details);
                        toolCalls.add(new RecordedToolCall(
                                pendingToolStepIndex,
                                rb.toolCallId(),
                                toolName,
                                rawArgs,
                                CanonicalJson.canonicalize(rawArgs),
                                modJson,
                                approvalOutcome,
                                0L,
                                0L,
                                false,
                                toolResult,
                                null,
                                null
                        ));
                    }
                    pendingStatePatches.clear();
                    runningMessages.add(tm);
                } else if (msg instanceof Message.UserMessage um) {
                    if (!EvalSetReport.isCompactionUserMessage(um)) {
                        turnAssistantOutputs.add("");
                    }
                    runningMessages.add(msg);
                } else {
                    runningMessages.add(msg);
                }
            }
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("importedFromSession", true);
        if (projection.title() != null) {
            metadata.put("sessionTitle", projection.title());
        }
        if (!turnAssistantOutputs.isEmpty()) {
            metadata.put("turnCount", turnAssistantOutputs.size());
            metadata.put("turnAssistantOutputs", List.copyOf(turnAssistantOutputs));
        }

        return TrajectoryCassette.builder("imported-" + sessionId, sessionId)
                .runId("imported-" + sessionId)
                .model(activeModelId)
                .startedAt(startedAt)
                .finishedAt(finishedAt)
                .durationMs(durationMs)
                .terminationReason(RunTerminationReason.COMPLETED)
                .stopReason(lastStopReason)
                .totalUsage(totalUsage)
                .steps(steps)
                .toolCalls(toolCalls)
                .lifecycleEvents(lifecycleEvents)
                .finalState(projection.state())
                .metadata(metadata)
                .build();
    }

    private static long longMeta(Map<String, Object> meta, String key) {
        if (meta == null) {
            return 0L;
        }
        Object val = meta.get(key);
        return val instanceof Number n ? Math.max(0L, n.longValue()) : 0L;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> extractNestedMap(Map<String, Object> meta, String key) {
        if (meta == null || !(meta.get(key) instanceof Map<?, ?> outer)) {
            return Map.of();
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : outer.entrySet()) {
            if (e.getKey() != null && e.getValue() instanceof Map<?, ?> inner) {
                Map<String, Object> innerCopy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> ie : inner.entrySet()) {
                    if (ie.getKey() != null) {
                        innerCopy.put(String.valueOf(ie.getKey()), ie.getValue());
                    }
                }
                out.put(String.valueOf(e.getKey()), innerCopy);
            }
        }
        return out;
    }

    private static Map<String, String> extractStringMap(Map<String, Object> meta, String key) {
        if (meta == null || !(meta.get(key) instanceof Map<?, ?> outer)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : outer.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        return out;
    }
}
