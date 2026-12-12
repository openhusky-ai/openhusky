package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.StateSnapshotFreezer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Thread-safe batch result accumulator and abort barrier for a single assistant tool-call turn.
 */
final class BatchResultLedger {

    private final String sessionId;
    private final Consumer<Message> messageAppender;
    private final BiConsumer<String, Map<String, Object>> statePatchAppender;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final ReentrantReadWriteLock emitGate = new ReentrantReadWriteLock();
    private final Map<String, ContentBlock.ToolResultBlock> byCallId = new ConcurrentHashMap<>();
    private final Map<String, Long> stepApprovedToolGenerations = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> toolDetailsByCallId = new LinkedHashMap<>();
    private final Map<String, String> approvalModificationsByCallId = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> projectedState;
    private boolean closed;

    BatchResultLedger(String sessionId,
                      Consumer<Message> messageAppender,
                      BiConsumer<String, Map<String, Object>> statePatchAppender,
                      Map<String, Map<String, Object>> initialProjectedState) {
        this.sessionId = sessionId;
        this.messageAppender = messageAppender;
        this.statePatchAppender = statePatchAppender;
        this.projectedState = StateSnapshotFreezer.freezeState(initialProjectedState);
    }

    Map<String, Map<String, Object>> snapshotProjectedState() {
        stateLock.lock();
        try {
            return projectedState;
        } finally {
            stateLock.unlock();
        }
    }

    void recordStepSessionApproval(String toolName, long policyGeneration) {
        if (toolName != null && !toolName.isBlank()) {
            stepApprovedToolGenerations.put(toolName, policyGeneration);
        }
    }

    boolean isStepApprovedForSession(String toolName, long policyGeneration) {
        return toolName != null && Objects.equals(policyGeneration, stepApprovedToolGenerations.get(toolName));
    }

