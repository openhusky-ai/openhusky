package dev.openhusky.core.subagent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Zero-dependency, virtual-thread-safe in-memory {@link BackgroundTaskStore}.
 */
public final class InMemoryBackgroundTaskStore implements BackgroundTaskStore {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, BackgroundTaskRecord> tasks = new LinkedHashMap<>();

    @Override
    public void create(BackgroundTaskRecord record) {
        Objects.requireNonNull(record, "record");
        lock.lock();
        try {
            if (tasks.containsKey(record.taskId())) {
                throw new IllegalStateException("Background task already exists: " + record.taskId());
            }
            tasks.put(record.taskId(), record);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<BackgroundTaskRecord> get(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(tasks.get(taskId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<BackgroundTaskRecord> listByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return List.of();
        }
        lock.lock();
        try {
            List<BackgroundTaskRecord> result = new ArrayList<>();
            for (BackgroundTaskRecord record : tasks.values()) {
                if (parentSessionId.equals(record.parentSessionId())) {
                    result.add(record);
                }
            }
            result.sort(Comparator.comparing(BackgroundTaskRecord::createdAt));
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int countRunningByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            int count = 0;
            for (BackgroundTaskRecord record : tasks.values()) {
                if (parentSessionId.equals(record.parentSessionId())
                        && record.status() == BackgroundTaskStatus.RUNNING) {
                    count++;
                }
            }
            return count;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int countTotalByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            int count = 0;
            for (BackgroundTaskRecord record : tasks.values()) {
                if (parentSessionId.equals(record.parentSessionId())) {
                    count++;
                }
            }
            return count;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int countRunningGlobal() {
        lock.lock();
        try {
            int count = 0;
            for (BackgroundTaskRecord record : tasks.values()) {
                if (record.status() == BackgroundTaskStatus.RUNNING) {
                    count++;
                }
            }
            return count;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean updateHeartbeat(String taskId, String ownerInstanceId, Instant heartbeatAt) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = heartbeatAt != null ? heartbeatAt : Instant.now();
        lock.lock();
        try {
            BackgroundTaskRecord current = tasks.get(taskId);
            if (current == null
                    || current.status() != BackgroundTaskStatus.RUNNING
                    || !Objects.equals(current.ownerInstanceId(), ownerInstanceId)) {
                return false;
            }
            tasks.put(taskId, new BackgroundTaskRecord(
                    current.taskId(),
                    current.parentSessionId(),
                    current.childSessionId(),
                    current.subagentName(),
                    current.tenantId(),
                    current.principalId(),
                    current.prompt(),
                    current.status(),
                    current.deliveryMode(),
                    current.parentClosePolicy(),
                    current.resultText(),
                    current.errorMessage(),
                    current.details(),
                    current.ownerInstanceId(),
                    effective,
                    current.createdAt(),
                    effective,
                    current.completedAt(),
                    current.delegationDepth()
            ));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markTerminalIfRunningAndBound(String taskId, String expectedDurableTurnId,
                                                  BackgroundTaskStatus status, String resultText, String errorMessage,
                                                  Map<String, Object> details, Instant completedAt) {
        Objects.requireNonNull(status, "status");
        if (!status.isTerminal()) {
            throw new IllegalArgumentException("Status must be terminal: " + status);
        }
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = completedAt != null ? completedAt : Instant.now();
        lock.lock();
        try {
            BackgroundTaskRecord current = tasks.get(taskId);
            if (current == null || (expectedDurableTurnId != null
                    && !expectedDurableTurnId.equals(current.details().get("durableTurnId")))) {
                return false;
            }
            boolean eligible = current.status() == BackgroundTaskStatus.RUNNING
                    || (status == BackgroundTaskStatus.CANCELLED
                    && current.status() == BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL);
            if (!eligible) {
                return false;
            }
            Map<String, Object> mergedDetails = mergeDetails(current.details(), details);
            tasks.put(taskId, new BackgroundTaskRecord(
                    current.taskId(),
                    current.parentSessionId(),
                    current.childSessionId(),
                    current.subagentName(),
                    current.tenantId(),
                    current.principalId(),
                    current.prompt(),
                    status,
                    current.deliveryMode(),
                    current.parentClosePolicy(),
                    resultText,
                    errorMessage,
                    mergedDetails,
                    current.ownerInstanceId(),
                    current.heartbeatAt(),
                    current.createdAt(),
                    effective,
                    effective,
                    current.delegationDepth()
            ));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markSuspendedIfRunningAndBound(String taskId, String expectedDurableTurnId,
                                                   String approvalId, String toolName, Instant updatedAt) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = updatedAt != null ? updatedAt : Instant.now();
        lock.lock();
        try {
            BackgroundTaskRecord current = tasks.get(taskId);
            if (current == null || current.status() != BackgroundTaskStatus.RUNNING
                    || (expectedDurableTurnId != null && !expectedDurableTurnId.equals(current.details().get("durableTurnId")))) {
                return false;
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            if (approvalId != null) {
                extra.put("approvalId", approvalId);
            }
            if (toolName != null) {
                extra.put("approvalToolName", toolName);
            }
            tasks.put(taskId, new BackgroundTaskRecord(
                    current.taskId(),
                    current.parentSessionId(),
                    current.childSessionId(),
                    current.subagentName(),
                    current.tenantId(),
                    current.principalId(),
                    current.prompt(),
                    BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL,
                    current.deliveryMode(),
                    current.parentClosePolicy(),
                    current.resultText(),
                    current.errorMessage(),
                    mergeDetails(current.details(), extra),
                    current.ownerInstanceId(),
                    current.heartbeatAt(),
                    current.createdAt(),
                    effective,
                    null,
                    current.delegationDepth()
            ));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markResumedRunning(String taskId, String ownerInstanceId, Instant heartbeatAt, Map<String, Object> details) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = heartbeatAt != null ? heartbeatAt : Instant.now();
        lock.lock();
        try {
            BackgroundTaskRecord current = tasks.get(taskId);
            if (current == null || current.status() == BackgroundTaskStatus.RUNNING) {
                return false;
            }
            tasks.put(taskId, new BackgroundTaskRecord(
                    current.taskId(),
                    current.parentSessionId(),
                    current.childSessionId(),
                    current.subagentName(),
                    current.tenantId(),
                    current.principalId(),
                    current.prompt(),
                    BackgroundTaskStatus.RUNNING,
                    current.deliveryMode(),
                    current.parentClosePolicy(),
                    current.resultText(),
                    null,
                    details == null ? current.details() : details,
                    ownerInstanceId,
                    effective,
                    current.createdAt(),
                    effective,
                    null,
                    current.delegationDepth()
            ));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<BackgroundTaskRecord> findStaleRunning(Instant heartbeatBefore, int limit) {
        Objects.requireNonNull(heartbeatBefore, "heartbeatBefore");
        if (limit <= 0) {
            return List.of();
        }
        lock.lock();
        try {
            List<BackgroundTaskRecord> stale = new ArrayList<>();
            for (BackgroundTaskRecord record : tasks.values()) {
                if (record.status() == BackgroundTaskStatus.RUNNING
                        && record.heartbeatAt() != null
                        && record.heartbeatAt().isBefore(heartbeatBefore)) {
                    stale.add(record);
                }
            }
            stale.sort(Comparator.comparing(BackgroundTaskRecord::heartbeatAt));
            if (stale.size() > limit) {
                stale = stale.subList(0, limit);
            }
            return stale.isEmpty() ? List.of() : List.copyOf(stale);
        } finally {
            lock.unlock();
        }
    }

    private static Map<String, Object> mergeDetails(Map<String, Object> base, Map<String, Object> extra) {
        if ((base == null || base.isEmpty()) && (extra == null || extra.isEmpty())) {
            return Map.of();
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        if (base != null) {
            merged.putAll(base);
        }
        if (extra != null) {
            merged.putAll(extra);
        }
        return merged;
    }
}
