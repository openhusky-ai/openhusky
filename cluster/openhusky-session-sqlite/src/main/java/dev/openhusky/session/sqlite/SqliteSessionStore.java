package dev.openhusky.session.sqlite;

import dev.openhusky.session.SessionCorruptionException;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionFormatException;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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

        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                if (sessionExists(conn, header.id())) {
                    throw new SessionException("Session already exists: " + header.id());
                }
                insertSessionHeader(conn, header, header.createdAt(), null, null, 0);
                conn.commit();
                return header;
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException("Failed to create session " + header.id(), e);
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error creating session " + header.id(), e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<SessionHeader> getHeader(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return readHeader(conn, sessionId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading header for session " + sessionId, e);
        }
    }

    @Override
    public SessionEntry append(String sessionId, SessionEntry entry) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entry, "entry");

        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                if (!sessionExists(conn, sessionId)) {
                    insertSessionHeader(conn, SessionHeader.defaults(sessionId), entry.timestamp(), null, null, 0);
                }
                insertEntryAndFts(conn, sessionId, entry);
                updateSessionAfterAppend(conn, sessionId, entry);
                conn.commit();
                return entry;
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException("Failed to append entry " + entry.id() + " to session " + sessionId, e);
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error appending entry to session " + sessionId, e);
        } finally {
            writeLock.unlock();
        }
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

        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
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
                conn.commit();
                return entry;
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException("Failed to append entry atomically to session " + sessionId, e);
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error appending entry atomically to session " + sessionId, e);
        } finally {
            writeLock.unlock();
        }
    }

    private static void updateSessionAfterAppend(Connection conn, String sessionId, SessionEntry entry) throws SQLException {
        updateSessionAfterAppend(conn, sessionId, entry, 0L);
    }

    private static void updateSessionAfterAppend(Connection conn,
                                                 String sessionId,
                                                 SessionEntry entry,
                                                 long newEpoch) throws SQLException {
        String newTitle = entry instanceof SessionEntry.SessionInfoEntry si ? si.title() : null;
        if (newTitle != null) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE sessions
                    SET leaf_entry_id = ?,
                        entry_count = entry_count + 1,
                        updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END,
                        fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END,
                        title = ?
                    WHERE id = ?
                    """)) {
                String ts = formatTimestamp(entry.timestamp());
                ps.setString(1, entry.id());
                ps.setString(2, ts);
                ps.setString(3, ts);
                ps.setLong(4, newEpoch);
                ps.setLong(5, newEpoch);
                ps.setString(6, newTitle);
                ps.setString(7, sessionId);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE sessions
                    SET leaf_entry_id = ?,
                        entry_count = entry_count + 1,
                        updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END,
                        fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END
                    WHERE id = ?
                    """)) {
                String ts = formatTimestamp(entry.timestamp());
                ps.setString(1, entry.id());
                ps.setString(2, ts);
                ps.setString(3, ts);
                ps.setLong(4, newEpoch);
                ps.setLong(5, newEpoch);
                ps.setString(6, sessionId);
                ps.executeUpdate();
            }
        }
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT leaf_entry_id FROM sessions WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading leaf for session " + sessionId, e);
        }
    }

    @Override
    public void setLeaf(String sessionId, String leafEntryId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(leafEntryId, "leafEntryId");

        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                if (!sessionExists(conn, sessionId)) {
                    throw new SessionException("Session not found: " + sessionId);
                }
                if (!entryExists(conn, sessionId, leafEntryId)) {
                    throw new SessionException("Entry not found in session " + sessionId + ": " + leafEntryId);
                }
                List<SessionEntry> branch = extractBranch(conn, sessionId, leafEntryId);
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
                conn.commit();
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException("Failed to set leaf for session " + sessionId, e);
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error setting leaf for session " + sessionId, e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection()) {
            return extractBranch(conn, sessionId, leafEntryId);
        } catch (SQLException e) {
            throw new SessionException("SQLite error reading branch for session " + sessionId, e);
        }
    }

    @Override
    public List<SessionEntry> getAllEntries(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT payload_json FROM session_entries WHERE session_id = ? ORDER BY seq ASC")) {
            ps.setString(1, sessionId);
            List<SessionEntry> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(SessionJsonCodec.decodeEntry(rs.getString(1)));
                }
            }
            return List.copyOf(result);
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
        SessionQuery effective = query == null ? SessionQuery.all() : query;
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.title, s.tenant_id, s.principal_id, s.agent_id, s.session_key,
                       s.created_at, s.updated_at, s.entry_count, s.leaf_entry_id, s.parent_session_id
                FROM sessions s
                WHERE 1=1
                """);
        List<Object> params = new ArrayList<>();

        if (!effective.includeForkedChildren()) {
            sql.append(" AND s.parent_session_id IS NULL");
        }
        if (effective.tenantId() != null) {
            sql.append(" AND s.tenant_id = ?");
            params.add(effective.tenantId());
        }
        if (effective.principalId() != null) {
            sql.append(" AND s.principal_id = ?");
            params.add(effective.principalId());
        }
        if (effective.agentId() != null) {
            sql.append(" AND s.agent_id = ?");
            params.add(effective.agentId());
        }
        if (effective.sessionKey() != null) {
            sql.append(" AND s.session_key = ?");
            params.add(effective.sessionKey());
        }
        if (effective.textQuery() != null) {
            String ftsQuery = buildFtsMatchQuery(effective.textQuery());
            String likePattern = "%" + escapeLike(effective.textQuery().toLowerCase(Locale.ROOT)) + "%";
            if (ftsQuery != null) {
                sql.append("""
                         AND (
                            EXISTS (
                                SELECT 1 FROM session_entries_fts f
                                WHERE f.session_id = s.id AND f.session_entries_fts MATCH ?
                            )
                            OR EXISTS (
                                SELECT 1 FROM session_entries_fts f
                                WHERE f.session_id = s.id AND lower(f.content) LIKE ? ESCAPE '\\'
                            )
                            OR lower(COALESCE(s.title, '')) LIKE ? ESCAPE '\\'
                         )
                        """);
                params.add(ftsQuery);
                params.add(likePattern);
                params.add(likePattern);
            } else {
                sql.append("""
                         AND (
                            EXISTS (
                                SELECT 1 FROM session_entries_fts f
                                WHERE f.session_id = s.id AND lower(f.content) LIKE ? ESCAPE '\\'
                            )
                            OR lower(COALESCE(s.title, '')) LIKE ? ESCAPE '\\'
                         )
                        """);
                params.add(likePattern);
                params.add(likePattern);
            }
        }
        sql.append(" ORDER BY s.updated_at DESC, s.created_at DESC, s.id ASC LIMIT ? OFFSET ?");
        params.add(effective.limit());
        params.add(effective.offset());

        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            List<SessionSummary> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new SessionSummary(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getString(6),
                            Instant.parse(rs.getString(7)),
                            Instant.parse(rs.getString(8)),
                            rs.getInt(9),
                            rs.getString(10),
                            rs.getString(11)
                    ));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new SessionException("SQLite error listing sessions", e);
        }
    }

    @Override
    public boolean delete(String sessionId) {
        ensureOpen();
        SessionHeader.requireSafeSessionId(sessionId);

        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ftsDel = conn.prepareStatement(
                        "DELETE FROM session_entries_fts WHERE session_id = ?")) {
                    ftsDel.setString(1, sessionId);
                    ftsDel.executeUpdate();
                }
                int deleted;
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM sessions WHERE id = ?")) {
                    ps.setString(1, sessionId);
                    deleted = ps.executeUpdate();
                }
                conn.commit();
                return deleted > 0;
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException("Failed to delete session " + sessionId, e);
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error deleting session " + sessionId, e);
        } finally {
            writeLock.unlock();
        }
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
            applyConnectionPragmas(st);

            int userVersion;
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                userVersion = rs.next() ? rs.getInt(1) : 0;
            }
            if (userVersion > SessionHeader.CURRENT_FORMAT_VERSION) {
                throw new SessionFormatException(
                        "Unsupported SQLite session schema user_version " + userVersion
                                + " (max supported: " + SessionHeader.CURRENT_FORMAT_VERSION
                                + "); please upgrade OpenHusky");
            }

            st.execute("""
                    CREATE TABLE IF NOT EXISTS sessions (
                        id TEXT PRIMARY KEY,
                        version INTEGER NOT NULL,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        tenant_id TEXT NOT NULL,
                        principal_id TEXT NOT NULL,
                        agent_id TEXT,
                        session_key TEXT,
                        parent_session_id TEXT,
                        parent_entry_id TEXT,
                        metadata_json TEXT NOT NULL,
                        title TEXT,
                        leaf_entry_id TEXT,
                        entry_count INTEGER NOT NULL DEFAULT 0,
                        fencing_epoch INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            ensureFencingEpochColumn(st);
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_sessions_tenant_updated
                        ON sessions (tenant_id, principal_id, updated_at DESC)
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_sessions_key ON sessions (session_key)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_sessions_parent ON sessions (parent_session_id)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS session_entries (
                        seq INTEGER PRIMARY KEY AUTOINCREMENT,
                        session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
                        entry_id TEXT NOT NULL,
                        parent_id TEXT,
                        entry_type TEXT NOT NULL,
                        timestamp TEXT NOT NULL,
                        payload_json TEXT NOT NULL,
                        UNIQUE (session_id, entry_id)
                    )
                    """);
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_session_entries_session_seq
                        ON session_entries (session_id, seq)
                    """);
            st.execute("""
                    CREATE VIRTUAL TABLE IF NOT EXISTS session_entries_fts USING fts5(
                        session_id UNINDEXED,
                        entry_id UNINDEXED,
                        content,
                        tokenize='unicode61'
                    )
                    """);
            if (userVersion == 0) {
                st.execute("PRAGMA user_version = " + SessionHeader.CURRENT_FORMAT_VERSION);
            }
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("Failed to initialize SQLite session schema", e);
        } finally {
            writeLock.unlock();
        }
    }

    private static void ensureFencingEpochColumn(Statement st) throws SQLException {
        boolean hasFencingEpoch = false;
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(sessions)")) {
            while (rs.next()) {
                if ("fencing_epoch".equalsIgnoreCase(rs.getString("name"))) {
                    hasFencingEpoch = true;
                    break;
                }
            }
        }
        if (!hasFencingEpoch) {
            st.execute("ALTER TABLE sessions ADD COLUMN fencing_epoch INTEGER NOT NULL DEFAULT 0");
        }
    }

    private Connection openConnection() throws SQLException {
        Connection conn = dataSource.getConnection();
        if (!ownsDataSource) {
            try (Statement st = conn.createStatement()) {
                applyConnectionPragmas(st);
            }
        }
        return conn;
    }

    private void applyConnectionPragmas(Statement st) throws SQLException {
        st.execute("PRAGMA foreign_keys = ON");
        st.execute("PRAGMA busy_timeout = 5000");
        if (ownsDataSource) {
            st.execute("PRAGMA journal_mode = WAL");
            st.execute("PRAGMA synchronous = NORMAL");
        }
    }

    private String doFork(String sourceSessionId,
                          String fromEntryId,
                          String targetSessionId,
                          SessionHeader customTargetHeader) {
        writeLock.lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                SessionHeader sourceHeader = readHeader(conn, sourceSessionId)
                        .orElseThrow(() -> new SessionException("Source session not found: " + sourceSessionId));

                if (fromEntryId != null && !entryExists(conn, sourceSessionId, fromEntryId)) {
                    throw new SessionException(
                            "Source entry not found in session " + sourceSessionId + ": " + fromEntryId);
                }

                List<SessionEntry> branch = extractBranch(conn, sourceSessionId, fromEntryId);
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

                if (sessionExists(conn, targetHeader.id())) {
                    throw new SessionException("Target session already exists: " + targetHeader.id());
                }

                String leafId = branch.isEmpty() ? null : branch.get(branch.size() - 1).id();
                String title = SessionProjector.project(branch).title();
                insertSessionHeader(conn, targetHeader, targetHeader.createdAt(), title, leafId, branch.size());

                for (SessionEntry entry : branch) {
                    insertEntryAndFts(conn, targetHeader.id(), entry);
                }
                conn.commit();
                return targetHeader.id();
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException("Failed to fork session " + sourceSessionId, e);
            }
        } catch (SQLException e) {
            throw new SessionException("SQLite error forking session " + sourceSessionId, e);
        } finally {
            writeLock.unlock();
        }
    }

    private static boolean sessionExists(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sessions WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean entryExists(Connection conn, String sessionId, String entryId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM session_entries WHERE session_id = ? AND entry_id = ?")) {
            ps.setString(1, sessionId);
            ps.setString(2, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static Optional<SessionHeader> readHeader(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT version, id, created_at, tenant_id, principal_id, agent_id,
                       session_key, parent_session_id, parent_entry_id, metadata_json
                FROM sessions
                WHERE id = ?
                """)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                int version = rs.getInt(1);
                if (version > SessionHeader.CURRENT_FORMAT_VERSION) {
                    throw new SessionFormatException("Unsupported session version: " + version);
                }
                SessionHeader header = new SessionHeader(
                        version,
                        rs.getString(2),
                        Instant.parse(rs.getString(3)),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8),
                        rs.getString(9),
                        SessionJsonCodec.decodeMetadata(rs.getString(10))
                );
                return Optional.of(header);
            }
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

    private static List<SessionEntry> extractBranch(Connection conn,
                                                    String sessionId,
                                                    String leafEntryId) throws SQLException {
        String targetLeaf = leafEntryId;
        if (targetLeaf == null) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT leaf_entry_id FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return List.of();
                    }
                    targetLeaf = rs.getString(1);
                }
            }
        }
        if (targetLeaf == null) {
            return List.of();
        }

        Map<String, SessionEntry> byId = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT entry_id, payload_json FROM session_entries WHERE session_id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byId.put(rs.getString(1), SessionJsonCodec.decodeEntry(rs.getString(2)));
                }
            }
        }

        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String cursor = targetLeaf;
        while (cursor != null && visited.add(cursor)) {
            SessionEntry current = byId.get(cursor);
            if (current == null) {
                break;
            }
            reversed.add(current);
            cursor = current.parentId();
        }
        Collections.reverse(reversed);
        return List.copyOf(reversed);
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

    private static String buildFtsMatchQuery(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] tokens = raw.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            if (token.isEmpty() || token.codePoints().noneMatch(Character::isLetterOrDigit)) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(" AND ");
            }
            sb.append('"').append(token.replace("\"", "\"\"")).append('"').append('*');
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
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
}
