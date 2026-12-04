package dev.openhusky.session.jdbc;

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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.Function;

/**
 * Pure-JDBC {@link SessionStore} implementation supporting PostgreSQL, MySQL, and H2.
 *
 * <p>Uses row-level {@code SELECT ... FOR UPDATE} inside a single JDBC transaction to enforce
 * atomic leaf advancement, optimistic CAS ({@link #appendToLeafIfMatch}), and strictly monotonic
 * fencing epochs ({@link #appendToLeafFenced}) across multiple stateless pods.</p>
 *
 * <p>Zero Spring, zero JPA/Hibernate, and virtual-thread-safe (never holds {@code synchronized}
 * locks across database I/O).</p>
 */
public final class JdbcSessionStore implements SessionStore {

    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);
    private static final int MAX_AUTO_CREATE_RETRIES = 5;

    private final DataSource dataSource;
    private final JdbcDialect dialect;
    private final String tablePrefix;
    private final String sessionsTable;
    private final String entriesTable;

    private JdbcSessionStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : JdbcDialect.detect(this.dataSource);
        this.tablePrefix = JdbcDialect.normalizeTablePrefix(builder.tablePrefix);
        this.sessionsTable = this.tablePrefix + "sessions";
        this.entriesTable = this.tablePrefix + "session_entries";
        if (builder.schemaAutoInit) {
            initializeSchema();
        }
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    public JdbcDialect dialect() {
        return dialect;
    }

    public String tablePrefix() {
        return tablePrefix;
    }

    /**
     * Idempotently creates the session tables and indexes using dialect-appropriate DDL.
     */
    public void initializeSchema() {
        String textType = dialect.textTypeSql();
        String tsType = dialect.timestampTypeSql();
        String idPk = dialect.identityPrimaryKeySql();

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + sessionsTable + " ("
                    + "session_id VARCHAR(128) PRIMARY KEY, "
                    + "version INT NOT NULL DEFAULT 1, "
                    + "tenant_id VARCHAR(128) NOT NULL DEFAULT 'default', "
                    + "principal_id VARCHAR(128) NOT NULL DEFAULT 'anonymous', "
                    + "agent_id VARCHAR(128), "
                    + "session_key VARCHAR(256), "
                    + "parent_session_id VARCHAR(128), "
                    + "parent_entry_id VARCHAR(128), "
                    + "title VARCHAR(512), "
                    + "active_leaf_id VARCHAR(128), "
                    + "entry_count INT NOT NULL DEFAULT 0, "
                    + "fencing_epoch BIGINT NOT NULL DEFAULT 0, "
                    + "metadata_json " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")");

            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_tenant_updated",
                    sessionsTable,
                    "tenant_id, updated_at DESC");
            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_key",
                    sessionsTable,
                    "session_key");
            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_parent",
                    sessionsTable,
                    "parent_session_id");

            st.execute("CREATE TABLE IF NOT EXISTS " + entriesTable + " ("
                    + "seq_no " + idPk + ", "
                    + "entry_id VARCHAR(128) NOT NULL, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "parent_id VARCHAR(128), "
                    + "entry_type VARCHAR(64) NOT NULL, "
                    + "payload_json " + textType + " NOT NULL, "
                    + "searchable_text " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "CONSTRAINT uq_" + tablePrefix + "entries_sid_eid UNIQUE (session_id, entry_id), "
                    + "FOREIGN KEY (session_id) REFERENCES " + sessionsTable + " (session_id) ON DELETE CASCADE"
                    + ")");

            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "entries_session_seq",
                    entriesTable,
                    "session_id, seq_no");
        } catch (SQLException e) {
            throw new SessionException("Failed to initialize JDBC session schema", e);
        }
    }

    @Override
    public SessionHeader create(SessionHeader header) {
        Objects.requireNonNull(header, "header");
        SessionHeader.requireSafeSessionId(header.id());

        return inTransaction(conn -> {
            try {
                insertSessionHeader(conn, header, header.createdAt(), null, null, 0, 0L);
                return header;
            } catch (SQLException e) {
                if (JdbcDialect.isDuplicateKey(e)) {
                    throw new SessionException("Session already exists: " + header.id(), e);
                }
                throw e;
            }
        }, "Failed to create session " + header.id());
    }

    @Override
    public Optional<SessionHeader> getHeader(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = dataSource.getConnection()) {
            return readHeader(conn, sessionId);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading header for session " + sessionId, e);
        }
    }

    @Override
    public SessionEntry append(String sessionId, SessionEntry entry) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entry, "entry");

        for (int attempt = 0; attempt < MAX_AUTO_CREATE_RETRIES; attempt++) {
            try {
                return inTransaction(conn -> {
                    SessionLockState state = lockSessionRow(conn, sessionId);
                    if (!state.exists) {
                        try {
                            insertSessionHeader(conn, SessionHeader.defaults(sessionId),
                                    entry.timestamp(), null, null, 0, 0L);
                        } catch (SQLException e) {
                            if (JdbcDialect.isDuplicateKey(e)) {
                                throw new ConcurrentSessionCreateRetry();
                            }
                            throw e;
                        }
                    }
                    insertEntry(conn, sessionId, entry);
                    updateSessionAfterAppend(conn, sessionId, entry, state.fencingEpoch, false);
                    return entry;
                }, "Failed to append entry " + entry.id() + " to session " + sessionId);
            } catch (ConcurrentSessionCreateRetry retry) {
                // Another pod concurrently auto-created the same session; retry and acquire row lock.
            }
        }
        throw new SessionException("Exceeded retries auto-creating session during append: " + sessionId);
    }

    @Override
    public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory) {
        return appendToLeafAtomic(sessionId, false, null, 0L, entryFactory);
    }

    @Override
    public SessionEntry appendToLeafIfMatch(
            String sessionId,
            String expectedLeafId,
            Function<String, SessionEntry> entryFactory
    ) {
        return appendToLeafAtomic(sessionId, true, expectedLeafId, 0L, entryFactory);
    }

    @Override
    public SessionEntry appendToLeafFenced(
            String sessionId,
            long expectedEpoch,
            Function<String, SessionEntry> entryFactory
    ) {
        return appendToLeafAtomic(sessionId, false, null, expectedEpoch, entryFactory);
    }

    private SessionEntry appendToLeafAtomic(
            String sessionId,
            boolean checkExpectedLeaf,
            String expectedLeafId,
            long expectedEpoch,
            Function<String, SessionEntry> entryFactory
    ) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entryFactory, "entryFactory");

        for (int attempt = 0; attempt < MAX_AUTO_CREATE_RETRIES; attempt++) {
            try {
                return inTransaction(conn -> {
                    SessionLockState state = lockSessionRow(conn, sessionId);
                    String currentLeaf = state.exists ? state.activeLeafId : null;
                    long currentEpoch = state.exists ? state.fencingEpoch : 0L;

                    if (checkExpectedLeaf && !Objects.equals(currentLeaf, expectedLeafId)) {
                        throw new StaleSessionWriteException(sessionId, expectedLeafId, null,
                                "Active leaf changed concurrently (expected=" + expectedLeafId
                                        + ", actual=" + currentLeaf + ")");
                    }
                    if (expectedEpoch > 0L && expectedEpoch < currentEpoch) {
                        throw new StaleSessionWriteException(sessionId, null, expectedEpoch,
                                "Stale fencing epoch for session '" + sessionId
                                        + "' (expected=" + expectedEpoch + ", current=" + currentEpoch + ")");
                    }

                    SessionEntry entry = Objects.requireNonNull(
                            entryFactory.apply(currentLeaf), "entryFactory returned null");
                    if (!Objects.equals(currentLeaf, entry.parentId())) {
                        throw new SessionException("appendToLeaf expected parentId '" + currentLeaf
                                + "' but factory produced '" + entry.parentId() + "' for session " + sessionId);
                    }

                    if (!state.exists) {
                        try {
                            insertSessionHeader(conn, SessionHeader.defaults(sessionId),
                                    entry.timestamp(), null, null, 0, Math.max(0L, expectedEpoch));
                        } catch (SQLException e) {
                            if (JdbcDialect.isDuplicateKey(e)) {
                                throw new ConcurrentSessionCreateRetry();
                            }
                            throw e;
                        }
                    }

                    insertEntry(conn, sessionId, entry);
                    long targetEpoch = Math.max(currentEpoch, Math.max(0L, expectedEpoch));
                    int updated = updateSessionAfterAppend(conn, sessionId, entry, targetEpoch, expectedEpoch > 0L);
                    if (updated == 0 && expectedEpoch > 0L) {
                        throw new StaleSessionWriteException(sessionId, null, expectedEpoch,
                                "Fencing epoch advanced concurrently for session '" + sessionId + "'");
                    }
                    return entry;
                }, "Failed to append entry atomically to session " + sessionId);
            } catch (ConcurrentSessionCreateRetry retry) {
                // Retry transaction now that the session row exists.
            }
        }
        throw new SessionException("Exceeded retries auto-creating session during appendToLeaf: " + sessionId);
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        String sql = "SELECT active_leaf_id FROM " + sessionsTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading leaf for session " + sessionId, e);
        }
    }

    @Override
    public void setLeaf(String sessionId, String leafEntryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(leafEntryId, "leafEntryId");

        inTransaction(conn -> {
            SessionLockState state = lockSessionRow(conn, sessionId);
            if (!state.exists) {
                throw new SessionException("Session not found: " + sessionId);
            }
            if (!entryExists(conn, sessionId, leafEntryId)) {
                throw new SessionException("Entry not found in session " + sessionId + ": " + leafEntryId);
            }
            List<SessionEntry> branch = extractBranch(conn, sessionId, leafEntryId);
            String title = SessionProjector.project(branch).title();
            Timestamp nowTs = toTimestamp(Instant.now());
            String sql = "UPDATE " + sessionsTable
                    + " SET active_leaf_id = ?, title = ?,"
                    + " updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END"
                    + " WHERE session_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, leafEntryId);
                ps.setString(2, title);
                setTimestampUtc(ps, 3, nowTs);
                setTimestampUtc(ps, 4, nowTs);
                ps.setString(5, sessionId);
                ps.executeUpdate();
            }
            return null;
        }, "Failed to set leaf for session " + sessionId);
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = dataSource.getConnection()) {
            return extractBranch(conn, sessionId, leafEntryId);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading branch for session " + sessionId, e);
        }
    }

    @Override
    public List<SessionEntry> getAllEntries(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        String sql = "SELECT payload_json FROM " + entriesTable + " WHERE session_id = ? ORDER BY seq_no ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            List<SessionEntry> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(SessionJsonCodec.decodeEntry(rs.getString(1)));
                }
            }
            return List.copyOf(result);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading entries for session " + sessionId, e);
        }
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
        SessionHeader.requireSafeSessionId(sourceSessionId);
        String newId = (targetSessionId != null && !targetSessionId.isBlank())
                ? SessionHeader.requireSafeSessionId(targetSessionId)
                : UUID.randomUUID().toString();
        return doFork(sourceSessionId, fromEntryId, newId, null);
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader) {
        SessionHeader.requireSafeSessionId(sourceSessionId);
        Objects.requireNonNull(targetHeader, "targetHeader");
        return doFork(sourceSessionId, fromEntryId, targetHeader.id(), targetHeader);
    }

    private String doFork(
            String sourceSessionId,
            String fromEntryId,
            String targetSessionId,
            SessionHeader customTargetHeader
    ) {
        return inTransaction(conn -> {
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

            String leafId = branch.isEmpty() ? null : branch.get(branch.size() - 1).id();
            String title = SessionProjector.project(branch).title();
            try {
                insertSessionHeader(conn, targetHeader, targetHeader.createdAt(), title, leafId, branch.size(), 0L);
            } catch (SQLException e) {
                if (JdbcDialect.isDuplicateKey(e)) {
                    throw new SessionException("Target session already exists: " + targetHeader.id(), e);
                }
                throw e;
            }
            for (SessionEntry entry : branch) {
                insertEntry(conn, targetHeader.id(), entry);
            }
            return targetHeader.id();
        }, "Failed to fork session " + sourceSessionId);
    }

    @Override
    public List<SessionSummary> list(SessionQuery query) {
        SessionQuery effective = query == null ? SessionQuery.all() : query;
        StringBuilder sql = new StringBuilder(
                "SELECT s.session_id, s.title, s.tenant_id, s.principal_id, s.agent_id, s.session_key, "
                        + "s.created_at, s.updated_at, s.entry_count, s.active_leaf_id, s.parent_session_id "
                        + "FROM " + sessionsTable + " s WHERE 1=1");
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
            String likePattern = "%" + escapeLike(effective.textQuery().toLowerCase(Locale.ROOT)) + "%";
            sql.append(" AND (LOWER(COALESCE(s.title, '')) LIKE ? ESCAPE '!' "
                    + "OR EXISTS (SELECT 1 FROM " + entriesTable + " e "
                    + "WHERE e.session_id = s.session_id "
                    + "AND LOWER(COALESCE(e.searchable_text, '')) LIKE ? ESCAPE '!'))");
            params.add(likePattern);
            params.add(likePattern);
        }
        sql.append(" ORDER BY s.updated_at DESC, s.created_at DESC, s.session_id ASC LIMIT ? OFFSET ?");
        params.add(effective.limit());
        params.add(effective.offset());

        try (Connection conn = dataSource.getConnection();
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
                            getInstantUtc(rs, 7),
                            getInstantUtc(rs, 8),
                            rs.getInt(9),
                            rs.getString(10),
                            rs.getString(11)
                    ));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new SessionException("JDBC error listing sessions", e);
        }
    }

    @Override
    public boolean delete(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        return inTransaction(conn -> {
            try (PreparedStatement delEntries = conn.prepareStatement(
                    "DELETE FROM " + entriesTable + " WHERE session_id = ?")) {
                delEntries.setString(1, sessionId);
                delEntries.executeUpdate();
            }
            try (PreparedStatement delSession = conn.prepareStatement(
                    "DELETE FROM " + sessionsTable + " WHERE session_id = ?")) {
                delSession.setString(1, sessionId);
                return delSession.executeUpdate() > 0;
            }
        }, "Failed to delete session " + sessionId);
    }

    private SessionLockState lockSessionRow(Connection conn, String sessionId) throws SQLException {
        String sql = "SELECT active_leaf_id, fencing_epoch FROM " + sessionsTable + " WHERE session_id = ? FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new SessionLockState(false, null, 0L);
                }
                return new SessionLockState(true, rs.getString(1), rs.getLong(2));
            }
        }
    }

    private boolean entryExists(Connection conn, String sessionId, String entryId) throws SQLException {
        String sql = "SELECT 1 FROM " + entriesTable + " WHERE session_id = ? AND entry_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private Optional<SessionHeader> readHeader(Connection conn, String sessionId) throws SQLException {
        String sql = "SELECT version, session_id, created_at, tenant_id, principal_id, agent_id, "
                + "session_key, parent_session_id, parent_entry_id, metadata_json "
                + "FROM " + sessionsTable + " WHERE session_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                int version = rs.getInt(1);
                if (version > SessionHeader.CURRENT_FORMAT_VERSION) {
                    throw new SessionFormatException("Unsupported session version: " + version);
                }
                return Optional.of(new SessionHeader(
                        version,
                        rs.getString(2),
                        getInstantUtc(rs, 3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8),
                        rs.getString(9),
                        SessionJsonCodec.decodeMetadata(rs.getString(10))
                ));
            }
        }
    }

    private void insertSessionHeader(
            Connection conn,
            SessionHeader header,
            Instant updatedAt,
            String title,
            String leafEntryId,
            int entryCount,
            long fencingEpoch
    ) throws SQLException {
        String sql = "INSERT INTO " + sessionsTable + " ("
                + "session_id, version, tenant_id, principal_id, agent_id, session_key, "
                + "parent_session_id, parent_entry_id, title, active_leaf_id, entry_count, "
                + "fencing_epoch, metadata_json, created_at, updated_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, header.id());
            ps.setInt(2, header.version());
            ps.setString(3, header.tenantId());
            ps.setString(4, header.principalId());
            ps.setString(5, header.agentId());
            ps.setString(6, header.sessionKey());
            ps.setString(7, header.parentSessionId());
            ps.setString(8, header.parentEntryId());
            ps.setString(9, title);
            ps.setString(10, leafEntryId);
            ps.setInt(11, entryCount);
            ps.setLong(12, fencingEpoch);
            ps.setString(13, SessionJsonCodec.encodeMetadata(header.metadata()));
            setTimestampUtc(ps, 14, toTimestamp(header.createdAt()));
            setTimestampUtc(ps, 15, toTimestamp(updatedAt != null ? updatedAt : header.createdAt()));
            ps.executeUpdate();
        }
    }

    private void insertEntry(Connection conn, String sessionId, SessionEntry entry) throws SQLException {
        String payloadJson = SessionJsonCodec.encodeEntry(entry);
        String searchable = SessionProjector.searchableText(entry);
        String sql = "INSERT INTO " + entriesTable + " ("
                + "entry_id, session_id, parent_id, entry_type, payload_json, searchable_text, created_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, sessionId);
            ps.setString(3, entry.parentId());
            ps.setString(4, entryTypeName(entry));
            ps.setString(5, payloadJson);
            ps.setString(6, searchable.isBlank() ? null : searchable);
            setTimestampUtc(ps, 7, toTimestamp(entry.timestamp()));
            ps.executeUpdate();
        } catch (SQLException e) {
            if (JdbcDialect.isDuplicateKey(e)) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId, e);
            }
            throw e;
        }
    }

    private int updateSessionAfterAppend(
            Connection conn,
            String sessionId,
            SessionEntry entry,
            long targetEpoch,
            boolean checkEpochInWhere
    ) throws SQLException {
        String newTitle = entry instanceof SessionEntry.SessionInfoEntry si ? si.title() : null;
        Timestamp entryTs = toTimestamp(entry.timestamp());
        StringBuilder sql = new StringBuilder("UPDATE " + sessionsTable + " SET "
                + "active_leaf_id = ?, "
                + "entry_count = entry_count + 1, "
                + "updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END, "
                + "fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END");
        if (newTitle != null) {
            sql.append(", title = ?");
        }
        sql.append(" WHERE session_id = ?");
        if (checkEpochInWhere) {
            sql.append(" AND fencing_epoch <= ?");
        }

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            ps.setString(idx++, entry.id());
            setTimestampUtc(ps, idx++, entryTs);
            setTimestampUtc(ps, idx++, entryTs);
            ps.setLong(idx++, targetEpoch);
            ps.setLong(idx++, targetEpoch);
            if (newTitle != null) {
                ps.setString(idx++, newTitle);
            }
            ps.setString(idx++, sessionId);
            if (checkEpochInWhere) {
                ps.setLong(idx, targetEpoch);
            }
            return ps.executeUpdate();
        }
    }

    private List<SessionEntry> extractBranch(Connection conn, String sessionId, String leafEntryId) throws SQLException {
        String targetLeaf = leafEntryId;
        if (targetLeaf == null) {
            String leafSql = "SELECT active_leaf_id FROM " + sessionsTable + " WHERE session_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(leafSql)) {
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
        String entriesSql = "SELECT entry_id, payload_json FROM " + entriesTable + " WHERE session_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(entriesSql)) {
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
            } catch (ConcurrentSessionCreateRetry retry) {
                rollbackQuietly(conn);
                throw retry;
            } catch (Exception e) {
                rollbackQuietly(conn);
                throw wrapException(errorMessage, e);
            } finally {
                if (originalAutoCommit) {
                    restoreAutoCommitQuietly(conn);
                }
            }
        } catch (ConcurrentSessionCreateRetry retry) {
            throw retry;
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException(errorMessage, e);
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

    private static String escapeLike(String value) {
        return value.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }

    private static Timestamp toTimestamp(Instant instant) {
        return Timestamp.from(Objects.requireNonNull(instant, "instant"));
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
            // Best-effort pool hygiene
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

    private static final class SessionLockState {
        final boolean exists;
        final String activeLeafId;
        final long fencingEpoch;

        SessionLockState(boolean exists, String activeLeafId, long fencingEpoch) {
            this.exists = exists;
            this.activeLeafId = activeLeafId;
            this.fencingEpoch = fencingEpoch;
        }
    }

    private static final class ConcurrentSessionCreateRetry extends RuntimeException {
        ConcurrentSessionCreateRetry() {
            super(null, null, false, false);
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private JdbcDialect dialect;
        private boolean schemaAutoInit = false;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder dialect(JdbcDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
            return this;
        }

        public JdbcSessionStore build() {
            return new JdbcSessionStore(this);
        }
    }
}
