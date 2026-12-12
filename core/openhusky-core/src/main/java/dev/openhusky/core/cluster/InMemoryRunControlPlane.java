package dev.openhusky.core.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Zero-dependency, virtual-thread-safe in-memory {@link RunControlPlane}.
 */
public final class InMemoryRunControlPlane implements RunControlPlane {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryRunControlPlane.class);
    private static final int MAX_SEEN_COMMAND_IDS = 100_000;
    private static final String CANCELLED_OWNER_PREFIX = "cancelled:";

    private final Set<String> seenCommandIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<String> seenCommandOrder = new ConcurrentLinkedQueue<>();
    private final AtomicInteger seenCommandCount = new AtomicInteger();
    private final ConcurrentHashMap<String, Queue<Command.Steer>> steerQueues = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Queue<Command.FollowUp>> followUpQueues = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<Command.Abort>> abortLists = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> abortLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<Command.Inject>> injectLists = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> injectLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> claimedApprovals = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> nudgeListeners = new ConcurrentHashMap<>();

    @Override
    public void publish(Command command) {
        publishIdempotent(command);
    }

    @Override
    public boolean publishIdempotent(Command command) {
        Objects.requireNonNull(command, "command");
        if (!recordCommandIdIfAbsent(command.commandId())) {
            return false;
        }
        String sessionId = command.sessionId();
        if (command instanceof Command.Steer steer) {
            steerQueues.computeIfAbsent(sessionId, ignored -> new ConcurrentLinkedQueue<>()).offer(steer);
        } else if (command instanceof Command.FollowUp followUp) {
            followUpQueues.computeIfAbsent(sessionId, ignored -> new ConcurrentLinkedQueue<>()).offer(followUp);
        } else if (command instanceof Command.Abort abort) {
            ReentrantLock lock = abortLocks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
            lock.lock();
            try {
                abortLists.computeIfAbsent(sessionId, ignored -> new ArrayList<>()).add(abort);
            } finally {
                lock.unlock();
            }
        } else if (command instanceof Command.Inject inject) {
            ReentrantLock lock = injectLocks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
            lock.lock();
            try {
                injectLists.computeIfAbsent(sessionId, ignored -> new ArrayList<>()).add(inject);
            } finally {
                lock.unlock();
            }
        } else {
            throw new IllegalStateException("Unhandled RunControlPlane.Command: " + command);
        }
        fireNudges(sessionId);
        return true;
    }

    private boolean recordCommandIdIfAbsent(String commandId) {
        if (!seenCommandIds.add(commandId)) {
            return false;
        }
        seenCommandOrder.offer(commandId);
        if (seenCommandCount.incrementAndGet() > MAX_SEEN_COMMAND_IDS) {
            String evicted = seenCommandOrder.poll();
            if (evicted != null) {
                seenCommandIds.remove(evicted);
                seenCommandCount.decrementAndGet();
            }
        }
        return true;
    }

    @Override
    public List<Command.Steer> drainSteer(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        Queue<Command.Steer> queue = steerQueues.get(sessionId);
        if (queue == null) {
            return List.of();
        }
        List<Command.Steer> drained = new ArrayList<>();
        Command.Steer next;
        while ((next = queue.poll()) != null) {
            drained.add(next);
        }
        return drained.isEmpty() ? List.of() : List.copyOf(drained);
    }

    @Override
    public List<Command.Inject> drainInject(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        ReentrantLock lock = injectLocks.get(sessionId);
        if (lock == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<Command.Inject> list = injectLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            List<Command.Inject> drained = List.copyOf(list);
            list.clear();
            return drained;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void discardAbortableInjects(String sessionId) {
        if (sessionId == null) {
            return;
        }
        ReentrantLock lock = injectLocks.get(sessionId);
        if (lock == null) {
            return;
        }
        lock.lock();
        try {
            List<Command.Inject> list = injectLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return;
            }
            list.removeIf(Command.Inject::discardOnAbort);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void releaseConsumedInject(String sessionId, String commandId) {
        if (commandId == null || commandId.isBlank()) {
            return;
        }
        if (sessionId != null) {
            ReentrantLock lock = injectLocks.get(sessionId);
            if (lock != null) {
                lock.lock();
                try {
                    List<Command.Inject> list = injectLists.get(sessionId);
                    if (list != null) {
                        list.removeIf(cmd -> commandId.equals(cmd.commandId()));
                    }
                } finally {
                    lock.unlock();
                }
            }
        }
        if (seenCommandIds.remove(commandId)) {
            seenCommandCount.updateAndGet(c -> Math.max(0, c - 1));
        }
    }

    @Override
    public void unclaimInjects(String sessionId, List<Command.Inject> injects) {
        if (sessionId == null || injects == null || injects.isEmpty()) {
            return;
        }
        List<Command.Inject> valid = new ArrayList<>(injects.size());
        for (Command.Inject cmd : injects) {
            if (cmd != null) {
                valid.add(cmd);
            }
        }
        if (valid.isEmpty()) {
            return;
        }
        ReentrantLock lock = injectLocks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            List<Command.Inject> list = injectLists.computeIfAbsent(sessionId, ignored -> new ArrayList<>());
            list.addAll(0, valid);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Command.FollowUp> pollFollowUp(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        Queue<Command.FollowUp> queue = followUpQueues.get(sessionId);
        if (queue == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(queue.poll());
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        ReentrantLock lock = abortLocks.get(sessionId);
        if (lock == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            List<Command.Abort> list = abortLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return Optional.empty();
            }
            Iterator<Command.Abort> it = list.iterator();
            while (it.hasNext()) {
                Command.Abort candidate = it.next();
                if (candidate.runId() == null || Objects.equals(candidate.runId(), runId)) {
                    it.remove();
                    return Optional.of(candidate);
                }
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(ownerId, "ownerId");
        String claimKey = sessionId + ":" + approvalId;
        return claimedApprovals.putIfAbsent(claimKey, ownerId) == null;
    }

    @Override
    public boolean markApprovalCancelled(String sessionId, String approvalId, String actorId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        String effectiveActor = (actorId != null && !actorId.isBlank()) ? actorId.trim() : "unknown";
        String marker = CANCELLED_OWNER_PREFIX + effectiveActor;
        String claimKey = sessionId + ":" + approvalId;
        String existing = claimedApprovals.putIfAbsent(claimKey, marker);
        return existing == null || existing.startsWith(CANCELLED_OWNER_PREFIX);
    }

    @Override
    public boolean isApprovalCancelled(String sessionId, String approvalId) {
        if (sessionId == null || approvalId == null) {
            return false;
        }
        String existing = claimedApprovals.get(sessionId + ":" + approvalId);
        return existing != null && existing.startsWith(CANCELLED_OWNER_PREFIX);
    }

    @Override
    public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(onNudge, "onNudge");
        CopyOnWriteArrayList<Runnable> listeners = nudgeListeners.computeIfAbsent(
                sessionId, ignored -> new CopyOnWriteArrayList<>());
        listeners.add(onNudge);
        return () -> {
            listeners.remove(onNudge);
            if (listeners.isEmpty()) {
                nudgeListeners.remove(sessionId, listeners);
            }
        };
    }

    private void fireNudges(String sessionId) {
        CopyOnWriteArrayList<Runnable> listeners = nudgeListeners.get(sessionId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.warn("Control-plane nudge listener threw exception for session '{}': {}",
                        sessionId, ex.getMessage(), ex);
            }
        }
    }
}
