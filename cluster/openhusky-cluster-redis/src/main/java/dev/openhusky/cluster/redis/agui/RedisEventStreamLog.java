package dev.openhusky.cluster.redis.agui;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.DurableStreamAccess;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.StaleStreamWriteException;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.cluster.redis.RedisClusterOverlay;
import dev.openhusky.cluster.redis.RedisAmbiguousWriteException;
import dev.openhusky.cluster.redis.RedisConnectionProvider;
import dev.openhusky.cluster.redis.RedisKeySchema;
import dev.openhusky.cluster.redis.RedisOverlayMetrics;
import dev.openhusky.cluster.redis.RedisPubSubHub;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Redis Streams + Pub/Sub {@link EventStreamLog} implementing {@link DurableStreamAccess}
 * (RFC-031 §2.3, §3.1).
 *
 * <p>Lives strictly in {@code dev.openhusky.cluster.redis.agui} so {@code openhusky-agui} stays
 * an optional dependency of {@code openhusky-cluster-redis}.</p>
 *
 * <p>All Lua scripts execute strictly on the 3 co-located same-slot keys per bucket {@code {bB}}:
 * {@code meta}, {@code events}, and {@code active_index}. Durable non-terminal streams have NO
 * fixed TTL; stale cleanup rotates through the 256 buckets checking {@link TurnStore} and
 * {@link SessionLeaseManager} before deleting anything.</p>
 */
public final class RedisEventStreamLog implements EventStreamLog, DurableStreamAccess, AutoCloseable {

    public static final int DEFAULT_MAX_EVENTS_PER_RUN = 2000;
    public static final Duration DEFAULT_RETENTION_TTL = Duration.ofMinutes(30);
    public static final Duration DEFAULT_STALE_STREAM_AGE = Duration.ofHours(24);
    public static final Duration DEFAULT_STALE_STREAM_SCAN_INTERVAL = Duration.ofMinutes(5);
    public static final Duration DEFAULT_CHECK_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_FALLBACK_POLL_INTERVAL = Duration.ofMillis(500);
    public static final int REAPER_PAGE_SIZE = 200;
    private static final int CATCH_UP_BATCH_SIZE = 500;

