package dev.openhusky.a2a.server;

import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.core.tool.Principal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, bounded, virtual-thread-friendly in-memory {@link A2aTaskStore} using {@link ReentrantLock}.
 */
public final class InMemoryA2aTaskStore implements A2aTaskStore {

    public static final int DEFAULT_MAX_TASKS = 10_000;

    private record TaskEntry(A2aTask task, Principal owner, String durableIncarnation) {}

    private final int maxTasks;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, String> latestTaskByContext = new HashMap<>();
    private final LinkedHashMap<String, TaskEntry> tasks;

    public InMemoryA2aTaskStore() {
        this(DEFAULT_MAX_TASKS);
    }

    public InMemoryA2aTaskStore(int maxTasks) {
        if (maxTasks <= 0) {
            throw new IllegalArgumentException("maxTasks must be positive: " + maxTasks);
        }
        this.maxTasks = maxTasks;
        this.tasks = new LinkedHashMap<>(Math.min(maxTasks, 256), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, TaskEntry> eldest) {
                if (size() > InMemoryA2aTaskStore.this.maxTasks) {
                    String ctx = eldest.getValue().task().contextId();
                    if (eldest.getKey().equals(latestTaskByContext.get(ctx))) {
                        latestTaskByContext.remove(ctx);
                    }
                    return true;
                }
                return false;
            }
        };
    }

    public int size() {
        lock.lock();
        try {
            return tasks.size();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void save(A2aTask task, Principal owner) {
        Objects.requireNonNull(task, "task");
        Principal effectiveOwner = owner == null ? Principal.anonymous() : owner;
        lock.lock();
        try {
            TaskEntry existing = tasks.get(task.id());
            if (existing != null && existing.durableIncarnation() != null) {
                throw new IllegalStateException(
                        "Cannot overwrite durable-bound A2A task '" + task.id() + "' via Direct save()");
            }
            Principal preservedOwner = existing != null ? existing.owner() : effectiveOwner;
            tasks.put(task.id(), new TaskEntry(task, preservedOwner, null));
            latestTaskByContext.put(task.contextId(), task.id());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<A2aTask> get(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry entry = tasks.get(taskId);
            return entry != null ? Optional.of(entry.task()) : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Principal> getOwner(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry entry = tasks.get(taskId);
            return entry != null ? Optional.of(entry.owner()) : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<A2aTask> findLatestByContextId(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            String taskId = latestTaskByContext.get(contextId);
            if (taskId != null) {
                TaskEntry entry = tasks.get(taskId);
                if (entry != null) {
                    return Optional.of(entry.task());
                }
            }
            // Fallback scan in case the latest task was evicted while an older one remains
            A2aTask latest = null;
            for (TaskEntry entry : tasks.values()) {
                if (contextId.equals(entry.task().contextId())) {
                    latest = entry.task();
                }
            }
            if (latest != null) {
                latestTaskByContext.put(contextId, latest.id());
            }
            return Optional.ofNullable(latest);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<A2aTask> updateStatus(String taskId, A2aTaskStatus status) {
        Objects.requireNonNull(status, "status");
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry existing = tasks.get(taskId);
            if (existing == null) {
                return Optional.empty();
            }
            A2aTask current = existing.task();
            // Do not allow racing updates to overwrite an already-terminal state.
            if (current.status().state().isTerminal()) {
                return Optional.of(current);
            }
            List<A2aMessage> history = appendMessageIfNew(current.history(), status.message());
            A2aTask updated = new A2aTask(
                    current.id(),
                    current.contextId(),
                    status,
                    current.artifacts(),
                    history,
                    current.metadata()
            );
            tasks.put(taskId, new TaskEntry(updated, existing.owner(), existing.durableIncarnation()));
            latestTaskByContext.put(updated.contextId(), updated.id());
            return Optional.of(updated);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<A2aTask> appendArtifact(String taskId, A2aArtifact artifact, boolean append) {
        Objects.requireNonNull(artifact, "artifact");
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry existing = tasks.get(taskId);
            if (existing == null) {
                return Optional.empty();
            }
            A2aTask current = existing.task();
            List<A2aArtifact> artifacts = new ArrayList<>(current.artifacts());
            int matchIndex = -1;
            for (int i = 0; i < artifacts.size(); i++) {
                if (artifacts.get(i).artifactId().equals(artifact.artifactId())) {
                    matchIndex = i;
                    break;
                }
            }
            if (matchIndex >= 0) {
                A2aArtifact merged = append ? artifacts.get(matchIndex).mergeAppend(artifact) : artifact;
                artifacts.set(matchIndex, merged);
            } else {
                artifacts.add(artifact);
            }
            A2aTask updated = new A2aTask(
                    current.id(),
                    current.contextId(),
                    current.status(),
                    artifacts,
                    current.history(),
                    current.metadata()
            );
            tasks.put(taskId, new TaskEntry(updated, existing.owner(), existing.durableIncarnation()));
            return Optional.of(updated);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<A2aTask> appendHistory(String taskId, A2aMessage message) {
        if (taskId == null || taskId.isBlank() || message == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry existing = tasks.get(taskId);
            if (existing == null) {
                return Optional.empty();
            }
            A2aTask current = existing.task();
            List<A2aMessage> history = appendMessageIfNew(current.history(), message);
            A2aTask updated = new A2aTask(
                    current.id(),
                    current.contextId(),
                    current.status(),
                    current.artifacts(),
                    history,
                    current.metadata()
            );
            tasks.put(taskId, new TaskEntry(updated, existing.owner(), existing.durableIncarnation()));
            return Optional.of(updated);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<A2aTask> mergeMetadata(String taskId, Map<String, Object> extraMetadata) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry existing = tasks.get(taskId);
            if (existing == null) {
                return Optional.empty();
            }
            A2aTask updated = existing.task().withMetadata(extraMetadata);
            tasks.put(taskId, new TaskEntry(updated, existing.owner(), existing.durableIncarnation()));
            return Optional.of(updated);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsDurableBinding() {
        return true;
    }

    @Override
    public void saveDurableBinding(A2aTask task, Principal owner, String durableIncarnation) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(owner, "owner");
        if (durableIncarnation == null || durableIncarnation.isBlank()) {
            throw new IllegalArgumentException("durableIncarnation must not be blank");
        }
        lock.lock();
        try {
            TaskEntry existing = tasks.get(task.id());
            if (existing != null) {
                if (!durableIncarnation.equals(existing.durableIncarnation())
                        || !Objects.equals(task.contextId(), existing.task().contextId())
                        || !Objects.equals(owner.id(), existing.owner().id())
                        || !Objects.equals(owner.tenantId(), existing.owner().tenantId())) {
                    throw new IllegalStateException(
                            "Conflicting A2A durable binding for taskId '" + task.id() + "'");
                }
            }
            tasks.put(task.id(), new TaskEntry(task, owner, durableIncarnation));
            latestTaskByContext.put(task.contextId(), task.id());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> getDurableIncarnation(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            TaskEntry entry = tasks.get(taskId);
            return entry == null ? Optional.empty() : Optional.ofNullable(entry.durableIncarnation());
        } finally {
            lock.unlock();
        }
    }

    private static List<A2aMessage> appendMessageIfNew(List<A2aMessage> existing, A2aMessage message) {
        if (message == null) {
            return existing;
        }
        if (!existing.isEmpty()) {
            A2aMessage last = existing.get(existing.size() - 1);
            if (message.messageId() != null && message.messageId().equals(last.messageId())) {
                return existing;
            }
        }
        List<A2aMessage> copy = new ArrayList<>(existing.size() + 1);
        copy.addAll(existing);
        copy.add(message);
        return copy;
    }
}
