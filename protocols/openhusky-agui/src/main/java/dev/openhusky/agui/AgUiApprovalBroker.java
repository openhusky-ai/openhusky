package dev.openhusky.agui;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.policy.ApprovalDecision;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Lightweight HITL approval coordinator bridging synchronous tool execution on virtual threads
 * with asynchronous AG-UI approval callbacks ({@code POST /approve}) and cooperative {@link AbortSignal} cancellation.
 */
public final class AgUiApprovalBroker implements ApprovalDecision.Handler {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

    private record PendingApproval(String sessionId, ApprovalDecision.Request request, CompletableFuture<ApprovalDecision> future) {}

    private final Duration approvalTimeout;
    private final ConcurrentHashMap<String, PendingApproval> pending = new ConcurrentHashMap<>();

    public AgUiApprovalBroker() {
        this(DEFAULT_TIMEOUT);
    }

    public AgUiApprovalBroker(Duration approvalTimeout) {
        Objects.requireNonNull(approvalTimeout, "approvalTimeout");
        if (approvalTimeout.isZero() || approvalTimeout.isNegative()) {
            throw new IllegalArgumentException("approvalTimeout must be positive");
        }
        this.approvalTimeout = approvalTimeout;
    }

    @Override
    public void prepareApproval(ApprovalDecision.Request request) {
        Objects.requireNonNull(request, "request");
        String approvalId = Objects.requireNonNull(request.approvalId(), "approvalId");
        pending.computeIfAbsent(approvalId, id -> new PendingApproval(request.sessionId(), request, new CompletableFuture<>()));
    }

    @Override
    public void cancelApproval(String approvalId, String reason) {
        if (approvalId == null || approvalId.isBlank()) {
            return;
        }
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Run aborted";
        PendingApproval entry = pending.remove(approvalId);
        if (entry != null) {
            entry.future().complete(ApprovalDecision.reject(effectiveReason));
        }
    }

    @Override
    public ApprovalDecision requestApproval(ApprovalDecision.Request request, AbortSignal signal) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        String approvalId = Objects.requireNonNull(request.approvalId(), "approvalId");
        PendingApproval entry = pending.computeIfAbsent(
                approvalId, id -> new PendingApproval(request.sessionId(), request, new CompletableFuture<>()));
        CompletableFuture<ApprovalDecision> future = entry.future();
        try {
            effectiveSignal.throwIfAborted();
            try (AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
                pending.remove(approvalId, entry);
                String reason = effectiveSignal.reason();
                future.complete(ApprovalDecision.reject(
                        (reason != null && !reason.isBlank()) ? reason : "Run aborted"));
            })) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                ApprovalDecision decision = future.get(approvalTimeout.toMillis(), TimeUnit.MILLISECONDS);
                effectiveSignal.throwIfAborted();
                return decision;
            }
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (TimeoutException e) {
            return ApprovalDecision.reject("Approval timed out");
        } catch (InterruptedException e) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            Thread.currentThread().interrupt();
            return ApprovalDecision.reject("Approval interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            return ApprovalDecision.reject("Approval failed: " + (cause != null ? cause.getMessage() : e.getMessage()));
        } catch (Exception e) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            return ApprovalDecision.reject("Approval failed: " + e.getMessage());
        } finally {
            pending.remove(approvalId, entry);
        }
    }

    /**
     * Completes a pending approval request by {@code approvalId}.
     *
     * <p>Leaves map cleanup to {@link #requestApproval} (or {@link #cancelApproval}) so a decision
     * that arrives between {@link #prepareApproval} and {@link #requestApproval} is never lost.</p>
     *
     * @return {@code true} if an unresolved pending request was found and completed, {@code false} otherwise.
     */
    public boolean resolve(String approvalId, ApprovalDecision decision) {
        if (approvalId == null || decision == null) {
            return false;
        }
        PendingApproval entry = pending.get(approvalId);
        if (entry == null) {
            return false;
        }
        return entry.future().complete(decision);
    }

    /**
     * Immediately rejects all pending approval requests belonging to {@code sessionId}
     * (e.g. when a run is aborted or the client SSE stream disconnects).
     */
    public int cancelForSession(String sessionId, String reason) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Run aborted";
        int cancelled = 0;
        for (var entry : pending.entrySet()) {
            if (sessionId.equals(entry.getValue().sessionId())) {
                if (pending.remove(entry.getKey(), entry.getValue())
                        && entry.getValue().future().complete(ApprovalDecision.reject(effectiveReason))) {
                    cancelled++;
                }
            }
        }
        return cancelled;
    }

    /**
     * Immediately rejects all pending approval requests across all sessions (e.g. on server shutdown).
     */
    public int cancelAll(String reason) {
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Server shutting down";
        int cancelled = 0;
        for (var entry : pending.entrySet()) {
            if (pending.remove(entry.getKey(), entry.getValue())
                    && entry.getValue().future().complete(ApprovalDecision.reject(effectiveReason))) {
                cancelled++;
            }
        }
        return cancelled;
    }

    public boolean hasPending(String approvalId) {
        if (approvalId == null) {
            return false;
        }
        PendingApproval entry = pending.get(approvalId);
        return entry != null && !entry.future().isDone();
    }

    /**
     * Returns the {@code sessionId} associated with a pending approval without resolving or removing it.
     */
    public Optional<String> sessionIdFor(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        PendingApproval entry = pending.get(approvalId);
        return (entry == null || entry.future().isDone()) ? Optional.empty() : Optional.ofNullable(entry.sessionId());
    }

    public int pendingCount() {
        int count = 0;
        for (PendingApproval entry : pending.values()) {
            if (!entry.future().isDone()) {
                count++;
            }
        }
        return count;
    }

    /**
     * Returns snapshots of all unresolved pending approval requests belonging to {@code sessionId}.
     */
    public List<ApprovalDecision.Request> pendingForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        List<ApprovalDecision.Request> out = new ArrayList<>();
        for (PendingApproval entry : pending.values()) {
            if (sessionId.equals(entry.sessionId()) && !entry.future().isDone() && entry.request() != null) {
                out.add(entry.request());
            }
        }
        return List.copyOf(out);
    }
}