    private static final Logger LOG = LoggerFactory.getLogger(RedisEventStreamLog.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper().copy();
    private static final String EMPTY_SPANS_JSON = "{}";

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=sessionId, [3]=incarnation, [4]=writerGen, [5]=attemptGen, [6]=nowMs, [7]=emptySpansJson
    static final String INIT_IF_ABSENT_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            local encodedId, sessionId, inc = ARGV[1], ARGV[2], ARGV[3]
            local writerGen = tonumber(ARGV[4])
            local attemptGen = tonumber(ARGV[5])
            local nowMs = ARGV[6]
            local emptySpans = ARGV[7]

            if redis.call('EXISTS', metaKey) == 0 then
                redis.call('HSET', metaKey,
                    'session', sessionId,
                    'incarnation', inc,
                    'writer_gen', tostring(writerGen),
                    'attempt_gen', tostring(attemptGen),
                    'flushed_gen', '0',
                    'last_seq', '0',
                    'trimmed_seq', '0',
                    'is_terminal', '0',
                    'terminal_at_ms', '0',
                    'updated_at_ms', nowMs,
                    'open_spans_json', emptySpans,
                    'stream_incomplete', '0')
                redis.call('ZADD', idxKey, nowMs, encodedId)
                return {'CLAIMED', tostring(writerGen), '0', emptySpans, '0', '0'}
            end

            local vals = redis.call('HMGET', metaKey,
                'session', 'incarnation', 'writer_gen', 'attempt_gen', 'flushed_gen',
                'last_seq', 'is_terminal', 'open_spans_json', 'stream_incomplete')
            local curSession = vals[1] or ''
            local curInc = vals[2] or ''
            local curGen = tonumber(vals[3] or '0')
            local curAttempt = tonumber(vals[4] or '0')
            local curFlushed = tonumber(vals[5] or '0')
            local lastSeq = vals[6] or '0'
            local isTerm = vals[7] or '0'
            local spans = vals[8] or emptySpans
            local incomplete = vals[9] or '0'

            if curSession ~= sessionId or curInc ~= inc then
                return {'CONFLICT'}
            end
            if isTerm == '1' then
                return {'TERMINAL', tostring(curGen), lastSeq, spans, '1', incomplete}
            end
            if writerGen < curGen then
                return {'STALE', tostring(curGen)}
            end
            local newGen = (writerGen > curGen) and writerGen or curGen
            if attemptGen > 0 then
                if attemptGen < curAttempt then
                    return {'STALE', tostring(curGen)}
                end
                if attemptGen > curAttempt then
                    if curFlushed ~= curAttempt or attemptGen ~= curAttempt + 1 then
                        incomplete = '1'
                    end
                    curAttempt = attemptGen
                end
            end
            redis.call('HSET', metaKey,
                'writer_gen', tostring(newGen),
                'attempt_gen', tostring(curAttempt),
                'updated_at_ms', nowMs,
                'stream_incomplete', incomplete)
            redis.call('ZADD', idxKey, nowMs, encodedId)
            return {'CLAIMED', tostring(newGen), lastSeq, spans, '0', incomplete}
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=sessionId, [2]=incarnation
    static final String ATTACH_EXISTING_LUA = """
            local metaKey = KEYS[1]
            if redis.call('EXISTS', metaKey) == 0 then
                return {'MISSING'}
            end
            local vals = redis.call('HMGET', metaKey, 'session', 'incarnation', 'is_terminal')
            if (vals[1] or '') ~= ARGV[1] or (vals[2] or '') ~= ARGV[2] then
                return {'CONFLICT'}
            end
            if vals[3] == '1' then
                return {'TERMINAL'}
            end
            return {'ATTACHED'}
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=sessionId, [3]=incarnation, [4]=writerGen, [5]=attemptGenOrNeg1, [6]=nowMs
    static final String CLAIM_EXISTING_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            if redis.call('EXISTS', metaKey) == 0 then
                return {'MISSING'}
            end
            local encodedId, sessionId, inc = ARGV[1], ARGV[2], ARGV[3]
            local reqGen = tonumber(ARGV[4])
            local reqAttempt = tonumber(ARGV[5])
            local nowMs = ARGV[6]

            local vals = redis.call('HMGET', metaKey,
                'session', 'incarnation', 'writer_gen', 'attempt_gen', 'flushed_gen',
                'last_seq', 'is_terminal', 'open_spans_json', 'stream_incomplete')
            local curSession = vals[1] or ''
            local curInc = vals[2] or ''
            local curGen = tonumber(vals[3] or '0')
            local curAttempt = tonumber(vals[4] or '0')
            local curFlushed = tonumber(vals[5] or '0')
            local lastSeq = vals[6] or '0'
            local isTerm = vals[7] or '0'
            local spans = vals[8] or '{}'
            local incomplete = vals[9] or '0'

            if curSession ~= sessionId or curInc ~= inc then
                return {'CONFLICT'}
            end
            if isTerm == '1' then
                return {'TERMINAL', tostring(curGen), lastSeq, spans, '1', incomplete}
            end
            if reqGen < curGen then
                return {'STALE', tostring(curGen)}
            end
            local newGen = (reqGen > curGen) and reqGen or curGen
            if reqAttempt > 0 then
                if reqAttempt < curAttempt then
                    return {'STALE', tostring(curGen)}
                end
                if reqAttempt > curAttempt then
                    if curFlushed ~= curAttempt or reqAttempt ~= curAttempt + 1 then
                        incomplete = '1'
                    end
                    curAttempt = reqAttempt
                end
            end
            redis.call('HSET', metaKey,
                'writer_gen', tostring(newGen),
                'attempt_gen', tostring(curAttempt),
                'updated_at_ms', nowMs,
                'stream_incomplete', incomplete)
            redis.call('ZADD', idxKey, nowMs, encodedId)
            return {'CLAIMED', tostring(newGen), lastSeq, spans, '0', incomplete}
            """;

    // KEYS: [1]=meta
    // ARGV: [1]=sessionId, [2]=incarnation, [3]=writerGen, [4]=attemptGen, [5]=nowMs
    static final String CONFIRM_FLUSHED_LUA = """
            local metaKey = KEYS[1]
            if redis.call('EXISTS', metaKey) == 0 then
                return 'MISSING'
            end
            local vals = redis.call('HMGET', metaKey, 'session', 'incarnation', 'writer_gen', 'attempt_gen', 'is_terminal')
            if (vals[1] or '') ~= ARGV[1] or (vals[2] or '') ~= ARGV[2] then
                return 'CONFLICT'
            end
            if vals[5] == '1' or (vals[3] or '0') ~= ARGV[3] or (vals[4] or '0') ~= ARGV[4] then
                return 'IGNORED'
            end
            redis.call('HSET', metaKey, 'flushed_gen', ARGV[4], 'updated_at_ms', ARGV[5])
            return 'OK'
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=sessionId, [3]=nowMs, [4]=emptySpansJson
    static final String REGISTER_DIRECT_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            local encodedId, sessionId, nowMs, emptySpans = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
            if redis.call('EXISTS', metaKey) == 0 then
                redis.call('HSET', metaKey,
                    'session', sessionId,
                    'incarnation', '',
                    'writer_gen', '0',
                    'attempt_gen', '0',
                    'flushed_gen', '0',
                    'last_seq', '0',
                    'trimmed_seq', '0',
                    'is_terminal', '0',
                    'terminal_at_ms', '0',
                    'updated_at_ms', nowMs,
                    'open_spans_json', emptySpans,
                    'stream_incomplete', '0')
                redis.call('ZADD', idxKey, nowMs, encodedId)
                return 'OK'
            end
            local vals = redis.call('HMGET', metaKey, 'session', 'incarnation', 'writer_gen')
            if (vals[2] or '') ~= '' or tonumber(vals[3] or '0') > 0 then
                return 'DURABLE_CONFLICT'
            end
            if (vals[1] or '') ~= '' and (vals[1] or '') ~= sessionId then
                return 'SESSION_CONFLICT'
            end
            redis.call('HSET', metaKey, 'session', sessionId, 'updated_at_ms', nowMs)
            redis.call('ZADD', idxKey, nowMs, encodedId)
            return 'OK'
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=expectedThreadIdOrEmpty, [3]=eventType, [4]=eventJson,
    //       [5]=maxEvents, [6]=nowMs, [7]=emptySpansJson
    static final String APPEND_DIRECT_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            local encodedId, expThread, evType, evJson = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
            local maxEvents = tonumber(ARGV[5])
            local nowMs, emptySpans = ARGV[6], ARGV[7]

            if redis.call('EXISTS', metaKey) == 0 then
                if expThread ~= '' then
                    return {'OWNER_CONFLICT'}
                end
                redis.call('HSET', metaKey,
                    'session', '',
                    'incarnation', '',
                    'writer_gen', '0',
                    'attempt_gen', '0',
                    'flushed_gen', '0',
                    'last_seq', '0',
                    'trimmed_seq', '0',
                    'is_terminal', '0',
                    'terminal_at_ms', '0',
                    'updated_at_ms', nowMs,
                    'open_spans_json', emptySpans,
                    'stream_incomplete', '0')
            end
            local vals = redis.call('HMGET', metaKey, 'session', 'incarnation', 'writer_gen', 'last_seq', 'trimmed_seq', 'is_terminal')
            local curSession = vals[1] or ''
            local curInc = vals[2] or ''
            local curGen = tonumber(vals[3] or '0')
            local lastSeq = tonumber(vals[4] or '0')
            local trimmedSeq = tonumber(vals[5] or '0')
            local isTerm = vals[6] or '0'
            if curInc ~= '' or curGen > 0 then
                return {'STALE', tostring(curGen)}
            end
            if expThread ~= '' and curSession ~= expThread then
                return {'OWNER_CONFLICT'}
            end
            if isTerm == '1' then
                return {'STALE', tostring(curGen)}
            end
            if lastSeq > 0 then
                local tail = redis.call('XREVRANGE', eventsKey, '+', '-', 'COUNT', 1)
                if #tail == 0 or tail[1][1] ~= (tostring(lastSeq) .. '-0') then
                    return {'CORRUPTED'}
                end
            end
            local nextSeq = lastSeq + 1
            redis.call('XADD', eventsKey, tostring(nextSeq) .. '-0', 't', evType, 'p', evJson)
            if nextSeq > maxEvents then
                local minKeep = nextSeq - maxEvents + 1
                redis.call('XTRIM', eventsKey, 'MINID', tostring(minKeep) .. '-0')
                if (minKeep - 1) > trimmedSeq then
                    trimmedSeq = minKeep - 1
                end
            end
            redis.call('HSET', metaKey,
                'last_seq', tostring(nextSeq),
                'trimmed_seq', tostring(trimmedSeq),
                'updated_at_ms', nowMs)
            redis.call('ZADD', idxKey, nowMs, encodedId)
            return {'OK', tostring(nextSeq)}
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=writerGen, [3]=incarnation, [4]=eventType, [5]=eventJson,
    //       [6]=spansJsonOrEmpty, [7]=incompleteBitOrEmpty, [8]=maxEvents, [9]=nowMs
    static final String APPEND_FENCED_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            if redis.call('EXISTS', metaKey) == 0 then
                return {'STALE', '0'}
            end
            local encodedId = ARGV[1]
            local reqGen = tonumber(ARGV[2])
            local reqInc = ARGV[3]
            local evType, evJson = ARGV[4], ARGV[5]
            local spansJson, incBit = ARGV[6], ARGV[7]
            local maxEvents = tonumber(ARGV[8])
            local nowMs = ARGV[9]

            local vals = redis.call('HMGET', metaKey, 'incarnation', 'writer_gen', 'last_seq', 'trimmed_seq', 'is_terminal', 'stream_incomplete')
            local curInc = vals[1] or ''
            local curGen = tonumber(vals[2] or '0')
            local lastSeq = tonumber(vals[3] or '0')
            local trimmedSeq = tonumber(vals[4] or '0')
            local isTerm = vals[5] or '0'
            local curIncomplete = vals[6] or '0'

            if curInc ~= reqInc or curGen ~= reqGen or isTerm == '1' then
                return {'STALE', tostring(curGen)}
            end
            if lastSeq > 0 then
                local tail = redis.call('XREVRANGE', eventsKey, '+', '-', 'COUNT', 1)
                if #tail == 0 or tail[1][1] ~= (tostring(lastSeq) .. '-0') then
                    redis.call('HSET', metaKey, 'stream_incomplete', '1', 'updated_at_ms', nowMs)
                    return {'CORRUPTED'}
                end
            end
            local nextSeq = lastSeq + 1
            redis.call('XADD', eventsKey, tostring(nextSeq) .. '-0', 't', evType, 'p', evJson)
            if nextSeq > maxEvents then
                local minKeep = nextSeq - maxEvents + 1
                redis.call('XTRIM', eventsKey, 'MINID', tostring(minKeep) .. '-0')
                if (minKeep - 1) > trimmedSeq then
                    trimmedSeq = minKeep - 1
                end
            end
            local stickyIncomplete = (curIncomplete == '1' or incBit == '1') and '1' or '0'
            if spansJson ~= '' then
                redis.call('HSET', metaKey,
                    'last_seq', tostring(nextSeq),
                    'trimmed_seq', tostring(trimmedSeq),
                    'updated_at_ms', nowMs,
                    'open_spans_json', spansJson,
                    'stream_incomplete', stickyIncomplete)
            else
                redis.call('HSET', metaKey,
                    'last_seq', tostring(nextSeq),
                    'trimmed_seq', tostring(trimmedSeq),
                    'updated_at_ms', nowMs,
                    'stream_incomplete', stickyIncomplete)
            end
            redis.call('ZADD', idxKey, nowMs, encodedId)
            return {'OK', tostring(nextSeq)}
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=writerGen, [2]=incarnation, [3]=spansJson, [4]=incompleteBit, [5]=nowMs
    static final String UPDATE_OPEN_SPANS_LUA = """
            local metaKey = KEYS[1]
            if redis.call('EXISTS', metaKey) == 0 then
                return {'STALE', '0'}
            end
            local vals = redis.call('HMGET', metaKey, 'incarnation', 'writer_gen', 'is_terminal', 'stream_incomplete')
            local curInc = vals[1] or ''
            local curGen = tonumber(vals[2] or '0')
            if curInc ~= ARGV[2] or curGen ~= tonumber(ARGV[1]) or vals[3] == '1' then
                return {'STALE', tostring(curGen)}
            end
            local sticky = (vals[4] == '1' or ARGV[4] == '1') and '1' or '0'
            redis.call('HSET', metaKey, 'open_spans_json', ARGV[3], 'stream_incomplete', sticky, 'updated_at_ms', ARGV[5])
            return {'OK'}
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=writerGen, [2]=incarnation, [3]=nowMs
    static final String REVOKE_WRITER_LUA = """
            local metaKey = KEYS[1]
            if redis.call('EXISTS', metaKey) == 0 then
                return 'MISSING'
            end
            local vals = redis.call('HMGET', metaKey, 'incarnation', 'writer_gen', 'is_terminal')
            if (vals[1] or '') ~= ARGV[2] then
                return 'CONFLICT'
            end
            if vals[3] == '1' or tonumber(vals[2] or '0') ~= tonumber(ARGV[1]) then
                return 'SKIP'
            end
            redis.call('HSET', metaKey, 'writer_gen', tostring(tonumber(ARGV[1]) + 1), 'updated_at_ms', ARGV[3])
            return 'OK'
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=expectedThreadIdOrEmpty, [3]=writerGenOr0, [4]=incarnationOrEmpty,
    //       [5]=retentionTtlMs, [6]=nowMs, [7]=emptySpansJson
    static final String MARK_TERMINAL_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            local encodedId, expThread = ARGV[1], ARGV[2]
            local reqGen = tonumber(ARGV[3])
            local reqInc = ARGV[4]
            local ttlMs = tonumber(ARGV[5])
            local nowMs, emptySpans = ARGV[6], ARGV[7]

            if redis.call('EXISTS', metaKey) == 0 then
                if reqGen > 0 then
                    return {'STALE', '0'}
                end
                return {'MISSING'}
            end
            local vals = redis.call('HMGET', metaKey, 'session', 'incarnation', 'writer_gen', 'last_seq')
            local curSession = vals[1] or ''
            local curInc = vals[2] or ''
            local curGen = tonumber(vals[3] or '0')
            local lastSeq = vals[4] or '0'
            if expThread ~= '' and curSession ~= expThread then
                return {'OWNER_CONFLICT'}
            end
            if reqGen > 0 then
                if curInc ~= reqInc or curGen ~= reqGen then
                    return {'STALE', tostring(curGen)}
                end
            else
                if curInc ~= '' or curGen > 0 then
                    return {'STALE', tostring(curGen)}
                end
            end
            redis.call('HSET', metaKey,
                'is_terminal', '1',
                'terminal_at_ms', nowMs,
                'updated_at_ms', nowMs,
                'open_spans_json', emptySpans)
            redis.call('PEXPIRE', metaKey, ttlMs)
            if redis.call('EXISTS', eventsKey) == 1 then
                redis.call('PEXPIRE', eventsKey, ttlMs)
            end
            redis.call('ZREM', idxKey, encodedId)
            return {'OK', lastSeq}
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=checkIdentity(0/1), [2]=expectedSession, [3]=expectedIncarnation, [4]=afterSeq, [5]=limit
    // Returns header array followed by event entries (seqId, type, json)...
    static final String INSPECT_REPLAY_LUA = """
            local metaKey, eventsKey = KEYS[1], KEYS[2]
            if redis.call('EXISTS', metaKey) == 0 then
                return {'MISSING'}
            end
            local checkId = ARGV[1] == '1'
            local expSession, expInc = ARGV[2], ARGV[3]
            local afterSeq = tonumber(ARGV[4])
            local limit = tonumber(ARGV[5])

            local vals = redis.call('HMGET', metaKey,
                'session', 'incarnation', 'writer_gen', 'attempt_gen', 'flushed_gen',
                'last_seq', 'trimmed_seq', 'is_terminal', 'updated_at_ms', 'stream_incomplete')
            local session = vals[1] or ''
            local inc = vals[2] or ''
            local writerGen = vals[3] or '0'
            local attemptGen = vals[4] or '0'
            local flushedGen = vals[5] or '0'
            local lastSeq = tonumber(vals[6] or '0')
            local trimmedSeq = tonumber(vals[7] or '0')
            local isTerm = vals[8] or '0'
            local updatedAt = vals[9] or '0'
            local incomplete = vals[10] or '0'

            if checkId and (session ~= expSession or inc ~= expInc) then
                return {'CONFLICT'}
            end

            if lastSeq > 0 then
                local tail = redis.call('XREVRANGE', eventsKey, '+', '-', 'COUNT', 1)
                if #tail == 0 or tail[1][1] ~= (tostring(lastSeq) .. '-0')
                        or redis.call('XLEN', eventsKey) ~= lastSeq - trimmedSeq then
                    return {'CORRUPTED', session, inc, writerGen, attemptGen, flushedGen,
                            tostring(lastSeq), tostring(trimmedSeq), isTerm, updatedAt, '1'}
                end
            end

            if lastSeq == 0 then
                return {'EMPTY', session, inc, writerGen, attemptGen, flushedGen,
                        '0', tostring(trimmedSeq), isTerm, updatedAt, incomplete}
            end
            if afterSeq < trimmedSeq or afterSeq > lastSeq then
                return {'TRIMMED', session, inc, writerGen, attemptGen, flushedGen,
                        tostring(lastSeq), tostring(trimmedSeq), isTerm, updatedAt, incomplete}
            end

            local out = {'REPLAYABLE', session, inc, writerGen, attemptGen, flushedGen,
                         tostring(lastSeq), tostring(trimmedSeq), isTerm, updatedAt, incomplete}
            if limit > 0 and afterSeq < lastSeq then
                local rows = redis.call('XRANGE', eventsKey, tostring(afterSeq + 1) .. '-0', '+', 'COUNT', limit)
                for _, row in ipairs(rows) do
                    local id = row[1]
                    local dash = string.find(id, '-', 1, true)
                    local seq = dash and string.sub(id, 1, dash - 1) or id
                    local flds = row[2]
                    local evType, evJson = '', ''
                    for i = 1, #flds, 2 do
                        if flds[i] == 't' then evType = flds[i + 1]
                        elseif flds[i] == 'p' then evJson = flds[i + 1] end
                    end
                    table.insert(out, seq)
                    table.insert(out, evType)
                    table.insert(out, evJson)
                end
            end
            return out
            """;

    // KEYS: [1]=meta, [2]=events, [3]=active_index
    // ARGV: [1]=encodedRunId, [2]=expectedIncarnation, [3]=expectedUpdatedAtMsOrNeg1, [4]=requireNonTerminal(0/1)
    static final String PURGE_IF_MATCH_LUA = """
            local metaKey, eventsKey, idxKey = KEYS[1], KEYS[2], KEYS[3]
            local encodedId, expInc, expUpdated, reqNonTerm = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
            if redis.call('EXISTS', metaKey) == 0 then
                redis.call('ZREM', idxKey, encodedId)
                return 0
            end
            local vals = redis.call('HMGET', metaKey, 'incarnation', 'updated_at_ms', 'is_terminal')
            if (vals[1] or '') ~= expInc then
                return 0
            end
            if expUpdated ~= '-1' and (vals[2] or '') ~= expUpdated then
                return 0
            end
            if reqNonTerm == '1' and vals[3] == '1' then
                return 0
            end
            redis.call('DEL', metaKey, eventsKey)
            redis.call('ZREM', idxKey, encodedId)
            return 1
            """;

    // KEYS: [1]=Pthread:{sS}:active_run
    // ARGV: [1]=expectedValue
    static final String ACTIVE_RUN_DEL_IF_MATCH_LUA = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """;

    private final RedisConnectionProvider connectionProvider;
    private final RedisPubSubHub pubSubHub;
    private final RedisKeySchema keySchema;
    private final RedisOverlayMetrics metrics;
    private final Supplier<TurnStore> turnStoreSupplier;
    private final Supplier<SessionLeaseManager> leaseManagerSupplier;
    private final int maxEventsPerRun;
    private final Duration retentionTtl;
    private final Duration staleStreamAge;
    private final Duration staleStreamScanInterval;
    private final Duration checkInterval;
    private final Duration fallbackPollInterval;

    private final ConcurrentHashMap<String, StreamSub> subscriptions = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor scheduler;
    private final ExecutorService dispatchExecutor;
    private final AtomicInteger reaperBucketCursor = new AtomicInteger(0);
    private final int[] reaperOffset = new int[RedisKeySchema.STREAM_BUCKET_COUNT];
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> reaperFuture;
    private final AutoCloseable healthRegistration;

    private RedisEventStreamLog(Builder builder) {
        this.connectionProvider = Objects.requireNonNull(builder.connectionProvider, "connectionProvider");
        this.pubSubHub = Objects.requireNonNull(builder.pubSubHub, "pubSubHub");
        this.keySchema = builder.keySchema != null ? builder.keySchema : RedisKeySchema.defaults();
        this.metrics = builder.metrics != null ? builder.metrics : new RedisOverlayMetrics();
        this.turnStoreSupplier = builder.turnStoreSupplier != null ? builder.turnStoreSupplier : () -> null;
        this.leaseManagerSupplier = builder.leaseManagerSupplier != null ? builder.leaseManagerSupplier : () -> null;
        this.maxEventsPerRun = builder.maxEventsPerRun;
        this.retentionTtl = builder.retentionTtl;
        this.staleStreamAge = builder.staleStreamAge;
        this.staleStreamScanInterval = builder.staleStreamScanInterval;
        this.checkInterval = builder.checkInterval;
        this.fallbackPollInterval = builder.fallbackPollInterval;

        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1,
                HuskyExecutors.newThreadFactory("openhusky-redis-stream-maint-", 0L));
        exec.setRemoveOnCancelPolicy(true);
        this.scheduler = exec;
        this.dispatchExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-redis-stream-dispatch-");
        this.healthRegistration = this.pubSubHub.onHealthChange(this::rescheduleAllSubscriptions);
        if (builder.autoStartReaper) {
            startReaper();
        }
    }

