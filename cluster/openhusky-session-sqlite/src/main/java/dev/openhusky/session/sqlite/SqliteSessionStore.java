package dev.openhusky.session.sqlite;

import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionCorruptionException;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionJsonCodec;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
import dev.openhusky.session.StaleSessionWriteException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * SQLite + FTS5 {@link SessionStore} implementation.
 *
 * <p>Stores session headers in {@code sessions}, immutable tree nodes in {@code session_entries}
 * (with {@code ON DELETE CASCADE}), and full-text tokens in {@code session_entries_fts}
 * ({@code tokenize='unicode61'}). Uses a {@link ReentrantLock} around write transactions
 * so virtual threads never pin carrier threads.</p>
 */
public final class SqliteSessionStore implements SessionStore, AutoCloseable {

    private static final DateTimeFormatter ISO_NANOS_UTC =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'").withZone(ZoneOffset.UTC);

    private final DataSource dataSource;
    private final boolean ownsDataSource;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Map<String, Long> pendingFencingEpochs = new HashMap<>();
    private volatile boolean closed;

    private SqliteSessionStore(DataSource dataSource, boolean ownsDataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.ownsDataSource = ownsDataSource;
        initializeSchema();
    }

    public static SqliteSessionStore open(Path dbPath) {
        Objects.requireNonNull(dbPath, "dbPath");
        Path normalized = dbPath.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new SessionException("Failed to create SQLite parent directory: " + parent, e);
            }
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        config.setBusyTimeout(5000);
        config.enforceForeignKeys(true);

