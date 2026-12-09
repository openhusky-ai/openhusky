package dev.openhusky.core.memory;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Non-blocking runtime event listener that triggers background {@link MemoryExtractor} runs on
 * {@link AgentEvent.RunFinished} or {@link AgentEvent.CompactionApplied} using {@link HuskyExecutors}
 * virtual threads and bounded {@link Semaphore} backpressure.
 */
public final class AsyncMemoryIngestionListener
        implements BiConsumer<EventContext, AgentEvent>, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AsyncMemoryIngestionListener.class);

    private final SessionStore sessionStore;
    private final MemoryStore memoryStore;
    private final MemoryExtractor extractor;
    private final String agentId;
    private final String namespace;
    private final boolean onRunFinished;
    private final boolean onCompactionApplied;
    private final Set<RunTerminationReason> eligibleTerminationReasons;
    private final int maxMessagesToInspect;
    private final Semaphore concurrencySemaphore;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final Duration shutdownTimeout;
    private final BiConsumer<MemoryExtractor.ExtractionContext, Throwable> onError;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantLock flightLock = new ReentrantLock();
    private final Condition flightIdle = flightLock.newCondition();
    private int inFlightCount;

    private AsyncMemoryIngestionListener(Builder builder) {
        this.sessionStore = builder.sessionStore;
        this.memoryStore = builder.memoryStore;
        this.extractor = builder.extractor;
        this.agentId = builder.agentId;
        this.namespace = builder.namespace;
        this.onRunFinished = builder.onRunFinished;
        this.onCompactionApplied = builder.onCompactionApplied;
        this.eligibleTerminationReasons = Set.copyOf(builder.eligibleTerminationReasons);
        this.maxMessagesToInspect = builder.maxMessagesToInspect;
        this.concurrencySemaphore = new Semaphore(builder.maxConcurrentExtractions);
        if (builder.executor != null) {
            this.executor = builder.executor;
            this.ownsExecutor = false;
        } else {
            this.executor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-memory-ingest-");
            this.ownsExecutor = true;
        }
        this.shutdownTimeout = builder.shutdownTimeout;
        this.onError = builder.onError;
    }

    public static Builder builder(SessionStore sessionStore, MemoryStore memoryStore, MemoryExtractor extractor) {
        return new Builder(sessionStore, memoryStore, extractor);
    }

    @Override
    public void accept(EventContext ctx, AgentEvent event) {
        if (closed.get() || ctx == null || event == null) {
            return;
        }

        MemoryExtractor.Trigger trigger;
        String runId;
        if (event instanceof AgentEvent.RunFinished rf) {
            if (!onRunFinished
                    || rf.terminationReason() == null
                    || !eligibleTerminationReasons.contains(rf.terminationReason())) {
                return;
            }
            trigger = MemoryExtractor.Trigger.RUN_FINISHED;
            runId = rf.runId();
        } else if (event instanceof AgentEvent.CompactionApplied ca) {
            if (!onCompactionApplied) {
                return;
            }
            trigger = MemoryExtractor.Trigger.COMPACTION_APPLIED;
            runId = ca.runId();
        } else {
            return;
        }

        if (!concurrencySemaphore.tryAcquire()) {
            log.warn("Dropping async memory ingestion for session '{}' (concurrency limit saturated)", ctx.sessionId());
            return;
        }

        incrementInFlight();
        try {
            if (closed.get()) {
                concurrencySemaphore.release();
                decrementInFlight();
                return;
            }
            executor.execute(() -> runExtraction(ctx, runId, trigger));
        } catch (RejectedExecutionException rejected) {
            concurrencySemaphore.release();
            decrementInFlight();
            log.warn("Rejected async memory ingestion task for session '{}': {}", ctx.sessionId(), rejected.getMessage());
        }
    }

    private void runExtraction(EventContext ctx, String runId, MemoryExtractor.Trigger trigger) {
        MemoryExtractor.ExtractionContext extractionContext = null;
        try {
            Optional<ActiveSessionWindow> windowOpt = sessionStore.loadActiveWindow(ctx.sessionId());
            if (windowOpt.isEmpty()) {
                return;
            }
            List<Message> projected = windowOpt.get().project().messages();
            int fromIndex = Math.max(0, projected.size() - maxMessagesToInspect);
            List<Message> recentMessages = projected.subList(fromIndex, projected.size());
            MemoryScope targetScope = MemoryScope.forPrincipal(ctx.principal(), agentId, namespace);
            extractionContext = new MemoryExtractor.ExtractionContext(
                    ctx.sessionId(),
                    runId,
                    ctx.principal(),
                    agentId,
                    namespace,
                    trigger,
                    recentMessages,
                    memoryStore,
                    targetScope
            );
            List<MemoryPutRequest> extracted = extractor.extract(extractionContext);
            if (extracted != null) {
                for (MemoryPutRequest req : extracted) {
                    if (req != null) {
                        memoryStore.upsert(targetScope, req);
                    }
                }
            }
        } catch (Throwable t) {
            log.warn("Async memory ingestion failed for session '{}' (trigger={}): {}",
                    ctx.sessionId(), trigger, t.getMessage(), t);
            if (onError != null) {
                try {
                    onError.accept(extractionContext, t);
                } catch (Throwable callbackError) {
                    log.warn("Memory ingestion onError callback failed: {}", callbackError.getMessage(), callbackError);
                }
            }
        } finally {
            concurrencySemaphore.release();
            decrementInFlight();
        }
    }

    private void incrementInFlight() {
        flightLock.lock();
        try {
            inFlightCount++;
        } finally {
            flightLock.unlock();
        }
    }

    private void decrementInFlight() {
        flightLock.lock();
        try {
            inFlightCount = Math.max(0, inFlightCount - 1);
            if (inFlightCount == 0) {
                flightIdle.signalAll();
            }
        } finally {
            flightLock.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        long remainingNanos = Math.max(0L, shutdownTimeout.toNanos());
        boolean interrupted = false;
        flightLock.lock();
        try {
            while (inFlightCount > 0 && remainingNanos > 0L) {
                try {
                    remainingNanos = flightIdle.awaitNanos(remainingNanos);
                } catch (InterruptedException e) {
                    interrupted = true;
                    break;
                }
            }
        } finally {
            flightLock.unlock();
        }

        if (ownsExecutor) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(Math.max(1L, shutdownTimeout.toMillis()), TimeUnit.MILLISECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                interrupted = true;
                executor.shutdownNow();
            }
            HuskyExecutors.close(executor);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public static final class Builder {
        private final SessionStore sessionStore;
        private final MemoryStore memoryStore;
        private final MemoryExtractor extractor;
        private String agentId = MemoryScope.DEFAULT_AGENT_ID;
        private String namespace = MemoryScope.DEFAULT_NAMESPACE;
        private boolean onRunFinished = true;
        private boolean onCompactionApplied = true;
        private Set<RunTerminationReason> eligibleTerminationReasons = Set.of(
                RunTerminationReason.COMPLETED,
                RunTerminationReason.MAX_STEPS
        );
        private int maxMessagesToInspect = 24;
        private int maxConcurrentExtractions = 16;
        private ExecutorService executor;
        private Duration shutdownTimeout = Duration.ofSeconds(5);
        private BiConsumer<MemoryExtractor.ExtractionContext, Throwable> onError;

        private Builder(SessionStore sessionStore, MemoryStore memoryStore, MemoryExtractor extractor) {
            this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
            this.memoryStore = Objects.requireNonNull(memoryStore, "memoryStore");
            this.extractor = Objects.requireNonNull(extractor, "extractor");
        }

        public Builder agentId(String agentId) {
            this.agentId = (agentId == null || agentId.isBlank()) ? MemoryScope.DEFAULT_AGENT_ID : agentId.trim();
            return this;
        }

        public Builder namespace(String namespace) {
            this.namespace = (namespace == null || namespace.isBlank()) ? MemoryScope.DEFAULT_NAMESPACE : namespace.trim();
            return this;
        }

        public Builder onRunFinished(boolean onRunFinished) {
            this.onRunFinished = onRunFinished;
            return this;
        }

        public Builder onCompactionApplied(boolean onCompactionApplied) {
            this.onCompactionApplied = onCompactionApplied;
            return this;
        }

        public Builder eligibleTerminationReasons(Set<RunTerminationReason> reasons) {
            this.eligibleTerminationReasons = Objects.requireNonNull(reasons, "reasons");
            return this;
        }

        public Builder maxMessagesToInspect(int maxMessagesToInspect) {
            if (maxMessagesToInspect <= 0) {
                throw new IllegalArgumentException("maxMessagesToInspect must be > 0: " + maxMessagesToInspect);
            }
            this.maxMessagesToInspect = maxMessagesToInspect;
            return this;
        }

        public Builder maxConcurrentExtractions(int maxConcurrentExtractions) {
            if (maxConcurrentExtractions <= 0) {
                throw new IllegalArgumentException("maxConcurrentExtractions must be > 0: " + maxConcurrentExtractions);
            }
            this.maxConcurrentExtractions = maxConcurrentExtractions;
            return this;
        }

        public Builder executor(ExecutorService executor) {
            this.executor = executor;
            return this;
        }

        public Builder shutdownTimeout(Duration shutdownTimeout) {
            Objects.requireNonNull(shutdownTimeout, "shutdownTimeout");
            if (shutdownTimeout.isNegative()) {
                throw new IllegalArgumentException("shutdownTimeout must be >= 0: " + shutdownTimeout);
            }
            this.shutdownTimeout = shutdownTimeout;
            return this;
        }

        public Builder onError(BiConsumer<MemoryExtractor.ExtractionContext, Throwable> onError) {
            this.onError = onError;
            return this;
        }

        public AsyncMemoryIngestionListener build() {
            return new AsyncMemoryIngestionListener(this);
        }
    }
}
