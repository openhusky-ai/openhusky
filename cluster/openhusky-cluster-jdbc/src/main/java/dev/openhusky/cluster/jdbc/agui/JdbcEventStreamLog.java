package dev.openhusky.cluster.jdbc.agui;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiEventType;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.cluster.jdbc.JdbcClusterSchema;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Pure-JDBC {@link EventStreamLog} enabling cross-pod resumable AG-UI SSE streams
 * ({@code GET /runs/{runId}/stream} with {@code Last-Event-ID}).
 *
 * <p>Lives in {@code dev.openhusky.cluster.jdbc.agui} so {@code openhusky-agui} remains
 * {@code <optional>true</optional>} for non-AG-UI callers of {@code openhusky-cluster-jdbc}.</p>
 */
public final class JdbcEventStreamLog implements EventStreamLog, AutoCloseable {

    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(50);

    private static final Logger LOG = LoggerFactory.getLogger(JdbcEventStreamLog.class);
    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);
    private static final int MAX_UPSERT_RETRIES = 5;
    private static final int PRUNE_EVERY_N_APPENDS = 128;
    private static final int POLL_BATCH_SIZE = 500;

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final DataSource dataSource;
    private final JdbcDialect dialect;
    private final String tablePrefix;
    private final String streamsTable;
    private final String eventsTable;
    private final int maxEventsPerRun;
    private final Duration retentionTtl;
    private final Duration pollInterval;
    private final Clock clock;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<EventSubscription>> eventSubscriptions =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<TerminalSubscription>> terminalSubscriptions =
            new ConcurrentHashMap<>();
    private final AtomicInteger appendCounter = new AtomicInteger();
    private final ReentrantLock pollerLock = new ReentrantLock();
    private volatile ScheduledExecutorService poller;
    private volatile boolean closed;

    private JdbcEventStreamLog(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : JdbcDialect.detect(this.dataSource);
        this.tablePrefix = JdbcDialect.normalizeTablePrefix(builder.tablePrefix);
        this.streamsTable = this.tablePrefix + "run_streams";
        this.eventsTable = this.tablePrefix + "run_events";
        if (builder.maxEventsPerRun <= 0) {
            throw new IllegalArgumentException("maxEventsPerRun must be positive: " + builder.maxEventsPerRun);
        }
        Objects.requireNonNull(builder.retentionTtl, "retentionTtl");
        if (builder.retentionTtl.isZero() || builder.retentionTtl.isNegative()) {
            throw new IllegalArgumentException("retentionTtl must be positive: " + builder.retentionTtl);
        }
        Objects.requireNonNull(builder.pollInterval, "pollInterval");
        if (builder.pollInterval.isZero() || builder.pollInterval.isNegative()) {
            throw new IllegalArgumentException("pollInterval must be positive: " + builder.pollInterval);
        }
        this.maxEventsPerRun = builder.maxEventsPerRun;
        this.retentionTtl = builder.retentionTtl;
        this.pollInterval = builder.pollInterval;
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initEventStreamTables(this.dataSource, this.dialect, this.tablePrefix);
        }
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    public JdbcDialect dialect() {
        return dialect;
    }

    public int maxEventsPerRun() {
        return maxEventsPerRun;
    }

    public Duration retentionTtl() {
        return retentionTtl;
    }

    @Override
    public long append(String runId, AgUiEvent event) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(event, "event");

        if ((appendCounter.incrementAndGet() % PRUNE_EVERY_N_APPENDS) == 0) {
            try {
                pruneExpired();
            } catch (RuntimeException ex) {
                LOG.debug("Background TTL prune failed: {}", ex.getMessage(), ex);
            }
        }

        String payloadJson = AgUiSseCodec.encodeJson(event);
        String eventType = event.type().name();
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        long seq = -1L;
        for (int attempt = 0; attempt < MAX_UPSERT_RETRIES; attempt++) {
            try {
                seq = inTransaction(conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    long nextSeq;
                    long trimmedThrough;

                    if (!meta.exists) {
                        nextSeq = 1L;
                        trimmedThrough = 0L;
                        String insertStream = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at, created_at, updated_at)"
                                + " VALUES (?, NULL, 1, 0, FALSE, NULL, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insertStream)) {
                            ps.setString(1, validRunId);
                            setTimestampUtc(ps, 2, nowTs);
                            setTimestampUtc(ps, 3, nowTs);
                            ps.executeUpdate();
                        } catch (SQLException e) {
                            if (JdbcDialect.isDuplicateKey(e)) {
                                throw new ConcurrentUpsertRetry();
                            }
                            throw e;
                        }
                    } else if (isExpired(meta, now)) {
                        try (PreparedStatement del = conn.prepareStatement(
                                "DELETE FROM " + eventsTable + " WHERE run_id = ?")) {
                            del.setString(1, validRunId);
                            del.executeUpdate();
                        }
                        nextSeq = 1L;
                        trimmedThrough = 0L;
                        String resetStream = "UPDATE " + streamsTable
                                + " SET last_seq = 1, trimmed_through_seq = 0, is_terminal = FALSE, terminal_at = NULL, updated_at = ?"
                                + " WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(resetStream)) {
                            setTimestampUtc(ps, 1, nowTs);
                            ps.setString(2, validRunId);
                            ps.executeUpdate();
                        }
                    } else {
                        nextSeq = meta.lastSeq + 1L;
                        trimmedThrough = meta.trimmedThroughSeq;
                        String updateStream = "UPDATE " + streamsTable
                                + " SET last_seq = ?, updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(updateStream)) {
                            ps.setLong(1, nextSeq);
                            setTimestampUtc(ps, 2, nowTs);
                            ps.setString(3, validRunId);
                            ps.executeUpdate();
                        }
                    }

                    String insertEvent = "INSERT INTO " + eventsTable
                            + " (run_id, seq_id, event_type, payload_json, is_terminal, created_at)"
                            + " VALUES (?, ?, ?, ?, FALSE, ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertEvent)) {
                        ps.setString(1, validRunId);
                        ps.setLong(2, nextSeq);
                        ps.setString(3, eventType);
                        ps.setString(4, payloadJson);
                        setTimestampUtc(ps, 5, nowTs);
                        ps.executeUpdate();
                    }

                    if ((nextSeq - trimmedThrough) > maxEventsPerRun) {
                        long newTrimmed = nextSeq - maxEventsPerRun;
                        try (PreparedStatement del = conn.prepareStatement(
                                "DELETE FROM " + eventsTable + " WHERE run_id = ? AND seq_id <= ?")) {
                            del.setString(1, validRunId);
                            del.setLong(2, newTrimmed);
                            del.executeUpdate();
                        }
                        try (PreparedStatement upd = conn.prepareStatement(
                                "UPDATE " + streamsTable + " SET trimmed_through_seq = ? WHERE run_id = ?")) {
                            upd.setLong(1, newTrimmed);
                            upd.setString(2, validRunId);
                            upd.executeUpdate();
                        }
                    }
                    return nextSeq;
                }, "Failed to append AG-UI event for runId=" + validRunId);
                break;
            } catch (ConcurrentUpsertRetry retry) {
                if (attempt == MAX_UPSERT_RETRIES - 1) {
                    throw new IllegalStateException("Exceeded retries appending event for runId=" + validRunId);
                }
            }
        }

        SequencedEvent sequenced = new SequencedEvent(seq, event);
        deliverToLocalSubscribers(validRunId, sequenced);
        return seq;
    }

    @Override
    public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
        if (runId == null || runId.isBlank() || limit <= 0) {
            return List.of();
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists || isExpired(meta, now)) {
                return List.of();
            }
            String sql = "SELECT seq_id, event_type, payload_json FROM " + eventsTable
                    + " WHERE run_id = ? AND seq_id > ? ORDER BY seq_id ASC LIMIT ?";
            List<SequencedEvent> result = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, runId);
                ps.setLong(2, afterSequenceId);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seq = rs.getLong(1);
                        String type = rs.getString(2);
                        String json = rs.getString(3);
                        result.add(new SequencedEvent(seq, decodeEvent(type, json)));
                    }
                }
            }
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading events for runId=" + runId, e);
        }
    }

    @Override
    public void markTerminal(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        for (int attempt = 0; attempt < MAX_UPSERT_RETRIES; attempt++) {
            try {
                inTransaction(conn -> {
                    StreamMeta meta = lockStreamRow(conn, runId);
                    if (!meta.exists) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at, created_at, updated_at)"
                                + " VALUES (?, NULL, 0, 0, TRUE, ?, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, runId);
                            setTimestampUtc(ps, 2, nowTs);
                            setTimestampUtc(ps, 3, nowTs);
                            setTimestampUtc(ps, 4, nowTs);
                            ps.executeUpdate();
                        } catch (SQLException e) {
                            if (JdbcDialect.isDuplicateKey(e)) {
                                throw new ConcurrentUpsertRetry();
                            }
                            throw e;
                        }
                    } else {
                        String update = "UPDATE " + streamsTable
                                + " SET is_terminal = TRUE, terminal_at = ?, updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(update)) {
                            setTimestampUtc(ps, 1, nowTs);
                            setTimestampUtc(ps, 2, nowTs);
                            ps.setString(3, runId);
                            ps.executeUpdate();
                        }
                        if (meta.lastSeq > 0L) {
                            try (PreparedStatement ps = conn.prepareStatement(
                                    "UPDATE " + eventsTable + " SET is_terminal = TRUE WHERE run_id = ? AND seq_id = ?")) {
                                ps.setString(1, runId);
                                ps.setLong(2, meta.lastSeq);
                                ps.executeUpdate();
                            }
                        }
                    }
                    return null;
                }, "Failed to mark run terminal: " + runId);
                break;
            } catch (ConcurrentUpsertRetry retry) {
                if (attempt == MAX_UPSERT_RETRIES - 1) {
                    throw new IllegalStateException("Exceeded retries marking run terminal: " + runId);
                }
            }
        }

        notifyLocalTerminalSubscribers(runId);
    }

    @Override
    public boolean hasCursor(String runId, long afterSequenceId) {
        if (runId == null || runId.isBlank() || afterSequenceId < 0L) {
            return false;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists || isExpired(meta, now)) {
                return false;
            }
            if (meta.lastSeq == 0L && !meta.terminal) {
                return false;
            }
            return afterSequenceId >= meta.trimmedThroughSeq && afterSequenceId <= meta.lastSeq;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error checking cursor for runId=" + runId, e);
        }
    }

    @Override
    public boolean isTerminal(String runId) {
        if (runId == null || runId.isBlank()) {
            return false;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists || isExpired(meta, now)) {
                return false;
            }
            return meta.terminal;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error checking terminal status for runId=" + runId, e);
        }
    }

    @Override
    public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        long initialSeq = queryCurrentLastSeq(validRunId);
        EventSubscription sub = new EventSubscription(listener, initialSeq);
        CopyOnWriteArrayList<EventSubscription> list = eventSubscriptions.computeIfAbsent(
                validRunId, ignored -> new CopyOnWriteArrayList<>());
        list.add(sub);
        ensurePollerRunning();
        return () -> {
            list.remove(sub);
            if (list.isEmpty()) {
                eventSubscriptions.remove(validRunId, list);
            }
        };
    }

    @Override
    public AutoCloseable onTerminal(String runId, Runnable listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        TerminalSubscription sub = new TerminalSubscription(listener);
        CopyOnWriteArrayList<TerminalSubscription> list = terminalSubscriptions.computeIfAbsent(
                validRunId, ignored -> new CopyOnWriteArrayList<>());
        list.add(sub);
        ensurePollerRunning();
        return () -> {
            list.remove(sub);
            if (list.isEmpty()) {
                terminalSubscriptions.remove(validRunId, list);
            }
        };
    }

    @Override
    public void registerRunThread(String runId, String threadId) {
        if (runId == null || runId.isBlank() || threadId == null || threadId.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);
        for (int attempt = 0; attempt < MAX_UPSERT_RETRIES; attempt++) {
            try {
                inTransaction(conn -> {
                    StreamMeta meta = lockStreamRow(conn, runId);
                    if (!meta.exists) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at, created_at, updated_at)"
                                + " VALUES (?, ?, 0, 0, FALSE, NULL, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, runId);
                            ps.setString(2, threadId);
                            setTimestampUtc(ps, 3, nowTs);
                            setTimestampUtc(ps, 4, nowTs);
                            ps.executeUpdate();
                        } catch (SQLException e) {
                            if (JdbcDialect.isDuplicateKey(e)) {
                                throw new ConcurrentUpsertRetry();
                            }
                            throw e;
                        }
                    } else {
                        String update = "UPDATE " + streamsTable
                                + " SET thread_id = ?, updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(update)) {
                            ps.setString(1, threadId);
                            setTimestampUtc(ps, 2, nowTs);
                            ps.setString(3, runId);
                            ps.executeUpdate();
                        }
                    }
                    return null;
                }, "Failed to register run thread for runId=" + runId);
                return;
            } catch (ConcurrentUpsertRetry retry) {
                // Retry on concurrent insert
            }
        }
    }

    @Override
    public Optional<String> threadIdForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT thread_id FROM " + streamsTable + " WHERE run_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error looking up threadId for runId=" + runId, e);
        }
    }

    @Override
    public Optional<String> activeRunIdForThread(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT run_id FROM " + streamsTable
                + " WHERE thread_id = ? AND is_terminal = FALSE ORDER BY updated_at DESC LIMIT 1";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error looking up active runId for threadId=" + threadId, e);
        }
    }

    /**
     * Prunes terminal run streams (and their event rows) whose {@code terminal_at} is at or before
     * {@code now - retentionTtl}. Returns the number of pruned run streams.
     */
    public int pruneExpired() {
        Instant cutoff = clock.instant().minus(retentionTtl);
        Timestamp cutoffTs = Timestamp.from(cutoff);
        return inTransaction(conn -> {
            String deleteEvents = "DELETE FROM " + eventsTable + " WHERE run_id IN ("
                    + "SELECT run_id FROM " + streamsTable + " WHERE is_terminal = TRUE AND terminal_at <= ?)";
            try (PreparedStatement ps = conn.prepareStatement(deleteEvents)) {
                setTimestampUtc(ps, 1, cutoffTs);
                ps.executeUpdate();
            }
            String deleteStreams = "DELETE FROM " + streamsTable
                    + " WHERE is_terminal = TRUE AND terminal_at <= ?";
            try (PreparedStatement ps = conn.prepareStatement(deleteStreams)) {
                setTimestampUtc(ps, 1, cutoffTs);
                return ps.executeUpdate();
            }
        }, "Failed to prune expired JDBC run events");
    }

    @Override
    public void close() {
        closed = true;
        pollerLock.lock();
        try {
            ScheduledExecutorService exec = this.poller;
            this.poller = null;
            if (exec != null) {
                exec.shutdownNow();
            }
        } finally {
            pollerLock.unlock();
        }
        eventSubscriptions.clear();
        terminalSubscriptions.clear();
    }

    private void ensurePollerRunning() {
        if (closed) {
            return;
        }
        if (poller == null) {
            pollerLock.lock();
            try {
                if (closed || poller != null) {
                    return;
                }
                ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "openhusky-jdbc-event-poller");
                    t.setDaemon(true);
                    return t;
                });
                long intervalMs = Math.max(1L, pollInterval.toMillis());
                exec.scheduleWithFixedDelay(this::pollSubscribedRunsSafe, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
                this.poller = exec;
            } finally {
                pollerLock.unlock();
            }
        }
    }

    private void pollSubscribedRunsSafe() {
        if (closed) {
            return;
        }
        if (eventSubscriptions.isEmpty() && terminalSubscriptions.isEmpty()) {
            return;
        }
        Set<String> runIds = new HashSet<>(eventSubscriptions.keySet());
        runIds.addAll(terminalSubscriptions.keySet());
        for (String runId : runIds) {
            if (closed) {
                return;
            }
            try {
                pollSingleRun(runId);
            } catch (RuntimeException ex) {
                if (!closed) {
                    LOG.debug("JDBC event stream poll failed for runId={}: {}", runId, ex.getMessage(), ex);
                }
            }
        }
    }

    private void pollSingleRun(String runId) {
        CopyOnWriteArrayList<EventSubscription> subs = eventSubscriptions.get(runId);
        if (subs != null && !subs.isEmpty()) {
            long minSeq = Long.MAX_VALUE;
            for (EventSubscription sub : subs) {
                long s = sub.lastDeliveredSeq;
                if (s < minSeq) {
                    minSeq = s;
                }
            }
            if (minSeq != Long.MAX_VALUE) {
                long cursor = minSeq;
                while (!closed) {
                    List<SequencedEvent> batch = readAfter(runId, cursor, POLL_BATCH_SIZE);
                    if (batch.isEmpty()) {
                        break;
                    }
                    for (SequencedEvent se : batch) {
                        deliverToLocalSubscribers(runId, se);
                        cursor = se.sequenceId();
                    }
                    if (batch.size() < POLL_BATCH_SIZE) {
                        break;
                    }
                }
            }
        }

        CopyOnWriteArrayList<TerminalSubscription> termSubs = terminalSubscriptions.get(runId);
        if (termSubs != null && !termSubs.isEmpty() && isTerminal(runId)) {
            notifyLocalTerminalSubscribers(runId);
        }
    }

    private void deliverToLocalSubscribers(String runId, SequencedEvent se) {
        CopyOnWriteArrayList<EventSubscription> subs = eventSubscriptions.get(runId);
        if (subs == null || subs.isEmpty()) {
            return;
        }
        for (EventSubscription sub : subs) {
            sub.deliverIfNewer(runId, se);
        }
    }

    private void notifyLocalTerminalSubscribers(String runId) {
        CopyOnWriteArrayList<TerminalSubscription> subs = terminalSubscriptions.get(runId);
        if (subs == null || subs.isEmpty()) {
            return;
        }
        for (TerminalSubscription sub : subs) {
            sub.fireOnce(runId);
        }
    }

    private long queryCurrentLastSeq(String runId) {
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists || isExpired(meta, now)) {
                return 0L;
            }
            return meta.lastSeq;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading last_seq for runId=" + runId, e);
        }
    }

    private StreamMeta lockStreamRow(Connection conn, String runId) throws SQLException {
        String sql = "SELECT last_seq, trimmed_through_seq, is_terminal, terminal_at FROM " + streamsTable
                + " WHERE run_id = ? FOR UPDATE";
        return readStreamMetaWithSql(conn, runId, sql);
    }

    private StreamMeta readStreamMeta(Connection conn, String runId) throws SQLException {
        String sql = "SELECT last_seq, trimmed_through_seq, is_terminal, terminal_at FROM " + streamsTable
                + " WHERE run_id = ?";
        return readStreamMetaWithSql(conn, runId, sql);
    }

    private StreamMeta readStreamMetaWithSql(Connection conn, String runId, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return StreamMeta.ABSENT;
                }
                return new StreamMeta(true, rs.getLong(1), rs.getLong(2), rs.getBoolean(3), getInstantUtc(rs, 4));
            }
        }
    }

    private boolean isExpired(StreamMeta meta, Instant now) {
        return meta.terminal
                && meta.terminalAt != null
                && !now.isBefore(meta.terminalAt.plus(retentionTtl));
    }

    private <T> T inTransaction(SqlWork<T> work, String errorMessage) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            if (originalAutoCommit) {
                conn.setAutoCommit(false);
            }
            try {
                T result = work.run(conn);
                conn.commit();
                return result;
            } catch (ConcurrentUpsertRetry retry) {
                rollbackQuietly(conn);
                throw retry;
            } catch (Exception e) {
                rollbackQuietly(conn);
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException(errorMessage, e);
            } finally {
                if (originalAutoCommit) {
                    restoreAutoCommitQuietly(conn);
                }
            }
        } catch (ConcurrentUpsertRetry retry) {
            throw retry;
        } catch (SQLException e) {
            throw new IllegalStateException(errorMessage, e);
        }
    }

    static AgUiEvent decodeEvent(String eventTypeName, String payloadJson) {
        AgUiEventType type = AgUiEventType.valueOf(eventTypeName);
        Class<? extends AgUiEvent> targetClass = switch (type) {
            case RUN_STARTED -> AgUiEvent.RunStarted.class;
            case RUN_FINISHED -> AgUiEvent.RunFinished.class;
            case RUN_ERROR -> AgUiEvent.RunError.class;
            case STEP_STARTED -> AgUiEvent.StepStarted.class;
            case STEP_FINISHED -> AgUiEvent.StepFinished.class;
            case TEXT_MESSAGE_START -> AgUiEvent.TextMessageStart.class;
            case TEXT_MESSAGE_CONTENT -> AgUiEvent.TextMessageContent.class;
            case TEXT_MESSAGE_END -> AgUiEvent.TextMessageEnd.class;
            case REASONING_START -> AgUiEvent.ReasoningStart.class;
            case REASONING_MESSAGE_START -> AgUiEvent.ReasoningMessageStart.class;
            case REASONING_MESSAGE_CONTENT -> AgUiEvent.ReasoningMessageContent.class;
            case REASONING_MESSAGE_END -> AgUiEvent.ReasoningMessageEnd.class;
            case REASONING_END -> AgUiEvent.ReasoningEnd.class;
            case TOOL_CALL_START -> AgUiEvent.ToolCallStart.class;
            case TOOL_CALL_ARGS -> AgUiEvent.ToolCallArgs.class;
            case TOOL_CALL_END -> AgUiEvent.ToolCallEnd.class;
            case TOOL_CALL_RESULT -> AgUiEvent.ToolCallResult.class;
            case STATE_SNAPSHOT -> AgUiEvent.StateSnapshot.class;
            case STATE_DELTA -> AgUiEvent.StateDelta.class;
            case MESSAGES_SNAPSHOT -> AgUiEvent.MessagesSnapshot.class;
            case CUSTOM -> AgUiEvent.Custom.class;
        };
        try {
            return MAPPER.readValue(payloadJson, targetClass);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize AG-UI event of type " + eventTypeName, e);
        }
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static void setTimestampUtc(PreparedStatement ps, int index, Timestamp ts) throws SQLException {
        ps.setTimestamp(index, ts, Calendar.getInstance(UTC));
    }

    private static Instant getInstantUtc(ResultSet rs, int index) throws SQLException {
        Timestamp ts = rs.getTimestamp(index, Calendar.getInstance(UTC));
        return ts == null ? null : ts.toInstant();
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Preserve original exception
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn) {
        try {
            conn.setAutoCommit(true);
        } catch (SQLException ignored) {
            // Pool hygiene
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws Exception;
    }

    private static final class ConcurrentUpsertRetry extends RuntimeException {
        ConcurrentUpsertRetry() {
            super(null, null, false, false);
        }
    }

    private static final class StreamMeta {
        static final StreamMeta ABSENT = new StreamMeta(false, 0L, 0L, false, null);

        final boolean exists;
        final long lastSeq;
        final long trimmedThroughSeq;
        final boolean terminal;
        final Instant terminalAt;

        StreamMeta(boolean exists, long lastSeq, long trimmedThroughSeq, boolean terminal, Instant terminalAt) {
            this.exists = exists;
            this.lastSeq = lastSeq;
            this.trimmedThroughSeq = trimmedThroughSeq;
            this.terminal = terminal;
            this.terminalAt = terminalAt;
        }
    }

    private static final class EventSubscription {
        private final ReentrantLock deliveryLock = new ReentrantLock();
        private final Consumer<SequencedEvent> listener;
        private volatile long lastDeliveredSeq;

        EventSubscription(Consumer<SequencedEvent> listener, long initialSeq) {
            this.listener = listener;
            this.lastDeliveredSeq = initialSeq;
        }

        void deliverIfNewer(String runId, SequencedEvent se) {
            deliveryLock.lock();
            try {
                if (se.sequenceId() <= lastDeliveredSeq) {
                    return;
                }
                lastDeliveredSeq = se.sequenceId();
                try {
                    listener.accept(se);
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                }
            } finally {
                deliveryLock.unlock();
            }
        }
    }

    private static final class TerminalSubscription {
        private final Runnable listener;
        private final AtomicBoolean fired = new AtomicBoolean(false);

        TerminalSubscription(Runnable listener) {
            this.listener = listener;
        }

        void fireOnce(String runId) {
            if (fired.compareAndSet(false, true)) {
                try {
                    listener.run();
                } catch (RuntimeException ex) {
                    LOG.warn("JdbcEventStreamLog terminal listener threw exception for runId={}: {}",
                            runId, ex.getMessage(), ex);
                }
            }
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private JdbcDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private int maxEventsPerRun = InMemoryEventStreamLog.DEFAULT_MAX_EVENTS_PER_RUN;
        private Duration retentionTtl = InMemoryEventStreamLog.DEFAULT_RETENTION_TTL;
        private Duration pollInterval = DEFAULT_POLL_INTERVAL;
        private Clock clock = Clock.systemUTC();

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder dialect(JdbcDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
            return this;
        }

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        public Builder maxEventsPerRun(int maxEventsPerRun) {
            this.maxEventsPerRun = maxEventsPerRun;
            return this;
        }

        public Builder retentionTtl(Duration retentionTtl) {
            this.retentionTtl = Objects.requireNonNull(retentionTtl, "retentionTtl");
            return this;
        }

        public Builder pollInterval(Duration pollInterval) {
            this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcEventStreamLog build() {
            return new JdbcEventStreamLog(this);
        }
    }
}
