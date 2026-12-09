package dev.openhusky.core.quota;

import dev.openhusky.core.tool.Principal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Pure-JDK, thread-safe, virtual-thread-friendly single-node {@link QuotaPolicy} implementation
 * enforcing per-tenant concurrency limits, sliding-window RPM/TPM, and daily USD spend caps.
 *
 * <p>Uses per-tenant {@link ReentrantLock}s (zero {@code synchronized} blocks, zero global lock
 * contention) and an injectable {@link Clock} for deterministic offline testing. By default,
 * {@code countSubagentsTowardConcurrency} is {@code false} (preventing synchronous
 * {@code SubagentTool} self-deadlock when {@code maxConcurrentRuns == 1}) while subagents still
 * aggregate into tenant RPM, TPM, and daily USD spend.</p>
 */
public final class InMemoryTenantQuotaPolicy implements QuotaPolicy {

    private static final Duration SLIDING_WINDOW = Duration.ofSeconds(60);

    public enum StepRateLimitBehavior {
        DENY,
        THROTTLE
    }

    /**
     * Per-tenant quota limits. Non-positive values ({@code <= 0}) mean unlimited for that dimension.
     */
    public record TenantLimits(
            int maxConcurrentRuns,
            int maxConcurrentSubagentRuns,
            int requestsPerMinute,
            long tokensPerMinute,
            double maxDailyCostUsd
    ) {
        public static final TenantLimits UNLIMITED = new TenantLimits(0, 0, 0, 0L, 0.0);

        public TenantLimits {
            maxConcurrentRuns = Math.max(0, maxConcurrentRuns);
            maxConcurrentSubagentRuns = Math.max(0, maxConcurrentSubagentRuns);
            requestsPerMinute = Math.max(0, requestsPerMinute);
            tokensPerMinute = Math.max(0L, tokensPerMinute);
            maxDailyCostUsd = Math.max(0.0, maxDailyCostUsd);
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private int maxConcurrentRuns;
            private int maxConcurrentSubagentRuns;
            private int requestsPerMinute;
            private long tokensPerMinute;
            private double maxDailyCostUsd;

            private Builder() {}

            public Builder maxConcurrentRuns(int maxConcurrentRuns) {
                this.maxConcurrentRuns = maxConcurrentRuns;
                return this;
            }

            public Builder maxConcurrentSubagentRuns(int maxConcurrentSubagentRuns) {
                this.maxConcurrentSubagentRuns = maxConcurrentSubagentRuns;
                return this;
            }

            public Builder requestsPerMinute(int requestsPerMinute) {
                this.requestsPerMinute = requestsPerMinute;
                return this;
            }

            public Builder tokensPerMinute(long tokensPerMinute) {
                this.tokensPerMinute = tokensPerMinute;
                return this;
            }

            public Builder maxDailyCostUsd(double maxDailyCostUsd) {
                this.maxDailyCostUsd = maxDailyCostUsd;
                return this;
            }

            public TenantLimits build() {
                return new TenantLimits(
                        maxConcurrentRuns, maxConcurrentSubagentRuns,
                        requestsPerMinute, tokensPerMinute, maxDailyCostUsd);
            }
        }
    }

    public record TenantSnapshot(
            String tenantId,
            int activeRuns,
            int activeSubagentRuns,
            int requestsInLastMinute,
            long tokensInLastMinute,
            double dailyCostUsd,
            LocalDate usageDate
    ) {}

    private record TokenEntry(Instant timestamp, int tokens) {}

    private static final class TenantLedger {
        final ReentrantLock lock = new ReentrantLock();
        final Set<String> activeMainLeases = new HashSet<>();
        final Set<String> activeSubagentLeases = new HashSet<>();
        final ArrayDeque<Instant> requestTimestamps = new ArrayDeque<>();
        final ArrayDeque<TokenEntry> tokenEntries = new ArrayDeque<>();
        long windowTokens;
        LocalDate dailyDate;
        double dailyCostUsd;
    }

