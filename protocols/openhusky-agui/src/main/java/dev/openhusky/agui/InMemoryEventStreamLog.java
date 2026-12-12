package dev.openhusky.agui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Zero-dependency, virtual-thread-safe in-memory {@link EventStreamLog} backed by a bounded
 * per-run ring buffer with TTL retention and lock-free listener dispatch.
 */
public final class InMemoryEventStreamLog implements EventStreamLog {

    public static final int DEFAULT_MAX_EVENTS_PER_RUN = 2000;
    public static final Duration DEFAULT_RETENTION_TTL = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(InMemoryEventStreamLog.class);
    private static final int SWEEP_INTERVAL_OPS = 64;

    private final int maxEventsPerRun;
    private final Duration retentionTtl;
    private final Clock clock;

    private final ConcurrentHashMap<String, RunBuffer> buffers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Consumer<SequencedEvent>>> eventListeners =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> terminalListeners =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> runToThread = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeRunByThread = new ConcurrentHashMap<>();
    private final AtomicInteger opCounter = new AtomicInteger();

    public InMemoryEventStreamLog() {
        this(DEFAULT_MAX_EVENTS_PER_RUN, DEFAULT_RETENTION_TTL, Clock.systemUTC());
    }

    public InMemoryEventStreamLog(int maxEventsPerRun, Duration retentionTtl) {
        this(maxEventsPerRun, retentionTtl, Clock.systemUTC());
    }