    public static RedisEventStreamLog from(RedisClusterOverlay overlay) {
        Objects.requireNonNull(overlay, "overlay");
        return builder(overlay.connectionProvider(), overlay.pubSubHub())
                .keySchema(overlay.keySchema())
                .metrics(overlay.metrics())
                .turnStoreSupplier(overlay::turnStore)
                .leaseManagerSupplier(overlay::leaseManager)
                .checkInterval(overlay.streamCheckInterval())
                .fallbackPollInterval(overlay.streamFallbackPollInterval())
                .build();
    }

    public static Builder builder(RedisConnectionProvider connectionProvider, RedisPubSubHub pubSubHub) {
        return new Builder(connectionProvider, pubSubHub);
    }

    public void startReaper() {
        if (closed.get() || reaperFuture != null) {
            return;
        }
        long periodMs = Math.max(1000L, staleStreamScanInterval.toMillis());
        reaperFuture = scheduler.scheduleWithFixedDelay(
                this::reapNextBucketSafely, periodMs, periodMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public Optional<DurableStreamAccess> durableStreamAccess() {
        return Optional.of(this);
    }

    @Override
    public Duration healthyCheckInterval() {
        return checkInterval;
    }

    // --- DurableStreamAccess ---

    @Override
    public AttachOutcome attachExisting(String runId, String sessionId, String incarnation) {
        String validRunId = requireNonBlank(runId, "runId");
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validInc = requireNonBlank(incarnation, "incarnation");
        List<String> out = RedisConnectionProvider.decodeStringList(connectionProvider.evalRead(
                ATTACH_EXISTING_LUA, streamKeys(validRunId), List.of(validSession, validInc)));
        if (out.isEmpty()) {
            return AttachOutcome.MISSING;
        }
        return switch (out.get(0)) {
            case "ATTACHED" -> AttachOutcome.ATTACHED;
            case "TERMINAL" -> AttachOutcome.TERMINAL;
            case "CONFLICT" -> AttachOutcome.CONFLICT;
            default -> {
                metrics.incStreamMissingSkipped();
                yield AttachOutcome.MISSING;
            }
        };
    }

    @Override
    public DurableClaimResult initializeIfAbsent(
            String runId, String sessionId, String incarnation, long writerGeneration, long attemptGeneration) {
        String validRunId = requireNonBlank(runId, "runId");
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validInc = requireNonBlank(incarnation, "incarnation");
        String encoded = RedisKeySchema.encodeId(validRunId, "runId");
        long nowMs = System.currentTimeMillis();
        List<String> out = RedisConnectionProvider.decodeStringList(writeScript(
                INIT_IF_ABSENT_LUA,
                streamKeys(validRunId),
                List.of(encoded, validSession, validInc,
                        Long.toString(Math.max(0L, writerGeneration)),
                        Long.toString(Math.max(0L, attemptGeneration)),
                        Long.toString(nowMs),
                        EMPTY_SPANS_JSON)));
        return parseDurableClaimResult(validRunId, writerGeneration, out);
    }

    @Override
    public DurableClaimResult claimExistingWriter(
            String runId, String sessionId, String incarnation, long writerGeneration, Long attemptGenerationToRecord) {
        String validRunId = requireNonBlank(runId, "runId");
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validInc = requireNonBlank(incarnation, "incarnation");
        requirePositiveGeneration(writerGeneration);
        String encoded = RedisKeySchema.encodeId(validRunId, "runId");
        long nowMs = System.currentTimeMillis();
        String attemptArg = attemptGenerationToRecord != null
                ? Long.toString(Math.max(0L, attemptGenerationToRecord))
                : "-1";
        List<String> out = RedisConnectionProvider.decodeStringList(writeScript(
                CLAIM_EXISTING_LUA,
                streamKeys(validRunId),
                List.of(encoded, validSession, validInc,
                        Long.toString(writerGeneration), attemptArg, Long.toString(nowMs))));
        return parseDurableClaimResult(validRunId, writerGeneration, out);
    }

    @Override
    public boolean confirmFlushed(
            String runId, String sessionId, String incarnation, long writerGeneration, long attemptGeneration) {
        String validRunId = requireNonBlank(runId, "runId");
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validInc = requireNonBlank(incarnation, "incarnation");
        String res = RedisConnectionProvider.decodeString(writeScript(
                CONFIRM_FLUSHED_LUA,
                streamKeys(validRunId),
                List.of(validSession, validInc,
                        Long.toString(writerGeneration), Long.toString(attemptGeneration),
                        Long.toString(System.currentTimeMillis()))));
        boolean ok = "OK".equals(res);
        if (!ok) {
            metrics.incStreamFlushProofUnconfirmed();
        }
        return ok;
    }

    @Override
    public ReplayInspection inspectReplay(String runId, StreamIdentity expected, long afterSequenceId, int limit) {
        String validRunId = requireNonBlank(runId, "runId");
        boolean checkId = expected != null;
        String expSession = checkId && expected.sessionId() != null ? expected.sessionId() : "";
        String expInc = checkId && expected.incarnation() != null ? expected.incarnation() : "";
        try {
            List<String> out = RedisConnectionProvider.decodeStringList(connectionProvider.evalRead(
                    INSPECT_REPLAY_LUA,
                    streamKeys(validRunId),
                    List.of(checkId ? "1" : "0", expSession, expInc,
                            Long.toString(Math.max(0L, afterSequenceId)),
                            Integer.toString(Math.max(0, limit)))));
            if (out.isEmpty()) {
                return new ReplayInspection(ReplayStatus.UNAVAILABLE, null, 0L, false, 0L, 0L, List.of(), "empty");
            }
            String statusRaw = out.get(0);
            if ("MISSING".equals(statusRaw)) {
                return new ReplayInspection(ReplayStatus.MISSING, null, 0L, false, 0L, 0L, List.of(), "");
            }
            if ("CONFLICT".equals(statusRaw)) {
                return new ReplayInspection(ReplayStatus.CONFLICT, null, 0L, false, 0L, 0L, List.of(), "identity mismatch");
            }
            if (out.size() < 11) {
                return new ReplayInspection(ReplayStatus.CORRUPTED, null, 0L, true, 0L, 0L, List.of(), "truncated header");
            }
            String session = emptyToNull(out.get(1));
            String inc = emptyToNull(out.get(2));
            long writerGen = Long.parseLong(out.get(3));
            long attemptGen = Long.parseLong(out.get(4));
            long flushedGen = Long.parseLong(out.get(5));
            long lastSeq = Long.parseLong(out.get(6));
            long trimmedSeq = Long.parseLong(out.get(7));
            boolean isTerm = "1".equals(out.get(8));
            Instant updatedAt = Instant.ofEpochMilli(Long.parseLong(out.get(9)));
            boolean incomplete = "1".equals(out.get(10));
            StreamMetadata meta = new StreamMetadata(session, writerGen, isTerm, lastSeq, updatedAt, inc);
            StreamIdentity frameIdentity = new StreamIdentity(session, inc);

            if ("CORRUPTED".equals(statusRaw)) {
                metrics.incStreamCorrupted();
                return new ReplayInspection(ReplayStatus.CORRUPTED, meta, trimmedSeq, true,
                        attemptGen, flushedGen, List.of(), "stream tail mismatch");
            }
            if ("EMPTY".equals(statusRaw)) {
                return new ReplayInspection(ReplayStatus.EMPTY, meta, trimmedSeq, incomplete,
                        attemptGen, flushedGen, List.of(), "");
            }
            if ("TRIMMED".equals(statusRaw)) {
                return new ReplayInspection(ReplayStatus.TRIMMED, meta, trimmedSeq, incomplete,
                        attemptGen, flushedGen, List.of(), "cursor out of range");
            }
            List<SequencedEvent> events = new ArrayList<>();
            for (int i = 11; i + 2 < out.size(); i += 3) {
                long seq = Long.parseLong(out.get(i));
                String evType = out.get(i + 1);
                String json = out.get(i + 2);
                AgUiEvent event = RedisAgUiEventCodec.decode(evType, json);
                events.add(new SequencedEvent(seq, event, frameIdentity));
            }
            return new ReplayInspection(ReplayStatus.REPLAYABLE, meta, trimmedSeq, incomplete,
                    attemptGen, flushedGen, events, "");
        } catch (DurableInfrastructureException ex) {
            return new ReplayInspection(ReplayStatus.UNAVAILABLE, null, 0L, false, 0L, 0L, List.of(), ex.getMessage());
        } catch (RuntimeException ex) {
            return new ReplayInspection(ReplayStatus.UNAVAILABLE, null, 0L, false, 0L, 0L, List.of(), ex.getMessage());
        }
    }

    // --- EventStreamLog ---

    @Override
    public Optional<StreamMetadata> streamMetadata(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        ReplayInspection insp = inspectReplay(runId, null, 0L, 0);
        if (insp.status() == ReplayStatus.UNAVAILABLE) {
            throw new DurableInfrastructureException("Redis stream metadata unavailable: " + insp.detail());
        }
        return Optional.ofNullable(insp.metadata());
    }

    @Override
    public long append(String runId, AgUiEvent event) {
        return appendDirectInternal(runId, null, event);
    }

    @Override
    public long append(String runId, String expectedThreadId, AgUiEvent event) {
        return appendDirectInternal(runId, requireNonBlank(expectedThreadId, "expectedThreadId"), event);
    }

    private long appendDirectInternal(String runId, String expectedThreadId, AgUiEvent event) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(event, "event");
        String encoded = RedisKeySchema.encodeId(validRunId, "runId");
        String json = encodeEvent(event);
        long nowMs = System.currentTimeMillis();
        List<String> out = RedisConnectionProvider.decodeStringList(writeScript(
                APPEND_DIRECT_LUA,
                streamKeys(validRunId),
                List.of(encoded, expectedThreadId != null ? expectedThreadId : "",
                        event.type().name(), json,
                        Integer.toString(maxEventsPerRun),
                        Long.toString(nowMs),
                        EMPTY_SPANS_JSON)));
        if (out.isEmpty()) {
            throw new DurableInfrastructureException("Redis direct append returned empty response");
        }
        return switch (out.get(0)) {
            case "OK" -> {
                long seq = Long.parseLong(out.get(1));
                publishStreamNudge(validRunId, seq, false, expectedThreadId, null);
                yield seq;
            }
            case "OWNER_CONFLICT" -> throw new SecurityException("Missing or mismatched run stream binding");
            case "STALE" -> {
                metrics.incStreamStaleRejected();
                throw new StaleStreamWriteException(validRunId, 0L, out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L);
            }
            case "CORRUPTED" -> {
                metrics.incStreamCorrupted();
                throw new IllegalStateException("Stream tail corrupted for runId=" + validRunId);
            }
            default -> throw new DurableInfrastructureException("Unexpected append response: " + out.get(0));
        };
    }

    @Override
    public WriterClaimResult claimWriterGeneration(String runId, String threadId, long writerGeneration) {
        throw new IllegalStateException(
                "claimWriterGeneration without incarnation is disabled on RedisEventStreamLog; use incarnation overload");
    }

    @Override
    public WriterClaimResult claimWriterGeneration(
            String runId, String threadId, long writerGeneration, String incarnation) {
        // Legacy overload MUST NOT implicitly create a stream (RFC-031 §3.1.1).
        DurableClaimResult res = claimExistingWriter(runId, threadId, incarnation, writerGeneration, null);
        if (res.outcome() == ClaimOutcome.MISSING) {
            throw new IllegalStateException("Stream does not exist for runId=" + runId);
        }
        if (res.outcome() == ClaimOutcome.CONFLICT) {
            throw new SecurityException("Stream identity conflict for runId=" + runId);
        }
        return res.claim();
    }

    @Override
    public long appendFenced(
            String runId, long generation, String incarnation, AgUiEvent event, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(generation);
        Objects.requireNonNull(event, "event");
        String validInc = incarnation != null ? incarnation : "";
        String encoded = RedisKeySchema.encodeId(validRunId, "runId");
        String json = encodeEvent(event);
        String spansJson = openSpans != null ? encodeOpenSpans(openSpans) : "";
        String incBit = (openSpans != null && openSpans.streamIncomplete()) ? "1" : "0";
        long nowMs = System.currentTimeMillis();
        List<String> out = RedisConnectionProvider.decodeStringList(writeScript(
                APPEND_FENCED_LUA,
                streamKeys(validRunId),
                List.of(encoded, Long.toString(generation), validInc,
                        event.type().name(), json, spansJson, incBit,
                        Integer.toString(maxEventsPerRun), Long.toString(nowMs))));
        if (out.isEmpty()) {
            throw new DurableInfrastructureException("Redis appendFenced returned empty response");
        }
        return switch (out.get(0)) {
            case "OK" -> {
                long seq = Long.parseLong(out.get(1));
                publishStreamNudge(validRunId, seq, false, null, emptyToNull(validInc));
                yield seq;
            }
            case "STALE" -> {
                metrics.incStreamStaleRejected();
                throw new StaleStreamWriteException(
                        validRunId, generation, out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L);
            }
            case "CORRUPTED" -> {
                metrics.incStreamCorrupted();
                throw new IllegalStateException("Stream tail corrupted for runId=" + validRunId);
            }
            default -> throw new DurableInfrastructureException("Unexpected appendFenced response: " + out.get(0));
        };
    }

    @Override
    public void updateOpenSpans(String runId, long writerGeneration, OpenSpansSnapshot openSpans) {
        updateOpenSpans(runId, writerGeneration, null, openSpans);
    }

    @Override
    public void updateOpenSpans(
            String runId, long writerGeneration, String incarnation, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        OpenSpansSnapshot eff = openSpans != null ? openSpans : OpenSpansSnapshot.EMPTY;
        String spansJson = encodeOpenSpans(eff);
        String incBit = eff.streamIncomplete() ? "1" : "0";
        List<String> out = RedisConnectionProvider.decodeStringList(writeScript(
                UPDATE_OPEN_SPANS_LUA,
                streamKeys(validRunId),
                List.of(Long.toString(writerGeneration),
                        incarnation != null ? incarnation : "",
                        spansJson, incBit, Long.toString(System.currentTimeMillis()))));
        if (!out.isEmpty() && "STALE".equals(out.get(0))) {
            metrics.incStreamStaleRejected();
            throw new StaleStreamWriteException(
                    validRunId, writerGeneration, out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L);
        }
    }

    @Override
    public OpenSpansSnapshot loadOpenSpans(String runId) {
        if (runId == null || runId.isBlank()) {
            return OpenSpansSnapshot.EMPTY;
        }
        List<String> pair = RedisConnectionProvider.decodeStringList(connectionProvider.evalRead(
                "local v = redis.call('HMGET', KEYS[1], 'open_spans_json', 'stream_incomplete'); return {v[1] or '{}', v[2] or '0'}",
                streamKeys(runId),
                List.of()));
        if (pair.isEmpty()) {
            return OpenSpansSnapshot.EMPTY;
        }
        OpenSpansSnapshot snap = decodeOpenSpans(pair.get(0));
        return (pair.size() >= 2 && "1".equals(pair.get(1))) ? snap.withStreamIncomplete() : snap;
    }

    @Override
    public long writerGeneration(String runId) {
        return streamMetadata(runId).map(StreamMetadata::writerGeneration).orElse(0L);
    }

    @Override
    public boolean revokeWriter(String runId, long writerGeneration, String incarnation) {
        requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        String res = RedisConnectionProvider.decodeString(writeScript(
                REVOKE_WRITER_LUA,
                streamKeys(runId),
                List.of(Long.toString(writerGeneration),
                        incarnation != null ? incarnation : "",
                        Long.toString(System.currentTimeMillis()))));
        if ("CONFLICT".equals(res)) {
            metrics.incStreamStaleRejected();
            throw new StaleStreamWriteException(runId, writerGeneration, -1L);
        }
        return "OK".equals(res);
    }

    @Override
    public void markTerminal(String runId) {
        markTerminalInternal(runId, null, 0L, null);
    }

    @Override
    public void markTerminal(String runId, String expectedThreadId) {
        markTerminalInternal(runId, requireNonBlank(expectedThreadId, "expectedThreadId"), 0L, null);
    }

    @Override
    public void markTerminalFenced(String runId, long generation, String incarnation) {
        requirePositiveGeneration(generation);
        markTerminalInternal(runId, null, generation, incarnation);
    }

    private void markTerminalInternal(String runId, String expectedThreadId, long writerGen, String incarnation) {
        String validRunId = requireNonBlank(runId, "runId");
        String encoded = RedisKeySchema.encodeId(validRunId, "runId");
        long nowMs = System.currentTimeMillis();
        List<String> out = RedisConnectionProvider.decodeStringList(writeScript(
                MARK_TERMINAL_LUA,
                streamKeys(validRunId),
                List.of(encoded,
                        expectedThreadId != null ? expectedThreadId : "",
                        Long.toString(writerGen),
                        incarnation != null ? incarnation : "",
                        Long.toString(retentionTtl.toMillis()),
                        Long.toString(nowMs),
                        EMPTY_SPANS_JSON)));
        if (out.isEmpty()) {
            return;
        }
        switch (out.get(0)) {
            case "OK" -> {
                long lastSeq = out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L;
                clearActiveRunHintIfMatches(expectedThreadId, validRunId, incarnation);
                publishStreamNudge(validRunId, lastSeq, true, expectedThreadId, incarnation);
            }
            case "OWNER_CONFLICT" -> throw new SecurityException("Missing or mismatched run stream binding");
            case "STALE" -> {
                metrics.incStreamStaleRejected();
                throw new StaleStreamWriteException(
                        validRunId, writerGen, out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L);
            }
            default -> {
                // MISSING for non-fenced direct markTerminal is a no-op
            }
        }
    }

    @Override
    public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
        ReplayInspection insp = inspectReplay(runId, null, afterSequenceId, limit);
        if (insp.status() == ReplayStatus.UNAVAILABLE) {
            throw new DurableInfrastructureException("Redis readAfter unavailable: " + insp.detail());
        }
        return insp.status() == ReplayStatus.REPLAYABLE ? insp.events() : List.of();
    }