    private final TenantLimits defaultLimits;
    private final Function<String, TenantLimits> limitsResolver;
    private final boolean countSubagentsTowardConcurrency;
    private final StepRateLimitBehavior stepRateLimitBehavior;
    private final Clock clock;
    private final ZoneId resetZone;
    private final ConcurrentHashMap<String, TenantLedger> ledgers = new ConcurrentHashMap<>();

    private InMemoryTenantQuotaPolicy(Builder builder) {
        this.defaultLimits = builder.defaultLimits;
        this.limitsResolver = builder.limitsResolver;
        this.countSubagentsTowardConcurrency = builder.countSubagentsTowardConcurrency;
        this.stepRateLimitBehavior = builder.stepRateLimitBehavior;
        this.clock = builder.clock;
        this.resetZone = builder.resetZone;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public QuotaLease acquireRun(RunQuotaRequest request) {
        Objects.requireNonNull(request, "request");
        Principal principal = request.principal();
        String tenantId = normalizeTenantId(principal.tenantId());
        TenantLimits limits = resolveLimits(tenantId);
        TenantLedger ledger = ledgerFor(tenantId);
        Instant now = clock.instant();

        ledger.lock.lock();
        try {
            pruneAndRollover(ledger, now);

            // 1. Concurrency checks
            if (request.isSubagent()) {
                if (countSubagentsTowardConcurrency && limits.maxConcurrentRuns() > 0) {
                    int totalActive = ledger.activeMainLeases.size() + ledger.activeSubagentLeases.size();
                    if (totalActive >= limits.maxConcurrentRuns()) {
                        throw new QuotaExceededException(
                                "CONCURRENCY",
                                "Tenant '" + tenantId + "' reached maxConcurrentRuns (" + limits.maxConcurrentRuns() + ")",
                                null
                        );
                    }
                }
                if (limits.maxConcurrentSubagentRuns() > 0
                        && ledger.activeSubagentLeases.size() >= limits.maxConcurrentSubagentRuns()) {
                    throw new QuotaExceededException(
                            "SUBAGENT_CONCURRENCY",
                            "Tenant '" + tenantId + "' reached maxConcurrentSubagentRuns ("
                                    + limits.maxConcurrentSubagentRuns() + ")",
                            null
                    );
                }
            } else if (limits.maxConcurrentRuns() > 0) {
                int currentActive = countSubagentsTowardConcurrency
                        ? ledger.activeMainLeases.size() + ledger.activeSubagentLeases.size()
                        : ledger.activeMainLeases.size();
                if (currentActive >= limits.maxConcurrentRuns()) {
                    throw new QuotaExceededException(
                            "CONCURRENCY",
                            "Tenant '" + tenantId + "' reached maxConcurrentRuns (" + limits.maxConcurrentRuns() + ")",
                            null
                    );
                }
            }

            // 2. Daily USD cost check
            if (limits.maxDailyCostUsd() > 0.0 && ledger.dailyCostUsd >= limits.maxDailyCostUsd()) {
                throw new QuotaExceededException(
                        "DAILY_COST",
                        "Tenant '" + tenantId + "' reached daily spend limit ($" + limits.maxDailyCostUsd() + ")",
                        durationUntilNextMidnight(now)
                );
            }

            // 3. Sliding-window RPM check
            if (limits.requestsPerMinute() > 0 && ledger.requestTimestamps.size() >= limits.requestsPerMinute()) {
                Duration retryAfter = computeWindowRetryAfter(now, ledger.requestTimestamps.peekFirst());
                throw new QuotaExceededException(
                        "RPM",
                        "Tenant '" + tenantId + "' exceeded requestsPerMinute (" + limits.requestsPerMinute() + ")",
                        retryAfter
                );
            }

            // 4. Sliding-window TPM fast check (when already saturated before run starts)
            if (limits.tokensPerMinute() > 0 && ledger.windowTokens >= limits.tokensPerMinute()) {
                Duration retryAfter = computeTpmRetryAfter(now, ledger, 0, limits.tokensPerMinute());
                throw new QuotaExceededException(
                        "TPM",
                        "Tenant '" + tenantId + "' exceeded tokensPerMinute (" + limits.tokensPerMinute() + ")",
                        retryAfter
                );
            }

            // Admit lease & record initial request timestamp
            String leaseId = "lease-" + UUID.randomUUID();
            if (request.isSubagent()) {
                ledger.activeSubagentLeases.add(leaseId);
            } else {
                ledger.activeMainLeases.add(leaseId);
            }
            if (limits.requestsPerMinute() > 0) {
                ledger.requestTimestamps.addLast(now);
            }
            return new QuotaLease(
                    leaseId,
                    tenantId,
                    principal.id(),
                    request.sessionId(),
                    request.runId(),
                    request.isSubagent(),
                    request.parentRunId(),
                    now,
                    Map.of()
            );
        } finally {
            ledger.lock.unlock();
        }
    }

    @Override
    public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(request, "request");
        String tenantId = normalizeTenantId(lease.tenantId());
        TenantLimits limits = resolveLimits(tenantId);
        TenantLedger ledger = ledgerFor(tenantId);
        Instant now = clock.instant();

        ledger.lock.lock();
        try {
            pruneAndRollover(ledger, now);

            // 1. Daily USD cost check
            if (limits.maxDailyCostUsd() > 0.0 && ledger.dailyCostUsd >= limits.maxDailyCostUsd()) {
                return StepQuotaDecision.deny(
                        "DAILY_COST",
                        "Tenant '" + tenantId + "' reached daily spend limit ($" + limits.maxDailyCostUsd() + ")",
                        durationUntilNextMidnight(now)
                );
            }

            // 2. Sliding-window RPM check (step 1 was already counted by acquireRun)
            if (request.stepIndex() > 1 && limits.requestsPerMinute() > 0
                    && ledger.requestTimestamps.size() >= limits.requestsPerMinute()) {
                Duration retryAfter = computeWindowRetryAfter(now, ledger.requestTimestamps.peekFirst());
                String msg = "Tenant '" + tenantId + "' exceeded requestsPerMinute (" + limits.requestsPerMinute() + ")";
                return stepRateLimitBehavior == StepRateLimitBehavior.THROTTLE
                        ? StepQuotaDecision.throttle(retryAfter, msg)
                        : StepQuotaDecision.deny("RPM", msg, retryAfter);
            }

            // 3. Sliding-window TPM check (considering estimatedInputTokens)
            if (limits.tokensPerMinute() > 0) {
                long projected = ledger.windowTokens + request.estimatedInputTokens();
                if (ledger.windowTokens >= limits.tokensPerMinute()
                        || (request.estimatedInputTokens() > 0 && projected > limits.tokensPerMinute())) {
                    String msg = "Tenant '" + tenantId + "' exceeded tokensPerMinute (" + limits.tokensPerMinute() + ")";
                    if (ledger.tokenEntries.isEmpty()) {
                        // Single step alone exceeds TPM on an empty window; waiting cannot relieve it.
                        return StepQuotaDecision.deny("TPM", msg, Duration.ZERO);
                    }
                    Duration retryAfter = computeTpmRetryAfter(now, ledger,
                            request.estimatedInputTokens(), limits.tokensPerMinute());
                    return stepRateLimitBehavior == StepRateLimitBehavior.THROTTLE
                            ? StepQuotaDecision.throttle(retryAfter, msg)
                            : StepQuotaDecision.deny("TPM", msg, retryAfter);
                }
            }

            if (request.stepIndex() > 1 && limits.requestsPerMinute() > 0) {
                ledger.requestTimestamps.addLast(now);
            }
            return StepQuotaDecision.allow();
        } finally {
            ledger.lock.unlock();
        }
    }

