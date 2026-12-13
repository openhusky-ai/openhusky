package dev.openhusky.core.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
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
 * Zero-dependency, virtual-thread-safe in-memory {@link RunControlPlane} supporting both
 * single-phase inline drains and generation-bound two-phase durable consumption (RFC-028 §6.3).
 */
public final class InMemoryRunControlPlane implements RunControlPlane {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryRunControlPlane.class);
    private static final int MAX_SEEN_COMMAND_IDS = 100_000;
    private static final String CANCELLED_OWNER_PREFIX = "cancelled:";

    private static final class TrackedCommand<C extends Command> {
        final C command;
        ClaimState state = ClaimState.PENDING;
        Long claimedGeneration;

        TrackedCommand(C command) {
            this.command = command;
        }
    }

    // 保留 Inject 所属会话，确保释放去重记录时与 JDBC 的会话和命令类型条件一致。
    private final ConcurrentHashMap<String, String> seenCommandIds = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> seenCommandOrder = new ConcurrentLinkedQueue<>();
    private final AtomicInteger seenCommandCount = new AtomicInteger();
    private final ConcurrentHashMap<String, List<TrackedCommand<Command.Steer>>> steerLists = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> steerLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Queue<Command.FollowUp>> followUpQueues = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<Command.Abort>> abortLists = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> abortLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<TrackedCommand<Command.Inject>>> injectLists = new ConcurrentHashMap<>();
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
        if (!recordCommandIdIfAbsent(command)) {
            return false;
        }
        String sessionId = command.sessionId();
        if (command instanceof Command.Steer steer) {
            ReentrantLock lock = steerLocks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
            lock.lock();
            try {
                steerLists.computeIfAbsent(sessionId, ignored -> new ArrayList<>())
                        .add(new TrackedCommand<>(steer));
            } finally {
                lock.unlock();
            }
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
                injectLists.computeIfAbsent(sessionId, ignored -> new ArrayList<>())
                        .add(new TrackedCommand<>(inject));
            } finally {
                lock.unlock();
            }
        } else {
            throw new IllegalStateException("Unhandled RunControlPlane.Command: " + command);
        }
        fireNudges(sessionId);
        return true;
    }

    private boolean recordCommandIdIfAbsent(Command command) {
        String commandId = command.commandId();
        String injectSession = command instanceof Command.Inject ? command.sessionId() : "";
        if (seenCommandIds.putIfAbsent(commandId, injectSession) != null) {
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
        ReentrantLock lock = steerLocks.get(sessionId);
        if (lock == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<TrackedCommand<Command.Steer>> list = steerLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            List<Command.Steer> drained = new ArrayList<>();
            Iterator<TrackedCommand<Command.Steer>> it = list.iterator();
            while (it.hasNext()) {
                TrackedCommand<Command.Steer> tc = it.next();
                if (tc.state == ClaimState.PENDING && tc.command.targetTurnId() == null) {
                    tc.state = ClaimState.COMMITTED;
                    drained.add(tc.command);
                    it.remove();
                }
            }
            return drained.isEmpty() ? List.of() : List.copyOf(drained);
        } finally {
            lock.unlock();
        }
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
            List<TrackedCommand<Command.Inject>> list = injectLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            List<Command.Inject> drained = new ArrayList<>();
            Iterator<TrackedCommand<Command.Inject>> it = list.iterator();
            while (it.hasNext()) {
                TrackedCommand<Command.Inject> tc = it.next();
                if (tc.state == ClaimState.PENDING && tc.command.targetTurnId() == null) {
                    tc.state = ClaimState.COMMITTED;
                    drained.add(tc.command);
                    it.remove();
                }
            }
            return drained.isEmpty() ? List.of() : List.copyOf(drained);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, long generation) {
        return claimSteerInFlight(sessionId, targetTurnId, null, generation);
    }

    @Override
    public List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, String incarnation, long generation) {
        if (sessionId == null) {
            return List.of();
        }
        ReentrantLock lock = steerLocks.get(sessionId);
        if (lock == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<TrackedCommand<Command.Steer>> list = steerLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            List<Command.Steer> claimed = new ArrayList<>();
            for (TrackedCommand<Command.Steer> tc : list) {
                if (tc.state == ClaimState.PENDING && matchesTurnTarget(tc.command, targetTurnId, incarnation)) {
                    tc.state = ClaimState.IN_FLIGHT;
                    tc.claimedGeneration = generation;
                    claimed.add(tc.command);
                }
            }
            return claimed.isEmpty() ? List.of() : List.copyOf(claimed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, long generation) {
        return claimInjectInFlight(sessionId, targetTurnId, null, generation);
    }

    @Override
    public List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, String incarnation, long generation) {
        if (sessionId == null) {
            return List.of();
        }
        ReentrantLock lock = injectLocks.get(sessionId);
        if (lock == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<TrackedCommand<Command.Inject>> list = injectLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            List<Command.Inject> claimed = new ArrayList<>();
            for (TrackedCommand<Command.Inject> tc : list) {
                if (tc.state == ClaimState.PENDING && matchesTurnTarget(tc.command, targetTurnId, incarnation)) {
                    tc.state = ClaimState.IN_FLIGHT;
                    tc.claimedGeneration = generation;
                    claimed.add(tc.command);
                }
            }
            return claimed.isEmpty() ? List.of() : List.copyOf(claimed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int commitInFlightCommands(String sessionId, Collection<String> commandIds, long generation) {
        if (sessionId == null || commandIds == null || commandIds.isEmpty()) {
            return 0;
        }
        Set<String> targets = new HashSet<>(commandIds);
        int committed = 0;
        committed += commitInFlightList(steerLocks.get(sessionId), steerLists.get(sessionId), targets, generation);
        committed += commitInFlightList(injectLocks.get(sessionId), injectLists.get(sessionId), targets, generation);
        return committed;
    }

    private <C extends Command> int commitInFlightList(
            ReentrantLock lock,
            List<TrackedCommand<C>> list,
            Set<String> targets,
            long generation
    ) {
        if (lock == null || list == null) {
            return 0;
        }
        lock.lock();
        try {
            int count = 0;
            Iterator<TrackedCommand<C>> it = list.iterator();
            while (it.hasNext()) {
                TrackedCommand<C> tc = it.next();
                if (tc.state == ClaimState.IN_FLIGHT
                        && tc.claimedGeneration != null
                        && tc.claimedGeneration == generation
                        && targets.contains(tc.command.commandId())) {
                    tc.state = ClaimState.COMMITTED;
                    it.remove();
                    count++;
                }
            }
            return count;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int releaseInFlightForStaleGeneration(String sessionId, String targetTurnId, long generation,
                                                 Collection<String> committed) {
        return releaseInFlightForStaleGeneration(sessionId, targetTurnId, null, generation, committed);
    }

    @Override
    public int releaseInFlightForStaleGeneration(
            String sessionId,
            String targetTurnId,
            String incarnation,
            long currentGeneration,
            Collection<String> alreadyCommittedCommandIds
    ) {
        if (sessionId == null) {
            return 0;
        }
        Set<String> committedIds = (alreadyCommittedCommandIds == null || alreadyCommittedCommandIds.isEmpty())
                ? Set.of()
                : new HashSet<>(alreadyCommittedCommandIds);
        int released = 0;
        released += releaseStaleInList(
                steerLocks.get(sessionId), steerLists.get(sessionId), targetTurnId, incarnation, currentGeneration, committedIds);
        released += releaseStaleInList(
                injectLocks.get(sessionId), injectLists.get(sessionId), targetTurnId, incarnation, currentGeneration, committedIds);
        return released;
    }

    private <C extends Command> int releaseStaleInList(
            ReentrantLock lock,
            List<TrackedCommand<C>> list,
            String targetTurnId,
            String incarnation,
            long currentGeneration,
            Set<String> committedIds
    ) {
        if (lock == null || list == null) {
            return 0;
        }
        lock.lock();
        try {
            int released = 0;
            Iterator<TrackedCommand<C>> it = list.iterator();
            while (it.hasNext()) {
                TrackedCommand<C> tc = it.next();
                if (tc.state != ClaimState.IN_FLIGHT || tc.claimedGeneration == null
                        || tc.claimedGeneration >= currentGeneration) {
                    continue;
                }
                if (!matchesTurnTarget(tc.command, targetTurnId, incarnation)) {
                    continue;
                }
                if (committedIds.contains(tc.command.commandId())) {
                    tc.state = ClaimState.COMMITTED;
                    it.remove();
                } else {
                    tc.state = ClaimState.PENDING;
                    tc.claimedGeneration = null;
                    released++;
                }
            }
            return released;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int cancelTargetedForTurn(String sessionId, String targetTurnId) {
        return cancelTargetedForTurn(sessionId, targetTurnId, null);
    }

    @Override
    public int cancelTargetedForTurn(String sessionId, String targetTurnId, String incarnation) {
        if (sessionId == null || targetTurnId == null || targetTurnId.isBlank()) {
            return 0;
        }
        return removeTargeted(sessionId, targetTurnId, incarnation, true);
    }

    public void purgeTargeted(String sessionId, String targetTurnId, String incarnation) {
        removeTargeted(sessionId, targetTurnId, incarnation, false);
    }

    private int removeTargeted(String sessionId, String targetTurnId, String incarnation, boolean cancelInFlight) {
        int cancelled = 0;
        ReentrantLock steerLock = steerLocks.get(sessionId);
        if (steerLock != null) {
            steerLock.lock();
            try {
                List<TrackedCommand<Command.Steer>> list = steerLists.get(sessionId);
                if (list != null) {
                    Iterator<TrackedCommand<Command.Steer>> it = list.iterator();
                    while (it.hasNext()) {
                        TrackedCommand<Command.Steer> tc = it.next();
                        if (targetTurnId.equals(tc.command.targetTurnId())
                                && Objects.equals(incarnation, tc.command.targetIncarnation())) {
                            tc.state = ClaimState.COMMITTED;
                            it.remove();
                            cancelled++;
                        }
                    }
                }
            } finally {
                steerLock.unlock();
            }
        }
        ReentrantLock injectLock = injectLocks.get(sessionId);
        if (injectLock != null) {
            injectLock.lock();
            try {
                List<TrackedCommand<Command.Inject>> list = injectLists.get(sessionId);
                if (list != null) {
                    Iterator<TrackedCommand<Command.Inject>> it = list.iterator();
                    while (it.hasNext()) {
                        TrackedCommand<Command.Inject> tc = it.next();
                        if (targetTurnId.equals(tc.command.targetTurnId())
                                && Objects.equals(incarnation, tc.command.targetIncarnation())) {
                            tc.state = ClaimState.COMMITTED;
                            it.remove();
                            cancelled++;
                        } else if (cancelInFlight && tc.command.targetTurnId() == null && tc.state == ClaimState.IN_FLIGHT) {
                            if (tc.command.discardOnAbort()) {
                                it.remove();
                                cancelled++;
                                continue;
                            }
                            // Preserve unconsumed session-scoped non-abortable notifications for the next turn
                            tc.state = ClaimState.PENDING;
                            tc.claimedGeneration = null;
                        }
                    }
                }
            } finally {
                injectLock.unlock();
            }
        }
        ReentrantLock abortLock = abortLocks.get(sessionId);
        if (abortLock != null) {
            abortLock.lock();
            try {
                var aborts = abortLists.get(sessionId);
                int size = aborts.size();
                aborts.removeIf(cmd -> targetTurnId.equals(cmd.runId()) && incarnation != null
                        && incarnation.equals(cmd.targetIncarnation()));
                cancelled += size - aborts.size();
            } finally {
                abortLock.unlock();
            }
        }
        return cancelled;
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
            List<TrackedCommand<Command.Inject>> list = injectLists.get(sessionId);
            if (list == null || list.isEmpty()) {
                return;
            }
            list.removeIf(tc -> tc.state == ClaimState.PENDING && tc.command.targetTurnId() == null && tc.command.discardOnAbort());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void releaseConsumedInject(String sessionId, String commandId) {
        if (sessionId == null || sessionId.isBlank() || commandId == null || commandId.isBlank()) {
            return;
        }
        ReentrantLock lock = injectLocks.get(sessionId);
        if (lock == null) {
            return;
        }
        lock.lock();
        try {
            List<TrackedCommand<Command.Inject>> list = injectLists.get(sessionId);
            if (list != null) {
                for (var it = list.iterator(); it.hasNext();) {
                    var tracked = it.next();
                    if (!commandId.equals(tracked.command.commandId())) {
                        continue;
                    }
                    if (tracked.state == ClaimState.PENDING) {
                        return;
                    }
                    it.remove();
                    break;
                }
            }
            if (seenCommandIds.remove(commandId, sessionId)) {
                seenCommandCount.decrementAndGet();
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void unclaimInjects(String sessionId, List<Command.Inject> injects) {
        if (sessionId == null || injects == null || injects.isEmpty()) {
            return;
        }
        List<TrackedCommand<Command.Inject>> valid = new ArrayList<>(injects.size());
        for (Command.Inject cmd : injects) {
            if (cmd != null) {
                valid.add(new TrackedCommand<>(cmd));
            }
        }
        if (valid.isEmpty()) {
            return;
        }
        ReentrantLock lock = injectLocks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            List<TrackedCommand<Command.Inject>> list = injectLists.computeIfAbsent(
                    sessionId, ignored -> new ArrayList<>());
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
        return pollAbort(sessionId, runId, null);
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId, String incarnation) {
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
                if (candidate.runId() == null || (Objects.equals(candidate.runId(), runId)
                        && Objects.equals(candidate.targetIncarnation(), incarnation))) {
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

    private static boolean matchesTurnTarget(Command command, String turnId, String incarnation) {
        String target = command instanceof Command.Steer steer ? steer.targetTurnId()
                : ((Command.Inject) command).targetTurnId();
        return target == null || (target.equals(turnId) && Objects.equals(command.targetIncarnation(), incarnation));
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
