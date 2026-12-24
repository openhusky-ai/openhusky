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

    private record ActiveRunBinding(String runId, String incarnation) {}

    private final ConcurrentHashMap<String, RunBuffer> buffers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<EventRegistration>> eventListeners =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<TerminalRegistration>> terminalListeners =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveRunBinding> activeRunByThread = new ConcurrentHashMap<>();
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
        return claimWriterGeneration(runId, threadId, writerGeneration, null);
    }

    @Override
    public WriterClaimResult claimWriterGeneration(String runId, String threadId, long writerGeneration, String incarnation) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        maybeSweepExpired();

        Instant now = clock.instant();
        RunBuffer buffer = lockOrCreateBuffer(validRunId, now);
        try {
            if (incarnation == null && buffer.incarnation != null && !isExpiredLocked(buffer, now)) {
                throw new StaleStreamWriteException(validRunId, writerGeneration, buffer.writerGeneration);
            }
            prepareLocked(buffer, threadId, incarnation, now);
            if (writerGeneration < buffer.writerGeneration) {
                throw new StaleStreamWriteException(validRunId, writerGeneration, buffer.writerGeneration);
            }
            bindThreadLocked(buffer, validRunId, threadId);
            buffer.writerGeneration = writerGeneration;
            buffer.lastUpdatedAt = now;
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
    public long appendFenced(String runId, long writerGeneration, String incarnation,
                             AgUiEvent event,
                             OpenSpansSnapshot openSpans) {
        requirePositiveGeneration(writerGeneration);
        return appendFrame(runId, null, writerGeneration, incarnation, event, openSpans);
    }

    @Override
    public long append(String runId, AgUiEvent event) {
        return appendFrame(runId, null, 0, null, event, null);
    }

    @Override
    public long append(String runId, String expectedThreadId, AgUiEvent event) {
        return appendFrame(runId, requireNonBlank(expectedThreadId, "threadId"), 0, null, event, null);
    }

    private RunBuffer lockOrCreateBuffer(String runId, Instant now) {
        while (true) {
            RunBuffer buffer = buffers.computeIfAbsent(runId, ignored -> new RunBuffer(now));
            buffer.lock.lock();
            if (buffers.get(runId) == buffer) {
                return buffer;
            }
            buffer.lock.unlock();
        }
    }

    private RunBuffer lockExistingBuffer(String runId) {
        while (true) {
            RunBuffer buffer = buffers.get(runId);
            if (buffer == null) {
                return null;
            }
            buffer.lock.lock();
            if (buffers.get(runId) == buffer) {
                return buffer;
            }
            buffer.lock.unlock();
        }
    }

    private RunBuffer lockBufferForWrite(String runId, long generation, Instant now) {
        if (generation == 0) {
            return lockOrCreateBuffer(runId, now);
        }
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            throw new StaleStreamWriteException(runId, generation, 0);
        }
        return buffer;
    }

    private long appendFrame(String runId, String expectedThreadId, long writerGeneration, String incarnation,
                             AgUiEvent event, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(event, "event");
        maybeSweepExpired();

        Instant now = clock.instant();
        RunBuffer buffer = lockBufferForWrite(validRunId, writerGeneration, now);
        SequencedEvent sequenced;
        try {
            if (isExpiredLocked(buffer, now)) {
                buffer.resetLocked(now);
            }
            buffer.verifyWriter(validRunId, expectedThreadId, writerGeneration, incarnation);
            String threadId = event instanceof AgUiEvent.RunStarted started ? started.threadId()
                    : event instanceof AgUiEvent.RunFinished finished ? finished.threadId() : null;
            bindThreadLocked(buffer, validRunId, threadId);
            long seq = buffer.nextSeq++;
            sequenced = new SequencedEvent(seq, event, new StreamIdentity(buffer.threadId, buffer.incarnation));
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
        updateOpenSpans(runId, writerGeneration, null, openSpans);
    }

    @Override
    public void updateOpenSpans(String runId, long writerGeneration, String incarnation, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        Instant now = clock.instant();
        RunBuffer buffer = lockBufferForWrite(validRunId, writerGeneration, now);
        try {
            if (isExpiredLocked(buffer, now)) {
                buffer.resetLocked(now);
            }
            buffer.verifyWriter(validRunId, null, writerGeneration, incarnation);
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
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            return OpenSpansSnapshot.EMPTY;
        }
        Instant now = clock.instant();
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
    public Optional<StreamMetadata> streamMetadata(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            return Optional.empty();
        }
        try {
            if (isExpiredLocked(buffer, clock.instant())) {
                buffers.remove(runId, buffer);
                return Optional.empty();
            }
            return Optional.of(new StreamMetadata(buffer.threadId, buffer.writerGeneration, buffer.terminal,
                    buffer.nextSeq - 1, buffer.lastUpdatedAt, buffer.incarnation));
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public long writerGeneration(String runId) {
        return streamMetadata(runId).map(StreamMetadata::writerGeneration).orElse(0L);
    }

    @Override
    public boolean revokeWriter(String runId, long writerGeneration, String incarnation) {
        requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            return false;
        }
        try {
            if (!Objects.equals(incarnation, buffer.incarnation)) {
                throw new StaleStreamWriteException(runId, writerGeneration, buffer.writerGeneration);
            }
            if (buffer.terminal || buffer.writerGeneration != writerGeneration) {
                return false;
            }
            buffer.writerGeneration++;
            buffer.lastUpdatedAt = clock.instant();
            return true;
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public void markTerminalFenced(String runId, long writerGeneration, String incarnation) {
        requirePositiveGeneration(writerGeneration);
        finishStream(runId, null, writerGeneration, incarnation);
    }

    @Override
    public void markTerminal(String runId) {
        if (runId != null && !runId.isBlank()) {
            finishStream(runId, null, 0, null);
        }
    }

    @Override
    public void markTerminal(String runId, String expectedThreadId) {
        finishStream(runId, requireNonBlank(expectedThreadId, "threadId"), 0, null);
    }

    private void finishStream(String runId, String expectedThreadId, long writerGeneration, String incarnation) {
        String validRunId = requireNonBlank(runId, "runId");
        Instant now = clock.instant();
        RunBuffer buffer = lockBufferForWrite(validRunId, writerGeneration, now);
        StreamIdentity terminalIdentity;
        try {
            buffer.verifyWriter(validRunId, expectedThreadId, writerGeneration, incarnation);
            buffer.openSpans = OpenSpansSnapshot.EMPTY;
            buffer.terminal = true;
            buffer.terminalAt = now;
            buffer.lastUpdatedAt = now;
            terminalIdentity = new StreamIdentity(buffer.threadId, buffer.incarnation);
        } finally {
            buffer.lock.unlock();
        }
        notifyTerminalCleanupAndListeners(validRunId, terminalIdentity);
    }

    @Override
    public void purgeIncarnation(String runId, String incarnation) {
        Objects.requireNonNull(incarnation, "incarnation");
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) return;
        try {
            if (incarnation.equals(buffer.incarnation) && buffers.remove(runId, buffer)) {
                if (buffer.threadId != null) {
                    activeRunByThread.remove(buffer.threadId, new ActiveRunBinding(runId, buffer.incarnation));
                }
            }
        } finally {
            buffer.lock.unlock();
        }
    }

    @Override
    public int purgeStaleUnterminated(Instant updatedBefore) {
        Objects.requireNonNull(updatedBefore, "updatedBefore");
        int purged = 0;
        for (Map.Entry<String, RunBuffer> entry : buffers.entrySet()) {
            String runId = entry.getKey();
            RunBuffer buf = entry.getValue();
            buf.lock.lock();
            try {
                if (buffers.get(runId) == buf && !buf.terminal && buf.incarnation == null
                        && buf.lastUpdatedAt != null && buf.lastUpdatedAt.isBefore(updatedBefore)) {
                    if (buffers.remove(runId, buf)) {
                        purged++;
                        String threadId = buf.threadId;
                        if (threadId != null) {
                            activeRunByThread.remove(threadId, new ActiveRunBinding(runId, buf.incarnation));
                        }
                    }
                }
            } finally {
                buf.lock.unlock();
            }
        }
        return purged;
    }

    private void dispatchEventListeners(String validRunId, SequencedEvent sequenced) {
        CopyOnWriteArrayList<EventRegistration> listeners = eventListeners.get(validRunId);
        if (listeners != null && !listeners.isEmpty()) {
            for (EventRegistration registration : listeners) {
                try {
                    registration.listener.accept(sequenced);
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
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            return List.of();
        }
        Instant now = clock.instant();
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

    private void notifyTerminalCleanupAndListeners(String runId, StreamIdentity terminalIdentity) {
        String threadId = terminalIdentity != null ? terminalIdentity.sessionId() : null;
        if (threadId != null) {
            activeRunByThread.remove(threadId, new ActiveRunBinding(runId, terminalIdentity.incarnation()));
        }

        CopyOnWriteArrayList<TerminalRegistration> listeners = terminalListeners.get(runId);
        if (listeners != null && !listeners.isEmpty()) {
            for (TerminalRegistration registration : listeners) {
                if (registration.matches(terminalIdentity)) {
                    registration.fireOnce(runId);
                }
            }
        }
    }

    @Override
    public boolean hasCursor(String runId, long afterSequenceId) {
        if (runId == null || runId.isBlank() || afterSequenceId < 0L) {
            return false;
        }
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            return false;
        }
        Instant now = clock.instant();
        try {
            if (isExpiredLocked(buffer, now)) {
                buffers.remove(runId, buffer);
                return false;
            }
            if (buffer.events.isEmpty() && !buffer.terminal) {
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
        RunBuffer buffer = lockExistingBuffer(runId);
        if (buffer == null) {
            return false;
        }
        Instant now = clock.instant();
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
        EventRegistration registration = new EventRegistration(listener);
        eventListeners.compute(validRunId, (ignored, existing) -> {
            CopyOnWriteArrayList<EventRegistration> list =
                    existing != null ? existing : new CopyOnWriteArrayList<>();
            list.add(registration);
            return list;
        });
        return () -> eventListeners.computeIfPresent(validRunId, (ignored, existing) -> {
            existing.remove(registration);
            return existing.isEmpty() ? null : existing;
        });
    }

    @Override
    public AutoCloseable onTerminal(String runId, Runnable listener) {
        return onTerminalInternal(runId, null, listener);
    }

    @Override
    public AutoCloseable onTerminal(String runId, StreamIdentity expected, Runnable listener) {
        return onTerminalInternal(runId, Objects.requireNonNull(expected, "expected"), listener);
    }

    private AutoCloseable onTerminalInternal(String runId, StreamIdentity expected, Runnable listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        if (isMatchingTerminal(validRunId, expected)) {
            invokeTerminalListenerSafe(validRunId, listener);
            return () -> {};
        }
        TerminalRegistration registration = new TerminalRegistration(expected, listener);
        terminalListeners.compute(validRunId, (ignored, existing) -> {
            CopyOnWriteArrayList<TerminalRegistration> list =
                    existing != null ? existing : new CopyOnWriteArrayList<>();
            list.add(registration);
            return list;
        });
        if (isMatchingTerminal(validRunId, expected)) {
            terminalListeners.computeIfPresent(validRunId, (ignored, existing) -> {
                existing.remove(registration);
                return existing.isEmpty() ? null : existing;
            });
            registration.fireOnce(validRunId);
            return () -> {};
        }
        return () -> terminalListeners.computeIfPresent(validRunId, (ignored, existing) -> {
            existing.remove(registration);
            return existing.isEmpty() ? null : existing;
        });
    }

    private boolean isMatchingTerminal(String runId, StreamIdentity expected) {
        if (expected == null) {
            return isTerminal(runId);
        }
        return streamMetadata(runId)
                .map(meta -> meta.isTerminal() && expected.equals(meta.identity()))
                .orElse(false);
    }

    private static final class EventRegistration {
        private final Consumer<SequencedEvent> listener;

        EventRegistration(Consumer<SequencedEvent> listener) {
            this.listener = listener;
        }
    }

    private static final class TerminalRegistration {
        private final StreamIdentity expected;
        private final Runnable listener;
        private final AtomicBoolean fired = new AtomicBoolean(false);

        TerminalRegistration(StreamIdentity expected, Runnable listener) {
            this.expected = expected;
            this.listener = listener;
        }

        boolean matches(StreamIdentity terminalIdentity) {
            return expected == null || expected.equals(terminalIdentity);
        }

        void fireOnce(String runId) {
            if (fired.compareAndSet(false, true)) {
                invokeTerminalListenerSafe(runId, listener);
            }
        }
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
        registerRunThread(runId, threadId, null);
    }

    @Override
    public void registerRunThread(String runId, String threadId, String incarnation) {
        if (runId == null || runId.isBlank() || threadId == null || threadId.isBlank()) {
            return;
        }
        maybeSweepExpired();
        Instant now = clock.instant();
        RunBuffer buffer = lockOrCreateBuffer(runId, now);
        try {
            if (incarnation == null && !isExpiredLocked(buffer, now)
                    && (buffer.incarnation != null || buffer.writerGeneration > 0)) {
                throw new SecurityException("Run ID already belongs to a durable stream");
            }
            prepareLocked(buffer, threadId, incarnation, now);
            bindThreadLocked(buffer, runId, threadId);
        } finally {
            buffer.lock.unlock();
        }
    }

    private void prepareLocked(RunBuffer buffer, String threadId, String incarnation, Instant now) {
        if (isExpiredLocked(buffer, now)) {
            buffer.resetLocked(now);
        }
        if (incarnation == null || incarnation.equals(buffer.incarnation)) {
            return;
        }
        requireNonBlank(threadId, "threadId");
        if (buffer.threadId != null && !threadId.equals(buffer.threadId)) {
            throw new SecurityException("Run stream already belongs to a different session");
        }
        if (buffer.incarnation != null) {
            throw new IllegalStateException("Stream belongs to a different turn incarnation");
        }
        if (buffer.terminal) {
            buffer.resetLocked(now);
        }
        buffer.incarnation = incarnation;
    }

    private void bindThreadLocked(RunBuffer buffer, String runId, String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return;
        }
        if (buffer.threadId != null && !threadId.equals(buffer.threadId)) {
            throw new SecurityException("Run stream already belongs to a different session");
        }
        buffer.threadId = threadId;
        if (!buffer.terminal) {
            activeRunByThread.put(threadId, new ActiveRunBinding(runId, buffer.incarnation));
        }
    }

    @Override
    public Optional<String> threadIdForRun(String runId) {
        return streamMetadata(runId).map(StreamMetadata::sessionId);
    }

    @Override
    public Optional<String> activeRunIdForThread(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return Optional.empty();
        }
        ActiveRunBinding binding = activeRunByThread.get(threadId);
        if (binding == null) {
            return Optional.empty();
        }
        Optional<StreamMetadata> metaOpt = streamMetadata(binding.runId());
        if (metaOpt.isEmpty()) {
            activeRunByThread.remove(threadId, binding);
            return Optional.empty();
        }
        StreamMetadata meta = metaOpt.get();
        if (meta.isTerminal() || !Objects.equals(binding.incarnation(), meta.incarnation())
                || !threadId.equals(meta.sessionId())) {
            activeRunByThread.remove(threadId, binding);
            return Optional.empty();
        }
        return Optional.of(binding.runId());
    }

    private void maybeSweepExpired() {
        if ((opCounter.incrementAndGet() % SWEEP_INTERVAL_OPS) != 0) {
            return;
        }
        Instant now = clock.instant();
        for (Map.Entry<String, RunBuffer> entry : buffers.entrySet()) {
            String key = entry.getKey();
            RunBuffer buf = entry.getValue();
            if (buf.lock.tryLock()) {
                try {
                    if (buffers.get(key) == buf && isExpiredLocked(buf, now)) {
                        buffers.remove(key, buf);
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
        String threadId;
        String incarnation;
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

        void verifyWriter(String id, String expectedThreadId, long generation, String expectedIncarnation) {
            if (expectedThreadId != null && !expectedThreadId.equals(threadId)) {
                throw new SecurityException("Missing or mismatched run stream binding");
            }
            if (writerGeneration != generation || !Objects.equals(incarnation, expectedIncarnation)) {
                throw new StaleStreamWriteException(id, generation, writerGeneration);
            }
        }

        void resetLocked(Instant now) {
            events.clear();
            threadId = null;
            incarnation = null;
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
