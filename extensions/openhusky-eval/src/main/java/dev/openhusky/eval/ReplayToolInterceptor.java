package dev.openhusky.eval;

import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.ToolResult;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fail-closed, side-effect-free {@link ToolInterceptor} that replays recorded {@link ToolResult}s
 * (including null-preserving {@code stateDelta}s and {@code details}) by canonical
 * {@code (toolName, canonicalArgs)} with FIFO ordering per key.
 *
 * <p>Real {@link dev.openhusky.core.tool.AgentTool} implementations are NEVER invoked unless a tool
 * name is explicitly whitelisted via {@link Builder#allowPassthrough(String...)}.</p>
 */
public final class ReplayToolInterceptor implements ToolInterceptor {

    private record MatchKey(String toolName, String canonicalArgs) {}

    private record StubEntry(ToolResult result, String exceptionType, String exceptionMessage) {}

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<MatchKey, Deque<StubEntry>> queues;
    private final Set<String> ignoredArgPaths;
    private final ReplayMissPolicy missPolicy;
    private final Set<String> passthroughTools;
    private final FaultInjector faultInjector;

    private final ConcurrentHashMap<String, AtomicInteger> callCounters = new ConcurrentHashMap<>();
    private final AtomicInteger replayHits = new AtomicInteger();
    private final AtomicInteger replayMisses = new AtomicInteger();
    private final AtomicInteger passthroughCalls = new AtomicInteger();
    private final List<ReplayMissException> recordedMisses = new ArrayList<>();

    private ReplayToolInterceptor(Builder builder) {
        this.ignoredArgPaths = Set.copyOf(builder.ignoredArgPaths);
        this.missPolicy = builder.missPolicy != null ? builder.missPolicy : ReplayMissPolicy.FAIL_CLOSED_THROW;
        this.passthroughTools = Set.copyOf(builder.passthroughTools);
        this.faultInjector = builder.faultInjector != null ? builder.faultInjector : FaultInjector.none();
        this.queues = new LinkedHashMap<>();

        for (TrajectoryCassette cassette : builder.cassettes) {
            for (RecordedToolCall call : cassette.toolCalls()) {
                if (call.approvalDecision() == ApprovalOutcome.DENIED) {
                    continue;
                }
                String argsSource = call.effectiveArgumentsJson() != null
                        ? call.effectiveArgumentsJson()
                        : call.rawArgumentsJson();
                String canonical = CanonicalJson.canonicalize(argsSource, this.ignoredArgPaths);
                enqueue(new MatchKey(call.toolName(), canonical),
                        new StubEntry(call.result(), call.exceptionType(), call.exceptionMessage()));
            }
        }
        for (Builder.ProgrammaticStub stub : builder.programmaticStubs) {
            String canonical = CanonicalJson.canonicalize(stub.rawArgsJson, this.ignoredArgPaths);
            enqueue(new MatchKey(stub.toolName, canonical), new StubEntry(stub.result, null, null));
        }
    }

    private void enqueue(MatchKey key, StubEntry entry) {
        queues.computeIfAbsent(key, ignored -> new ArrayDeque<>()).addLast(entry);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static ReplayToolInterceptor fromCassette(TrajectoryCassette cassette) {
        return builder().fromCassette(cassette).build();
    }

    @Override
    public ToolResult intercept(Invocation invocation, Chain next) {
        String toolName = invocation.tool().spec().name();
        int callIndex = callCounters.computeIfAbsent(toolName, ignored -> new AtomicInteger()).incrementAndGet();

        // Evaluate chaos faults before replay/execution.
        Optional<ToolResult> faultResult = faultInjector.apply(invocation, callIndex);
        if (faultResult.isPresent()) {
            return faultResult.get();
        }

        String actualCanonicalArgs = CanonicalJson.canonicalize(invocation.arguments(), ignoredArgPaths);
        MatchKey key = new MatchKey(toolName, actualCanonicalArgs);

        StubEntry matched = null;
        List<String> expectedForTool = List.of();
        int remainingTotal = 0;

        lock.lock();
        try {
            Deque<StubEntry> deque = queues.get(key);
            if (deque != null && !deque.isEmpty()) {
                matched = deque.pollFirst();
            } else if (!passthroughTools.contains(toolName)) {
                expectedForTool = collectExpectedForToolLocked(toolName);
                remainingTotal = countRemainingLocked();
            }
        } finally {
            lock.unlock();
        }

        if (matched != null) {
            replayHits.incrementAndGet();
            if (matched.result() != null) {
                return matched.result();
            }
            throw new IllegalStateException("Replayed tool exception ("
                    + (matched.exceptionType() != null ? matched.exceptionType() : "RuntimeException")
                    + "): " + (matched.exceptionMessage() != null ? matched.exceptionMessage() : ""));
        }

        if (passthroughTools.contains(toolName)) {
            passthroughCalls.incrementAndGet();
            return next.proceed(invocation);
        }

        replayMisses.incrementAndGet();
        ReplayMissException miss = new ReplayMissException(toolName, actualCanonicalArgs, expectedForTool, remainingTotal);
        lock.lock();
        try {
            recordedMisses.add(miss);
        } finally {
            lock.unlock();
        }

        if (missPolicy == ReplayMissPolicy.FAIL_CLOSED_ERROR) {
            return ToolResult.error(miss.getMessage());
        }
        throw miss;
    }

    public int replayHits() {
        return replayHits.get();
    }

    public int replayMisses() {
        return replayMisses.get();
    }

    public int passthroughCalls() {
        return passthroughCalls.get();
    }

    public int remainingStubCount() {
        lock.lock();
        try {
            return countRemainingLocked();
        } finally {
            lock.unlock();
        }
    }

    public List<ReplayMissException> recordedMisses() {
        lock.lock();
        try {
            return List.copyOf(recordedMisses);
        } finally {
            lock.unlock();
        }
    }

    private List<String> collectExpectedForToolLocked(String toolName) {
        List<String> expected = new ArrayList<>();
        for (Map.Entry<MatchKey, Deque<StubEntry>> entry : queues.entrySet()) {
            if (toolName.equals(entry.getKey().toolName()) && !entry.getValue().isEmpty()) {
                expected.add(entry.getKey().canonicalArgs());
            }
        }
        return expected;
    }

    private int countRemainingLocked() {
        int total = 0;
        for (Deque<StubEntry> deque : queues.values()) {
            total += deque.size();
        }
        return total;
    }

    public static final class Builder {
        private record ProgrammaticStub(String toolName, String rawArgsJson, ToolResult result) {}

        private final List<TrajectoryCassette> cassettes = new ArrayList<>();
        private final List<ProgrammaticStub> programmaticStubs = new ArrayList<>();
        private final Set<String> ignoredArgPaths = new LinkedHashSet<>();
        private ReplayMissPolicy missPolicy = ReplayMissPolicy.FAIL_CLOSED_THROW;
        private final Set<String> passthroughTools = new LinkedHashSet<>();
        private FaultInjector faultInjector = FaultInjector.none();

        private Builder() {}

        public Builder fromCassette(TrajectoryCassette cassette) {
            cassettes.add(Objects.requireNonNull(cassette, "cassette"));
            return this;
        }

        public Builder fromCassettes(Collection<TrajectoryCassette> cassettes) {
            Objects.requireNonNull(cassettes, "cassettes");
            for (TrajectoryCassette c : cassettes) {
                fromCassette(c);
            }
            return this;
        }

        public Builder fromJsonl(Path jsonlFile) {
            return fromCassettes(TrajectoryCodec.readAll(jsonlFile));
        }

        public Builder stub(String toolName, String argsJson, ToolResult result) {
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(result, "result");
            programmaticStubs.add(new ProgrammaticStub(toolName, argsJson != null ? argsJson : "{}", result));
            return this;
        }

        public Builder stub(String toolName, Map<String, Object> args, ToolResult result) {
            return stub(toolName, CanonicalJson.canonicalize(args), result);
        }

        public Builder ignoreArgPaths(String... paths) {
            if (paths != null) {
                for (String p : paths) {
                    if (p != null && !p.isBlank()) {
                        ignoredArgPaths.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder ignoreArgPaths(Collection<String> paths) {
            if (paths != null) {
                for (String p : paths) {
                    if (p != null && !p.isBlank()) {
                        ignoredArgPaths.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder missPolicy(ReplayMissPolicy missPolicy) {
            this.missPolicy = Objects.requireNonNull(missPolicy, "missPolicy");
            return this;
        }

        public Builder allowPassthrough(String... toolNames) {
            if (toolNames != null) {
                for (String name : toolNames) {
                    if (name != null && !name.isBlank()) {
                        passthroughTools.add(name.trim());
                    }
                }
            }
            return this;
        }

        public Builder faultInjector(FaultInjector faultInjector) {
            this.faultInjector = faultInjector != null ? faultInjector : FaultInjector.none();
            return this;
        }

        public ReplayToolInterceptor build() {
            return new ReplayToolInterceptor(this);
        }
    }
}
