package dev.openhusky.cluster.redis;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy.StepRateLimitBehavior;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy.TenantLimits;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Distributed Redis-backed {@link QuotaPolicy} using same-slot Lua scripts, Redis {@code TIME},
 * independent lease renewal, exact millisecond sliding windows, and micro-USD deduplicated
 * cost accounting (RFC-031 §3.4).
 *
 * <p>All tenant keys share hash tag {@code {tT}}. The namespace readiness marker
 * {@code Pquota:ready} (version {@code "1"}, provisioned out-of-band by operators) is checked
 * separately before executing any tenant Lua script.</p>
 */
public final class RedisTenantQuotaPolicy implements QuotaPolicy, AutoCloseable {

    public enum FailureMode {
        FAIL_CLOSED,
        FAIL_OPEN
    }

    public static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(5);
    public static final Duration TRANSIENT_RETRY_AFTER = Duration.ofSeconds(1);

    private static final Logger LOG = LoggerFactory.getLogger(RedisTenantQuotaPolicy.class);
    private static final String ATTR_FAIL_OPEN = "openhusky.quota.failOpen";
    private static final String ATTR_INTERNAL_LEASE = "openhusky.quota.leaseId";

    // KEYS: [1]=main, [2]=sub, [3]=rpm, [4]=tpm, [5]=cost:YYYY-MM-DD
    // ARGV: [1]=leaseId, [2]=isSub(0/1), [3]=leaseTtlMs, [4]=maxMain, [5]=maxSub,
    //       [6]=countSubInMain(0/1), [7]=maxRpm, [8]=maxTpm, [9]=maxDailyMicros, [10]=rpmMemberId
    static final String ACQUIRE_LUA = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local winStart = now - 60000
            local mainKey, subKey, rpmKey, tpmKey, costKey = KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5]
            local leaseId = ARGV[1]
            local isSub = tonumber(ARGV[2])
            local leaseTtlMs = tonumber(ARGV[3])
            local maxMain = tonumber(ARGV[4])
            local maxSub = tonumber(ARGV[5])
            local countSubInMain = tonumber(ARGV[6])
            local maxRpm = tonumber(ARGV[7])
            local maxTpm = tonumber(ARGV[8])
            local maxDailyMicros = tonumber(ARGV[9])
            local rpmMember = ARGV[10]

            redis.call('ZREMRANGEBYSCORE', mainKey, '-inf', now)
            redis.call('ZREMRANGEBYSCORE', subKey, '-inf', now)
            redis.call('ZREMRANGEBYSCORE', rpmKey, '-inf', winStart)
            redis.call('ZREMRANGEBYSCORE', tpmKey, '-inf', winStart)

            local targetKey = (isSub == 1) and subKey or mainKey
            local existingExp = redis.call('ZSCORE', targetKey, leaseId)
            if existingExp and tonumber(existingExp) > now then
                return {'OK', existingExp}
            end

            local mainCount = redis.call('ZCARD', mainKey)
            local subCount = redis.call('ZCARD', subKey)
            if isSub == 1 then
                if countSubInMain == 1 and maxMain > 0 and (mainCount + subCount) >= maxMain then
                    return {'DENY', 'CONCURRENCY', '0'}
                end
                if maxSub > 0 and subCount >= maxSub then
                    return {'DENY', 'SUBAGENT_CONCURRENCY', '0'}
                end
            else
                local effectiveMain = (countSubInMain == 1) and (mainCount + subCount) or mainCount
                if maxMain > 0 and effectiveMain >= maxMain then
                    return {'DENY', 'CONCURRENCY', '0'}
                end
            end

            if maxDailyMicros > 0 then
                local spent = tonumber(redis.call('GET', costKey) or '0')
                if spent >= maxDailyMicros then
                    return {'DENY', 'DAILY_COST', '-1'}
                end
            end

            if maxRpm > 0 then
                local rpmCount = redis.call('ZCARD', rpmKey)
                if rpmCount >= maxRpm then
                    local oldest = redis.call('ZRANGE', rpmKey, 0, 0, 'WITHSCORES')
                    local waitMs = 0
                    if #oldest >= 2 then
                        waitMs = math.max(0, math.floor(tonumber(oldest[2]) + 60000 - now))
                    end
                    return {'DENY', 'RPM', tostring(waitMs)}
                end
            end

            if maxTpm > 0 then
                local tpmItems = redis.call('ZRANGE', tpmKey, 0, -1, 'WITHSCORES')
                local usedTokens = 0
                local parsed = {}
                for i = 1, #tpmItems, 2 do
                    local member = tpmItems[i]
                    local score = tonumber(tpmItems[i + 1])
                    local sep = string.match(member, '^.*():')
                    local tok = sep and tonumber(string.sub(member, sep + 1)) or 0
                    usedTokens = usedTokens + tok
                    table.insert(parsed, {tok, score})
                end
                if usedTokens >= maxTpm then
                    local projected = usedTokens
                    local waitMs = 0
                    for _, entry in ipairs(parsed) do
                        projected = projected - entry[1]
                        waitMs = math.max(0, math.floor(entry[2] + 60000 - now))
                        if projected < maxTpm then
                            break
                        end
                    end
                    return {'DENY', 'TPM', tostring(waitMs)}
                end
            end

            local newExpiry = now + leaseTtlMs
            redis.call('ZADD', targetKey, newExpiry, leaseId)
            local maxEntry = redis.call('ZRANGE', targetKey, -1, -1, 'WITHSCORES')
            local maxExp = (#maxEntry >= 2) and tonumber(maxEntry[2]) or newExpiry
            local pttlMs = math.max(leaseTtlMs + 1000, math.floor(maxExp - now) + 1000)
            redis.call('PEXPIRE', targetKey, pttlMs)

            if maxRpm > 0 then
                redis.call('ZADD', rpmKey, now, rpmMember)
                redis.call('EXPIRE', rpmKey, 120)
            end

            return {'OK', tostring(newExpiry)}
            """;

    // KEYS: [1]=leaseSet (main or sub)
    // ARGV: [1]=leaseTtlMs, [2..N]=leaseIds
    static final String RENEW_LUA = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local key = KEYS[1]
            local leaseTtlMs = tonumber(ARGV[1])
            local newExpiry = now + leaseTtlMs
            local out = {}
            local anyAlive = false
            for i = 2, #ARGV do
                local lid = ARGV[i]
                local exp = redis.call('ZSCORE', key, lid)
                if exp and tonumber(exp) > now then
                    redis.call('ZADD', key, newExpiry, lid)
                    table.insert(out, 'OK')
                    anyAlive = true
                else
                    if exp then
                        redis.call('ZREM', key, lid)
                    end
                    table.insert(out, 'LOST')
                end
            end
            if anyAlive then
                local maxEntry = redis.call('ZRANGE', key, -1, -1, 'WITHSCORES')
                local maxExp = (#maxEntry >= 2) and tonumber(maxEntry[2]) or newExpiry
                local pttlMs = math.max(leaseTtlMs + 1000, math.floor(maxExp - now) + 1000)
                redis.call('PEXPIRE', key, pttlMs)
            elseif redis.call('ZCARD', key) == 0 then
                redis.call('DEL', key)
            end
            return out
            """;

    // KEYS: [1]=leaseSet, [2]=rpm, [3]=tpm, [4]=cost:YYYY-MM-DD
    // ARGV: [1]=leaseId, [2]=rpmMember, [3]=countRpm(0/1), [4]=maxRpm, [5]=maxTpm,
    //       [6]=estInputTokens, [7]=maxDailyMicros
    static final String CHECK_STEP_LUA = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local winStart = now - 60000
            local leaseKey, rpmKey, tpmKey, costKey = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
            local leaseId = ARGV[1]
            local rpmMember = ARGV[2]
            local countRpm = tonumber(ARGV[3])
            local maxRpm = tonumber(ARGV[4])
            local maxTpm = tonumber(ARGV[5])
            local estInput = tonumber(ARGV[6])
            local maxDailyMicros = tonumber(ARGV[7])

            local exp = redis.call('ZSCORE', leaseKey, leaseId)
            if not exp or tonumber(exp) <= now then
                return {'LOST'}
            end

            redis.call('ZREMRANGEBYSCORE', rpmKey, '-inf', winStart)
            redis.call('ZREMRANGEBYSCORE', tpmKey, '-inf', winStart)

            if maxDailyMicros > 0 then
                local spent = tonumber(redis.call('GET', costKey) or '0')
                if spent >= maxDailyMicros then
                    return {'DENY', 'DAILY_COST', '-1'}
                end
            end

            if maxTpm > 0 and estInput > maxTpm then
                return {'LIMIT_SINGLE', 'TPM', '0'}
            end
            if countRpm == 1 and maxRpm > 0 then
                local rpmCount = redis.call('ZCARD', rpmKey)
                if rpmCount >= maxRpm then
                    local oldest = redis.call('ZRANGE', rpmKey, 0, 0, 'WITHSCORES')
                    local waitMs = 0
                    if #oldest >= 2 then
                        waitMs = math.max(0, math.floor(tonumber(oldest[2]) + 60000 - now))
                    end
                    return {'LIMIT', 'RPM', tostring(waitMs)}
                end
            end

            if maxTpm > 0 then
                local tpmItems = redis.call('ZRANGE', tpmKey, 0, -1, 'WITHSCORES')
                local usedTokens = 0
                local parsed = {}
                for i = 1, #tpmItems, 2 do
                    local member = tpmItems[i]
                    local score = tonumber(tpmItems[i + 1])
                    local sep = string.match(member, '^.*():')
                    local tok = sep and tonumber(string.sub(member, sep + 1)) or 0
                    usedTokens = usedTokens + tok
                    table.insert(parsed, {tok, score})
                end
                local projected = usedTokens + estInput
                if usedTokens >= maxTpm or (estInput > 0 and projected > maxTpm) then
                    if #parsed == 0 then
                        return {'LIMIT_SINGLE', 'TPM', '0'}
                    end
                    local waitMs = 0
                    for _, entry in ipairs(parsed) do
                        projected = projected - entry[1]
                        waitMs = math.max(0, math.floor(entry[2] + 60000 - now))
                        if projected <= maxTpm then
                            break
                        end
                    end
                    return {'LIMIT', 'TPM', tostring(waitMs)}
                end
            end

            if countRpm == 1 and maxRpm > 0 then
                redis.call('ZADD', rpmKey, now, rpmMember)
                redis.call('EXPIRE', rpmKey, 120)
            end

            return {'OK'}
            """;

    // KEYS: [1]=tpm, [2]=cost:YYYY-MM-DD, [3]=usage_seen
    // ARGV: [1]=callId, [2]=tokens, [3]=costMicros
    static final String RECORD_USAGE_LUA = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local tpmKey, costKey, seenKey = KEYS[1], KEYS[2], KEYS[3]
            local callId = ARGV[1]
            local tokens = tonumber(ARGV[2])
            local costMicros = tonumber(ARGV[3])

            redis.call('ZREMRANGEBYSCORE', seenKey, '-inf', now - 172800000)
            if redis.call('ZSCORE', seenKey, callId) then
                return 0
            end
            redis.call('ZADD', seenKey, now, callId)
            redis.call('EXPIRE', seenKey, 172800)

            if tokens > 0 then
                redis.call('ZREMRANGEBYSCORE', tpmKey, '-inf', now - 60000)
                redis.call('ZADD', tpmKey, now, callId .. ':' .. tostring(tokens))
                redis.call('EXPIRE', tpmKey, 120)
            end
            if costMicros > 0 then
                redis.call('INCRBY', costKey, costMicros)
                redis.call('EXPIRE', costKey, 172800)
            end
            return 1
            """;

    // KEYS: [1]=leaseSet
    // ARGV: [1]=leaseId
    static final String RELEASE_LUA = """
            local key = KEYS[1]
            local leaseId = ARGV[1]
            local removed = redis.call('ZREM', key, leaseId)
            if redis.call('ZCARD', key) == 0 then
                redis.call('DEL', key)
            end
            return removed
            """;

    private static final class ActiveLease {
        final String leaseId;
        final String tenantId;
        final boolean isSubagent;
        volatile boolean lost;
        volatile boolean released;
        volatile boolean failOpen;
        volatile long localExpiryMs;
        final AtomicLong callSeq = new AtomicLong();

        ActiveLease(String leaseId, String tenantId, boolean isSubagent, boolean failOpen, long localExpiryMs) {
            this.leaseId = leaseId;
            this.tenantId = tenantId;
            this.isSubagent = isSubagent;
            this.failOpen = failOpen;
            this.localExpiryMs = localExpiryMs;
        }
    }

    private final RedisConnectionProvider connectionProvider;
    private final RedisKeySchema keySchema;
    private final RedisOverlayMetrics metrics;
    private final TenantLimits defaultLimits;
    private final Function<String, TenantLimits> limitsResolver;
    private final boolean countSubagentsTowardConcurrency;
    private final StepRateLimitBehavior stepRateLimitBehavior;
    private final FailureMode failureMode;
    private final Duration leaseTtl;
    private final ZoneId resetZone;

    private final ConcurrentHashMap<String, ActiveLease> activeLeases = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor renewalScheduler;
    private final ScheduledFuture<?> renewalFuture;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private RedisTenantQuotaPolicy(Builder builder) {
        this.connectionProvider = Objects.requireNonNull(builder.connectionProvider, "connectionProvider");
        this.keySchema = builder.keySchema != null ? builder.keySchema : RedisKeySchema.defaults();
        this.metrics = builder.metrics != null ? builder.metrics : new RedisOverlayMetrics();
        this.defaultLimits = builder.defaultLimits != null ? builder.defaultLimits : TenantLimits.UNLIMITED;
        this.limitsResolver = builder.limitsResolver;
        this.countSubagentsTowardConcurrency = builder.countSubagentsTowardConcurrency;
        this.stepRateLimitBehavior = builder.stepRateLimitBehavior;
        this.failureMode = builder.failureMode;
        this.leaseTtl = builder.leaseTtl;
        this.resetZone = builder.resetZone;

        long renewIntervalMs = Math.max(50L, this.leaseTtl.toMillis() / 3L);
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1,
                HuskyExecutors.newThreadFactory("openhusky-redis-quota-renew-", 0L));
        exec.setRemoveOnCancelPolicy(true);
        this.renewalScheduler = exec;
        this.renewalFuture = this.renewalScheduler.scheduleAtFixedRate(
                this::renewActiveLeasesSafely, renewIntervalMs, renewIntervalMs, TimeUnit.MILLISECONDS);
    }

    public static Builder builder(RedisConnectionProvider connectionProvider) {
        return new Builder(connectionProvider);
    }

    public FailureMode failureMode() {
        return failureMode;
    }

    public Duration leaseTtl() {
        return leaseTtl;
    }

    public ZoneId resetZone() {
        return resetZone;
    }

    public int activeLeaseCount() {
        return activeLeases.size();
    }

    @Override
    public QuotaLease acquireRun(RunQuotaRequest request) {
        Objects.requireNonNull(request, "request");
        Principal principal = request.principal();
        String tenantId = RedisKeySchema.normalizeTenantId(principal.tenantId());
        TenantLimits limits = resolveLimits(tenantId);
        String leaseId = UUID.randomUUID().toString();
        LocalDate today = LocalDate.now(resetZone);

        try {
            ensureReady();
            List<String> keys = List.of(
                    keySchema.quotaMainKey(tenantId),
                    keySchema.quotaSubKey(tenantId),
                    keySchema.quotaRpmKey(tenantId),
                    keySchema.quotaTpmKey(tenantId),
                    keySchema.quotaCostKey(tenantId, today)
            );
            List<String> args = List.of(
                    leaseId,
                    request.isSubagent() ? "1" : "0",
                    Long.toString(leaseTtl.toMillis()),
                    Integer.toString(limits.maxConcurrentRuns()),
                    Integer.toString(limits.maxConcurrentSubagentRuns()),
                    countSubagentsTowardConcurrency ? "1" : "0",
                    Integer.toString(limits.requestsPerMinute()),
                    Long.toString(limits.tokensPerMinute()),
                    Long.toString(toMicroUsd(limits.maxDailyCostUsd())),
                    leaseId + ":init"
            );
            List<String> result = RedisConnectionProvider.decodeStringList(
                    connectionProvider.evalWrite(ACQUIRE_LUA, keys, args));
            if (result.isEmpty()) {
                return handleAcquireUnavailable(request, tenantId, leaseId, "Empty Redis quota response");
            }
            String status = result.get(0);
            if ("OK".equals(status)) {
                long expiryMs = result.size() >= 2 ? Long.parseLong(result.get(1))
                        : System.currentTimeMillis() + leaseTtl.toMillis();
                activeLeases.put(leaseId, new ActiveLease(leaseId, tenantId, request.isSubagent(), false, expiryMs));
                return buildQuotaLease(request, tenantId, leaseId, false);
            }
            if ("DENY".equals(status)) {
                metrics.incQuotaDenied();
                String quotaType = result.size() >= 2 ? result.get(1) : "QUOTA";
                long waitMs = result.size() >= 3 ? Long.parseLong(result.get(2)) : 0L;
                Duration retryAfter = "DAILY_COST".equals(quotaType)
                        ? durationUntilNextMidnight()
                        : (waitMs > 0L ? Duration.ofMillis(waitMs) : null);
                throw new QuotaExceededException(
                        quotaType,
                        "Tenant '" + tenantId + "' exceeded " + quotaType + " quota",
                        retryAfter);
            }
            return handleAcquireUnavailable(request, tenantId, leaseId, "Unexpected quota status: " + status);
        } catch (QuotaExceededException qee) {
            throw qee;
        } catch (RuntimeException ex) {
            return handleAcquireUnavailable(request, tenantId, leaseId, ex.getMessage());
        }
    }

    @Override
    public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(request, "request");
        String tenantId = RedisKeySchema.normalizeTenantId(lease.tenantId());
        ActiveLease state = activeLeases.get(lease.leaseId());
        if (state == null || state.lost) {
            metrics.incQuotaDenied();
            return StepQuotaDecision.deny(
                    "QUOTA_LEASE_LOST",
                    "Distributed quota lease lost for tenant '" + tenantId + "'",
                    TRANSIENT_RETRY_AFTER);
        }

        TenantLimits limits = resolveLimits(tenantId);
        // If previously admitted via FAIL_OPEN without a Redis lease, attempt re-admission now.
        boolean readmitted = state.failOpen;
        if (readmitted) {
            try {
                ensureReady();
                QuotaLease reacquired = acquireRun(new RunQuotaRequest(
                        lease.sessionId(),
                        lease.runId(),
                        Principal.of(lease.principalId(), tenantId),
                        request.model(),
                        lease.isSubagent(),
                        null,
                        lease.parentRunId(),
                        "FAIL_OPEN_READMIT",
                        Map.of()
                ));
                ActiveLease fresh = activeLeases.remove(reacquired.leaseId());
                if (fresh == null || fresh.failOpen) {
                    return handleStepUnavailable(tenantId, "Lease re-admission unavailable");
                }
                state = fresh;
                activeLeases.put(lease.leaseId(), fresh);
            } catch (QuotaExceededException qee) {
                if ("QUOTA_BACKEND_UNAVAILABLE".equals(qee.quotaType()) && failureMode == FailureMode.FAIL_OPEN) {
                    metrics.incQuotaFailOpenAllowed();
                    return StepQuotaDecision.allow();
                }
                metrics.incQuotaDenied();
                return StepQuotaDecision.deny(qee.quotaType(), qee.reason(), qee.retryAfter());
            } catch (RuntimeException ex) {
                return handleStepUnavailable(tenantId, ex.getMessage());
            }
        }

        LocalDate today = LocalDate.now(resetZone);
        String leaseKey = lease.isSubagent()
                ? keySchema.quotaSubKey(tenantId)
                : keySchema.quotaMainKey(tenantId);
        String rpmMember = state.leaseId + ":s:" + request.turnIndex() + ":" + request.stepIndex()
                + ":" + state.callSeq.incrementAndGet();
        boolean countRpm = !readmitted && request.stepIndex() > 1;

        try {
            ensureReady();
            List<String> keys = List.of(
                    leaseKey,
                    keySchema.quotaRpmKey(tenantId),
                    keySchema.quotaTpmKey(tenantId),
                    keySchema.quotaCostKey(tenantId, today)
            );
            List<String> args = List.of(
                    state.leaseId,
                    rpmMember,
                    countRpm ? "1" : "0",
                    Integer.toString(limits.requestsPerMinute()),
                    Long.toString(limits.tokensPerMinute()),
                    Integer.toString(request.estimatedInputTokens()),
                    Long.toString(toMicroUsd(limits.maxDailyCostUsd()))
            );
            List<String> result = RedisConnectionProvider.decodeStringList(
                    connectionProvider.evalWrite(CHECK_STEP_LUA, keys, args));
            if (result.isEmpty()) {
                return handleStepUnavailable(tenantId, "Empty Redis quota response");
            }
            String status = result.get(0);
            if ("OK".equals(status)) {
                return StepQuotaDecision.allow();
            }
            if ("LOST".equals(status)) {
                state.lost = true;
                metrics.incQuotaLeaseLost();
                metrics.incQuotaDenied();
                return StepQuotaDecision.deny(
                        "QUOTA_LEASE_LOST",
                        "Distributed quota lease expired or lost for tenant '" + tenantId + "'",
                        TRANSIENT_RETRY_AFTER);
            }
            if ("DENY".equals(status)) {
                metrics.incQuotaDenied();
                String quotaType = result.size() >= 2 ? result.get(1) : "QUOTA";
                Duration retryAfter = "DAILY_COST".equals(quotaType)
                        ? durationUntilNextMidnight()
                        : Duration.ZERO;
                return StepQuotaDecision.deny(quotaType,
                        "Tenant '" + tenantId + "' exceeded " + quotaType + " quota", retryAfter);
            }
            if ("LIMIT_SINGLE".equals(status)) {
                metrics.incQuotaDenied();
                String quotaType = result.size() >= 2 ? result.get(1) : "TPM";
                return StepQuotaDecision.deny(quotaType,
                        "Single request exceeds tenant '" + tenantId + "' " + quotaType + " quota",
                        Duration.ZERO);
            }
            if ("LIMIT".equals(status)) {
                String quotaType = result.size() >= 2 ? result.get(1) : "RPM";
                long waitMs = result.size() >= 3 ? Long.parseLong(result.get(2)) : 0L;
                Duration retryAfter = Duration.ofMillis(Math.max(0L, waitMs));
                String msg = "Tenant '" + tenantId + "' exceeded " + quotaType + " quota";
                if (stepRateLimitBehavior == StepRateLimitBehavior.THROTTLE) {
                    return StepQuotaDecision.throttle(retryAfter, msg);
                }
                metrics.incQuotaDenied();
                return StepQuotaDecision.deny(quotaType, msg, retryAfter);
            }
            return handleStepUnavailable(tenantId, "Unexpected quota status: " + status);
        } catch (RuntimeException ex) {
            return handleStepUnavailable(tenantId, ex.getMessage());
        }
    }

    @Override
    public void recordStepUsage(QuotaLease lease, StepUsageReport report) {
        if (lease == null || report == null) {
            return;
        }
        String tenantId = RedisKeySchema.normalizeTenantId(lease.tenantId());
        ActiveLease state = activeLeases.get(lease.leaseId());
        String baseId = state != null ? state.leaseId : lease.leaseId();
        long seq = state != null ? state.callSeq.incrementAndGet() : System.nanoTime();
        String callId = baseId + ":u:" + report.turnIndex() + ":" + report.stepIndex() + ":" + seq;
        LocalDate usageDate = LocalDate.now(resetZone);
        int tokens = report.usage().totalTokens();
        long costMicros = toMicroUsd(report.costUsd());
        recordStepUsageWithId(tenantId, callId, usageDate, tokens, costMicros);
    }

    /**
     * Records usage using an explicit deduplication {@code callId} and fixed {@code usageDate}
     * so retries (even across midnight boundaries) never double-count tokens or cost.
     */
    public boolean recordStepUsageWithId(
            String tenantId,
            String callId,
            LocalDate usageDate,
            int tokens,
            long costMicros
    ) {
        String normTenant = RedisKeySchema.normalizeTenantId(tenantId);
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(usageDate, "usageDate");
        if (tokens <= 0 && costMicros <= 0L) {
            return false;
        }
        try {
            List<String> keys = List.of(
                    keySchema.quotaTpmKey(normTenant),
                    keySchema.quotaCostKey(normTenant, usageDate),
                    keySchema.quotaUsageSeenKey(normTenant)
            );
            List<String> args = List.of(
                    callId,
                    Integer.toString(Math.max(0, tokens)),
                    Long.toString(Math.max(0L, costMicros))
            );
            long recorded = RedisConnectionProvider.decodeLong(
                    connectionProvider.evalWrite(RECORD_USAGE_LUA, keys, args));
            return recorded > 0L;
        } catch (RuntimeException ex) {
            metrics.incQuotaUnconfirmedUsage();
            LOG.error("Unconfirmed Redis quota usage write for tenant (cost/tokens not replayed)", ex);
            return false;
        }
    }

    @Override
    public void releaseRun(QuotaLease lease, RunUsageSummary summary) {
        if (lease == null) {
            return;
        }
        // Remove from local renewal set FIRST so no concurrent renewal can race.
        ActiveLease state = activeLeases.remove(lease.leaseId());
        if (state != null) {
            state.released = true;
            if (state.failOpen) {
                return;
            }
        }
        String effectiveLeaseId = state != null ? state.leaseId : lease.leaseId();
        String tenantId = RedisKeySchema.normalizeTenantId(lease.tenantId());
        String key = lease.isSubagent()
                ? keySchema.quotaSubKey(tenantId)
                : keySchema.quotaMainKey(tenantId);
        try {
            connectionProvider.evalWrite(RELEASE_LUA, List.of(key), List.of(effectiveLeaseId));
        } catch (RuntimeException ex) {
            metrics.incQuotaRenewFailures();
            LOG.debug("Redis quota lease release failed (will expire by TTL): {}", ex.getClass().getSimpleName());
        }
    }

    /**
     * Triggers one immediate renewal sweep (useful for deterministic testing).
     */
    public void renewNow() {
        renewActiveLeasesSafely();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (renewalFuture != null) {
            renewalFuture.cancel(false);
        }
        renewalScheduler.shutdownNow();
        activeLeases.clear();
    }

    private void renewActiveLeasesSafely() {
        if (closed.get() || activeLeases.isEmpty()) {
            return;
        }
        Map<String, List<ActiveLease>> byKey = new LinkedHashMap<>();
        for (ActiveLease lease : activeLeases.values()) {
            if (lease.released || lease.lost || lease.failOpen) {
                continue;
            }
            String key = lease.isSubagent
                    ? keySchema.quotaSubKey(lease.tenantId)
                    : keySchema.quotaMainKey(lease.tenantId);
            byKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(lease);
        }

        for (Map.Entry<String, List<ActiveLease>> entry : byKey.entrySet()) {
            if (closed.get()) {
                return;
            }
            String key = entry.getKey();
            List<ActiveLease> batch = entry.getValue();
            List<String> args = new ArrayList<>(batch.size() + 1);
            args.add(Long.toString(leaseTtl.toMillis()));
            for (ActiveLease l : batch) {
                args.add(l.leaseId);
            }
            try {
                List<String> results = RedisConnectionProvider.decodeStringList(
                        connectionProvider.evalWrite(RENEW_LUA, List.of(key), args));
                for (int i = 0; i < batch.size() && i < results.size(); i++) {
                    ActiveLease lease = batch.get(i);
                    if ("LOST".equals(results.get(i))) {
                        lease.lost = true;
                        metrics.incQuotaLeaseLost();
                    } else if ("OK".equals(results.get(i))) {
                        lease.localExpiryMs = System.currentTimeMillis() + leaseTtl.toMillis();
                    }
                }
            } catch (RuntimeException ex) {
                metrics.incQuotaRenewFailures();
                LOG.debug("Quota lease renewal batch failed: {}", ex.getClass().getSimpleName());
            }
        }
    }

    private void ensureReady() {
        String val = connectionProvider.getString(keySchema.quotaReadyKey());
        if (!RedisKeySchema.QUOTA_READY_VERSION.equals(val)) {
            metrics.incQuotaReadyMissing();
            throw new IllegalStateException(
                    "Redis quota readiness marker '" + keySchema.quotaReadyKey() + "' is missing or invalid");
        }
    }

    private QuotaLease handleAcquireUnavailable(
            RunQuotaRequest request,
            String tenantId,
            String leaseId,
            String reason
    ) {
        if (failureMode == FailureMode.FAIL_OPEN) {
            metrics.incQuotaFailOpenAllowed();
            ActiveLease failOpenLease = new ActiveLease(leaseId, tenantId, request.isSubagent(), true, 0L);
            activeLeases.put(leaseId, failOpenLease);
            return buildQuotaLease(request, tenantId, leaseId, true);
        }
        metrics.incQuotaDenied();
        throw new QuotaExceededException(
                "QUOTA_BACKEND_UNAVAILABLE",
                "Distributed quota backend unavailable: " + (reason != null ? reason : "unknown"),
                TRANSIENT_RETRY_AFTER);
    }

    private StepQuotaDecision handleStepUnavailable(String tenantId, String reason) {
        if (failureMode == FailureMode.FAIL_OPEN) {
            metrics.incQuotaFailOpenAllowed();
            return StepQuotaDecision.allow();
        }
        metrics.incQuotaDenied();
        return StepQuotaDecision.deny(
                "QUOTA_BACKEND_UNAVAILABLE",
                "Distributed quota backend unavailable for tenant '" + tenantId + "': "
                        + (reason != null ? reason : "unknown"),
                TRANSIENT_RETRY_AFTER);
    }

    private QuotaLease buildQuotaLease(RunQuotaRequest request, String tenantId, String leaseId, boolean failOpen) {
        Map<String, Object> attrs = failOpen
                ? Map.of(ATTR_FAIL_OPEN, Boolean.TRUE, ATTR_INTERNAL_LEASE, leaseId)
                : Map.of(ATTR_INTERNAL_LEASE, leaseId);
        return new QuotaLease(
                leaseId,
                tenantId,
                request.principal().id(),
                request.sessionId(),
                request.runId(),
                request.isSubagent(),
                request.parentRunId(),
                Instant.now(),
                attrs
        );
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

    private Duration durationUntilNextMidnight() {
        ZonedDateTime zonedNow = Instant.now().atZone(resetZone);
        ZonedDateTime nextMidnight = zonedNow.toLocalDate().plusDays(1).atStartOfDay(resetZone);
        Duration wait = Duration.between(zonedNow.toInstant(), nextMidnight.toInstant());
        return wait.isNegative() ? Duration.ZERO : wait;
    }

    static long toMicroUsd(double usd) {
        if (usd <= 0.0 || !Double.isFinite(usd)) {
            return 0L;
        }
        return Math.round(usd * 1_000_000.0d);
    }

    public static final class Builder {
        private final RedisConnectionProvider connectionProvider;
        private RedisKeySchema keySchema = RedisKeySchema.defaults();
        private RedisOverlayMetrics metrics;
        private TenantLimits defaultLimits = TenantLimits.UNLIMITED;
        private Function<String, TenantLimits> limitsResolver;
        private boolean countSubagentsTowardConcurrency;
        private StepRateLimitBehavior stepRateLimitBehavior = StepRateLimitBehavior.DENY;
        private FailureMode failureMode = FailureMode.FAIL_CLOSED;
        private Duration leaseTtl = DEFAULT_LEASE_TTL;
        private ZoneId resetZone = ZoneOffset.UTC;

        private Builder(RedisConnectionProvider connectionProvider) {
            this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider");
        }

        public Builder keyPrefix(String keyPrefix) {
            this.keySchema = new RedisKeySchema(keyPrefix);
            return this;
        }

        public Builder keySchema(RedisKeySchema keySchema) {
            this.keySchema = Objects.requireNonNull(keySchema, "keySchema");
            return this;
        }

        public Builder metrics(RedisOverlayMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public Builder defaultLimits(TenantLimits defaultLimits) {
            this.defaultLimits = defaultLimits != null ? defaultLimits : TenantLimits.UNLIMITED;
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

        public Builder failureMode(FailureMode failureMode) {
            this.failureMode = Objects.requireNonNull(failureMode, "failureMode");
            return this;
        }

        public Builder leaseTtl(Duration leaseTtl) {
            Objects.requireNonNull(leaseTtl, "leaseTtl");
            if (leaseTtl.isZero() || leaseTtl.isNegative()) {
                throw new IllegalArgumentException("leaseTtl must be positive: " + leaseTtl);
            }
            this.leaseTtl = leaseTtl;
            return this;
        }

        public Builder resetZone(ZoneId resetZone) {
            this.resetZone = Objects.requireNonNull(resetZone, "resetZone");
            return this;
        }

        public RedisTenantQuotaPolicy build() {
            return new RedisTenantQuotaPolicy(this);
        }
    }
}
