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

    /**
     * Returns {@code true} if this store supports atomic RFC-033 server-side durable binding
     * ({@code durable_incarnation}). Existing third-party stores default to {@code false}.
     */
    default boolean supportsDurableBinding() {
        return false;
    }

    /**
     * Atomically writes a durable task binding (task, owner, server-side {@code durableIncarnation}).
     * Never writes {@code durableIncarnation} into {@code task.metadata()} and refuses to overwrite
     * conflicting bindings.
     */
    default void saveDurableBinding(A2aTask task, Principal owner, String durableIncarnation) {
        throw new UnsupportedOperationException("A2aTaskStore does not support RFC-033 durable bindings");
    }

    /**
     * Returns the server-side {@code durable_incarnation} bound to {@code taskId}, or empty for
     * legacy Direct tasks.
     */
    default Optional<String> getDurableIncarnation(String taskId) {
        return Optional.empty();
    }
}
