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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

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
        this.poller = new JdbcEventStreamPoller(
                builder.pollInterval,
                this::readAfterWithTerminal,
                this::readStreamMetaBatch,
                this::readEventsBatch
        );

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initEventStreamTables(this.dataSource, this.dialect, this.tablePrefix);
            JdbcClusterSchema.initDurableTurnTables(this.dataSource, this.dialect, this.tablePrefix);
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
    public Optional<StreamMetadata> streamMetadata(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta row = readStreamMeta(conn, runId);
            if (!row.exists() || isExpired(row, clock.instant())) {
                return Optional.empty();
            }
            return Optional.of(new StreamMetadata(row.threadId(), row.writerGeneration(), row.terminal(),
                    row.lastSeq(), row.updatedAt(), row.incarnation()));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read stream metadata for " + runId, e);
        }
    }

    @Override
    public boolean revokeWriter(String runId, long writerGeneration, String incarnation) {
        requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        String sql = "UPDATE " + streamsTable + " SET writer_generation = writer_generation + 1, updated_at = ?"
                + " WHERE run_id = ? AND writer_generation = ? AND is_terminal = " + dialect.booleanFalseLiteral();
        return JdbcSupport.inTransaction(dataSource, conn -> {
            StreamMeta meta = lockStreamRow(conn, runId);
            if (!meta.exists()) return false;
            if (!Objects.equals(meta.incarnation(), incarnation)) {
                throw new StaleStreamWriteException(runId, writerGeneration, meta.writerGeneration());
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                JdbcSupport.setTimestampUtc(ps, 1, clock.instant());
                ps.setString(2, runId);
                ps.setLong(3, writerGeneration);
                return ps.executeUpdate() == 1;
            }
        }, "Failed to revoke stream writer for " + runId);
    }

    @Override
    public WriterClaimResult claimWriterGeneration(String runId, String threadId, long writerGeneration) {
        return claimWriterGeneration(runId, threadId, writerGeneration, null);
    }

    @Override
    public WriterClaimResult claimWriterGeneration(String runId, String threadId, long generation, String incarnation) {
        requirePositiveGeneration(generation);
        return prepareStream(runId, threadId, generation, incarnation);
    }

    private WriterClaimResult prepareStream(String runId, String threadId, long generation, String incarnation) {
        String validRunId = requireNonBlank(runId, "runId");
        if (incarnation != null) {
            requireNonBlank(threadId, "threadId");
        }
        String validThreadId = (threadId == null || threadId.isBlank()) ? null : threadId;
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        return JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    boolean expired = isExpired(meta, now);
                    if (!expired) {
                        meta.verifyOwner(validThreadId);
                        if (generation == 0 && incarnation == null
                                && (meta.incarnation() != null || meta.writerGeneration() > 0)) {
                            throw new SecurityException("Run ID already belongs to a durable stream");
                        }
                    }
                    boolean changed = incarnation != null && !incarnation.equals(meta.incarnation());
                    if (!meta.exists()) {
                        deleteEvents(conn, validRunId);
                        String insert = "INSERT INTO " + streamsTable
                                + " (run_id, thread_id, incarnation, writer_generation, created_at, updated_at)"
                                + " VALUES (?, ?, ?, ?, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insert)) {
                            ps.setString(1, validRunId);
                            ps.setString(2, validThreadId);
                            ps.setString(3, incarnation);
                            ps.setLong(4, generation);
                            JdbcSupport.setTimestampUtc(ps, 5, nowTs);
                            JdbcSupport.setTimestampUtc(ps, 6, nowTs);
                            ps.executeUpdate();
                        }
                        return new WriterClaimResult(generation, 0L, OpenSpansSnapshot.EMPTY, false);
                    }
                    if (expired || (meta.terminal() && changed && meta.incarnation() == null)) {
                        deleteEvents(conn, validRunId);
                        String reset = "UPDATE " + streamsTable
                                + " SET thread_id = ?, incarnation = ?, last_seq = 0, trimmed_through_seq = 0,"
                                + " is_terminal = " + dialect.booleanFalseLiteral()
                                + ", terminal_at = NULL, writer_generation = ?, open_spans_json = NULL, updated_at = ?"
                                + " WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(reset)) {
                            ps.setString(1, validThreadId);
                            ps.setString(2, incarnation);
                            ps.setLong(3, generation);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            ps.setString(5, validRunId);
                            ps.executeUpdate();
                        }
                        return new WriterClaimResult(generation, 0L, OpenSpansSnapshot.EMPTY, false);
                    }
                    if (changed && meta.incarnation() != null) {
                        throw new IllegalStateException("Stream belongs to a different turn incarnation");
                    }
                    if (generation > 0 && incarnation == null && meta.incarnation() != null) {
                        throw new StaleStreamWriteException(validRunId, generation, meta.writerGeneration());
                    }
                    long writer = generation == 0 ? meta.writerGeneration() : generation;
                    if (writer < meta.writerGeneration()) {
                        throw new StaleStreamWriteException(validRunId, writer, meta.writerGeneration());
                    }
                    if (generation > 0 || changed || meta.threadId() == null) {
                        String update = "UPDATE " + streamsTable
                                + " SET writer_generation = ?, thread_id = COALESCE(thread_id, ?),"
                                + " incarnation = COALESCE(incarnation, ?), updated_at = ? WHERE run_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(update)) {
                            ps.setLong(1, writer);
                            ps.setString(2, validThreadId);
                            ps.setString(3, incarnation);
                            JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                            ps.setString(5, validRunId);
                            ps.executeUpdate();
                        }
                    }
                    return new WriterClaimResult(writer, meta.lastSeq(), decodeOpenSpans(meta.openSpansJson()), meta.terminal());
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to claim writer generation for runId=" + validRunId,
                () -> new IllegalStateException("Exceeded retries claiming writer generation for runId=" + validRunId));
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

    private long appendFrame(String runId, String expectedThreadId, long writerGeneration, String incarnation,
                             AgUiEvent event, OpenSpansSnapshot openSpans) {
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
        String encodedOpenSpans = openSpans != null ? encodeOpenSpans(openSpans) : null;
        boolean updateOpenSpans = openSpans != null;
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        SequencedEvent frame = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    (isExpired(meta, now) ? StreamMeta.ABSENT : meta)
                            .verifyWriter(validRunId, expectedThreadId, writerGeneration, incarnation);
                    String threadId = event instanceof AgUiEvent.RunStarted started ? started.threadId()
                            : event instanceof AgUiEvent.RunFinished finished ? finished.threadId() : null;
                    if (!isExpired(meta, now)) {
                        meta.verifyOwner(threadId);
                    }
                    long nextSeq;
                    long trimmedThrough;

                    if (!meta.exists()) {
                        deleteEvents(conn, validRunId);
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
                        deleteEvents(conn, validRunId);
                        nextSeq = 1L;
                        trimmedThrough = 0L;
                        String resetStream = "UPDATE " + streamsTable
                                + " SET incarnation = NULL, thread_id = NULL, last_seq = 1, trimmed_through_seq = 0, is_terminal = "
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

                    if (threadId != null && (meta.threadId() == null || isExpired(meta, now))) {
                        try (PreparedStatement bind = conn.prepareStatement("UPDATE " + streamsTable
                                + " SET thread_id = ? WHERE run_id = ? AND thread_id IS NULL")) {
                            bind.setString(1, threadId);
                            bind.setString(2, validRunId);
                            bind.executeUpdate();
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
                    String bound = threadId != null ? threadId : isExpired(meta, now) ? null : meta.threadId();
                    return new SequencedEvent(nextSeq, event, new StreamIdentity(bound, incarnation));
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to append fenced AG-UI event for runId=" + validRunId,
                () -> new IllegalStateException("Exceeded retries appending fenced event for runId=" + validRunId));

        poller.deliverToLocalSubscribers(validRunId, frame);
        return frame.sequenceId();
    }

    @Override
    public void updateOpenSpans(String runId, long writerGeneration, OpenSpansSnapshot openSpans) {
        updateOpenSpans(runId, writerGeneration, null, openSpans);
    }

    @Override
    public void updateOpenSpans(String runId, long writerGeneration, String incarnation, OpenSpansSnapshot openSpans) {
        String validRunId = requireNonBlank(runId, "runId");
        requirePositiveGeneration(writerGeneration);
        String encoded = encodeOpenSpans(openSpans);
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    meta.verifyWriter(validRunId, null, writerGeneration, incarnation);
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

    private record TerminalCommit(long lastSeq, StreamIdentity identity) {}

    private void finishStream(String runId, String expectedThreadId, long writerGeneration, String incarnation) {
        String validRunId = requireNonBlank(runId, "runId");
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        TerminalCommit committed = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    StreamMeta meta = lockStreamRow(conn, validRunId);
                    meta.verifyWriter(validRunId, expectedThreadId, writerGeneration, incarnation);
                    if (!meta.exists()) {
                        deleteEvents(conn, validRunId);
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
                        return new TerminalCommit(0L, new StreamIdentity(null, null));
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
                    return new TerminalCommit(meta.lastSeq(), new StreamIdentity(meta.threadId(), meta.incarnation()));
                },
                MAX_UPSERT_RETRIES,
                this::isDuplicateKeyException,
                "Failed to mark fenced run terminal: " + validRunId,
                () -> new IllegalStateException("Exceeded retries marking fenced run terminal: " + validRunId));

        poller.onLocalTerminal(validRunId, committed.lastSeq(), committed.identity());
    }

    private void deleteEvents(Connection conn, String runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + eventsTable + " WHERE run_id = ?")) {
            ps.setString(1, runId);
            ps.executeUpdate();
        }
    }

    @Override
    public void purgeIncarnation(String runId, String incarnation) {
        Objects.requireNonNull(incarnation, "incarnation");
        JdbcSupport.inTransaction(dataSource, conn -> {
            StreamMeta meta = lockStreamRow(conn, runId);
            if (!meta.exists()) return null;
            if (!incarnation.equals(meta.incarnation())) return null;
            deleteEvents(conn, runId);
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + streamsTable + " WHERE run_id = ?")) {
                ps.setString(1, runId);
                ps.executeUpdate();
            }
            return null;
        }, "Failed to purge stream for " + runId);
    }

    @Override
    public void purgeIfIncarnationMatches(String runId, String incarnation) {
        purgeIncarnation(runId, incarnation);
    }

    @Override
    public int purgeStaleUnterminated(Instant updatedBefore) {
        Objects.requireNonNull(updatedBefore, "updatedBefore");
        return JdbcSupport.inTransaction(dataSource, conn -> {
            StringBuilder select = new StringBuilder("SELECT run_id FROM ")
                    .append(SqlDialect.formatTableWithLockHint(streamsTable, dialect))
                    .append(" WHERE is_terminal = ").append(dialect.booleanFalseLiteral())
                    .append(" AND updated_at < ? AND NOT EXISTS (SELECT 1 FROM ").append(tablePrefix)
                    .append("turns t WHERE t.turn_id = ").append(streamsTable)
                    .append(".run_id AND t.status NOT IN ('COMPLETED','FAILED','CANCELLED'))");
            dialect.appendForUpdate(select);
            try (PreparedStatement candidates = conn.prepareStatement(select.toString());
                 PreparedStatement events = conn.prepareStatement("DELETE FROM " + eventsTable + " WHERE run_id = ?");
                 PreparedStatement streams = conn.prepareStatement("DELETE FROM " + streamsTable + " WHERE run_id = ?")) {
                JdbcSupport.setTimestampUtc(candidates, 1, updatedBefore);
                int count = 0;
                try (ResultSet rs = candidates.executeQuery()) {
                    while (rs.next()) {
                        events.setString(1, rs.getString(1));
                        events.addBatch();
                        streams.setString(1, rs.getString(1));
                        streams.addBatch();
                        count++;
                    }
                }
                events.executeBatch();
                streams.executeBatch();
                return count;
            }
        }, "Failed to purge stale unterminated JDBC run streams");
    }

    record PollResult(
            List<SequencedEvent> events,
            boolean terminal,
            StreamIdentity identity,
            long trimmedThroughSeq,
            long lastSeq
    ) {
        static final PollResult EMPTY_NON_TERMINAL = new PollResult(List.of(), false, null, 0L, 0L);

        PollResult {
            events = events == null || events.isEmpty() ? List.of() : List.copyOf(events);
        }
    }

    record RunStreamMetaRow(
            String runId,
            StreamIdentity identity,
            long lastSeq,
            long trimmedThroughSeq,
            boolean terminal
    ) {}

    record DirtyRunCursor(
            String runId,
            StreamIdentity expectedIdentity,
            long afterSeq,
            boolean terminal,
            long lastSeq,
            long trimmedThroughSeq
    ) {}

    record BatchedEventBatch(
            Map<String, List<SequencedEvent>> eventsByRunId,
            Map<String, Long> trimmedThroughByRunId,
            Map<String, Long> lastSeqByRunId,
            Set<String> terminalRunIds,
            Set<String> identityMismatchedRunIds,
            int totalRows,
            String lastSeenRunId
    ) {
        static final BatchedEventBatch EMPTY = new BatchedEventBatch(
                Map.of(), Map.of(), Map.of(), Set.of(), Set.of(), 0, null);
    }

    Map<String, RunStreamMetaRow> readStreamMetaBatch(List<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder sql = new StringBuilder(
                "SELECT run_id, thread_id, incarnation, last_seq, trimmed_through_seq, is_terminal, terminal_at FROM ")
                .append(streamsTable)
                .append(" WHERE run_id IN (");
        for (int i = 0; i < runIds.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        sql.append(')');
        Instant now = clock.instant();
        Map<String, RunStreamMetaRow> out = new HashMap<>(runIds.size());
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < runIds.size(); i++) {
                ps.setString(i + 1, runIds.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String runId = rs.getString(1);
                    String threadId = rs.getString(2);
                    String incarnation = rs.getString(3);
                    long lastSeq = rs.getLong(4);
                    long trimmedThrough = rs.getLong(5);
                    boolean terminal = rs.getBoolean(6);
                    Instant terminalAt = JdbcSupport.getInstantUtc(rs, 7);
                    if (isExpired(terminal, terminalAt, now)) {
                        continue;
                    }
                    out.put(runId, new RunStreamMetaRow(
                            runId, new StreamIdentity(threadId, incarnation), lastSeq, trimmedThrough, terminal));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error batch-reading stream metadata", e);
        }
    }

    BatchedEventBatch readEventsBatch(List<DirtyRunCursor> dirtyRuns, int limit) {
        if (dirtyRuns == null || dirtyRuns.isEmpty() || limit <= 0) {
            return BatchedEventBatch.EMPTY;
        }
        Map<String, DirtyRunCursor> expectedByRunId = new HashMap<>(dirtyRuns.size());
        StringBuilder sql = new StringBuilder(
                "SELECT e.run_id, e.seq_id, e.event_type, e.payload_json, "
                + "s.thread_id, s.incarnation, s.trimmed_through_seq, s.last_seq, s.is_terminal FROM ")
                .append(eventsTable).append(" e JOIN ").append(streamsTable)
                .append(" s ON s.run_id = e.run_id WHERE e.seq_id > s.trimmed_through_seq"
                        + " AND e.seq_id <= s.last_seq AND (");
        for (int i = 0; i < dirtyRuns.size(); i++) {
            DirtyRunCursor cursor = dirtyRuns.get(i);
            expectedByRunId.put(cursor.runId(), cursor);
            if (i > 0) {
                sql.append(" OR ");
            }
            sql.append("(e.run_id = ? AND e.seq_id > ?)");
        }
        sql.append(") ORDER BY e.run_id ASC, e.seq_id ASC");
        dialect.appendLimitOffset(sql, false);

        Map<String, List<SequencedEvent>> eventsByRunId = new HashMap<>();
        Map<String, Long> trimmedThroughByRunId = new HashMap<>();
        Map<String, Long> lastSeqByRunId = new HashMap<>();
        Set<String> terminalRunIds = new HashSet<>();
        Set<String> identityMismatchedRunIds = new HashSet<>();
        int totalRows = 0;
        String lastSeenRunId = null;

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            for (DirtyRunCursor cursor : dirtyRuns) {
                ps.setString(idx++, cursor.runId());
                ps.setLong(idx++, cursor.afterSeq());
            }
            ps.setInt(idx, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    totalRows++;
                    String runId = rs.getString(1);
                    lastSeenRunId = runId;
                    if (identityMismatchedRunIds.contains(runId)) {
                        continue;
                    }
                    DirtyRunCursor expected = expectedByRunId.get(runId);
                    if (expected == null) {
                        continue;
                    }
                    String threadId = rs.getString(5);
                    String incarnation = rs.getString(6);
                    StreamIdentity expectedId = expected.expectedIdentity();
                    if (!Objects.equals(expectedId.sessionId(), threadId)
                            || !Objects.equals(expectedId.incarnation(), incarnation)) {
                        identityMismatchedRunIds.add(runId);
                        eventsByRunId.remove(runId);
                        continue;
                    }
                    long seq = rs.getLong(2);
                    String type = rs.getString(3);
                    String json = rs.getString(4);
                    long trimmedThrough = rs.getLong(7);
                    long lastSeq = rs.getLong(8);
                    boolean terminal = rs.getBoolean(9);

                    trimmedThroughByRunId.merge(runId, trimmedThrough, Math::max);
                    lastSeqByRunId.merge(runId, lastSeq, Math::max);
                    if (terminal) {
                        terminalRunIds.add(runId);
                    }
                    eventsByRunId.computeIfAbsent(runId, ignored -> new ArrayList<>())
                            .add(new SequencedEvent(seq, JdbcAgUiEventCodec.decode(type, json), expectedId));
                }
            }
            return new BatchedEventBatch(
                    eventsByRunId,
                    trimmedThroughByRunId,
                    lastSeqByRunId,
                    terminalRunIds,
                    identityMismatchedRunIds,
                    totalRows,
                    lastSeenRunId);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error batch-reading events", e);
        }
    }

    PollResult readAfterWithTerminal(String runId, long afterSequenceId, int limit) {
        return readAfterWithTerminal(runId, afterSequenceId, limit, null);
    }

    PollResult readAfterWithTerminal(
            String runId,
            long afterSequenceId,
            int limit,
            ToLongFunction<StreamIdentity> cursorResolver
    ) {
        if (runId == null || runId.isBlank() || limit <= 0) {
            return PollResult.EMPTY_NON_TERMINAL;
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            StreamMeta meta = readStreamMeta(conn, runId);
            if (!meta.exists() || isExpired(meta, now)) {
                return PollResult.EMPTY_NON_TERMINAL;
            }
            var identity = new StreamIdentity(meta.threadId(), meta.incarnation());
            long effectiveAfter = cursorResolver != null ? cursorResolver.applyAsLong(identity) : afterSequenceId;
            if (effectiveAfter == Long.MAX_VALUE || meta.lastSeq() <= effectiveAfter) {
                return new PollResult(List.of(), meta.terminal(), identity, meta.trimmedThroughSeq(), meta.lastSeq());
            }
            // 元数据快读和事件读取之间可能复用 run_id，必须在读取载荷的同一条语句中确认归属。
            StringBuilder sql = new StringBuilder(
                    "SELECT e.seq_id, e.event_type, e.payload_json, s.thread_id, s.incarnation, "
                    + "s.trimmed_through_seq, s.last_seq, s.is_terminal FROM "
                    + eventsTable + " e JOIN " + streamsTable + " s ON s.run_id = e.run_id"
                    + " WHERE e.run_id = ? AND e.seq_id > ? AND e.seq_id > s.trimmed_through_seq"
                    + " AND e.seq_id <= s.last_seq ORDER BY e.seq_id ASC");
            dialect.appendLimitOffset(sql, false);
            List<SequencedEvent> result = new ArrayList<>();
            long trimmedThrough = meta.trimmedThroughSeq();
            long lastSeq = meta.lastSeq();
            boolean terminal = meta.terminal();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                ps.setString(1, runId);
                ps.setLong(2, effectiveAfter);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (!Objects.equals(identity.sessionId(), rs.getString(4))
                                || !Objects.equals(identity.incarnation(), rs.getString(5))) {
                            return PollResult.EMPTY_NON_TERMINAL;
                        }
                        long seq = rs.getLong(1);
                        String type = rs.getString(2);
                        String json = rs.getString(3);
                        if (result.isEmpty()) {
                            trimmedThrough = Math.max(trimmedThrough, rs.getLong(6));
                        }
                        lastSeq = Math.max(lastSeq, rs.getLong(7));
                        if (rs.getBoolean(8)) {
                            terminal = true;
                        }
                        result.add(new SequencedEvent(seq, JdbcAgUiEventCodec.decode(type, json), identity));
                    }
                }
            }
            return new PollResult(result, terminal, identity, trimmedThrough, lastSeq);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading events for runId=" + runId, e);
        }
    }

    @Override
    public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
        return readAfterWithTerminal(runId, afterSequenceId, limit).events();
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
    public AutoCloseable subscribe(String runId, StreamIdentity expected, Consumer<SequencedEvent> listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(listener, "listener");
        long initialSeq = streamMetadata(validRunId)
                .filter(meta -> expected.equals(meta.identity()))
                .map(StreamMetadata::lastSequenceId)
                .orElse(0L);
        return poller.subscribe(validRunId, expected, initialSeq, listener);
    }

    @Override
    public AutoCloseable onTerminal(String runId, Runnable listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(listener, "listener");
        return poller.onTerminal(validRunId, listener);
    }

    @Override
    public AutoCloseable onTerminal(String runId, StreamIdentity expected, Runnable listener) {
        String validRunId = requireNonBlank(runId, "runId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(listener, "listener");
        return poller.onTerminal(validRunId, expected, listener);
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
        prepareStream(runId, threadId, 0L, incarnation);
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
                "SELECT last_seq, trimmed_through_seq, is_terminal, terminal_at, writer_generation, open_spans_json, thread_id, updated_at, incarnation FROM ")
                .append(SqlDialect.formatTableWithLockHint(streamsTable, dialect))
                .append(" WHERE run_id = ?");
        dialect.appendForUpdate(sql);
        return readStreamMetaWithSql(conn, runId, sql.toString());
    }

    private StreamMeta readStreamMeta(Connection conn, String runId) throws SQLException {
        String sql = "SELECT last_seq, trimmed_through_seq, is_terminal, terminal_at, writer_generation, open_spans_json, thread_id, updated_at, incarnation FROM "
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
                        JdbcSupport.getInstantUtc(rs, 4), rs.getLong(5), rs.getString(6),
                        rs.getString(7), JdbcSupport.getInstantUtc(rs, 8), rs.getString(9));
            }
        }
    }

    private static String encodeOpenSpans(OpenSpansSnapshot snapshot) {
        if (snapshot == null || (!snapshot.hasOpenSpans() && !snapshot.streamIncomplete())) {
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
        return isExpired(meta.terminal(), meta.terminalAt(), now);
    }

    private boolean isExpired(boolean terminal, Instant terminalAt, Instant now) {
        return terminal
                && terminalAt != null
                && !now.isBefore(terminalAt.plus(retentionTtl));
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
            String openSpansJson,
            String threadId,
            Instant updatedAt,
            String incarnation
    ) {
        static final StreamMeta ABSENT = new StreamMeta(false, 0L, 0L, false, null, 0L, null, null, null, null);

        void verifyWriter(String id, String expectedThreadId, long generation, String expectedIncarnation) {
            if (expectedThreadId != null && !expectedThreadId.equals(threadId)) {
                throw new SecurityException("Missing or mismatched run stream binding");
            }
            if (writerGeneration != generation || !Objects.equals(incarnation, expectedIncarnation)) {
                throw new StaleStreamWriteException(id, generation, writerGeneration);
            }
        }

        void verifyOwner(String requested) {
            if (threadId != null && requested != null && !threadId.equals(requested)) {
                throw new SecurityException("Run stream already belongs to a different session");
            }
        }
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
