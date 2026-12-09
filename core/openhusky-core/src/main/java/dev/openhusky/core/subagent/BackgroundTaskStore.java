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
    boolean markTerminalIfRunning(String taskId,
                                  BackgroundTaskStatus status,
                                  String resultText,
                                  String errorMessage,
                                  Map<String, Object> details,
                                  Instant completedAt);

    boolean markSuspendedIfRunning(String taskId, String approvalId, String toolName, Instant updatedAt);

    boolean markResumedRunning(String taskId, String ownerInstanceId, Instant heartbeatAt);

    List<BackgroundTaskRecord> findStaleRunning(Instant heartbeatBefore, int limit);
}
