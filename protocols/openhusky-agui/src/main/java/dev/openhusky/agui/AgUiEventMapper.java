package dev.openhusky.agui;

import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Stateful per-run mapper translating {@link AgentEvent}s into spec-compliant {@link AgUiEvent}s
 * while enforcing valid AG-UI v1.0 open/close bracketing invariants.
 */
public final class AgUiEventMapper {

    private final String threadId;
    private String runId;

    private final ReentrantLock lock = new ReentrantLock();
    private String openStepName;
    private String openReasoningId;
    private String openTextMessageId;
    private String lastAssistantMessageId;
    private final Set<String> openToolCalls = new LinkedHashSet<>();
    private final Set<String> streamedToolCalls = new HashSet<>();
    private final Set<String> closedToolCalls = new HashSet<>();
    private TokenUsage openStepUsage;
    private int lastStepContextTokens;
    private AgentEvent.ApprovalRequested lastApprovalRequested;

    public AgUiEventMapper(String threadId, String runId) {
        this.threadId = Objects.requireNonNull(threadId, "threadId");
        this.runId = (runId == null || runId.isBlank()) ? null : runId;
    }

    /**
     * Maps a single {@link AgentEvent} into zero or more ordered {@link AgUiEvent}s.
     */
    public List<AgUiEvent> map(AgentEvent event) {
        Objects.requireNonNull(event, "event");
        long ts = event.timestamp() != null ? event.timestamp().toEpochMilli() : System.currentTimeMillis();

        lock.lock();
        try {
            List<AgUiEvent> out = new ArrayList<>(4);
            if (event instanceof AgentEvent.RunStarted rs) {
                String effRunId = resolveRunId(rs.runId());
                out.add(new AgUiEvent.RunStarted(threadId, effRunId, ts, Map.of()));
            } else if (event instanceof AgentEvent.StepStarted ss) {
                closeReasoning(out, ts);
                closeText(out, ts);
                closeOpenToolCalls(out, ts);
                closeStep(out, ts);
                lastAssistantMessageId = null;
                lastApprovalRequested = null;
                openStepName = "step-" + ss.stepIndex();
                out.add(new AgUiEvent.StepStarted(openStepName, ts, Map.of()));
            } else if (event instanceof AgentEvent.StepFinished sf) {
                if (sf.usage() != null) {
                    openStepUsage = sf.usage();
                    int ctxTokens = sf.usage().totalTokens();
                    if (ctxTokens > 0) {
                        lastStepContextTokens = ctxTokens;
                    }
                }
            } else if (event instanceof AgentEvent.ThinkingDelta td) {
                if (td.delta() == null || td.delta().isEmpty()) {
                    return List.of();
                }
                closeText(out, ts);
                if (openReasoningId == null) {
                    openReasoningId = UUID.randomUUID().toString();
                    out.add(new AgUiEvent.ReasoningStart(openReasoningId, ts, Map.of()));
                    out.add(new AgUiEvent.ReasoningMessageStart(openReasoningId, "reasoning", ts, Map.of()));
                }
                out.add(new AgUiEvent.ReasoningMessageContent(openReasoningId, td.delta(), ts, Map.of()));
            } else if (event instanceof AgentEvent.TextDelta td) {
                if (td.delta() == null || td.delta().isEmpty()) {
                    return List.of();
                }
                closeReasoning(out, ts);
                if (openTextMessageId == null) {
                    openTextMessageId = UUID.randomUUID().toString();
                    lastAssistantMessageId = openTextMessageId;
                    out.add(new AgUiEvent.TextMessageStart(openTextMessageId, "assistant", ts, Map.of()));
                }
                out.add(new AgUiEvent.TextMessageContent(openTextMessageId, td.delta(), ts, Map.of()));
            } else if (event instanceof AgentEvent.ToolCallDelta tcd) {
                closeReasoning(out, ts);
                closeText(out, ts);
                String callId = tcd.toolCallId();
                if (!openToolCalls.contains(callId) && !closedToolCalls.contains(callId)) {
                    openToolCalls.add(callId);
                    streamedToolCalls.add(callId);
                    out.add(new AgUiEvent.ToolCallStart(callId, tcd.toolName(), lastAssistantMessageId, ts, Map.of()));
                }
                if (tcd.argumentsDelta() != null && !tcd.argumentsDelta().isEmpty()) {
                    out.add(new AgUiEvent.ToolCallArgs(callId, tcd.argumentsDelta(), ts, Map.of()));
                }
            } else if (event instanceof AgentEvent.ToolCallStarted tcs) {
                closeReasoning(out, ts);
                closeText(out, ts);
                String callId = tcs.toolCallId();
                if (!streamedToolCalls.contains(callId) && !closedToolCalls.contains(callId)) {
                    out.add(new AgUiEvent.ToolCallStart(callId, tcs.toolName(), lastAssistantMessageId, ts, Map.of()));
                    if (tcs.argumentsJson() != null && !tcs.argumentsJson().isEmpty()) {
                        out.add(new AgUiEvent.ToolCallArgs(callId, tcs.argumentsJson(), ts, Map.of()));
                    }
                }
                if (closedToolCalls.add(callId)) {
                    openToolCalls.remove(callId);
                    out.add(new AgUiEvent.ToolCallEnd(callId, ts, Map.of()));
                }
            } else if (event instanceof AgentEvent.ToolCallFinished tcf) {
                String callId = tcf.toolCallId();
                if (closedToolCalls.add(callId)) {
                    if (!openToolCalls.remove(callId) && !streamedToolCalls.contains(callId)) {
                        out.add(new AgUiEvent.ToolCallStart(callId, tcf.toolName(), lastAssistantMessageId, ts, Map.of()));
                    }
                    out.add(new AgUiEvent.ToolCallEnd(callId, ts, Map.of()));
                }
                Map<String, Object> meta = new LinkedHashMap<>();
                if (tcf.toolName() != null && !tcf.toolName().isBlank()) {
                    meta.put("toolName", tcf.toolName());
                }
                meta.put("isError", tcf.isError());
                meta.put("durationMs", tcf.durationMs());
                if (tcf.details() != null && !tcf.details().isEmpty()) {
                    meta.put("details", tcf.details());
                }
                out.add(new AgUiEvent.ToolCallResult(
                        UUID.randomUUID().toString(),
                        callId,
                        tcf.outputPreview() != null ? tcf.outputPreview() : "",
                        "tool",
                        ts,
                        meta
                ));
            } else if (event instanceof AgentEvent.StateDelta sd) {
                String ns = (sd.namespace() == null || sd.namespace().isBlank()) ? "default" : sd.namespace();
                List<JsonPatchOp> ops = new ArrayList<>();
                if (sd.patch() != null) {
                    for (Map.Entry<String, Object> entry : sd.patch().entrySet()) {
                        String path = JsonPatchOp.pointer(ns, entry.getKey());
                        if (entry.getValue() == null) {
                            ops.add(JsonPatchOp.remove(path));
                        } else {
                            ops.add(JsonPatchOp.add(path, entry.getValue()));
                        }
                    }
                }
                out.add(new AgUiEvent.StateDelta(ops, ts, Map.of()));
            } else if (event instanceof AgentEvent.RunError re) {
                closeAllOpen(out, ts);
                String code = re.cause() != null ? re.cause().getClass().getName() : null;
                out.add(new AgUiEvent.RunError(re.message(), code, ts, Map.of()));
            } else if (event instanceof AgentEvent.RunFinished rf) {
                closeAllOpen(out, ts);
                String effRunId = resolveRunId(rf.runId());
                String outcome = mapOutcome(rf.stopReason());
                Map<String, Object> usageMap = mapUsage(rf.totalUsage());
                Map<String, Object> meta = new LinkedHashMap<>();
                if (rf.terminationReason() != null) {
                    meta.put("terminationReason", rf.terminationReason().name());
                }
                if (rf.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL
                        && lastApprovalRequested != null) {
                    meta.put("approvalId", lastApprovalRequested.approvalId());
                    if (lastApprovalRequested.toolCallId() != null) {
                        meta.put("toolCallId", lastApprovalRequested.toolCallId());
                    }
                    if (lastApprovalRequested.toolName() != null) {
                        meta.put("toolName", lastApprovalRequested.toolName());
                    }
                }
                if (lastStepContextTokens > 0) {
                    meta.put("contextTokens", lastStepContextTokens);
                }
                if (rf.durationMs() > 0L) {
                    meta.put("durationMs", rf.durationMs());
                }
                out.add(new AgUiEvent.RunFinished(threadId, effRunId, outcome, null, usageMap, ts, meta));
            } else if (event instanceof AgentEvent.ApprovalRequested ar) {
                lastApprovalRequested = ar;
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("approvalId", ar.approvalId());
                v.put("toolCallId", ar.toolCallId());
                v.put("toolName", ar.toolName());
                v.put("argumentsJson", ar.argumentsJson());
                v.put("reason", ar.reason());
                out.add(new AgUiEvent.Custom("openhusky:approval_requested", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.ApprovalResolved ar) {
                lastApprovalRequested = null;
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("approvalId", ar.approvalId());
                v.put("toolName", ar.toolName());
                v.put("approved", ar.approved());
                v.put("reason", ar.reason());
                v.put("modified", ar.modified());
                if (ar.modified() && ar.effectiveArgumentsJson() != null) {
                    v.put("effectiveArgumentsJson", ar.effectiveArgumentsJson());
                }
                out.add(new AgUiEvent.Custom("openhusky:approval_resolved", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.ToolCallProgress tcp) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("toolCallId", tcp.toolCallId());
                v.put("toolName", tcp.toolName());
                v.put("message", tcp.message());
                out.add(new AgUiEvent.Custom("openhusky:tool_progress", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.SteeringApplied sa) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("steeringText", sa.steeringText());
                v.put("skippedToolsCount", sa.skippedToolsCount());
                out.add(new AgUiEvent.Custom("openhusky:steering_applied", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.ContextInjected ci) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("source", ci.source());
                v.put("textPreview", ci.textPreview());
                v.put("injectedCount", ci.injectedCount());
                v.put("runId", this.runId != null ? this.runId : ci.runId());
                out.add(new AgUiEvent.Custom("openhusky:context_injected", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.BackgroundTaskUpdated btu) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("taskId", btu.taskId());
                v.put("childSessionId", btu.childSessionId());
                v.put("subagentName", btu.subagentName());
                v.put("status", btu.status());
                v.put("summary", btu.summary());
                out.add(new AgUiEvent.Custom("openhusky:background_task_updated", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.ScheduleUpdated su) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("scheduleId", su.scheduleId());
                v.put("kind", su.kind());
                v.put("status", su.status());
                if (su.nextRunAt() != null) {
                    v.put("nextRunAt", su.nextRunAt().toString());
                }
                out.add(new AgUiEvent.Custom("openhusky:schedule_updated", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.CompactionApplied ca) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("messagesBefore", ca.messagesBefore());
                v.put("messagesAfter", ca.messagesAfter());
                out.add(new AgUiEvent.Custom("openhusky:compaction_applied", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.ModelChanged mc) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("providerId", mc.providerId());
                v.put("modelId", mc.modelId());
                v.put("reasoningEffort", mc.reasoningEffort());
                out.add(new AgUiEvent.Custom("openhusky:model_changed", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.AgentHandoff ah) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("fromProfile", ah.fromProfileId());
                v.put("toProfile", ah.toProfileId());
                if (ah.reason() != null) {
                    v.put("reason", ah.reason());
                }
                v.put("sticky", ah.sticky());
                v.put("handoffCount", ah.handoffCount());
                out.add(new AgUiEvent.Custom("openhusky:agent_handoff", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.PermissionPolicyChanged ppc) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("modeName", ppc.modeName());
                out.add(new AgUiEvent.Custom("openhusky:permission_policy_changed", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.DoomLoopDetected dld) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("toolName", dld.toolName());
                v.put("consecutiveCount", dld.consecutiveCount());
                v.put("action", dld.action());
                out.add(new AgUiEvent.Custom("openhusky:doom_loop_detected", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.ModelRetryScheduled mrs) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("attempt", mrs.attempt());
                v.put("maxRetries", mrs.maxRetries());
                v.put("delayMs", mrs.delayMs());
                v.put("nextRetryAt", ts + Math.max(0L, mrs.delayMs()));
                v.put("reason", mrs.reason() != null ? mrs.reason() : "");
                out.add(new AgUiEvent.Custom("openhusky:model_retry", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.GuardrailTriggered gt) {
                String retractedMessageId = null;
                if (gt.retractPrevious()) {
                    retractedMessageId = openTextMessageId;
                    closeReasoning(out, ts);
                    closeText(out, ts);
                    closeOpenToolCalls(out, ts);
                }
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("direction", gt.direction().name());
                v.put("guardrailName", gt.guardrailName());
                v.put("code", gt.code());
                v.put("reason", gt.reason());
                v.put("action", gt.action().name());
                v.put("retractPrevious", gt.retractPrevious());
                if (retractedMessageId != null) {
                    v.put("retractedMessageId", retractedMessageId);
                }
                out.add(new AgUiEvent.Custom("openhusky:guardrail_triggered", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.QuotaExceeded qe) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("quotaType", qe.quotaType());
                v.put("reason", qe.reason());
                if (qe.retryAfter() != null) {
                    v.put("retryAfterMs", qe.retryAfter().toMillis());
                }
                out.add(new AgUiEvent.Custom("openhusky:quota_exceeded", v, ts, Map.of()));
            } else if (event instanceof AgentEvent.TurnStarted || event instanceof AgentEvent.TurnFinished) {
                // Already bracketed by RUN_* / STEP_* / TEXT_MESSAGE_*.
            } else {
                throw new IllegalStateException("Unhandled AgentEvent: " + event);
            }
            return List.copyOf(out);
        } finally {
            lock.unlock();
        }
    }

    private String resolveRunId(String eventRunId) {
        if (this.runId != null) {
            return this.runId;
        }
        if (eventRunId != null && !eventRunId.isBlank()) {
            this.runId = eventRunId;
        } else {
            this.runId = UUID.randomUUID().toString();
        }
        return this.runId;
    }

    private void closeReasoning(List<AgUiEvent> out, long ts) {
        if (openReasoningId != null) {
            out.add(new AgUiEvent.ReasoningMessageEnd(openReasoningId, ts, Map.of()));
            out.add(new AgUiEvent.ReasoningEnd(openReasoningId, ts, Map.of()));
            openReasoningId = null;
        }
    }

    private void closeText(List<AgUiEvent> out, long ts) {
        if (openTextMessageId != null) {
            out.add(new AgUiEvent.TextMessageEnd(openTextMessageId, ts, Map.of()));
            openTextMessageId = null;
        }
    }

    private void closeOpenToolCalls(List<AgUiEvent> out, long ts) {
        if (!openToolCalls.isEmpty()) {
            for (String callId : openToolCalls) {
                if (closedToolCalls.add(callId)) {
                    out.add(new AgUiEvent.ToolCallEnd(callId, ts, Map.of()));
                }
            }
            openToolCalls.clear();
        }
    }

    private void closeStep(List<AgUiEvent> out, long ts) {
        if (openStepName != null) {
            Map<String, Object> meta = Map.of();
            if (openStepUsage != null) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contextTokens", openStepUsage.totalTokens());
                m.put("usage", mapUsage(openStepUsage));
                meta = m;
            }
            out.add(new AgUiEvent.StepFinished(openStepName, ts, meta));
            openStepName = null;
            openStepUsage = null;
        }
    }

    private void closeAllOpen(List<AgUiEvent> out, long ts) {
        closeReasoning(out, ts);
        closeText(out, ts);
        closeOpenToolCalls(out, ts);
        closeStep(out, ts);
    }

    private static String mapOutcome(StopReason stopReason) {
        if (stopReason == null) {
            return "success";
        }
        return switch (stopReason) {
            case ERROR -> "error";
            case ABORTED -> "aborted";
            default -> "success";
        };
    }

    private static Map<String, Object> mapUsage(TokenUsage usage) {
        if (usage == null) {
            return null;
        }
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("inputTokens", usage.inputTokens());
        u.put("outputTokens", usage.outputTokens());
        u.put("totalTokens", usage.totalTokens());
        u.put("cacheReadTokens", usage.cacheReadTokens());
        u.put("cacheWriteTokens", usage.cacheWriteTokens());
        return u;
    }
}