    void seedFromCheckpoint(List<ContentBlock.ToolResultBlock> completedResults,
                            Map<String, Map<String, Object>> completedToolDetails,
                            Map<String, String> completedApprovalModifications) {
        stateLock.lock();
        try {
            if (completedResults != null) {
                for (ContentBlock.ToolResultBlock result : completedResults) {
                    if (result != null && result.toolCallId() != null) {
                        byCallId.put(result.toolCallId(), result);
                    }
                }
            }
            if (completedToolDetails != null) {
                for (Map.Entry<String, Map<String, Object>> entry : completedToolDetails.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
                        toolDetailsByCallId.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
                    }
                }
            }
            if (completedApprovalModifications != null) {
                for (Map.Entry<String, String> entry : completedApprovalModifications.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isBlank()) {
                        approvalModificationsByCallId.put(entry.getKey(), entry.getValue());
                    }
                }
            }
        } finally {
            stateLock.unlock();
        }
    }

    void seedMemoizedResult(ContentBlock.ToolCallBlock call, JournalResultPayload payload) {
        if (call == null || call.id() == null || payload == null) {
            return;
        }
        stateLock.lock();
        try {
            ContentBlock.ToolResultBlock block = new ContentBlock.ToolResultBlock(
                    call.id(), call.name(), payload.content(), payload.isError());
            byCallId.put(call.id(), block);
            if (!payload.details().isEmpty()) {
                toolDetailsByCallId.put(call.id(), payload.details());
            }
            if (payload.approvalModification() != null && !payload.approvalModification().isBlank()) {
                approvalModificationsByCallId.put(call.id(), payload.approvalModification());
            }
        } finally {
            stateLock.unlock();
        }
    }

    void closeWithoutPersisting() {
        stateLock.lock();
        try {
            closed = true;
        } finally {
            stateLock.unlock();
        }
        if (emitGate.getReadHoldCount() == 0) {
            emitGate.writeLock().lock();
            emitGate.writeLock().unlock();
        }
    }

    List<ContentBlock.ToolResultBlock> snapshotCompleted(List<ContentBlock.ToolCallBlock> calls) {
        stateLock.lock();
        try {
            return orderResults(calls, byCallId);
        } finally {
            stateLock.unlock();
        }
    }

    Map<String, Map<String, Object>> snapshotToolDetails() {
        stateLock.lock();
        try {
            if (toolDetailsByCallId.isEmpty()) {
                return Map.of();
            }
            Map<String, Map<String, Object>> copy = new LinkedHashMap<>(toolDetailsByCallId.size());
            for (Map.Entry<String, Map<String, Object>> entry : toolDetailsByCallId.entrySet()) {
                copy.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
            }
            return Collections.unmodifiableMap(copy);
        } finally {
            stateLock.unlock();
        }
    }

    Map<String, String> snapshotApprovalModifications() {
        stateLock.lock();
        try {
            if (approvalModificationsByCallId.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(approvalModificationsByCallId));
        } finally {
            stateLock.unlock();
        }
    }

    ContentBlock.ToolResultBlock commitAndEmit(String runId,
                                               ContentBlock.ToolCallBlock call,
                                               ToolResult rawResult,
                                               long startNanos,
                                               Consumer<AgentEvent> emitter) {
        long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        return commitAndEmit(runId, call, rawResult, durationMs, 0L, durationMs, false, emitter);
    }

    ContentBlock.ToolResultBlock commitAndEmit(String runId,
                                               ContentBlock.ToolCallBlock call,
                                               ToolResult rawResult,
                                               long durationMs,
                                               long approvalWaitMs,
                                               long executionMs,
                                               boolean eagerlyExecuted,
                                               Consumer<AgentEvent> emitter) {
        return commitInternal(runId, call, rawResult, durationMs, approvalWaitMs, executionMs,
                eagerlyExecuted, true, emitter);
    }

    /**
     * Records a tool result whose {@code StatePatchEntry} was already persisted atomically inside
     * {@code ToolExecutionJournal.recordFinishedAtomic} (RFC-028 §6.2), updating in-memory
     * {@code projectedState} and emitting {@code StateDelta} / {@code ToolCallFinished} strictly
     * post-commit without double-appending to {@code SessionStore}.
     */
    ContentBlock.ToolResultBlock commitExternallyPersistedAndEmit(String runId,
                                                                  ContentBlock.ToolCallBlock call,
                                                                  ToolResult rawResult,
                                                                  long durationMs,
                                                                  long approvalWaitMs,
                                                                  long executionMs,
                                                                  boolean eagerlyExecuted,
                                                                  Consumer<AgentEvent> emitter) {
        return commitInternal(runId, call, rawResult, durationMs, approvalWaitMs, executionMs,
                eagerlyExecuted, false, emitter);
    }

    private ContentBlock.ToolResultBlock commitInternal(String runId,
                                                        ContentBlock.ToolCallBlock call,
                                                        ToolResult rawResult,
                                                        long durationMs,
                                                        long approvalWaitMs,
                                                        long executionMs,
                                                        boolean eagerlyExecuted,
                                                        boolean persistStatePatch,
                                                        Consumer<AgentEvent> emitter) {
        ToolResult result = rawResult != null ? rawResult : ToolResult.ok("");
        long safeDurationMs = Math.max(0L, durationMs);
        long safeApprovalWaitMs = Math.max(0L, approvalWaitMs);
        long safeExecutionMs = Math.max(0L, executionMs);
        ContentBlock.ToolResultBlock resultBlock = new ContentBlock.ToolResultBlock(
                call.id(), call.name(), result.content(), result.isError());
        emitGate.readLock().lock();
        try {
            AgentEvent.StateDelta stateDeltaEvent = null;
            AgentEvent.ToolCallFinished finishedEvent;
            stateLock.lock();
            try {
                if (closed) {
                    return null;
                }
                if (byCallId.putIfAbsent(call.id(), resultBlock) != null) {
                    return byCallId.get(call.id());
                }
                if (!result.details().isEmpty()) {
                    toolDetailsByCallId.put(call.id(), result.details());
                }
                if (result.hasStateDelta()) {
                    String ns = (result.stateNamespace() == null || result.stateNamespace().isBlank())
                            ? "default"
                            : result.stateNamespace();
                    if (persistStatePatch) {
                        statePatchAppender.accept(ns, result.stateDelta());
                    }
                    projectedState = applyStatePatchCopyOnWrite(projectedState, ns, result.stateDelta());
                    stateDeltaEvent = new AgentEvent.StateDelta(
                            sessionId, runId, ns, result.stateDelta(), Instant.now());
                }
                String preview = truncate(result.plainText(), 240);
                finishedEvent = new AgentEvent.ToolCallFinished(
                        sessionId, runId, call.id(), call.name(), preview, result.isError(),
                        safeDurationMs, result.details(), safeApprovalWaitMs, safeExecutionMs,
                        eagerlyExecuted, Instant.now());
            } finally {
                stateLock.unlock();
            }

            // Emit outside stateLock so slow subscribers never block other parallel tool workers,
            // while emitGate.readLock() prevents closeAndPersistAborted from returning until done.
            if (stateDeltaEvent != null) {
                AgentLoop.emit(emitter, stateDeltaEvent);
            }
            AgentLoop.emit(emitter, finishedEvent);
            return resultBlock;
        } finally {
            emitGate.readLock().unlock();
        }
    }

    void recordApprovalModification(String callId, String effectiveArgumentsJson) {
        if (callId == null || effectiveArgumentsJson == null || effectiveArgumentsJson.isBlank()) {
            return;
        }
        stateLock.lock();
        try {
            if (!closed) {
                approvalModificationsByCallId.put(callId, effectiveArgumentsJson);
            }
        } finally {
            stateLock.unlock();
        }
    }

    void recordSkipped(ContentBlock.ToolCallBlock call) {
        stateLock.lock();
        try {
            if (!closed) {
                byCallId.putIfAbsent(call.id(), skippedResult(call));
            }
        } finally {
            stateLock.unlock();
        }
    }

    void recordHandoffSkipped(ContentBlock.ToolCallBlock call, String targetProfileId) {
        stateLock.lock();
        try {
            if (!closed) {
                byCallId.putIfAbsent(call.id(), handoffSkippedResult(call, targetProfileId));
            }
        } finally {
            stateLock.unlock();
        }
    }

    void closeAndPersistAborted(List<ContentBlock.ToolCallBlock> calls) {
        stateLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            persistPartialAbortedBatch(calls, byCallId);
        } finally {
            stateLock.unlock();
        }
        if (emitGate.getReadHoldCount() == 0) {
            emitGate.writeLock().lock();
            emitGate.writeLock().unlock();
        }
    }

    List<ContentBlock.ToolResultBlock> snapshotOrdered(List<ContentBlock.ToolCallBlock> calls) {
        stateLock.lock();
        try {
            closed = true;
            return orderResults(calls, byCallId);
        } finally {
            stateLock.unlock();
        }
    }

    Map<String, Object> snapshotMetadata() {
        stateLock.lock();
        try {
            return snapshotMetadataLocked();
        } finally {
            stateLock.unlock();
        }
    }

    private Map<String, Object> snapshotMetadataLocked() {
        if (toolDetailsByCallId.isEmpty() && approvalModificationsByCallId.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        if (!toolDetailsByCallId.isEmpty()) {
            meta.put("toolDetails", Collections.unmodifiableMap(new LinkedHashMap<>(toolDetailsByCallId)));
        }
        if (!approvalModificationsByCallId.isEmpty()) {
            meta.put("approvalModifications", Collections.unmodifiableMap(new LinkedHashMap<>(approvalModificationsByCallId)));
        }
        return Collections.unmodifiableMap(meta);
    }

    private void persistPartialAbortedBatch(List<ContentBlock.ToolCallBlock> calls,
                                            Map<String, ContentBlock.ToolResultBlock> completedByCallId) {
        List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(calls.size());
        for (ContentBlock.ToolCallBlock call : calls) {
            ContentBlock.ToolResultBlock real = completedByCallId.get(call.id());
            if (real != null) {
                ordered.add(real);
            } else {
                ordered.add(ContentBlock.ToolResultBlock.text(
                        call.id(),
                        call.name(),
                        "Tool execution was aborted before completion.",
                        true
                ));
            }
        }
        messageAppender.accept(new Message.ToolMessage(List.copyOf(ordered), snapshotMetadataLocked()));
    }

    private static List<ContentBlock.ToolResultBlock> orderResults(List<ContentBlock.ToolCallBlock> calls,
                                                                   Map<String, ContentBlock.ToolResultBlock> byId) {
        List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(calls.size());
        for (ContentBlock.ToolCallBlock call : calls) {
            ContentBlock.ToolResultBlock res = byId.get(call.id());
            if (res != null) {
                ordered.add(res);
            }
        }
        return List.copyOf(ordered);
    }

    private static ContentBlock.ToolResultBlock skippedResult(ContentBlock.ToolCallBlock call) {
        return ContentBlock.ToolResultBlock.text(
                call.id(),
                call.name(),
                "Skipped because user sent a steering instruction mid-turn.",
                true
        );
    }

    private static ContentBlock.ToolResultBlock handoffSkippedResult(
            ContentBlock.ToolCallBlock call, String targetProfileId) {
        return ContentBlock.ToolResultBlock.text(
                call.id(),
                call.name(),
                "Skipped because conversation was handed off to '" + targetProfileId + "'.",
                false
        );
    }

    private static Map<String, Map<String, Object>> applyStatePatchCopyOnWrite(
            Map<String, Map<String, Object>> currentState,
            String namespace,
            Map<String, Object> delta) {
        Map<String, Object> existingNs = currentState.get(namespace);
        Map<String, Object> nextNs = existingNs == null || existingNs.isEmpty()
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(existingNs);
        for (Map.Entry<String, Object> kv : delta.entrySet()) {
            if (kv.getValue() == null) {
                nextNs.remove(kv.getKey());
            } else {
                nextNs.put(kv.getKey(), StateSnapshotFreezer.deepFreeze(kv.getValue()));
            }
        }
        Map<String, Object> immutableNs = StateSnapshotFreezer.freezeNamespace(nextNs);
        Map<String, Map<String, Object>> nextState = new LinkedHashMap<>(currentState);
        nextState.put(namespace, immutableNs);
        return StateSnapshotFreezer.freezeState(nextState);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s == null ? "" : s;
        }
        return s.substring(0, max) + "...";
    }
}