    @Override
    public List<SequencedEvent> readAfter(String runId, StreamIdentity expected, long afterSequenceId, int limit) {
        ReplayInspection insp = inspectReplay(runId, expected, afterSequenceId, limit);
        if (insp.status() == ReplayStatus.UNAVAILABLE) {
            throw new DurableInfrastructureException("Redis readAfter unavailable: " + insp.detail());
        }
        return insp.status() == ReplayStatus.REPLAYABLE ? insp.events() : List.of();
    }

    @Override
    public boolean hasCursor(String runId, long afterSequenceId) {
        if (runId == null || runId.isBlank() || afterSequenceId < 0L) {
            return false;
        }
        ReplayInspection insp = inspectReplay(runId, null, afterSequenceId, 0);
        if (insp.status() == ReplayStatus.UNAVAILABLE) {
            throw new DurableInfrastructureException("Redis hasCursor unavailable: " + insp.detail());
        }
        if (insp.status() == ReplayStatus.REPLAYABLE) {
            return true;
        }
        return insp.status() == ReplayStatus.EMPTY && insp.metadata() != null
                && insp.metadata().isTerminal() && afterSequenceId == 0L;
    }

    @Override
    public boolean isTerminal(String runId) {
        return streamMetadata(runId).map(StreamMetadata::isTerminal).orElse(false);
    }

