package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.agui.StaleStreamWriteException;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.cluster.jdbc.JdbcClusterSchema;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final int MAX_UPSERT_RETRIES = 5;
    private static final int PRUNE_EVERY_N_APPENDS = 128;

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String streamsTable;
    private final String eventsTable;
    private final int maxEventsPerRun;
    private final Duration retentionTtl;
    private final Clock clock;
    private final AtomicInteger appendCounter = new AtomicInteger();
    private final JdbcEventStreamPoller poller;

    private JdbcEventStreamLog(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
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
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        this.poller = new JdbcEventStreamPoller(builder.pollInterval, this::readAfterWithTerminal);

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initEventStreamTables(this.dataSource, this.dialect, this.tablePrefix);
        }
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    public JdbcDialect dialect() {
        return dialect instanceof JdbcDialect jd ? jd : null;
    }

    public SqlDialect sqlDialect() {
        return dialect;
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
        String validThreadId = (threadId == null || threadId.isBlank()) ? null : threadId;
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        return JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    if (!meta.exists()) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at,"
                                + " writer_generation, open_spans_json, created_at, updated_at)"
                                + " VALUES (?, ?, 0, 0, " + dialect.booleanFalseLiteral() + ", NULL, ?, NULL, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, validRunId);
                            ps.setString(2, validThreadId);
                            ps.setLong(3, writerGeneration);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 5, nowTs);
                            ps.executeUpdate();
                        }
                        return new WriterClaimResult(writerGeneration, 0L, OpenSpansSnapshot.EMPTY, false);
                    }
                    if (isExpired(meta, now)) {
                        try (PreparedStatement del = conn.prepareStatement(
                                "DELETE FROM " + eventsTable + " WHERE run_id = ?")) {
                            del.setString(1, validRunId);
                            del.executeUpdate();
                        }
                        String reset = "UPDATE " + streamsTable
                                + " SET thread_id = COALESCE(?, thread_id), last_seq = 0, trimmed_through_seq = 0,"
                                + " is_terminal = " + dialect.booleanFalseLiteral()
                                + ", terminal_at = NULL, writer_generation = ?, open_spans_json = NULL, updated_at = ?"
                                + " WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(reset)) {
                            ps.setString(1, validThreadId);
                            ps.setLong(2, writerGeneration);
                            JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                            ps.setString(4, validRunId);
                            ps.executeUpdate();
                        }
                        return new WriterClaimResult(writerGeneration, 0L, OpenSpansSnapshot.EMPTY, false);
                    }
                    if (writerGeneration < meta.writerGeneration()) {
                        throw new StaleStreamWriteException(validRunId, writerGeneration, meta.writerGeneration());
                    }
                    String update = "UPDATE " + streamsTable
                            + " SET writer_generation = ?, thread_id = COALESCE(thread_id, ?), updated_at = ?"
                            + " WHERE run_id = ?";
                    try (PreparedStatement ps = conn.prepareStatement(update)) {
                        ps.setLong(1, writerGeneration);
                        ps.setString(2, validThreadId);
                        JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                        ps.setString(4, validRunId);
                        ps.executeUpdate();
                    }
                    return new WriterClaimResult(
                            writerGeneration,
                            meta.lastSeq(),
                            decodeOpenSpans(meta.openSpansJson()),
                            meta.terminal()
                    );
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to claim writer generation for runId=" + validRunId,
                () -> new IllegalStateException("Exceeded retries claiming writer generation for runId=" + validRunId));
    }

    @Override
    public long appendFenced(String runId,
                             long writerGeneration,
                             AgUiEvent event,
                             OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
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
        String encodedOpenSpans = openSpans != null ? encodeOpenSpans(openSpans) : null;
        boolean updateOpenSpans = openSpans != null;
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        long seq = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    long nextSeq;
                    long trimmedThrough;

                    if (!meta.exists()) {
                        nextSeq = 1L;
                        trimmedThrough = 0L;
                        String insertStream = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at,"
                                + " writer_generation, open_spans_json, created_at, updated_at)"
                                + " VALUES (?, NULL, 1, 0, " + dialect.booleanFalseLiteral() + ", NULL, ?, ?, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insertStream)) {
                            ps.setString(1, validRunId);
                            ps.setLong(2, writerGeneration);
                            ps.setString(3, encodedOpenSpans);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 5, nowTs);
                            ps.executeUpdate();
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
                                + " SET last_seq = 1, trimmed_through_seq = 0, is_terminal = "
                                + dialect.booleanFalseLiteral()
                                + ", terminal_at = NULL, writer_generation = ?, open_spans_json = ?, updated_at = ?"
                                + " WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(resetStream)) {
                            ps.setLong(1, writerGeneration);
                            ps.setString(2, encodedOpenSpans);
                            JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                            ps.setString(4, validRunId);
                            ps.executeUpdate();
                        }
                    } else {
                        if (writerGeneration < meta.writerGeneration()) {
                            throw new StaleStreamWriteException(validRunId, writerGeneration, meta.writerGeneration());
                        }
                        nextSeq = meta.lastSeq() + 1L;
                        trimmedThrough = meta.trimmedThroughSeq();
                        String updateStream = updateOpenSpans
                                ? "UPDATE " + streamsTable
                                        + " SET last_seq = ?, writer_generation = ?, open_spans_json = ?, updated_at = ?"
                                        + " WHERE run_id = ?"
                                : "UPDATE " + streamsTable
                                        + " SET last_seq = ?, writer_generation = ?, updated_at = ?"
                                        + " WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(updateStream)) {
                            ps.setLong(1, nextSeq);
                            ps.setLong(2, writerGeneration);
                            if (updateOpenSpans) {
                                ps.setString(3, encodedOpenSpans);
                                JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                                ps.setString(5, validRunId);
                            } else {
                                JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                                ps.setString(4, validRunId);
                            }
                            ps.executeUpdate();
                        }
                    }

                    String insertEvent = "INSERT INTO " + eventsTable
                            + " (run_id, seq_id, event_type, payload_json, is_terminal, created_at)"
                            + " VALUES (?, ?, ?, ?, " + dialect.booleanFalseLiteral() + ", ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertEvent)) {
                        ps.setString(1, validRunId);
                        ps.setLong(2, nextSeq);
                        ps.setString(3, eventType);
                        ps.setString(4, payloadJson);
                        JdbcSupport.setTimestampUtc(ps, 5, nowTs);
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
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to append fenced AG-UI event for runId=" + validRunId,
                () -> new IllegalStateException("Exceeded retries appending fenced event for runId=" + validRunId));

        poller.deliverToLocalSubscribers(validRunId, new SequencedEvent(seq, event));
        return seq;
    }

    @Override
    public void updateOpenSpans(String runId, long writerGeneration, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        String encoded = encodeOpenSpans(openSpans);
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    if (!meta.exists()) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at,"
                                + " writer_generation, open_spans_json, created_at, updated_at)"
                                + " VALUES (?, NULL, 0, 0, " + dialect.booleanFalseLiteral() + ", NULL, ?, ?, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, validRunId);
                            ps.setLong(2, writerGeneration);
                            ps.setString(3, encoded);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 5, nowTs);
                            ps.executeUpdate();
                        }
                        return null;
                    }
                    if (writerGeneration < meta.writerGeneration()) {
                        throw new StaleStreamWriteException(validRunId, writerGeneration, meta.writerGeneration());
                    }
                    String update = "UPDATE " + streamsTable
                            + " SET writer_generation = ?, open_spans_json = ?, updated_at = ? WHERE run_id = ?";
                    try (PreparedStatement ps = conn.prepareStatement(update)) {
                        ps.setLong(1, writerGeneration);
                        ps.setString(2, encoded);
                        JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                        ps.setString(4, validRunId);
                        ps.executeUpdate();
                    }
                    return null;
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to update open spans for runId=" + validRunId,
                null);
    }

    @Override
    public OpenSpansSnapshot loadOpenSpans(String runId) {
        if (runId == null || runId.isBlank()) {
            return OpenSpansSnapshot.EMPTY;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists() || isExpired(meta, now)) {
                return OpenSpansSnapshot.EMPTY;
            }
            return decodeOpenSpans(meta.openSpansJson());
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading open spans for runId=" + runId, e);
        }
    }

    @Override
    public long writerGeneration(String runId) {
        if (runId == null || runId.isBlank()) {
            return 0L;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists() || isExpired(meta, now)) {
                return 0L;
            }
            return meta.writerGeneration();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading writer_generation for runId=" + runId, e);
        }
    }

    @Override
    public void markTerminalFenced(String runId, long writerGeneration) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        long finalLastSeq = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    if (!meta.exists()) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at,"
                                + " writer_generation, open_spans_json, created_at, updated_at)"
                                + " VALUES (?, NULL, 0, 0, " + dialect.booleanTrueLiteral() + ", ?, ?, NULL, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, validRunId);
                            JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                            ps.setLong(3, writerGeneration);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 5, nowTs);
                            ps.executeUpdate();
                        }
                        return 0L;
                    }
                    if (writerGeneration < meta.writerGeneration()) {
                        throw new StaleStreamWriteException(validRunId, writerGeneration, meta.writerGeneration());
                    }
                    String update = "UPDATE " + streamsTable
                            + " SET is_terminal = " + dialect.booleanTrueLiteral()
                            + ", terminal_at = ?, writer_generation = ?, open_spans_json = NULL, updated_at = ?"
                            + " WHERE run_id = ?";
                    try (PreparedStatement ps = conn.prepareStatement(update)) {
                        JdbcSupport.setTimestampUtc(ps, 1, nowTs);
                        ps.setLong(2, writerGeneration);
                        JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                        ps.setString(4, validRunId);
                        ps.executeUpdate();
                    }
                    if (meta.lastSeq() > 0L) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE " + eventsTable + " SET is_terminal = " + dialect.booleanTrueLiteral()
                                        + " WHERE run_id = ? AND seq_id = ?")) {
                            ps.setString(1, validRunId);
                            ps.setLong(2, meta.lastSeq());
                            ps.executeUpdate();
                        }
                    }
                    return meta.lastSeq();
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to mark fenced run terminal: " + validRunId,
                () -> new IllegalStateException("Exceeded retries marking fenced run terminal: " + validRunId));

        poller.onLocalTerminal(validRunId, finalLastSeq);
    }

    @Override
    public int purgeStaleUnterminated(Instant updatedBefore) {
        Objects.requireNonNull(updatedBefore, "updatedBefore");
        Timestamp cutoffTs = Timestamp.from(updatedBefore);
        return JdbcSupport.inTransaction(dataSource, conn -> {
            String deleteEvents = "DELETE FROM " + eventsTable + " WHERE run_id IN ("
                    + "SELECT run_id FROM " + streamsTable
                    + " WHERE is_terminal = " + dialect.booleanFalseLiteral()
                    + " AND updated_at < ?)";
            try (PreparedStatement ps = conn.prepareStatement(deleteEvents)) {
                JdbcSupport.setTimestampUtc(ps, 1, cutoffTs);
                ps.executeUpdate();
            }
            String deleteStreams = "DELETE FROM " + streamsTable
                    + " WHERE is_terminal = " + dialect.booleanFalseLiteral()
                    + " AND updated_at < ?";
            try (PreparedStatement ps = conn.prepareStatement(deleteStreams)) {
                JdbcSupport.setTimestampUtc(ps, 1, cutoffTs);
                return ps.executeUpdate();
            }
        }, "Failed to purge stale unterminated JDBC run streams");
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

        long seq = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    long nextSeq;
                    long trimmedThrough;

                    if (!meta.exists()) {
                        nextSeq = 1L;
                        trimmedThrough = 0L;
                        String insertStream = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at, created_at, updated_at)"
                                + " VALUES (?, NULL, 1, 0, " + dialect.booleanFalseLiteral() + ", NULL, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insertStream)) {
                            ps.setString(1, validRunId);
                            JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                            ps.executeUpdate();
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
                                + " SET last_seq = 1, trimmed_through_seq = 0, is_terminal = "
                                + dialect.booleanFalseLiteral() + ", terminal_at = NULL, updated_at = ?"
                                + " WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(resetStream)) {
                            JdbcSupport.setTimestampUtc(ps, 1, nowTs);
                            ps.setString(2, validRunId);
                            ps.executeUpdate();
                        }
                    } else {
                        nextSeq = meta.lastSeq() + 1L;
                        trimmedThrough = meta.trimmedThroughSeq();
                        String updateStream = "UPDATE " + streamsTable
                                + " SET last_seq = ?, updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(updateStream)) {
                            ps.setLong(1, nextSeq);
                            JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                            ps.setString(3, validRunId);
                            ps.executeUpdate();
                        }
                    }

                    String insertEvent = "INSERT INTO " + eventsTable
                            + " (run_id, seq_id, event_type, payload_json, is_terminal, created_at)"
                            + " VALUES (?, ?, ?, ?, " + dialect.booleanFalseLiteral() + ", ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertEvent)) {
                        ps.setString(1, validRunId);
                        ps.setLong(2, nextSeq);
                        ps.setString(3, eventType);
                        ps.setString(4, payloadJson);
                        JdbcSupport.setTimestampUtc(ps, 5, nowTs);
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
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to append AG-UI event for runId=" + validRunId,
                () -> new IllegalStateException("Exceeded retries appending event for runId=" + validRunId));

        poller.deliverToLocalSubscribers(validRunId, new SequencedEvent(seq, event));
        return seq;
    }

    record PollResult(List<SequencedEvent> events, boolean terminal) {
        static final PollResult EMPTY_NON_TERMINAL = new PollResult(List.of(), false);

        PollResult {
            events = events == null || events.isEmpty() ? List.of() : List.copyOf(events);
        }
    }

    PollResult readAfterWithTerminal(String runId, long afterSequenceId, int limit) {
        if (runId == null || runId.isBlank() || limit <= 0) {
            return PollResult.EMPTY_NON_TERMINAL;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists() || isExpired(meta, now)) {
                return PollResult.EMPTY_NON_TERMINAL;
            }
            if (meta.lastSeq() <= afterSequenceId) {
                return new PollResult(List.of(), meta.terminal());
            }
            StringBuilder sql = new StringBuilder("SELECT seq_id, event_type, payload_json FROM " + eventsTable
                    + " WHERE run_id = ? AND seq_id > ? ORDER BY seq_id ASC");
            dialect.appendLimitOffset(sql, false);
            List<SequencedEvent> result = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                ps.setString(1, runId);
                ps.setLong(2, afterSequenceId);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seq = rs.getLong(1);
                        String type = rs.getString(2);
                        String json = rs.getString(3);
                        result.add(new SequencedEvent(seq, JdbcAgUiEventCodec.decode(type, json)));
                    }
                }
            }
            return new PollResult(result, meta.terminal());
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading events for runId=" + runId, e);
        }
    }

    @Override
    public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
        return readAfterWithTerminal(runId, afterSequenceId, limit).events();
    }

    @Override
    public void markTerminal(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        long finalLastSeq = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, runId);
                    if (!meta.exists()) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at, created_at, updated_at)"
                                + " VALUES (?, NULL, 0, 0, " + dialect.booleanTrueLiteral() + ", ?, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, runId);
                            JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            ps.executeUpdate();
                        }
                        return 0L;
                    } else {
                        String update = "UPDATE " + streamsTable
                                + " SET is_terminal = " + dialect.booleanTrueLiteral()
                                + ", terminal_at = ?, open_spans_json = NULL, updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(update)) {
                            JdbcSupport.setTimestampUtc(ps, 1, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                            ps.setString(3, runId);
                            ps.executeUpdate();
                        }
                        if (meta.lastSeq() > 0L) {
                            try (PreparedStatement ps = conn.prepareStatement(
                                    "UPDATE " + eventsTable + " SET is_terminal = " + dialect.booleanTrueLiteral() + " WHERE run_id = ? AND seq_id = ?")) {
                                ps.setString(1, runId);
                                ps.setLong(2, meta.lastSeq());
                                ps.executeUpdate();
                            }
                        }
                        return meta.lastSeq();
                    }
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to mark run terminal: " + runId,
                () -> new IllegalStateException("Exceeded retries marking run terminal: " + runId));

        poller.onLocalTerminal(runId, finalLastSeq);
    }

    @Override
    public boolean hasCursor(String runId, long afterSequenceId) {
        if (runId == null || runId.isBlank() || afterSequenceId < 0L) {
            return false;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists() || isExpired(meta, now)) {
                return false;
            }
            if (meta.lastSeq() == 0L && !meta.terminal()) {
                return false;
            }
            return afterSequenceId >= meta.trimmedThroughSeq() && afterSequenceId <= meta.lastSeq();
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
            if (!meta.exists() || isExpired(meta, now)) {
                return false;
            }
            return meta.terminal();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error checking terminal status for runId=" + runId, e);
        }
    }

    @Override
    public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        long initialSeq = queryCurrentLastSeq(validRunId);
        return poller.subscribe(validRunId, initialSeq, listener);
    }

    @Override
    public AutoCloseable onTerminal(String runId, Runnable listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        return poller.onTerminal(validRunId, listener);
    }

    @Override
    public void registerRunThread(String runId, String threadId) {
        if (runId == null || runId.isBlank() || threadId == null || threadId.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);
        JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, runId);
                    if (!meta.exists()) {
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, last_seq, trimmed_through_seq, is_terminal, terminal_at, created_at, updated_at)"
                                + " VALUES (?, ?, 0, 0, " + dialect.booleanFalseLiteral() + ", NULL, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, runId);
                            ps.setString(2, threadId);
                            JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            ps.executeUpdate();
                        }
                    } else {
                        String update = "UPDATE " + streamsTable
                                + " SET thread_id = ?, updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(update)) {
                            ps.setString(1, threadId);
                            JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                            ps.setString(3, runId);
                            ps.executeUpdate();
                        }
                    }
                    return null;
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to register run thread for runId=" + runId,
                null);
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
        StringBuilder sql = new StringBuilder("SELECT run_id FROM " + streamsTable
                + " WHERE thread_id = ? AND is_terminal = " + dialect.booleanFalseLiteral()
                + " ORDER BY updated_at DESC");
        dialect.appendLimit(sql, 1);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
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
        return JdbcSupport.inTransaction(dataSource, conn -> {
            String deleteEvents = "DELETE FROM " + eventsTable + " WHERE run_id IN ("
                    + "SELECT run_id FROM " + streamsTable + " WHERE is_terminal = "
                    + dialect.booleanTrueLiteral() + " AND terminal_at <= ?)";
            try (PreparedStatement ps = conn.prepareStatement(deleteEvents)) {
                JdbcSupport.setTimestampUtc(ps, 1, cutoffTs);
                ps.executeUpdate();
            }
            String deleteStreams = "DELETE FROM " + streamsTable
                    + " WHERE is_terminal = " + dialect.booleanTrueLiteral() + " AND terminal_at <= ?";
            try (PreparedStatement ps = conn.prepareStatement(deleteStreams)) {
                JdbcSupport.setTimestampUtc(ps, 1, cutoffTs);
                return ps.executeUpdate();
            }
        }, "Failed to prune expired JDBC run events");
    }

    @Override
    public void close() {
        poller.close();
    }

    void pausePollingForTest() {
        poller.pausePollingForTest();
    }

    void resumePollingForTest() {
        poller.resumePollingForTest();
    }

    static AgUiEvent decodeEvent(String eventTypeName, String payloadJson) {
        return JdbcAgUiEventCodec.decode(eventTypeName, payloadJson);
    }

    private long queryCurrentLastSeq(String runId) {
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists() || isExpired(meta, now)) {
                return 0L;
            }
            return meta.lastSeq();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading last_seq for runId=" + runId, e);
        }
    }

    private StreamMeta lockStreamRow(Connection conn, String runId) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT last_seq, trimmed_through_seq, is_terminal, terminal_at, writer_generation, open_spans_json FROM ")
                .append(SqlDialect.formatTableWithLockHint(streamsTable, dialect))
                .append(" WHERE run_id = ?");
        dialect.appendForUpdate(sql);
        return readStreamMetaWithSql(conn, runId, sql.toString());
    }

    private StreamMeta readStreamMeta(Connection conn, String runId) throws SQLException {
        String sql = "SELECT last_seq, trimmed_through_seq, is_terminal, terminal_at, writer_generation, open_spans_json FROM "
                + streamsTable + " WHERE run_id = ?";
        return readStreamMetaWithSql(conn, runId, sql);
    }

    private StreamMeta readStreamMetaWithSql(Connection conn, String runId, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return StreamMeta.ABSENT;
                }
                return new StreamMeta(true, rs.getLong(1), rs.getLong(2), rs.getBoolean(3),
                        JdbcSupport.getInstantUtc(rs, 4), rs.getLong(5), rs.getString(6));
            }
        }
    }

    private static String encodeOpenSpans(OpenSpansSnapshot snapshot) {
        if (snapshot == null || !snapshot.hasOpenSpans()) {
            return null;
        }
        try {
            return ProviderConfig.sharedObjectMapper().writeValueAsString(snapshot);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encode OpenSpansSnapshot JSON", ex);
        }
    }

    private static OpenSpansSnapshot decodeOpenSpans(String json) {
        if (json == null || json.isBlank()) {
            return OpenSpansSnapshot.EMPTY;
        }
        try {
            OpenSpansSnapshot parsed = ProviderConfig.sharedObjectMapper()
                    .readValue(json, OpenSpansSnapshot.class);
            return parsed != null ? parsed : OpenSpansSnapshot.EMPTY;
        } catch (Exception ex) {
            LOG.warn("Failed to decode persisted open_spans_json, falling back to empty: {}", ex.getMessage());
            return OpenSpansSnapshot.EMPTY;
        }
    }

    private static void requirePositiveGeneration(long writerGeneration) {
        if (writerGeneration <= 0L) {
            throw new IllegalArgumentException("writerGeneration must be positive: " + writerGeneration);
        }
    }

    private boolean isExpired(StreamMeta meta, Instant now) {
        return meta.terminal()
                && meta.terminalAt() != null
                && !now.isBefore(meta.terminalAt().plus(retentionTtl));
    }

    private boolean isDuplicateKeyException(Exception e) {
        return e instanceof SQLException se && dialect.isDuplicateKeyException(se);
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private record StreamMeta(
            boolean exists,
            long lastSeq,
            long trimmedThroughSeq,
            boolean terminal,
            Instant terminalAt,
            long writerGeneration,
            String openSpansJson
    ) {
        static final StreamMeta ABSENT = new StreamMeta(false, 0L, 0L, false, null, 0L, null);
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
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
            return dialect((SqlDialect) dialect);
        }

        public Builder dialect(SqlDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = SqlDialect.normalizeTablePrefix(tablePrefix);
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