        SQLiteDataSource ds = new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:" + normalized);
        return new SqliteSessionStore(ds, true);
    }

    public static SqliteSessionStore fromDataSource(DataSource dataSource) {
        return new SqliteSessionStore(dataSource, false);
    }

    private static final String EMPTY_SNAPSHOT_JSON = SessionJsonCodec.encodeBranchSnapshot(BranchSnapshot.EMPTY);

    @Override
    public SessionHeader create(SessionHeader header) {
        ensureOpen();
        Objects.requireNonNull(header, "header");
        SessionHeader.requireSafeSessionId(header.id());

        return inWriteTransaction(conn -> {
            if (SqliteSessionQueryExecutor.sessionExists(conn, header.id())) {
                throw new SessionException("Session already exists: " + header.id());
            }
            long initialEpoch = pendingFencingEpochs.getOrDefault(header.id(), 0L);
            insertSessionHeader(conn, header, header.createdAt(), null, null, 0L, null, 0L,
                    EMPTY_SNAPSHOT_JSON, 0, initialEpoch);
            pendingFencingEpochs.remove(header.id());
            return header;
        }, "Failed to create session " + header.id());
    }

    @Override
    public Optional<SessionHeader> getHeader(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.readHeader(conn, sessionId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading header for session " + sessionId, e);
        }
    }

    @Override
    public SessionEntry append(String sessionId, SessionEntry entry) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entry, "entry");

        return inWriteTransaction(conn -> {
            boolean exists = false;
            String prevLeaf = null;
            long prevEpoch = 0L;
            String prevSnapshotJson = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT leaf_entry_id, fencing_epoch, head_snapshot_json FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        exists = true;
                        prevLeaf = rs.getString(1);
                        prevEpoch = rs.getLong(2);
                        prevSnapshotJson = rs.getString(3);
                    }
                }
            }
            if (!exists) {
                long initialEpoch = pendingFencingEpochs.getOrDefault(sessionId, 0L);
                insertSessionHeader(conn, SessionHeader.defaults(sessionId),
                        entry.timestamp(), null, null, 0L, null, 0L, EMPTY_SNAPSHOT_JSON, 0, initialEpoch);
                pendingFencingEpochs.remove(sessionId);
                prevEpoch = initialEpoch;
            }
            long insertedSeq = insertEntryAndFts(conn, sessionId, entry);
            if (exists && !Objects.equals(entry.parentId(), prevLeaf)) {
                recomputeAndUpdateSessionAfterBranchAppend(conn, sessionId, entry, insertedSeq, prevEpoch);
            } else {
                updateSessionAfterAppend(conn, sessionId, entry, insertedSeq, exists, prevSnapshotJson, prevEpoch);
            }
            return entry;
        }, "Failed to append entry " + entry.id() + " to session " + sessionId);
    }

    @Override
    public SessionEntry appendToLeafFenced(String sessionId,
                                           long expectedEpoch,
                                           Function<String, SessionEntry> entryFactory) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entryFactory, "entryFactory");

        return inWriteTransaction(conn -> {
            boolean exists = false;
            String currentLeaf = null;
            long currentEpoch = 0L;
            String currentSnapshotJson = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT leaf_entry_id, fencing_epoch, head_snapshot_json FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        exists = true;
                        currentLeaf = rs.getString(1);
                        currentEpoch = rs.getLong(2);
                        currentSnapshotJson = rs.getString(3);
                    }
                }
            }
            if (!exists) {
                currentEpoch = pendingFencingEpochs.getOrDefault(sessionId, 0L);
            }
            if (expectedEpoch > 0L && expectedEpoch < currentEpoch) {
                throw new StaleSessionWriteException(sessionId, null, expectedEpoch,
                        "Stale fencing epoch for session '" + sessionId
                                + "' (expected=" + expectedEpoch + ", current=" + currentEpoch + ")");
            }
            SessionEntry entry = Objects.requireNonNull(entryFactory.apply(currentLeaf), "entryFactory returned null");
            if (!Objects.equals(currentLeaf, entry.parentId())) {
                throw new SessionException("appendToLeaf expected parentId '" + currentLeaf
                        + "' but factory produced '" + entry.parentId() + "' for session " + sessionId);
            }
            long effectiveEpoch = Math.max(currentEpoch, Math.max(0L, expectedEpoch));
            if (!exists) {
                insertSessionHeader(conn, SessionHeader.defaults(sessionId),
                        entry.timestamp(), null, null, 0L, null, 0L, EMPTY_SNAPSHOT_JSON, 0, effectiveEpoch);
                pendingFencingEpochs.remove(sessionId);
            }
            long insertedSeq = insertEntryAndFts(conn, sessionId, entry);
            updateSessionAfterAppend(conn, sessionId, entry, insertedSeq, exists, currentSnapshotJson, effectiveEpoch);
            return entry;
        }, "Failed to append entry atomically to session " + sessionId);
    }

    @Override
    public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        long minPrev = Math.max(0L, minPreviousEpoch);

        return inWriteTransaction(conn -> {
            boolean exists = false;
            long currentEpoch = 0L;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT fencing_epoch FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        exists = true;
                        currentEpoch = rs.getLong(1);
                    }
                }
            }
            if (exists) {
                long next = Math.max(currentEpoch, minPrev) + 1L;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE sessions SET fencing_epoch = ? WHERE id = ?")) {
                    ps.setLong(1, next);
                    ps.setString(2, sessionId);
                    ps.executeUpdate();
                }
                pendingFencingEpochs.remove(sessionId);
                return next;
            }
            long prev = pendingFencingEpochs.getOrDefault(sessionId, 0L);
            long next = Math.max(prev, minPrev) + 1L;
            pendingFencingEpochs.put(sessionId, next);
            return next;
        }, "Failed to advance fencing epoch for session " + sessionId);
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.currentLeafId(conn, sessionId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading leaf for session " + sessionId, e);
        }
    }

    @Override
    public void setLeaf(String sessionId, String leafEntryId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(leafEntryId, "leafEntryId");

        inWriteTransaction(conn -> {
            if (!SqliteSessionQueryExecutor.sessionExists(conn, sessionId)) {
                throw new SessionException("Session not found: " + sessionId);
            }
            if (!SqliteSessionQueryExecutor.entryExists(conn, sessionId, leafEntryId)) {
                throw new SessionException("Entry not found in session " + sessionId + ": " + leafEntryId);
            }
            List<SessionEntry> branch = SqliteSessionQueryExecutor.extractBranch(conn, sessionId, leafEntryId);
            SessionProjection projection = SessionProjector.project(branch);
            BranchSnapshot snapshot = BranchSnapshot.fromProjection(projection);
            String title = projection.title();
            String windowStartId = SessionProjector.resolveWindowStartEntryId(branch);
            long leafSeq = SqliteSessionQueryExecutor.findEntrySeq(conn, sessionId, leafEntryId);
            long windowStartSeq = windowStartId != null
                    ? SqliteSessionQueryExecutor.findEntrySeq(conn, sessionId, windowStartId)
                    : 0L;
            Instant now = Instant.now();
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE sessions
                    SET leaf_entry_id = ?,
                        active_leaf_seq = ?,
                        window_start_entry_id = ?,
                        window_start_seq = ?,
                        title = ?,
                        head_snapshot_json = ?,
                        updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END
                    WHERE id = ?
                    """)) {
                String nowStr = formatTimestamp(now);
                ps.setString(1, leafEntryId);
                ps.setLong(2, leafSeq);
                ps.setString(3, windowStartId);
                ps.setLong(4, windowStartSeq);
                ps.setString(5, title);
                ps.setString(6, SessionJsonCodec.encodeBranchSnapshot(snapshot));
                ps.setString(7, nowStr);
                ps.setString(8, nowStr);
                ps.setString(9, sessionId);
                ps.executeUpdate();
            }
            return null;
        }, "Failed to set leaf for session " + sessionId);
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.extractBranch(conn, sessionId, leafEntryId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading branch for session " + sessionId, e);
        }
    }

    @Override
    public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.loadActiveWindow(conn, sessionId);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("SQLite error loading active window for session " + sessionId, e);
        }
    }

    @Override
    public Optional<SessionHead> loadHead(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.loadHead(conn, sessionId);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("SQLite error loading head for session " + sessionId, e);
        }
    }

    @Override
    public Optional<String> findSessionIdByApprovalId(String approvalId) {
        ensureOpen();
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.findSessionIdByApprovalId(conn, approvalId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error looking up session for approvalId " + approvalId, e);
        }
    }

    @Override
    public List<SessionEntry> getAllEntries(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.getAllEntries(conn, sessionId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading entries for session " + sessionId, e);
        }
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sourceSessionId);
        String newId = (targetSessionId != null && !targetSessionId.isBlank())
                ? SessionHeader.requireSafeSessionId(targetSessionId)
                : UUID.randomUUID().toString();
        return doFork(sourceSessionId, fromEntryId, newId, null);
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sourceSessionId);
        Objects.requireNonNull(targetHeader, "targetHeader");
        return doFork(sourceSessionId, fromEntryId, targetHeader.id(), targetHeader);
    }

    @Override
    public List<SessionSummary> list(SessionQuery query) {
        ensureOpen();
        try (Connection conn = openConnection()) {
            return SqliteSessionQueryExecutor.list(conn, query);
        } catch (SQLException e) {
            throw new SessionException("SQLite error listing sessions", e);
        }
    }

    @Override
    public boolean delete(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);

        return inWriteTransaction(conn -> {
            pendingFencingEpochs.remove(sessionId);
            try (PreparedStatement ftsDel = conn.prepareStatement(
                    "DELETE FROM session_entries_fts WHERE session_id = ?")) {
                ftsDel.setString(1, sessionId);
                ftsDel.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                return ps.executeUpdate() > 0;
            }
        }, "Failed to delete session " + sessionId);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (ownsDataSource) {
            writeLock.lock();
            try (Connection conn = dataSource.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } catch (SQLException ignored) {
                // Best-effort WAL checkpoint on close
            } finally {
                writeLock.unlock();
            }
        }
    }

    private void initializeSchema() {
        writeLock.lock();
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            SqliteSchemaManager.initialize(st, ownsDataSource);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("Failed to initialize SQLite session schema", e);
        } finally {
            writeLock.unlock();
        }
    }

    private Connection openConnection() throws SQLException {
        Connection conn = dataSource.getConnection();
        if (!ownsDataSource) {
            try (Statement st = conn.createStatement()) {
                SqliteSchemaManager.applyConnectionPragmas(st, false);
            }
        }
        return conn;
    }

    private <T> T inWriteTransaction(SqlWork<T> work, String errorMessage) {
        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                T result = work.run(conn);
                conn.commit();
                return result;
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException(errorMessage, e);
            }
        } catch (SQLException e) {
            throw new SessionException(errorMessage, e);
        } finally {
            writeLock.unlock();
        }
    }

    private String doFork(String sourceSessionId,
                          String fromEntryId,
                          String targetSessionId,
                          SessionHeader customTargetHeader) {
        return inWriteTransaction(conn -> {
            SessionHeader sourceHeader = SqliteSessionQueryExecutor.readHeader(conn, sourceSessionId)
                    .orElseThrow(() -> new SessionException("Source session not found: " + sourceSessionId));

            if (fromEntryId != null && !SqliteSessionQueryExecutor.entryExists(conn, sourceSessionId, fromEntryId)) {
                throw new SessionException(
                        "Source entry not found in session " + sourceSessionId + ": " + fromEntryId);
            }

            List<SessionEntry> branch = SqliteSessionQueryExecutor.extractBranch(conn, sourceSessionId, fromEntryId);
            String effectiveFrom = fromEntryId != null
                    ? fromEntryId
                    : (branch.isEmpty() ? null : branch.get(branch.size() - 1).id());

            SessionHeader targetHeader = customTargetHeader == null
                    ? new SessionHeader(
                            SessionHeader.CURRENT_FORMAT_VERSION,
                            targetSessionId,
                            Instant.now(),
                            sourceHeader.tenantId(),
                            sourceHeader.principalId(),
                            sourceHeader.agentId(),
                            sourceHeader.sessionKey(),
                            sourceSessionId,
                            effectiveFrom,
                            sourceHeader.metadata())
                    : new SessionHeader(
                            customTargetHeader.version(),
                            customTargetHeader.id(),
                            customTargetHeader.createdAt(),
                            customTargetHeader.tenantId(),
                            customTargetHeader.principalId(),
                            customTargetHeader.agentId(),
                            customTargetHeader.sessionKey(),
                            customTargetHeader.parentSessionId() != null
                                    ? customTargetHeader.parentSessionId()
                                    : sourceSessionId,
                            customTargetHeader.parentEntryId() != null
                                    ? customTargetHeader.parentEntryId()
                                    : effectiveFrom,
                            customTargetHeader.metadata());

            if (SqliteSessionQueryExecutor.sessionExists(conn, targetHeader.id())) {
                throw new SessionException("Target session already exists: " + targetHeader.id());
            }

            String leafId = branch.isEmpty() ? null : branch.get(branch.size() - 1).id();
            SessionProjection projection = SessionProjector.project(branch);
            BranchSnapshot snapshot = BranchSnapshot.fromProjection(projection);
            String title = projection.title();
            String windowStartId = SessionProjector.resolveWindowStartEntryId(branch);
            String snapshotJson = branch.isEmpty() ? EMPTY_SNAPSHOT_JSON : SessionJsonCodec.encodeBranchSnapshot(snapshot);
            long initialEpoch = pendingFencingEpochs.getOrDefault(targetHeader.id(), 0L);
            insertSessionHeader(conn, targetHeader, targetHeader.createdAt(), title,
                    leafId, 0L, windowStartId, 0L, snapshotJson, branch.size(), initialEpoch);
            pendingFencingEpochs.remove(targetHeader.id());

            long lastSeq = 0L;
            long windowStartSeq = 0L;
            for (SessionEntry entry : branch) {
                long seq = insertEntryAndFts(conn, targetHeader.id(), entry);
                lastSeq = seq;
                if (windowStartId != null && windowStartId.equals(entry.id())) {
                    windowStartSeq = seq;
                }
            }
            if (!branch.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE sessions SET active_leaf_seq = ?, window_start_seq = ? WHERE id = ?")) {
                    ps.setLong(1, lastSeq);
                    ps.setLong(2, windowStartSeq);
                    ps.setString(3, targetHeader.id());
                    ps.executeUpdate();
                }
            }
            return targetHeader.id();
        }, "Failed to fork session " + sourceSessionId);
    }

    private static void updateSessionAfterAppend(Connection conn,
                                                 String sessionId,
                                                 SessionEntry entry,
                                                 long insertedSeq,
                                                 boolean sessionExistedBeforeAppend,
                                                 String prevHeadSnapshotJson,
                                                 long newEpoch) throws SQLException {
        String newTitle = entry instanceof SessionEntry.SessionInfoEntry si ? si.title() : null;
        boolean updateWindow = false;
        String newWindowStartId = null;
        long newWindowStartSeq = 0L;
        if (entry instanceof SessionEntry.CompactionEntry ce) {
            updateWindow = true;
            long firstKeptSeq = SqliteSessionQueryExecutor.findEntrySeq(conn, sessionId, ce.firstKeptEntryId());
            if (firstKeptSeq > 0L && firstKeptSeq <= insertedSeq) {
                newWindowStartId = ce.firstKeptEntryId();
                newWindowStartSeq = firstKeptSeq;
            } else {
                newWindowStartId = ce.id();
                newWindowStartSeq = insertedSeq;
            }
        }

        boolean updateSnapshot = BranchSnapshot.isSnapshotMutating(entry);
        String newSnapshotJson = null;
        if (updateSnapshot) {
            BranchSnapshot current = sessionExistedBeforeAppend
                    ? SessionJsonCodec.decodeBranchSnapshot(prevHeadSnapshotJson)
                    : BranchSnapshot.EMPTY;
            newSnapshotJson = SessionJsonCodec.encodeBranchSnapshot(current.apply(entry));
        }

        StringBuilder sql = new StringBuilder("""
                UPDATE sessions
                SET leaf_entry_id = ?,
                    active_leaf_seq = ?,
                    entry_count = entry_count + 1,
                    updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END,
                    fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END""");
        if (newTitle != null) {
            sql.append(",\n    title = ?");
        }
        if (updateWindow) {
            sql.append(",\n    window_start_entry_id = ?,\n    window_start_seq = ?");
        }
        if (updateSnapshot) {
            sql.append(",\n    head_snapshot_json = ?");
        }
        sql.append("\nWHERE id = ?");
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            String ts = formatTimestamp(entry.timestamp());
            int idx = 1;
            ps.setString(idx++, entry.id());
            ps.setLong(idx++, insertedSeq);
            ps.setString(idx++, ts);
            ps.setString(idx++, ts);
            ps.setLong(idx++, newEpoch);
            ps.setLong(idx++, newEpoch);
            if (newTitle != null) {
                ps.setString(idx++, newTitle);
            }
            if (updateWindow) {
                ps.setString(idx++, newWindowStartId);
                ps.setLong(idx++, newWindowStartSeq);
            }
            if (updateSnapshot) {
                ps.setString(idx++, newSnapshotJson);
            }
            ps.setString(idx, sessionId);
            ps.executeUpdate();
        }
    }

    private static void recomputeAndUpdateSessionAfterBranchAppend(Connection conn,
                                                                   String sessionId,
                                                                   SessionEntry entry,
                                                                   long insertedSeq,
                                                                   long newEpoch) throws SQLException {
        List<SessionEntry> branch = SqliteSessionQueryExecutor.extractBranch(conn, sessionId, entry.id());
        SessionProjection projection = SessionProjector.project(branch);
        BranchSnapshot snapshot = BranchSnapshot.fromProjection(projection);
        String windowStartId = SessionProjector.resolveWindowStartEntryId(branch);
        long windowStartSeq = windowStartId != null
                ? SqliteSessionQueryExecutor.findEntrySeq(conn, sessionId, windowStartId)
                : 0L;
        String ts = formatTimestamp(entry.timestamp());
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE sessions
                SET leaf_entry_id = ?,
                    active_leaf_seq = ?,
                    window_start_entry_id = ?,
                    window_start_seq = ?,
                    title = ?,
                    head_snapshot_json = ?,
                    entry_count = entry_count + 1,
                    updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END,
                    fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END
                WHERE id = ?
                """)) {
            ps.setString(1, entry.id());
            ps.setLong(2, insertedSeq);
            ps.setString(3, windowStartId);
            ps.setLong(4, windowStartSeq);
            ps.setString(5, projection.title());
            ps.setString(6, SessionJsonCodec.encodeBranchSnapshot(snapshot));
            ps.setString(7, ts);
            ps.setString(8, ts);
            ps.setLong(9, newEpoch);
            ps.setLong(10, newEpoch);
            ps.setString(11, sessionId);
            ps.executeUpdate();
        }
    }

    private static void insertSessionHeader(Connection conn,
                                            SessionHeader header,
                                            Instant updatedAt,
                                            String title,
                                            String leafEntryId,
                                            long activeLeafSeq,
                                            String windowStartEntryId,
                                            long windowStartSeq,
                                            String headSnapshotJson,
                                            int entryCount,
                                            long fencingEpoch) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO sessions (
                    id, version, created_at, updated_at, tenant_id, principal_id,
                    agent_id, session_key, parent_session_id, parent_entry_id,
                    metadata_json, title, leaf_entry_id, active_leaf_seq,
                    window_start_entry_id, window_start_seq, head_snapshot_json, entry_count,
                    fencing_epoch
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setString(1, header.id());
            ps.setInt(2, header.version());
            ps.setString(3, formatTimestamp(header.createdAt()));
            ps.setString(4, formatTimestamp(updatedAt != null ? updatedAt : header.createdAt()));
            ps.setString(5, header.tenantId());
            ps.setString(6, header.principalId());
            ps.setString(7, header.agentId());
            ps.setString(8, header.sessionKey());
            ps.setString(9, header.parentSessionId());
            ps.setString(10, header.parentEntryId());
            ps.setString(11, SessionJsonCodec.encodeMetadata(header.metadata()));
            ps.setString(12, title);
            ps.setString(13, leafEntryId);
            ps.setLong(14, activeLeafSeq);
            ps.setString(15, windowStartEntryId);
            ps.setLong(16, windowStartSeq);
            ps.setString(17, headSnapshotJson);
            ps.setInt(18, entryCount);
            ps.setLong(19, Math.max(0L, fencingEpoch));
            ps.executeUpdate();
        }
    }

    private static long insertEntryAndFts(Connection conn, String sessionId, SessionEntry entry) throws SQLException {
        String payloadJson = SessionJsonCodec.encodeEntry(entry);
        String approvalId = entry instanceof SessionEntry.PendingApprovalEntry pa ? pa.approvalId() : null;
        long insertedSeq = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO session_entries (session_id, entry_id, parent_id, entry_type, approval_id, timestamp, payload_json)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, sessionId);
            ps.setString(2, entry.id());
            ps.setString(3, entry.parentId());
            ps.setString(4, entryTypeName(entry));
            ps.setString(5, approvalId);
            ps.setString(6, formatTimestamp(entry.timestamp()));
            ps.setString(7, payloadJson);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    insertedSeq = keys.getLong(1);
                }
            }
        }
        if (insertedSeq <= 0L) {
            insertedSeq = SqliteSessionQueryExecutor.findEntrySeq(conn, sessionId, entry.id());
        }

        String searchable = SessionProjector.searchableText(entry);
        if (!searchable.isBlank()) {
            try (PreparedStatement fts = conn.prepareStatement("""
                    INSERT INTO session_entries_fts (session_id, entry_id, content)
                    VALUES (?, ?, ?)
                    """)) {
                fts.setString(1, sessionId);
                fts.setString(2, entry.id());
                fts.setString(3, searchable);
                fts.executeUpdate();
            }
        }
        return insertedSeq;
    }

    private static String entryTypeName(SessionEntry entry) {
        if (entry instanceof SessionEntry.MessageEntry) {
            return "message";
        } else if (entry instanceof SessionEntry.CompactionEntry) {
            return "compaction";
        } else if (entry instanceof SessionEntry.StatePatchEntry) {
            return "state_patch";
        } else if (entry instanceof SessionEntry.ModelChangeEntry) {
            return "model_change";
        } else if (entry instanceof SessionEntry.ProfileChangeEntry) {
            return "profile_change";
        } else if (entry instanceof SessionEntry.SessionInfoEntry) {
            return "session_info";
        } else if (entry instanceof SessionEntry.CustomEntry) {
            return "custom";
        } else if (entry instanceof SessionEntry.ApprovalGrantEntry) {
            return "approval_grant";
        } else if (entry instanceof SessionEntry.PendingApprovalEntry) {
            return "pending_approval";
        } else {
            throw new IllegalStateException("Unhandled SessionEntry: " + entry);
        }
    }

    private static String formatTimestamp(Instant instant) {
        return ISO_NANOS_UTC.format(Objects.requireNonNull(instant, "instant"));
    }

    private void ensureOpen() {
        if (closed) {
            throw new SessionException("SqliteSessionStore is closed");
        }
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Preserve original exception
        }
    }

    private static RuntimeException wrapException(String message, Exception cause) {
        if (cause instanceof SessionException se) {
            return se;
        }
        if (cause instanceof IllegalArgumentException iae) {
            return new SessionCorruptionException(message, iae);
        }
        return new SessionException(message, cause);
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws Exception;
    }
}
