package dev.openhusky.session.sqlite;

import dev.openhusky.session.SessionCorruptionException;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionJsonCodec;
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
import java.util.List;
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

    @Override
    public SessionHeader create(SessionHeader header) {
        ensureOpen();
        Objects.requireNonNull(header, "header");
        SessionHeader.requireSafeSessionId(header.id());

        return inWriteTransaction(conn -> {
            if (SqliteSessionQueryExecutor.sessionExists(conn, header.id())) {
                throw new SessionException("Session already exists: " + header.id());
            }
            insertSessionHeader(conn, header, header.createdAt(), null, null, 0);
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
            if (!SqliteSessionQueryExecutor.sessionExists(conn, sessionId)) {
                insertSessionHeader(conn, SessionHeader.defaults(sessionId), entry.timestamp(), null, null, 0);
            }
            insertEntryAndFts(conn, sessionId, entry);
            updateSessionAfterAppend(conn, sessionId, entry, 0L);
            return entry;
        }, "Failed to append entry " + entry.id() + " to session " + sessionId);
    }

    @Override
    public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory) {
        return appendToLeafFenced(sessionId, 0L, entryFactory);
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
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT leaf_entry_id, fencing_epoch FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        exists = true;
                        currentLeaf = rs.getString(1);
                        currentEpoch = rs.getLong(2);
                    }
                }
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
            if (!exists) {
                insertSessionHeader(conn, SessionHeader.defaults(sessionId), entry.timestamp(), null, null, 0);
            }
            insertEntryAndFts(conn, sessionId, entry);
            updateSessionAfterAppend(conn, sessionId, entry, Math.max(currentEpoch, Math.max(0L, expectedEpoch)));
            return entry;
        }, "Failed to append entry atomically to session " + sessionId);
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
            String title = SessionProjector.project(branch).title();
            Instant now = Instant.now();
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE sessions
                    SET leaf_entry_id = ?,
                        title = ?,
                        updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END
                    WHERE id = ?
                    """)) {
                String nowStr = formatTimestamp(now);
                ps.setString(1, leafEntryId);
                ps.setString(2, title);
                ps.setString(3, nowStr);
                ps.setString(4, nowStr);
                ps.setString(5, sessionId);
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
            String title = SessionProjector.project(branch).title();
            insertSessionHeader(conn, targetHeader, targetHeader.createdAt(), title, leafId, branch.size());

            for (SessionEntry entry : branch) {
                insertEntryAndFts(conn, targetHeader.id(), entry);
            }
            return targetHeader.id();
        }, "Failed to fork session " + sourceSessionId);
    }

    private static void updateSessionAfterAppend(Connection conn,
                                                 String sessionId,
                                                 SessionEntry entry,
                                                 long newEpoch) throws SQLException {
        String newTitle = entry instanceof SessionEntry.SessionInfoEntry si ? si.title() : null;
        StringBuilder sql = new StringBuilder("""
                UPDATE sessions
                SET leaf_entry_id = ?,
                    entry_count = entry_count + 1,
                    updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END,
                    fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END""");
        if (newTitle != null) {
            sql.append(",\n    title = ?");
        }
        sql.append("\nWHERE id = ?");
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            String ts = formatTimestamp(entry.timestamp());
            int idx = 1;
            ps.setString(idx++, entry.id());
            ps.setString(idx++, ts);
            ps.setString(idx++, ts);
            ps.setLong(idx++, newEpoch);
            ps.setLong(idx++, newEpoch);
            if (newTitle != null) {
                ps.setString(idx++, newTitle);
            }
            ps.setString(idx, sessionId);
            ps.executeUpdate();
        }
    }

    private static void insertSessionHeader(Connection conn,
                                            SessionHeader header,
                                            Instant updatedAt,
                                            String title,
                                            String leafEntryId,
                                            int entryCount) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO sessions (
                    id, version, created_at, updated_at, tenant_id, principal_id,
                    agent_id, session_key, parent_session_id, parent_entry_id,
                    metadata_json, title, leaf_entry_id, entry_count
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
            ps.setInt(14, entryCount);
            ps.executeUpdate();
        }
    }

    private static void insertEntryAndFts(Connection conn, String sessionId, SessionEntry entry) throws SQLException {
        String payloadJson = SessionJsonCodec.encodeEntry(entry);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO session_entries (session_id, entry_id, parent_id, entry_type, timestamp, payload_json)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            ps.setString(1, sessionId);
            ps.setString(2, entry.id());
            ps.setString(3, entry.parentId());
            ps.setString(4, entryTypeName(entry));
            ps.setString(5, formatTimestamp(entry.timestamp()));
            ps.setString(6, payloadJson);
            ps.executeUpdate();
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
