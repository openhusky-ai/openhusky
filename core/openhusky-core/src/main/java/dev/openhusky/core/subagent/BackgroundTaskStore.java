package dev.openhusky.core.subagent;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistence SPI for asynchronous background subagent tasks (RFC-018 §3.2).
 *
 * <p>Built-in {@link InMemoryBackgroundTaskStore} ships in {@code openhusky-core}; multi-pod durable
 * JDBC persistence lives in {@code openhusky-cluster-jdbc}.</p>
 */
public interface BackgroundTaskStore {

    void create(BackgroundTaskRecord record);

    Optional<BackgroundTaskRecord> get(String taskId);

    List<BackgroundTaskRecord> listByParentSession(String parentSessionId);

    int countRunningByParentSession(String parentSessionId);

    int countTotalByParentSession(String parentSessionId);

    int countRunningGlobal();

    boolean updateHeartbeat(String taskId, String ownerInstanceId, Instant heartbeatAt);

    /**
     * Atomic CAS transition from {@link BackgroundTaskStatus#RUNNING} (or
     * {@link BackgroundTaskStatus#SUSPENDED_WAITING_APPROVAL} for cancellation/orphan) to a
     * terminal status, preventing double-delivery of completion notifications.
     */
    default boolean markTerminalIfRunning(String taskId, BackgroundTaskStatus status, String resultText,
                                          String errorMessage, Map<String, Object> details, Instant completedAt) {
        return markTerminalIfRunningAndBound(taskId, null, status, resultText, errorMessage, details, completedAt);
    }

    /** Check the supplied durable turn binding under the same lock as the status transition. */
    boolean markTerminalIfRunningAndBound(String taskId, String expectedDurableTurnId, BackgroundTaskStatus status,
                                          String resultText, String errorMessage, Map<String, Object> details,
                                          Instant completedAt);

    default boolean markSuspendedIfRunning(String taskId, String approvalId, String toolName, Instant updatedAt) {
        return markSuspendedIfRunningAndBound(taskId, null, approvalId, toolName, updatedAt);
    }

    boolean markSuspendedIfRunningAndBound(String taskId, String expectedDurableTurnId, String approvalId,
                                           String toolName, Instant updatedAt);

    default boolean markResumedRunning(String taskId, String ownerInstanceId, Instant heartbeatAt) {
        return markResumedRunning(taskId, ownerInstanceId, heartbeatAt, null);
    }

    /** Atomically replaces task details when supplied, including the new durable child turn binding. */
    boolean markResumedRunning(String taskId, String ownerInstanceId, Instant heartbeatAt, Map<String, Object> details);

    List<BackgroundTaskRecord> findStaleRunning(Instant heartbeatBefore, int limit);
}