    public InMemoryEventStreamLog(int maxEventsPerRun, Duration retentionTtl, Clock clock) {
        if (maxEventsPerRun <= 0) {
            throw new IllegalArgumentException("maxEventsPerRun must be positive: " + maxEventsPerRun);
        }
        Objects.requireNonNull(retentionTtl, "retentionTtl");
        if (retentionTtl.isZero() || retentionTtl.isNegative()) {
            throw new IllegalArgumentException("retentionTtl must be positive: " + retentionTtl);
        }
        this.maxEventsPerRun = maxEventsPerRun;
        this.retentionTtl = retentionTtl;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public int maxEventsPerRun() {
        return maxEventsPerRun;
    }

    public Duration retentionTtl() {
        return retentionTtl;
    }

    @Override
    public WriterClaimResult claimWriterGeneration(String runId, String threadId, long writerGeneration) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        maybeSweepExpired();

        Instant now = clock.instant();
        RunBuffer buffer = buffers.computeIfAbsent(validRunId, ignored -> new RunBuffer(now));
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffer.resetLocked(now);
            }
            if (writerGeneration < buffer.writerGeneration) {
                throw new StaleStreamWriteException(validRunId, writerGeneration, buffer.writerGeneration);
            }
            buffer.writerGeneration = writerGeneration;
            buffer.lastUpdatedAt = now;
            if (threadId != null && !threadId.isBlank()) {
                runToThread.put(validRunId, threadId);
                if (!buffer.terminal) {
                    activeRunByThread.put(threadId, validRunId);
                }
            }
            return new WriterClaimResult(
                    buffer.writerGeneration,
                    buffer.nextSeq - 1L,
                    buffer.openSpans,
                    buffer.terminal
            );
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public long appendFenced(String runId,
                             long writerGeneration,
                             AgUiEvent event,
                             OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        Objects.requireNonNull(event, "event");
        maybeSweepExpired();

        Instant now = clock.instant();
        RunBuffer buffer = buffers.computeIfAbsent(validRunId, ignored -> new RunBuffer(now));
        SequencedEvent sequenced;
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffer.resetLocked(now);
            }
            if (writerGeneration < buffer.writerGeneration) {
                throw new StaleStreamWriteException(validRunId, writerGeneration, buffer.writerGeneration);
            }
            buffer.writerGeneration = writerGeneration;
            long seq = buffer.nextSeq++;
            sequenced = new SequencedEvent(seq, event);
            buffer.events.addLast(sequenced);
            while (buffer.events.size() > maxEventsPerRun) {
                SequencedEvent evicted = buffer.events.pollFirst();
                if (evicted != null) {
                    buffer.trimmedThroughSeq = evicted.sequenceId();
                }
            }
            if (openSpans != null) {
                buffer.openSpans = openSpans;
            }
            buffer.lastUpdatedAt = now;
        } finally {
            buffer.lock.unlock();
        }

        dispatchEventListeners(validRunId, sequenced);
        return sequenced.sequenceId();
    }

    @Override
    public void updateOpenSpans(String runId, long writerGeneration, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        Instant now = clock.instant();
        RunBuffer buffer = buffers.computeIfAbsent(validRunId, ignored -> new RunBuffer(now));
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffer.resetLocked(now);
            }
            if (writerGeneration < buffer.writerGeneration) {
                throw new StaleStreamWriteException(validRunId, writerGeneration, buffer.writerGeneration);
            }
            buffer.writerGeneration = writerGeneration;
            buffer.openSpans = openSpans != null ? openSpans : OpenSpansSnapshot.EMPTY;
            buffer.lastUpdatedAt = now;
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public OpenSpansSnapshot loadOpenSpans(String runId) {
        if (runId == null || runId.isBlank()) {
            return OpenSpansSnapshot.EMPTY;
        }
        RunBuffer buffer = buffers.get(runId);
        if (buffer == null) {
            return OpenSpansSnapshot.EMPTY;
        }
        Instant now = clock.instant();
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffers.remove(runId, buffer);
                return OpenSpansSnapshot.EMPTY;
            }
            return buffer.openSpans;
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public long writerGeneration(String runId) {
        if (runId == null || runId.isBlank()) {
            return 0L;
        }
        RunBuffer buffer = buffers.get(runId);
        if (buffer == null) {
            return 0L;
        }
        Instant now = clock.instant();
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffers.remove(runId, buffer);
                return 0L;
            }
            return buffer.writerGeneration;
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public void markTerminalFenced(String runId, long writerGeneration) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        Instant now = clock.instant();
        RunBuffer buffer = buffers.computeIfAbsent(validRunId, ignored -> new RunBuffer(now));
        buffer.lock.lock();
        try {
            if (writerGeneration < buffer.writerGeneration) {
                throw new StaleStreamWriteException(validRunId, writerGeneration, buffer.writerGeneration);
            }
            buffer.writerGeneration = writerGeneration;
            buffer.openSpans = OpenSpansSnapshot.EMPTY;
            buffer.terminal = true;
            buffer.terminalAt = now;
            buffer.lastUpdatedAt = now;
        } finally {
            buffer.lock.unlock();
        }
        notifyTerminalCleanupAndListeners(validRunId);
    }

    @Override
    public int purgeStaleUnterminated(Instant updatedBefore) {
        Objects.requireNonNull(updatedBefore, "updatedBefore");
        int purged = 0;
        Iterator<Map.Entry<String, RunBuffer>> it = buffers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RunBuffer> entry = it.next();
            String runId = entry.getKey();
            RunBuffer buf = entry.getValue();
            buf.lock.lock();
            try {
                if (!buf.terminal && buf.lastUpdatedAt != null && buf.lastUpdatedAt.isBefore(updatedBefore)) {
                    it.remove();
                    purged++;
                    String threadId = runToThread.remove(runId);
                    if (threadId != null) {
                        activeRunByThread.remove(threadId, runId);
                    }
                }
            } finally {
                buf.lock.unlock();
            }
        }
        return purged;
    }

    @Override
    public long append(String runId, AgUiEvent event) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(event, "event");
        maybeSweepExpired();

        Instant now = clock.instant();
        RunBuffer buffer = buffers.computeIfAbsent(validRunId, ignored -> new RunBuffer(now));
        SequencedEvent sequenced;
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffer.resetLocked(now);
            }
            long seq = buffer.nextSeq++;
            sequenced = new SequencedEvent(seq, event);
            buffer.events.addLast(sequenced);
            while (buffer.events.size() > maxEventsPerRun) {
                SequencedEvent evicted = buffer.events.pollFirst();
                if (evicted != null) {
                    buffer.trimmedThroughSeq = evicted.sequenceId();
                }
            }
            buffer.lastUpdatedAt = now;
        } finally {
            buffer.lock.unlock();
        }

        dispatchEventListeners(validRunId, sequenced);
        return sequenced.sequenceId();
    }

    private void dispatchEventListeners(String validRunId, SequencedEvent sequenced) {
        CopyOnWriteArrayList<Consumer<SequencedEvent>> listeners = eventListeners.get(validRunId);
        if (listeners != null && !listeners.isEmpty()) {
            for (Consumer<SequencedEvent> listener : listeners) {
                try {
                    listener.accept(sequenced);
                } catch (RuntimeException ex) {
                    log.warn("EventStreamLog listener threw exception for runId={}: {}",
                            validRunId, ex.getMessage(), ex);
                }
            }
        }
    }

    @Override
    public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
        if (runId == null || runId.isBlank() || limit <= 0) {
            return List.of();
        }
        RunBuffer buffer = buffers.get(runId);
        if (buffer == null) {
            return List.of();
        }
        Instant now = clock.instant();
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffers.remove(runId, buffer);
                return List.of();
            }
            if (buffer.events.isEmpty()) {
                return List.of();
            }
            List<SequencedEvent> result = new ArrayList<>(Math.min(limit, buffer.events.size()));
            for (SequencedEvent se : buffer.events) {
                if (se.sequenceId() > afterSequenceId) {
                    result.add(se);
                    if (result.size() >= limit) {
                        break;
                    }
                }
            }
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public void markTerminal(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        RunBuffer buffer = buffers.computeIfAbsent(runId, ignored -> new RunBuffer(now));
        buffer.lock.lock();
        try {
            buffer.openSpans = OpenSpansSnapshot.EMPTY;
            buffer.terminal = true;
            buffer.terminalAt = now;
            buffer.lastUpdatedAt = now;
        } finally {
            buffer.lock.unlock();
        }
        notifyTerminalCleanupAndListeners(runId);
    }

    private void notifyTerminalCleanupAndListeners(String runId) {
        String threadId = runToThread.get(runId);
        if (threadId != null) {
            activeRunByThread.remove(threadId, runId);
        }

        CopyOnWriteArrayList<Runnable> listeners = terminalListeners.get(runId);
        if (listeners != null && !listeners.isEmpty()) {
            for (Runnable listener : listeners) {
                try {
                    listener.run();
                } catch (RuntimeException ex) {
                    log.warn("EventStreamLog terminal listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                }
            }
        }
    }

    @Override
    public boolean hasCursor(String runId, long afterSequenceId) {
        if (runId == null || runId.isBlank() || afterSequenceId < 0L) {
            return false;
        }
        RunBuffer buffer = buffers.get(runId);
        if (buffer == null) {
            return false;
        }
        Instant now = clock.instant();
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffers.remove(runId, buffer);
                return false;
            }
            long lastSeq = buffer.nextSeq - 1L;
            return afterSequenceId >= buffer.trimmedThroughSeq && afterSequenceId <= lastSeq;
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public boolean isTerminal(String runId) {
        if (runId == null || runId.isBlank()) {
            return false;
        }
        RunBuffer buffer = buffers.get(runId);
        if (buffer == null) {
            return false;
        }
        Instant now = clock.instant();
        buffer.lock.lock();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffers.remove(runId, buffer);
                return false;
            }
            return buffer.terminal;
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        CopyOnWriteArrayList<Consumer<SequencedEvent>> list = eventListeners.computeIfAbsent(
                validRunId, ignored -> new CopyOnWriteArrayList<>());
        list.add(listener);
        return () -> {
            list.remove(listener);
            if (list.isEmpty()) {
                eventListeners.remove(validRunId, list);
            }
        };
    }

    @Override
    public AutoCloseable onTerminal(String runId, Runnable listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        if (isTerminal(validRunId)) {
            invokeTerminalListenerSafe(validRunId, listener);
            return () -> {};
        }
        AtomicBoolean fired = new AtomicBoolean(false);
        Runnable once = () -> {
            if (fired.compareAndSet(false, true)) {
                invokeTerminalListenerSafe(validRunId, listener);
            }
        };
        CopyOnWriteArrayList<Runnable> list = terminalListeners.computeIfAbsent(
                validRunId, ignored -> new CopyOnWriteArrayList<>());
        list.add(once);
        if (isTerminal(validRunId)) {
            list.remove(once);
            if (list.isEmpty()) {
                terminalListeners.remove(validRunId, list);
            }
            once.run();
            return () -> {};
        }
        return () -> {
            list.remove(once);
            if (list.isEmpty()) {
                terminalListeners.remove(validRunId, list);
            }
        };
    }

    private static void invokeTerminalListenerSafe(String runId, Runnable listener) {
        try {
            listener.run();
        } catch (RuntimeException ex) {
            log.warn("EventStreamLog terminal listener threw exception for runId={}: {}",
                    runId, ex.getMessage(), ex);
        }
    }

    @Override
    public void registerRunThread(String runId, String threadId) {
        if (runId == null || runId.isBlank() || threadId == null || threadId.isBlank()) {
            return;
        }
        runToThread.put(runId, threadId);
        activeRunByThread.put(threadId, runId);
    }

    @Override
    public Optional<String> threadIdForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(runToThread.get(runId));
    }

    @Override
    public Optional<String> activeRunIdForThread(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return Optional.empty();
        }
        String runId = activeRunByThread.get(threadId);
        if (runId == null) {
            return Optional.empty();
        }
        if (isTerminal(runId)) {
            activeRunByThread.remove(threadId, runId);
            return Optional.empty();
        }
        return Optional.of(runId);
    }

    private void maybeSweepExpired() {
        if ((opCounter.incrementAndGet() % SWEEP_INTERVAL_OPS) != 0) {
            return;
        }
        Instant now = clock.instant();
        Iterator<Map.Entry<String, RunBuffer>> it = buffers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RunBuffer> entry = it.next();
            RunBuffer buf = entry.getValue();
            if (buf.lock.tryLock()) {
                try {
                    if (isExpiredLocked(buf, now)) {
                        it.remove();
                    }
                } finally {
                    buf.lock.unlock();
                }
            }
        }
    }

    private boolean isExpiredLocked(RunBuffer buffer, Instant now) {
        return buffer.terminal
                && buffer.terminalAt != null
                && !now.isBefore(buffer.terminalAt.plus(retentionTtl));
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static void requirePositiveGeneration(long writerGeneration) {
        if (writerGeneration <= 0L) {
            throw new IllegalArgumentException("writerGeneration must be positive: " + writerGeneration);
        }
    }

    private static final class RunBuffer {
        final ReentrantLock lock = new ReentrantLock();
        final ArrayDeque<SequencedEvent> events = new ArrayDeque<>();
        long nextSeq = 1L;
        long trimmedThroughSeq = 0L;
        long writerGeneration = 0L;
        OpenSpansSnapshot openSpans = OpenSpansSnapshot.EMPTY;
        boolean terminal = false;
        Instant terminalAt;
        Instant lastUpdatedAt;

        RunBuffer(Instant createdAt) {
            this.lastUpdatedAt = createdAt;
        }

        void resetLocked(Instant now) {
            events.clear();
            nextSeq = 1L;
            trimmedThroughSeq = 0L;
            writerGeneration = 0L;
            openSpans = OpenSpansSnapshot.EMPTY;
            terminal = false;
            terminalAt = null;
            lastUpdatedAt = now;
        }
    }
}