    @Override
    public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
        return subscribeInternal(runId, null, listener, null);
    }

    @Override
    public AutoCloseable subscribe(String runId, StreamIdentity expected, Consumer<SequencedEvent> listener) {
        return subscribeInternal(runId, Objects.requireNonNull(expected, "expected"),
                Objects.requireNonNull(listener, "listener"), null);
    }

    @Override
    public AutoCloseable onTerminal(String runId, Runnable listener) {
        return subscribeInternal(runId, null, null, Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public AutoCloseable onTerminal(String runId, StreamIdentity expected, Runnable listener) {
        return subscribeInternal(runId, Objects.requireNonNull(expected, "expected"),
                null, Objects.requireNonNull(listener, "listener"));
    }

    private AutoCloseable subscribeInternal(
            String runId,
            StreamIdentity expected,
            Consumer<SequencedEvent> eventListener,
            Runnable terminalListener
    ) {
        String validRunId = requireNonBlank(runId, "runId");
        AtomicBoolean isNew = new AtomicBoolean(false);
        StreamSub sub = subscriptions.compute(validRunId, (id, existing) -> {
            if (existing != null && !existing.closed.get()) {
                return existing;
            }
            isNew.set(true);
            return new StreamSub(id);
        });
        ListenerEntry entry = new ListenerEntry(expected, eventListener, terminalListener);
        sub.listeners.add(entry);

        if (isNew.get()) {
            try {
                RedisPubSubHub.Subscription hubSub = pubSubHub.subscribe(
                        keySchema.streamChannel(validRunId),
                        msg -> sub.onNotification(msg),
                        () -> sub.scheduleCatchUp());
                sub.setHubSubscription(hubSub);
            } catch (RuntimeException ex) {
                LOG.debug("Stream Pub/Sub subscribe degraded; fallback check active: {}", ex.getMessage());
            }
            sub.scheduleNextCheck();
        }
        // Catch up immediately on subscribe (subscribe-before-replay).
        sub.scheduleCatchUp();

        AtomicBoolean closedHandle = new AtomicBoolean(false);
        return () -> {
            if (!closedHandle.compareAndSet(false, true)) {
                return;
            }
            sub.listeners.remove(entry);
            subscriptions.computeIfPresent(validRunId, (id, existing) -> {
                if (existing == sub && existing.listeners.isEmpty()) {
                    existing.markClosed();
                    return null;
                }
                return existing;
            });
        };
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
        if (incarnation != null) {
            // Durable registration must never implicitly create a stream (RFC-031 §3.1.1).
            AttachOutcome out = attachExisting(runId, threadId, incarnation);
            if (out == AttachOutcome.CONFLICT) {
                throw new SecurityException("Run stream already belongs to a different session or incarnation");
            }
            return;
        }
        String encoded = RedisKeySchema.encodeId(runId, "runId");
        String res = RedisConnectionProvider.decodeString(writeScript(
                REGISTER_DIRECT_LUA,
                streamKeys(runId),
                List.of(encoded, threadId, Long.toString(System.currentTimeMillis()), EMPTY_SPANS_JSON)));
        if ("DURABLE_CONFLICT".equals(res)) {
            throw new SecurityException("Run ID already belongs to a durable stream");
        }
        if ("SESSION_CONFLICT".equals(res)) {
            throw new SecurityException("Run stream already belongs to a different session");
        }
        try {
            connectionProvider.setString(keySchema.threadActiveRunKey(threadId), activeRunValue(runId, null));
        } catch (RuntimeException ignored) {
            // Active-run hint is advisory only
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
        String raw = connectionProvider.getString(keySchema.threadActiveRunKey(threadId));
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        int sep = raw.indexOf('|');
        String runId = sep >= 0 ? raw.substring(0, sep) : raw;
        String inc = sep >= 0 ? emptyToNull(raw.substring(sep + 1)) : null;
        // Always re-verify hint against authoritative stream metadata!
        Optional<StreamMetadata> meta = streamMetadata(runId);
        if (meta.isEmpty() || meta.get().isTerminal()
                || !threadId.equals(meta.get().sessionId())
                || !Objects.equals(inc, meta.get().incarnation())) {
            return Optional.empty();
        }
        return Optional.of(runId);
    }

    @Override
    public void purgeIncarnation(String runId, String incarnation) {
        Objects.requireNonNull(incarnation, "incarnation");
        String encoded = RedisKeySchema.encodeId(runId, "runId");
        long deleted = RedisConnectionProvider.decodeLong(writeScript(
                PURGE_IF_MATCH_LUA,
                streamKeys(runId),
                List.of(encoded, incarnation, "-1", "0")));
        if (deleted > 0L) {
            metrics.incStreamReaperDeleted();
        }
    }

    @Override
    public int purgeStaleUnterminated(Instant updatedBefore) {
        Objects.requireNonNull(updatedBefore, "updatedBefore");
        long cutoffMs = updatedBefore.toEpochMilli();
        int deleted = 0;
        for (int bucket = 0; bucket < RedisKeySchema.STREAM_BUCKET_COUNT; bucket++) {
            deleted += reapBucketPage(bucket, cutoffMs, true);
        }
        return deleted;
    }

    /**
     * Advances the bucket-rotating stale stream reaper by one bucket page (public for testing).
     */
    public int reapNextBucketSafely() {
        if (closed.get()) {
            return 0;
        }
        int bucket = Math.floorMod(reaperBucketCursor.getAndIncrement(), RedisKeySchema.STREAM_BUCKET_COUNT);
        long cutoffMs = System.currentTimeMillis() - staleStreamAge.toMillis();
        try {
            return reapBucketPage(bucket, cutoffMs, false);
        } catch (RuntimeException ex) {
            LOG.debug("Stale stream reaper skipped bucket {}: {}", bucket, ex.getMessage());
            return 0;
        }
    }

    private int reapBucketPage(int bucket, long cutoffMs, boolean directOnly) {
        String idxKey = keySchema.streamActiveIndexKey(bucket);
        int offset = reaperOffset[bucket];
        List<String> candidates = connectionProvider.zrangeByScore(
                idxKey, 0, cutoffMs, offset, REAPER_PAGE_SIZE);
        if (candidates.isEmpty()) {
            reaperOffset[bucket] = 0;
            return 0;
        }
        metrics.addStreamReaperScanned(candidates.size());
        TurnStore turnStore = turnStoreSupplier.get();
        SessionLeaseManager leaseManager = leaseManagerSupplier.get();
        int deleted = 0;

        for (String encodedRunId : candidates) {
            if (closed.get()) {
                return deleted;
            }
            String runId;
            try {
                runId = RedisKeySchema.decodeId(encodedRunId);
            } catch (IllegalArgumentException bad) {
                metrics.incStreamReaperSkipped();
                continue;
            }
            String metaKey = keySchema.streamMetaKeyByEncoded(bucket, encodedRunId);
            String eventsKey = keySchema.streamEventsKeyByEncoded(bucket, encodedRunId);
            List<String> keys = List.of(metaKey, eventsKey, idxKey);

            // Inspect metadata to decide protection rules.
            ReplayInspection insp;
            try {
                insp = inspectReplay(runId, null, 0L, 0);
            } catch (RuntimeException ex) {
                metrics.incStreamReaperSkipped();
                continue;
            }
            if (insp.status() == ReplayStatus.MISSING) {
                // Confirm meta missing and drop orphan index entry.
                writeScript("""
                        if redis.call('EXISTS', KEYS[1]) == 0 then
                            return redis.call('ZREM', KEYS[2], ARGV[1])
                        end
                        return 0
                        """, List.of(metaKey, idxKey), List.of(encodedRunId));
                continue;
            }
            StreamMetadata meta = insp.metadata();
            if (meta == null || meta.updatedAt() == null) {
                metrics.incStreamReaperSkipped();
                continue;
            }
            if (meta.updatedAt().toEpochMilli() >= cutoffMs) {
                metrics.incStreamReaperSkipped();
                continue;
            }

            boolean mayDelete;
            if (meta.incarnation() != null) {
                if (directOnly || turnStore == null) {
                    mayDelete = false;
                } else {
                    mayDelete = canReapDurableStream(turnStore, runId, meta);
                }
            } else {
                // Direct stream: delete ONLY if idle past cutoff AND SessionLeaseManager confirms not leased.
                if (leaseManager == null || meta.sessionId() == null) {
                    mayDelete = false;
                } else {
                    try {
                        mayDelete = !leaseManager.isLeased(meta.sessionId());
                    } catch (RuntimeException ex) {
                        mayDelete = false;
                    }
                }
            }

            if (!mayDelete) {
                metrics.incStreamReaperSkipped();
                continue;
            }

            String expInc = meta.incarnation() != null ? meta.incarnation() : "";
            String expUpdated = Long.toString(meta.updatedAt().toEpochMilli());
            long removed = RedisConnectionProvider.decodeLong(writeScript(
                    PURGE_IF_MATCH_LUA, keys, List.of(encodedRunId, expInc, expUpdated, "1")));
            if (removed > 0L) {
                deleted++;
                metrics.incStreamReaperDeleted();
                if (meta.sessionId() != null) {
                    clearActiveRunHintIfMatches(meta.sessionId(), runId, meta.incarnation());
                }
            } else {
                metrics.incStreamReaperSkipped();
            }
        }

        // Advance cursor past protected records if page was full; reset on short page.
        reaperOffset[bucket] = candidates.size() == REAPER_PAGE_SIZE ? offset + candidates.size() - deleted : 0;
        return deleted;
    }

    private boolean canReapDurableStream(TurnStore turnStore, String runId, StreamMetadata meta) {
        try {
            Optional<TurnRecord> found = turnStore.getTurn(runId);
            if (found.isEmpty()) {
                // Turn record confirmed deleted -> safe to reap.
                return true;
            }
            TurnRecord turn = found.get();
            if (!meta.incarnation().equals(turn.executionIncarnation())) {
                // Replaced by a new incarnation -> old stream safe to reap.
                return true;
            }
            if (!turn.status().isTerminal()) {
                // Non-terminal durable turn (including 72h approval wait / unknown effect) MUST be protected!
                return false;
            }
            // Business terminal but stream not yet marked terminal: wait completedAt + retentionTtl.
            if (turn.completedAt() == null) {
                return false;
            }
            return Instant.now().isAfter(turn.completedAt().plus(retentionTtl));
        } catch (RuntimeException ex) {
            // Query failure -> always skip (fail safe).
            return false;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            healthRegistration.close();
        } catch (Exception ignored) {
            // Best-effort
        }
        if (reaperFuture != null) {
            reaperFuture.cancel(false);
        }
        for (StreamSub sub : subscriptions.values()) {
            sub.markClosed();
        }
        subscriptions.clear();
        scheduler.shutdownNow();
        HuskyExecutors.close(dispatchExecutor);
    }

    // --- Helpers ---

    private Object writeScript(String script, List<String> keys, List<String> args) {
        try {
            return connectionProvider.evalWrite(script, keys, args);
        } catch (RedisAmbiguousWriteException ex) {
            metrics.incStreamAmbiguousWrites();
            throw ex;
        }
    }

    private List<String> streamKeys(String runId) {
        return List.of(
                keySchema.streamMetaKey(runId),
                keySchema.streamEventsKey(runId),
                keySchema.streamActiveIndexKeyForRun(runId)
        );
    }

    private DurableClaimResult parseDurableClaimResult(
            String runId, long requestedGen, List<String> out) {
        if (out.isEmpty()) {
            return DurableClaimResult.missing();
        }
        String tag = out.get(0);
        return switch (tag) {
            case "MISSING" -> {
                metrics.incStreamMissingSkipped();
                yield DurableClaimResult.missing();
            }
            case "CONFLICT" -> DurableClaimResult.conflict();
            case "STALE" -> {
                metrics.incStreamStaleRejected();
                long current = out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L;
                throw new StaleStreamWriteException(runId, requestedGen, current);
            }
            case "TERMINAL" -> DurableClaimResult.terminal(parseClaimPayload(out));
            case "CLAIMED" -> DurableClaimResult.claimed(parseClaimPayload(out));
            default -> DurableClaimResult.conflict();
        };
    }

    private static WriterClaimResult parseClaimPayload(List<String> out) {
        long gen = out.size() >= 2 ? Long.parseLong(out.get(1)) : 0L;
        long lastSeq = out.size() >= 3 ? Long.parseLong(out.get(2)) : 0L;
        OpenSpansSnapshot spans = out.size() >= 4 ? decodeOpenSpans(out.get(3)) : OpenSpansSnapshot.EMPTY;
        boolean terminal = out.size() >= 5 && "1".equals(out.get(4));
        boolean incomplete = out.size() >= 6 && "1".equals(out.get(5));
        if (incomplete) {
            spans = spans.withStreamIncomplete();
        }
        return new WriterClaimResult(gen, lastSeq, spans, terminal);
    }

    private void publishStreamNudge(String runId, long seq, boolean terminal, String sessionId, String incarnation) {
        String payload = seq + "|" + (terminal ? "1" : "0") + "|"
                + (sessionId != null ? sessionId : "") + "|"
                + (incarnation != null ? incarnation : "");
        try {
            connectionProvider.publish(keySchema.streamChannel(runId), payload);
        } catch (RuntimeException ex) {
            LOG.debug("Best-effort stream Pub/Sub nudge failed: {}", ex.getMessage());
        }
        // Fast local delivery wakeup
        StreamSub local = subscriptions.get(runId);
        if (local != null) {
            local.scheduleCatchUp();
        }
    }

    private void clearActiveRunHintIfMatches(String sessionId, String runId, String incarnation) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            writeScript(
                    ACTIVE_RUN_DEL_IF_MATCH_LUA,
                    List.of(keySchema.threadActiveRunKey(sessionId)),
                    List.of(activeRunValue(runId, incarnation)));
        } catch (RuntimeException ignored) {
            // Advisory hint only
        }
    }

    private static String activeRunValue(String runId, String incarnation) {
        return runId + "|" + (incarnation != null ? incarnation : "");
    }

    private void rescheduleAllSubscriptions() {
        for (StreamSub sub : subscriptions.values()) {
            if (!sub.closed.get()) {
                sub.scheduleNextCheck();
                if (pubSubHub.isHealthy()) {
                    sub.scheduleCatchUp();
                }
            }
        }
    }

    private static String encodeEvent(AgUiEvent event) {
        return AgUiSseCodec.encodeJson(event);
    }

    private static String encodeOpenSpans(OpenSpansSnapshot snap) {
        try {
            return MAPPER.writeValueAsString(snap);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize OpenSpansSnapshot", ex);
        }
    }

    private static OpenSpansSnapshot decodeOpenSpans(String json) {
        if (json == null || json.isBlank() || "{}".equals(json)) {
            return OpenSpansSnapshot.EMPTY;
        }
        try {
            OpenSpansSnapshot snap = MAPPER.readValue(json, OpenSpansSnapshot.class);
            return snap != null ? snap : OpenSpansSnapshot.EMPTY;
        } catch (JsonProcessingException ex) {
            return OpenSpansSnapshot.EMPTY;
        }
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isEmpty()) ? null : s;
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

    private static final class ListenerEntry {
        final StreamIdentity expected;
        final Consumer<SequencedEvent> eventListener;
        final Runnable terminalListener;
        long deliveredSeq;
        boolean terminalNotified;

        ListenerEntry(StreamIdentity expected, Consumer<SequencedEvent> eventListener, Runnable terminalListener) {
            this.expected = expected;
            this.eventListener = eventListener;
            this.terminalListener = terminalListener;
        }
    }

    private final class StreamSub {
        final String runId;
        final CopyOnWriteArrayList<ListenerEntry> listeners = new CopyOnWriteArrayList<>();
        final AtomicBoolean closed = new AtomicBoolean(false);
        final ReentrantLock lock = new ReentrantLock();
        RedisPubSubHub.Subscription hubSub;
        ScheduledFuture<?> checkFuture;
        boolean catchingUp;
        boolean pendingCatchUp;

        StreamSub(String runId) {
            this.runId = runId;
        }

        void setHubSubscription(RedisPubSubHub.Subscription sub) {
            boolean closeNow;
            lock.lock();
            try {
                if (closed.get()) {
                    closeNow = true;
                } else {
                    this.hubSub = sub;
                    closeNow = false;
                }
            } finally {
                lock.unlock();
            }
            if (closeNow && sub != null) {
                sub.close();
            }
        }

        void onNotification(String msg) {
            // Merge high-watermark notifications into a serialized catch-up read.
            scheduleCatchUp();
        }

        void scheduleCatchUp() {
            if (closed.get() || RedisEventStreamLog.this.closed.get()) {
                return;
            }
            boolean start = false;
            lock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (catchingUp) {
                    pendingCatchUp = true;
                    return;
                }
                catchingUp = true;
                start = true;
            } finally {
                lock.unlock();
            }
            if (start) {
                try {
                    dispatchExecutor.execute(this::catchUpLoop);
                } catch (RejectedExecutionException ignored) {
                    lock.lock();
                    try {
                        catchingUp = false;
                    } finally {
                        lock.unlock();
                    }
                }
            }
        }

        private void catchUpLoop() {
            while (true) {
                if (closed.get() || RedisEventStreamLog.this.closed.get()) {
                    lock.lock();
                    try {
                        catchingUp = false;
                        pendingCatchUp = false;
                    } finally {
                        lock.unlock();
                    }
                    return;
                }
                try {
                    pollAndDispatchOnce();
                } catch (RuntimeException ex) {
                    LOG.debug("Stream catch-up failed for runId={}: {}", runId, ex.getMessage());
                }
                lock.lock();
                try {
                    if (!pendingCatchUp || closed.get()) {
                        catchingUp = false;
                        pendingCatchUp = false;
                        return;
                    }
                    pendingCatchUp = false;
                } finally {
                    lock.unlock();
                }
            }
        }

        private void pollAndDispatchOnce() {
            if (listeners.isEmpty()) {
                return;
            }
            // Find minimum delivered sequence across event listeners to catch up all subscribers in batches.
            long minAfter = Long.MAX_VALUE;
            boolean hasEventListener = false;
            for (ListenerEntry le : listeners) {
                if (le.eventListener != null) {
                    hasEventListener = true;
                    minAfter = Math.min(minAfter, le.deliveredSeq);
                }
            }
            if (!hasEventListener) {
                minAfter = 0L;
            }
            long afterCursor = hasEventListener ? minAfter : 0L;
            StreamMetadata meta = null;
            StreamIdentity actualId = null;
            while (!closed.get() && !RedisEventStreamLog.this.closed.get()) {
                ReplayInspection insp = inspectReplay(runId, null, afterCursor,
                        hasEventListener ? CATCH_UP_BATCH_SIZE : 0);
                // 订阅共享的补读游标可从保留边界开始，客户端游标缺口仍由 Tailer 独立判定。
                if (insp.status() == ReplayStatus.TRIMMED && afterCursor < insp.trimmedThroughSeq()) {
                    afterCursor = insp.trimmedThroughSeq();
                    insp = inspectReplay(runId, insp.metadata().identity(), afterCursor,
                            hasEventListener ? CATCH_UP_BATCH_SIZE : 0);
                }
                if (insp.status() != ReplayStatus.REPLAYABLE && insp.status() != ReplayStatus.EMPTY) {
                    return;
                }
                meta = insp.metadata();
                if (meta == null) {
                    return;
                }
                actualId = meta.identity();
                if (!hasEventListener || insp.status() != ReplayStatus.REPLAYABLE || insp.events().isEmpty()) {
                    break;
                }
                long batchMax = afterCursor;
                for (SequencedEvent frame : insp.events()) {
                    batchMax = Math.max(batchMax, frame.sequenceId());
                    for (ListenerEntry le : listeners) {
                        if (le.eventListener == null) {
                            continue;
                        }
                        if (le.expected != null && !le.expected.equals(actualId)) {
                            continue;
                        }
                        if (frame.sequenceId() > le.deliveredSeq) {
                            try {
                                le.eventListener.accept(frame);
                                le.deliveredSeq = frame.sequenceId();
                            } catch (RuntimeException ex) {
                                LOG.error("Stream event listener threw", ex);
                            }
                        }
                    }
                }
                if (insp.events().size() < CATCH_UP_BATCH_SIZE || batchMax <= afterCursor) {
                    break;
                }
                afterCursor = batchMax;
            }
            if (meta == null || actualId == null) {
                return;
            }
            // Notify terminal listeners ONLY after last frame callback finishes!
            if (meta.isTerminal()) {
                for (ListenerEntry le : listeners) {
                    if (le.terminalListener == null || le.terminalNotified) {
                        continue;
                    }
                    if (le.expected != null && !le.expected.equals(actualId)) {
                        continue;
                    }
                    if (le.eventListener == null || le.deliveredSeq >= meta.lastSequenceId()) {
                        le.terminalNotified = true;
                        try {
                            le.terminalListener.run();
                        } catch (RuntimeException ex) {
                            LOG.error("Stream terminal listener threw", ex);
                        }
                    }
                }
            }
        }

        void scheduleNextCheck() {
            if (closed.get() || RedisEventStreamLog.this.closed.get()) {
                return;
            }
            long delayMs = Math.max(50L,
                    (pubSubHub.isHealthy() ? checkInterval : fallbackPollInterval).toMillis());
            lock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (checkFuture != null) {
                    checkFuture.cancel(false);
                }
                try {
                    checkFuture = scheduler.schedule(() -> {
                        if (closed.get() || RedisEventStreamLog.this.closed.get()) {
                            return;
                        }
                        scheduleCatchUp();
                        scheduleNextCheck();
                    }, delayMs, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException ignored) {
                    // Closing
                }
            } finally {
                lock.unlock();
            }
        }

        void markClosed() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            RedisPubSubHub.Subscription subToClose;
            lock.lock();
            try {
                subToClose = this.hubSub;
                this.hubSub = null;
                if (checkFuture != null) {
                    checkFuture.cancel(false);
                    checkFuture = null;
                }
                pendingCatchUp = false;
            } finally {
                lock.unlock();
            }
            if (subToClose != null) {
                subToClose.close();
            }
        }
    }

    public static final class Builder {
        private final RedisConnectionProvider connectionProvider;
        private final RedisPubSubHub pubSubHub;
        private RedisKeySchema keySchema = RedisKeySchema.defaults();
        private RedisOverlayMetrics metrics;
        private Supplier<TurnStore> turnStoreSupplier;
        private Supplier<SessionLeaseManager> leaseManagerSupplier;
        private int maxEventsPerRun = DEFAULT_MAX_EVENTS_PER_RUN;
        private Duration retentionTtl = DEFAULT_RETENTION_TTL;
        private Duration staleStreamAge = DEFAULT_STALE_STREAM_AGE;
        private Duration staleStreamScanInterval = DEFAULT_STALE_STREAM_SCAN_INTERVAL;
        private Duration checkInterval = DEFAULT_CHECK_INTERVAL;
        private Duration fallbackPollInterval = DEFAULT_FALLBACK_POLL_INTERVAL;
        private boolean autoStartReaper = true;

        private Builder(RedisConnectionProvider connectionProvider, RedisPubSubHub pubSubHub) {
            this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider");
            this.pubSubHub = Objects.requireNonNull(pubSubHub, "pubSubHub");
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

        public Builder turnStore(TurnStore turnStore) {
            this.turnStoreSupplier = () -> turnStore;
            return this;
        }

        public Builder turnStoreSupplier(Supplier<TurnStore> supplier) {
            this.turnStoreSupplier = supplier;
            return this;
        }

        public Builder leaseManager(SessionLeaseManager leaseManager) {
            this.leaseManagerSupplier = () -> leaseManager;
            return this;
        }

        public Builder leaseManagerSupplier(Supplier<SessionLeaseManager> supplier) {
            this.leaseManagerSupplier = supplier;
            return this;
        }

        public Builder maxEventsPerRun(int maxEventsPerRun) {
            if (maxEventsPerRun <= 0) {
                throw new IllegalArgumentException("maxEventsPerRun must be positive: " + maxEventsPerRun);
            }
            this.maxEventsPerRun = maxEventsPerRun;
            return this;
        }

        public Builder retentionTtl(Duration retentionTtl) {
            this.retentionTtl = requirePositive(retentionTtl, "retentionTtl");
            return this;
        }

        public Builder staleStreamAge(Duration staleStreamAge) {
            this.staleStreamAge = requirePositive(staleStreamAge, "staleStreamAge");
            return this;
        }

        public Builder staleStreamScanInterval(Duration interval) {
            this.staleStreamScanInterval = requirePositive(interval, "staleStreamScanInterval");
            return this;
        }

        public Builder checkInterval(Duration interval) {
            this.checkInterval = requirePositive(interval, "checkInterval");
            return this;
        }

        public Builder fallbackPollInterval(Duration interval) {
            this.fallbackPollInterval = requirePositive(interval, "fallbackPollInterval");
            return this;
        }

        public Builder autoStartReaper(boolean autoStartReaper) {
            this.autoStartReaper = autoStartReaper;
            return this;
        }

        public RedisEventStreamLog build() {
            return new RedisEventStreamLog(this);
        }

        private static Duration requirePositive(Duration d, String name) {
            Objects.requireNonNull(d, name);
            if (d.isZero() || d.isNegative()) {
                throw new IllegalArgumentException(name + " must be positive: " + d);
            }
            return d;
        }
    }
}
