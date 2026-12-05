package dev.openhusky.a2a.server;

import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.core.tool.Principal;

import java.util.Map;
import java.util.Optional;

/**
 * Storage SPI tracking A2A tasks, their status/artifacts/history, and owning {@link Principal}
 * for fail-closed {@link dev.openhusky.core.runtime.SessionAccessPolicy} enforcement.
 */
public interface A2aTaskStore {

    /**
     * Persists or replaces a task along with its owning {@link Principal}.
     */
    void save(A2aTask task, Principal owner);

    /**
     * Persists or replaces a task owned by {@link Principal#anonymous()}.
     */
    default void save(A2aTask task) {
        save(task, Principal.anonymous());
    }

    /**
     * Looks up a task by its unique {@code taskId}.
     */
    Optional<A2aTask> get(String taskId);

    /**
     * Returns the owning {@link Principal} recorded for {@code taskId}, if present.
     */
    Optional<Principal> getOwner(String taskId);

    /**
     * Returns the most recently updated task associated with {@code contextId}, if any.
     */
    Optional<A2aTask> findLatestByContextId(String contextId);

    /**
     * Updates the status of {@code taskId} (and appends {@code status.message()} to history when non-null).
     */
    Optional<A2aTask> updateStatus(String taskId, A2aTaskStatus status);

    /**
     * Appends or merges an artifact onto {@code taskId}.
     */
    Optional<A2aTask> appendArtifact(String taskId, A2aArtifact artifact, boolean append);

    /**
     * Appends a message to the task's conversation history.
     */
    Optional<A2aTask> appendHistory(String taskId, A2aMessage message);

    /**
     * Merges additional metadata entries onto {@code taskId}.
     */
    Optional<A2aTask> mergeMetadata(String taskId, Map<String, Object> extraMetadata);
}
