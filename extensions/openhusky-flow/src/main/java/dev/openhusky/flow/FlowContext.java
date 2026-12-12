package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Thread-safe ({@link ReentrantLock}) blackboard and execution context for {@link FlowNode}s (RFC-025).
 *
 * <p>For parallel fan-out, {@link #deriveForBranch(String, AbortSignal)} creates an isolated
 * branch context seeded with a frozen snapshot of parent variables and a branch-local write map
 * so sibling branches never contend on parent state or {@code SessionStore}.</p>
 */
public final class FlowContext {

    private static final Logger LOG = LoggerFactory.getLogger(FlowContext.class);
    private static final int MAX_SESSION_ID_LENGTH = 128;
    private static final int MAX_BRANCH_SEGMENT_LENGTH = 24;

    private final String flowRunId;
    private final String sessionId;
    private final String parentSessionId;
    private final Principal principal;
    private final AbortSignal abortSignal;
    private final RunOptions defaultRunOptions;
    private final Consumer<AgentEvent> eventListener;
    private final FlowObserver observer;
    private final ExecutorService executor;
    private final String input;
    private final boolean branch;
    private final boolean onCallerExecutor;
    private final AtomicInteger isolatedChildSeq;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Object> variables;
    private final Map<String, Object> localWrites;
    private String lastOutput;
    private int loopIteration;

    private FlowContext(String flowRunId,
                        String sessionId,
                        String parentSessionId,
                        Principal principal,
                        AbortSignal abortSignal,
                        RunOptions defaultRunOptions,
                        Consumer<AgentEvent> eventListener,
                        FlowObserver observer,
                        ExecutorService executor,
                        String input,
                        String lastOutput,
                        int loopIteration,
                        Map<String, Object> initialVariables,
                        boolean branch,
                        boolean onCallerExecutor,
                        AtomicInteger isolatedChildSeq) {
        this.flowRunId = flowRunId;
        this.sessionId = SessionHeader.requireSafeSessionId(sessionId);
        this.parentSessionId = parentSessionId;
        this.principal = principal != null ? principal : Principal.anonymous();
        this.abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
        this.defaultRunOptions = defaultRunOptions != null ? defaultRunOptions : RunOptions.empty();
        this.eventListener = eventListener;
        this.observer = observer != null ? observer : FlowObserver.NOOP;
        this.executor = executor;
        this.input = input != null ? input : "";
        this.lastOutput = lastOutput != null ? lastOutput : this.input;
        this.loopIteration = Math.max(0, loopIteration);
        this.variables = initialVariables == null || initialVariables.isEmpty()
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(initialVariables);
        this.branch = branch;
        this.onCallerExecutor = onCallerExecutor;
        this.localWrites = branch ? new LinkedHashMap<>() : null;
        this.isolatedChildSeq = isolatedChildSeq != null ? isolatedChildSeq : new AtomicInteger();
    }

    public static Builder builder(String sessionId) {
        return new Builder(sessionId);
    }

    public static FlowContext of(String sessionId, String input) {
        return builder(sessionId).input(input).build();
    }

    public String flowRunId() {
        return flowRunId;
    }

    public String sessionId() {
        return sessionId;
    }

    String parentSessionId() {
        return parentSessionId;
    }

    boolean isBranch() {
        return branch;
    }

    boolean isOnCallerExecutor() {
        return onCallerExecutor;
    }

    public Principal principal() {
        return principal;
    }

    public AbortSignal abortSignal() {
        return abortSignal;
    }

    public RunOptions defaultRunOptions() {
        return defaultRunOptions;
    }

    public Consumer<AgentEvent> eventListener() {
        return eventListener;
    }

    public FlowObserver observer() {
        return observer;
    }

    public ExecutorService executor() {
        return executor;
    }

    public String input() {
        return input;
    }

    public String lastOutput() {
        lock.lock();
        try {
            return lastOutput;
        } finally {
            lock.unlock();
        }
    }

    public int loopIteration() {
        lock.lock();
        try {
            return loopIteration;
        } finally {
            lock.unlock();
        }
    }

    public Object get(String key) {
        if (key == null) {
            return null;
        }
        lock.lock();
        try {
            return variables.get(key);
        } finally {
            lock.unlock();
        }
    }

    public String getString(String key) {
        Object val = get(key);
        return val != null ? String.valueOf(val) : null;
    }

    public <T> Optional<T> get(String key, Class<T> type) {
        Objects.requireNonNull(type, "type");
        Object val = get(key);
        return type.isInstance(val) ? Optional.of(type.cast(val)) : Optional.empty();
    }

    public Map<String, Object> variables() {
        lock.lock();
        try {
            if (variables.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        } finally {
            lock.unlock();
        }
    }

    public void put(String key, Object value) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Blackboard key must not be blank");
        }
        lock.lock();
        try {
            variables.put(key, value);
            if (localWrites != null) {
                localWrites.put(key, value);
            }
        } finally {
            lock.unlock();
        }
    }

    void setLastOutput(String output) {
        String normalized = output != null ? output : "";
        lock.lock();
        try {
            this.lastOutput = normalized;
        } finally {
            lock.unlock();
        }
    }

    int setLoopIteration(int iteration) {
        lock.lock();
        try {
            int prev = this.loopIteration;
            this.loopIteration = Math.max(0, iteration);
            return prev;
        } finally {
            lock.unlock();
        }
    }

    FlowContext deriveForBranch(String branchSessionId, AbortSignal branchSignal) {
        return deriveForBranch(branchSessionId, branchSignal, this.onCallerExecutor);
    }

    FlowContext deriveForBranch(String branchSessionId, AbortSignal branchSignal, boolean onCallerExecutor) {
        Map<String, Object> frozenVars;
        String currentLastOutput;
        int currentLoopIter;
        lock.lock();
        try {
            frozenVars = new LinkedHashMap<>(variables);
            currentLastOutput = lastOutput;
            currentLoopIter = loopIteration;
        } finally {
            lock.unlock();
        }
        return new FlowContext(
                flowRunId,
                branchSessionId,
                this.sessionId,
                principal,
                branchSignal,
                defaultRunOptions,
                eventListener,
                observer,
                executor,
                input,
                currentLastOutput,
                currentLoopIter,
                frozenVars,
                true,
                this.onCallerExecutor || onCallerExecutor,
                isolatedChildSeq
        );
    }

    Map<String, Object> snapshotLocalWrites() {
        if (localWrites == null) {
            return Map.of();
        }
        lock.lock();
        try {
            if (localWrites.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(localWrites));
        } finally {
            lock.unlock();
        }
    }

    void mergeBranchWrites(Map<String, Object> writes) {
        if (writes == null || writes.isEmpty()) {
            return;
        }
        lock.lock();
        try {
            variables.putAll(writes);
            if (localWrites != null) {
                localWrites.putAll(writes);
            }
        } finally {
            lock.unlock();
        }
    }

    String deriveChildSessionId(String label, int index) {
        return deriveChildSessionId(this.sessionId, this.flowRunId, label, index);
    }

    String nextIsolatedChildSessionId(String nodeName) {
        int idx = isolatedChildSeq.incrementAndGet();
        return deriveChildSessionId(this.sessionId, this.flowRunId, nodeName, idx);
    }

    static String deriveChildSessionId(String parentSessionId,
                                       String flowRunId,
                                       String branchName,
                                       int index) {
        String shortRunId = shortHex8(flowRunId);
        String sanitized = sanitizeBranchSegment(branchName);
        String candidate = parentSessionId + "-flow-" + shortRunId + "-" + sanitized + "-" + index;
        if (candidate.length() <= MAX_SESSION_ID_LENGTH) {
            return SessionHeader.requireSafeSessionId(candidate);
        }
        String suffix = "-" + sha256Hex8(candidate);
        int prefixLen = MAX_SESSION_ID_LENGTH - suffix.length();
        String bounded = candidate.substring(0, Math.max(1, prefixLen)) + suffix;
        return SessionHeader.requireSafeSessionId(bounded);
    }

    private static String shortHex8(String flowRunId) {
        String compact = flowRunId != null ? flowRunId.replace("-", "") : "";
        if (compact.length() >= 8) {
            return compact.substring(0, 8);
        }
        return sha256Hex8(flowRunId != null ? flowRunId : UUID.randomUUID().toString());
    }

    private static String sanitizeBranchSegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "branch";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_BRANCH_SEGMENT_LENGTH));
        for (int i = 0; i < raw.length() && sb.length() < MAX_BRANCH_SEGMENT_LENGTH; i++) {
            char ch = raw.charAt(i);
            if ((ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '_'
                    || ch == '-') {
                sb.append(ch);
            } else {
                sb.append('_');
            }
        }
        return sb.isEmpty() ? "branch" : sb.toString();
    }

    private static String sha256Hex8(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            final char[] digits = "0123456789abcdef".toCharArray();
            char[] hex = new char[8];
            for (int i = 0; i < 4; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    void notifyFlowStarted(String rootNodeName) {
        try {
            observer.onFlowStarted(new FlowObserver.FlowEvent.FlowStarted(
                    flowRunId, sessionId, rootNodeName, Instant.now()));
        } catch (RuntimeException ex) {
            LOG.warn("FlowObserver.onFlowStarted threw exception for '{}': {}", rootNodeName, ex.getMessage(), ex);
        }
    }

    void notifyFlowFinished(String rootNodeName, FlowStatus status, long durationMs, TokenUsage totalUsage) {
        try {
            observer.onFlowFinished(new FlowObserver.FlowEvent.FlowFinished(
                    flowRunId, sessionId, rootNodeName, status, durationMs, totalUsage, Instant.now()));
        } catch (RuntimeException ex) {
            LOG.warn("FlowObserver.onFlowFinished threw exception for '{}': {}", rootNodeName, ex.getMessage(), ex);
        }
    }

    void notifyNodeStarted(String nodeName, String nodeKind, int iteration) {
        try {
            observer.onNodeStarted(new FlowObserver.FlowEvent.NodeStarted(
                    flowRunId, sessionId, nodeName, nodeKind, iteration, Instant.now()));
        } catch (RuntimeException ex) {
            LOG.warn("FlowObserver.onNodeStarted threw exception for '{}': {}", nodeName, ex.getMessage(), ex);
        }
    }

    void notifyNodeFinished(String nodeName,
                            String nodeKind,
                            FlowStatus status,
                            long durationMs,
                            TokenUsage usage) {
        try {
            observer.onNodeFinished(new FlowObserver.FlowEvent.NodeFinished(
                    flowRunId, sessionId, nodeName, nodeKind, status, durationMs, usage, Instant.now()));
        } catch (RuntimeException ex) {
            LOG.warn("FlowObserver.onNodeFinished threw exception for '{}': {}", nodeName, ex.getMessage(), ex);
        }
    }

    public static final class Builder {
        private final String sessionId;
        private String flowRunId;
        private Principal principal = Principal.anonymous();
        private AbortSignal abortSignal = AbortSignal.none();
        private RunOptions defaultRunOptions = RunOptions.empty();
        private Consumer<AgentEvent> eventListener;
        private FlowObserver observer = FlowObserver.NOOP;
        private ExecutorService executor;
        private String input = "";
        private final Map<String, Object> variables = new LinkedHashMap<>();

        private Builder(String sessionId) {
            this.sessionId = SessionHeader.requireSafeSessionId(sessionId);
        }

        public Builder flowRunId(String flowRunId) {
            this.flowRunId = flowRunId;
            return this;
        }

        public Builder principal(Principal principal) {
            this.principal = principal != null ? principal : Principal.anonymous();
            return this;
        }

        public Builder abortSignal(AbortSignal abortSignal) {
            this.abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
            return this;
        }

        public Builder defaultRunOptions(RunOptions defaultRunOptions) {
            this.defaultRunOptions = defaultRunOptions != null ? defaultRunOptions : RunOptions.empty();
            return this;
        }

        public Builder eventListener(Consumer<AgentEvent> eventListener) {
            this.eventListener = eventListener;
            return this;
        }

        public Builder observer(FlowObserver observer) {
            this.observer = observer != null ? observer : FlowObserver.NOOP;
            return this;
        }

        public Builder executor(ExecutorService executor) {
            this.executor = executor;
            return this;
        }

        public Builder input(String input) {
            this.input = input != null ? input : "";
            return this;
        }

        public Builder variable(String key, Object value) {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("Variable key must not be blank");
            }
            this.variables.put(key, value);
            return this;
        }

        public Builder variables(Map<String, Object> variables) {
            if (variables != null) {
                for (Map.Entry<String, Object> entry : variables.entrySet()) {
                    variable(entry.getKey(), entry.getValue());
                }
            }
            return this;
        }

        public FlowContext build() {
            String effectiveRunId = (flowRunId == null || flowRunId.isBlank())
                    ? UUID.randomUUID().toString()
                    : flowRunId.trim();
            return new FlowContext(
                    effectiveRunId,
                    sessionId,
                    null,
                    principal,
                    abortSignal,
                    defaultRunOptions,
                    eventListener,
                    observer,
                    executor,
                    input,
                    input,
                    0,
                    variables,
                    false,
                    false,
                    new AtomicInteger()
            );
        }
    }
}