    @Override
    public void recordStepUsage(QuotaLease lease, StepUsageReport report) {
        if (lease == null || report == null) {
            return;
        }
        String tenantId = normalizeTenantId(lease.tenantId());
        TenantLedger ledger = ledgerFor(tenantId);
        Instant now = clock.instant();
        int tokens = report.usage().totalTokens();
        double costUsd = report.costUsd();

        ledger.lock.lock();
        try {
            pruneAndRollover(ledger, now);
            if (tokens > 0) {
                ledger.tokenEntries.addLast(new TokenEntry(now, tokens));
                ledger.windowTokens += tokens;
            }
            if (costUsd > 0.0) {
                ledger.dailyCostUsd += costUsd;
            }
        } finally {
            ledger.lock.unlock();
        }
    }

    @Override
    public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
        if (lease == null) {
            return;
        }
        String tenantId = normalizeTenantId(lease.tenantId());
        TenantLedger ledger = ledgers.get(tenantId);
        if (ledger == null) {
            return;
        }
        ledger.lock.lock();
        try {
            ledger.activeMainLeases.remove(lease.leaseId());
            ledger.activeSubagentLeases.remove(lease.leaseId());
        } finally {
            ledger.lock.unlock();
        }
    }

    /** Returns an immutable point-in-time snapshot of a tenant's quota ledger. */
    public TenantSnapshot snapshot(String tenantId) {
        String norm = normalizeTenantId(tenantId);
        Instant now = clock.instant();
        TenantLedger ledger = ledgers.get(norm);
        if (ledger == null) {
            return new TenantSnapshot(norm, 0, 0, 0, 0L, 0.0, LocalDate.ofInstant(now, resetZone));
        }
        ledger.lock.lock();
        try {
            pruneAndRollover(ledger, now);
            return new TenantSnapshot(
                    norm,
                    ledger.activeMainLeases.size(),
                    ledger.activeSubagentLeases.size(),
                    ledger.requestTimestamps.size(),
                    ledger.windowTokens,
                    ledger.dailyCostUsd,
                    ledger.dailyDate
            );
        } finally {
            ledger.lock.unlock();
        }
    }

    /** Clears all tenant ledgers (primarily for testing). */
    public void reset() {
        ledgers.clear();
    }

    private TenantLedger ledgerFor(String tenantId) {
        return ledgers.computeIfAbsent(tenantId, ignored -> new TenantLedger());
    }

    private TenantLimits resolveLimits(String tenantId) {
        if (limitsResolver != null) {
            TenantLimits resolved = limitsResolver.apply(tenantId);
            if (resolved != null) {
                return resolved;
            }
        }
        return defaultLimits;
    }

    private void pruneAndRollover(TenantLedger ledger, Instant now) {
        Instant cutoff = now.minus(SLIDING_WINDOW);
        while (!ledger.requestTimestamps.isEmpty() && !ledger.requestTimestamps.peekFirst().isAfter(cutoff)) {
            ledger.requestTimestamps.removeFirst();
        }
        while (!ledger.tokenEntries.isEmpty() && !ledger.tokenEntries.peekFirst().timestamp().isAfter(cutoff)) {
            TokenEntry expired = ledger.tokenEntries.removeFirst();
            ledger.windowTokens = Math.max(0L, ledger.windowTokens - expired.tokens());
        }
        LocalDate today = LocalDate.ofInstant(now, resetZone);
        if (!today.equals(ledger.dailyDate)) {
            ledger.dailyDate = today;
            ledger.dailyCostUsd = 0.0;
        }
    }

    private Duration computeWindowRetryAfter(Instant now, Instant oldest) {
        if (oldest == null) {
            return Duration.ZERO;
        }
        Duration wait = Duration.between(now, oldest.plus(SLIDING_WINDOW));
        return wait.isNegative() ? Duration.ZERO : wait;
    }

    private Duration computeTpmRetryAfter(Instant now, TenantLedger ledger, int neededTokens, long tpmLimit) {
        if (ledger.tokenEntries.isEmpty()) {
            return Duration.ZERO;
        }
        long projected = ledger.windowTokens + neededTokens;
        Instant releaseAt = ledger.tokenEntries.peekFirst().timestamp().plus(SLIDING_WINDOW);
        for (TokenEntry entry : ledger.tokenEntries) {
            projected -= entry.tokens();
            releaseAt = entry.timestamp().plus(SLIDING_WINDOW);
            if (projected <= tpmLimit) {
                break;
            }
        }
        Duration wait = Duration.between(now, releaseAt);
        return wait.isNegative() ? Duration.ZERO : wait;
    }

    private Duration durationUntilNextMidnight(Instant now) {
        ZonedDateTime zonedNow = now.atZone(resetZone);
        ZonedDateTime nextMidnight = zonedNow.toLocalDate().plusDays(1).atStartOfDay(resetZone);
        Duration wait = Duration.between(now, nextMidnight.toInstant());
        return wait.isNegative() ? Duration.ZERO : wait;
    }

    private static String normalizeTenantId(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? "default" : tenantId.trim();
    }

    public static final class Builder {
        private TenantLimits defaultLimits = TenantLimits.UNLIMITED;
        private Function<String, TenantLimits> limitsResolver;
        private boolean countSubagentsTowardConcurrency = false;
        private StepRateLimitBehavior stepRateLimitBehavior = StepRateLimitBehavior.DENY;
        private Clock clock = Clock.systemUTC();
        private ZoneId resetZone = ZoneOffset.UTC;

        private Builder() {}

        public Builder defaultLimits(TenantLimits defaultLimits) {
            this.defaultLimits = defaultLimits != null ? defaultLimits : TenantLimits.UNLIMITED;
            return this;
        }

        public Builder maxConcurrentRuns(int maxConcurrentRuns) {
            this.defaultLimits = new TenantLimits(
                    maxConcurrentRuns,
                    defaultLimits.maxConcurrentSubagentRuns(),
                    defaultLimits.requestsPerMinute(),
                    defaultLimits.tokensPerMinute(),
                    defaultLimits.maxDailyCostUsd()
            );
            return this;
        }

        public Builder maxConcurrentSubagentRuns(int maxConcurrentSubagentRuns) {
            this.defaultLimits = new TenantLimits(
                    defaultLimits.maxConcurrentRuns(),
                    maxConcurrentSubagentRuns,
                    defaultLimits.requestsPerMinute(),
                    defaultLimits.tokensPerMinute(),
                    defaultLimits.maxDailyCostUsd()
            );
            return this;
        }

        public Builder requestsPerMinute(int requestsPerMinute) {
            this.defaultLimits = new TenantLimits(
                    defaultLimits.maxConcurrentRuns(),
                    defaultLimits.maxConcurrentSubagentRuns(),
                    requestsPerMinute,
                    defaultLimits.tokensPerMinute(),
                    defaultLimits.maxDailyCostUsd()
            );
            return this;
        }

        public Builder tokensPerMinute(long tokensPerMinute) {
            this.defaultLimits = new TenantLimits(
                    defaultLimits.maxConcurrentRuns(),
                    defaultLimits.maxConcurrentSubagentRuns(),
                    defaultLimits.requestsPerMinute(),
                    tokensPerMinute,
                    defaultLimits.maxDailyCostUsd()
            );
            return this;
        }

        public Builder maxDailyCostUsd(double maxDailyCostUsd) {
            this.defaultLimits = new TenantLimits(
                    defaultLimits.maxConcurrentRuns(),
                    defaultLimits.maxConcurrentSubagentRuns(),
                    defaultLimits.requestsPerMinute(),
                    defaultLimits.tokensPerMinute(),
                    maxDailyCostUsd
            );
            return this;
        }

        public Builder limitsResolver(Function<String, TenantLimits> limitsResolver) {
            this.limitsResolver = limitsResolver;
            return this;
        }

        public Builder countSubagentsTowardConcurrency(boolean countSubagentsTowardConcurrency) {
            this.countSubagentsTowardConcurrency = countSubagentsTowardConcurrency;
            return this;
        }

        public Builder stepRateLimitBehavior(StepRateLimitBehavior behavior) {
            this.stepRateLimitBehavior = Objects.requireNonNull(behavior, "behavior");
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public Builder resetZone(ZoneId resetZone) {
            this.resetZone = Objects.requireNonNull(resetZone, "resetZone");
            return this;
        }

        public InMemoryTenantQuotaPolicy build() {
            return new InMemoryTenantQuotaPolicy(this);
        }
    }
}
