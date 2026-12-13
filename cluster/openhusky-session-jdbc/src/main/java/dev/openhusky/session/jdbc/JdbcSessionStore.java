package dev.openhusky.session.jdbc;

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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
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

    private static final int MAX_AUTO_CREATE_RETRIES = 5;
    private static final String EMPTY_SNAPSHOT_JSON = SessionJsonCodec.encodeBranchSnapshot(BranchSnapshot.EMPTY);

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String sessionsTable;
    private final String entriesTable;
    private final JdbcSessionQueryExecutor queryExecutor;
    private final JdbcFencingGuard fencingGuard;
    private final ReentrantLock pendingEpochsLock = new ReentrantLock();
    private final Map<String, Long> pendingFencingEpochs = new HashMap<>();

    private JdbcSessionStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.sessionsTable = this.tablePrefix + "sessions";
        this.entriesTable = this.tablePrefix + "session_entries";
        this.queryExecutor = new JdbcSessionQueryExecutor(this.dataSource, this.dialect, this.sessionsTable, this.entriesTable);
        this.fencingGuard = builder.fencingGuard;
        if (builder.schemaAutoInit) {
            initializeSchema();
        }
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    /**
     * Returns the built-in {@link JdbcDialect} when active, or {@code null} when a custom
     * {@link SqlDialect} SPI implementation is in use (prefer {@link #sqlDialect()}).
     */
    public JdbcDialect dialect() {
        return dialect instanceof JdbcDialect jd ? jd : null;
    }

    public boolean usesDataSource(DataSource source) {
        return dataSource == source;
    }

    public SqlDialect sqlDialect() {
        return dialect;
    }

    public String tablePrefix() {
        return tablePrefix;
    }

    /**
     * Idempotently creates the session tables and indexes using dialect-appropriate DDL.
     */
    public void initializeSchema() {
        JdbcSessionSchema.initialize(dataSource, dialect, tablePrefix, sessionsTable, entriesTable);
    }

    @Override
    public SessionHeader create(SessionHeader header) {
        Objects.requireNonNull(header, "header");
        SessionHeader.requireSafeSessionId(header.id());

        long seededEpoch = inTransaction(conn -> {
            long leaseEpoch = readGuardEpoch(conn, header.id());
            SessionLockState state = lockSessionRow(conn, header.id());
            if (state.exists()) {
                throw new SessionException("Session already exists: " + header.id());
            }
            long initialEpoch = Math.max(pendingEpoch(header.id()), leaseEpoch);
            try {
                insertSessionHeader(conn, header, header.createdAt(), null, null, 0L, null, 0L,
                        EMPTY_SNAPSHOT_JSON, 0, initialEpoch);
                return initialEpoch;
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    throw new SessionException("Session already exists: " + header.id(), e);
                }
                throw e;
            }
        }, "Failed to create session " + header.id());
        clearPendingEpochIfAtMost(header.id(), seededEpoch);
        return header;
    }

    @Override
    public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
        SessionHeader.requireSafeSessionId(sessionId);
        long floorPrev = Math.max(0L, minPreviousEpoch);

        EpochAdvanceResult result = inTransaction(conn -> {
            long leaseEpoch = readGuardEpoch(conn, sessionId);
            SessionLockState state = lockSessionRow(conn, sessionId);
            if (state.exists()) {
                long next = Math.max(Math.max(state.fencingEpoch(), leaseEpoch), floorPrev) + 1L;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + sessionsTable + " SET fencing_epoch = ? WHERE session_id = ?")) {
                    ps.setLong(1, next);
                    ps.setString(2, sessionId);
                    ps.executeUpdate();
                }
                return new EpochAdvanceResult(next, true);
            }
            long next;
            pendingEpochsLock.lock();
            try {
                long pending = pendingFencingEpochs.getOrDefault(sessionId, 0L);
                next = Math.max(Math.max(pending, leaseEpoch), floorPrev) + 1L;
                pendingFencingEpochs.put(sessionId, next);
            } finally {
                pendingEpochsLock.unlock();
            }
            return new EpochAdvanceResult(next, false);
        }, "Failed to advance fencing epoch for session " + sessionId);
        if (result.persisted()) {
            clearPendingEpochIfAtMost(sessionId, result.epoch());
        }
        return result.epoch();
    }

    @Override
    public Optional<SessionHeader> getHeader(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = dataSource.getConnection()) {
            return queryExecutor.readHeader(conn, sessionId);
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
        String errorMessage = "Failed to append entry " + entry.id() + " to session " + sessionId;

        AppendCommitResult committed = JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    long leaseEpoch = readGuardEpoch(conn, sessionId);
                    SessionLockState state = lockSessionRow(conn, sessionId);
                    long currentEpoch = Math.max(
                            state.exists() ? state.fencingEpoch() : pendingEpoch(sessionId),
                            leaseEpoch);
                    if (!state.exists()) {
                        insertSessionHeader(conn, SessionHeader.defaults(sessionId),
                                entry.timestamp(), null, null, 0L, null, 0L, EMPTY_SNAPSHOT_JSON, 0, currentEpoch);
                    }
                    long insertedSeq = insertEntry(conn, sessionId, entry);
                    if (state.exists() && !Objects.equals(entry.parentId(), state.activeLeafId())) {
                        recomputeAndUpdateSessionAfterBranchAppend(conn, sessionId, entry, insertedSeq, currentEpoch);
                    } else {
                        updateSessionAfterAppend(conn, sessionId, entry, insertedSeq, state, currentEpoch, false);
                    }
                    return new AppendCommitResult(entry, currentEpoch);
                },
                MAX_AUTO_CREATE_RETRIES,
                this::isDuplicateKeyException,
                e -> wrapException(errorMessage, e),
                () -> new SessionException("Exceeded retries auto-creating session during append: " + sessionId));
        clearPendingEpochIfAtMost(sessionId, committed.epoch());
        return committed.entry();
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

    /**
     * Fenced append participating in a caller-managed JDBC transaction (RFC-028 §3.1).
     *
     * <p>Executes entirely on {@code conn} without committing, rolling back, or closing it, so
     * callers such as {@code JdbcToolExecutionJournal} can atomically commit a tool journal row
     * together with a {@link SessionEntry.StatePatchEntry} or {@link SessionEntry.ProfileChangeEntry}
     * in a single database transaction.</p>
     *
     * @throws StaleSessionWriteException if {@code expectedEpoch > 0} and the authoritative fencing
     *                                    epoch is already greater than {@code expectedEpoch}
     */
    public SessionEntry appendToLeafFencedInTransaction(
            Connection conn,
            String sessionId,
            long expectedEpoch,
            Function<String, SessionEntry> entryFactory
    ) {
        Objects.requireNonNull(conn, "conn");
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entryFactory, "entryFactory");
        try {
            return appendToLeafOnConnection(conn, sessionId, false, null, expectedEpoch, entryFactory).entry();
        } catch (SessionException se) {
            throw se;
        } catch (Exception e) {
            throw wrapException("Failed to append entry in transaction to session " + sessionId, e);
        }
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
        String errorMessage = "Failed to append entry atomically to session " + sessionId;

        AppendCommitResult committed = JdbcSupport.inTransaction(
                dataSource,
                conn -> appendToLeafOnConnection(
                        conn, sessionId, checkExpectedLeaf, expectedLeafId, expectedEpoch, entryFactory),
                MAX_AUTO_CREATE_RETRIES,
                this::isDuplicateKeyException,
                e -> wrapException(errorMessage, e),
                () -> new SessionException("Exceeded retries auto-creating session during appendToLeaf: " + sessionId));
        clearPendingEpochIfAtMost(sessionId, committed.epoch());
        return committed.entry();
    }

    private AppendCommitResult appendToLeafOnConnection(
            Connection conn,
            String sessionId,
            boolean checkExpectedLeaf,
            String expectedLeafId,
            long expectedEpoch,
            Function<String, SessionEntry> entryFactory
    ) throws SQLException {
        long leaseEpoch = expectedEpoch > 0L ? readGuardEpoch(conn, sessionId) : 0L;
        SessionLockState state = lockSessionRow(conn, sessionId);
        String currentLeaf = state.exists() ? state.activeLeafId() : null;
        long currentEpoch = Math.max(
                state.exists() ? state.fencingEpoch() : pendingEpoch(sessionId),
                leaseEpoch);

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

        long targetEpoch = Math.max(currentEpoch, Math.max(0L, expectedEpoch));
        if (!state.exists()) {
            insertSessionHeader(conn, SessionHeader.defaults(sessionId),
                    entry.timestamp(), null, null, 0L, null, 0L, EMPTY_SNAPSHOT_JSON, 0, targetEpoch);
        }

        long insertedSeq = insertEntry(conn, sessionId, entry);
        int updated = updateSessionAfterAppend(
                conn, sessionId, entry, insertedSeq, state, targetEpoch, expectedEpoch > 0L);
        if (updated == 0 && expectedEpoch > 0L) {
            throw new StaleSessionWriteException(sessionId, null, expectedEpoch,
                    "Fencing epoch advanced concurrently for session '" + sessionId + "'");
        }
        return new AppendCommitResult(entry, targetEpoch);
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        return queryExecutor.currentLeafId(sessionId);
    }

    @Override
    public void setLeaf(String sessionId, String leafEntryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(leafEntryId, "leafEntryId");

        inTransaction(conn -> {
            SessionLockState state = lockSessionRow(conn, sessionId);
            if (!state.exists()) {
                throw new SessionException("Session not found: " + sessionId);
            }
            if (!queryExecutor.entryExists(conn, sessionId, leafEntryId)) {
                throw new SessionException("Entry not found in session " + sessionId + ": " + leafEntryId);
            }
            List<SessionEntry> branch = queryExecutor.extractBranch(conn, sessionId, leafEntryId);
            SessionProjection projection = SessionProjector.project(branch);
            BranchSnapshot snapshot = BranchSnapshot.fromProjection(projection);
            String title = projection.title();
            String windowStartId = SessionProjector.resolveWindowStartEntryId(branch);
            long leafSeq = queryExecutor.findEntrySeq(conn, sessionId, leafEntryId);
            long windowStartSeq = windowStartId != null
                    ? queryExecutor.findEntrySeq(conn, sessionId, windowStartId)
                    : 0L;
            Timestamp nowTs = toTimestamp(Instant.now());
            String sql = "UPDATE " + sessionsTable
                    + " SET active_leaf_id = ?, active_leaf_seq = ?, window_start_entry_id = ?,"
                    + " window_start_seq = ?, title = ?, head_snapshot_json = ?,"
                    + " updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END"
                    + " WHERE session_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, leafEntryId);
                ps.setLong(2, leafSeq);
                ps.setString(3, windowStartId);
                ps.setLong(4, windowStartSeq);
                ps.setString(5, title);
                ps.setString(6, SessionJsonCodec.encodeBranchSnapshot(snapshot));
                JdbcSupport.setTimestampUtc(ps, 7, nowTs);
                JdbcSupport.setTimestampUtc(ps, 8, nowTs);
                ps.setString(9, sessionId);
                ps.executeUpdate();
            }
            return null;
        }, "Failed to set leaf for session " + sessionId);
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        try (Connection conn = dataSource.getConnection()) {
            return queryExecutor.extractBranch(conn, sessionId, leafEntryId);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading branch for session " + sessionId, e);
        }
    }

    @Override
    public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        return queryExecutor.loadActiveWindow(sessionId);
    }

    /** Reads the active branch on the caller's transaction without borrowing another connection. */
    public Optional<ActiveSessionWindow> loadActiveWindowInTransaction(Connection conn, String sessionId)
            throws SQLException {
        SessionHeader.requireSafeSessionId(sessionId);
        return queryExecutor.loadActiveWindow(conn, sessionId);
    }

    @Override
    public Optional<SessionHead> loadHead(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        return queryExecutor.loadHead(sessionId);
    }

    @Override
    public Optional<String> findSessionIdByApprovalId(String approvalId) {
        return queryExecutor.findSessionIdByApprovalId(approvalId);
    }

    @Override
    public List<SessionEntry> getAllEntries(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        return queryExecutor.getAllEntries(sessionId);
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
            SessionHeader sourceHeader = queryExecutor.readHeader(conn, sourceSessionId)
                    .orElseThrow(() -> new SessionException("Source session not found: " + sourceSessionId));

            if (fromEntryId != null && !queryExecutor.entryExists(conn, sourceSessionId, fromEntryId)) {
                throw new SessionException(
                        "Source entry not found in session " + sourceSessionId + ": " + fromEntryId);
            }

            List<SessionEntry> branch = queryExecutor.extractBranch(conn, sourceSessionId, fromEntryId);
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
            SessionProjection projection = SessionProjector.project(branch);
            BranchSnapshot snapshot = BranchSnapshot.fromProjection(projection);
            String title = projection.title();
            String windowStartId = SessionProjector.resolveWindowStartEntryId(branch);
            String snapshotJson = branch.isEmpty() ? EMPTY_SNAPSHOT_JSON : SessionJsonCodec.encodeBranchSnapshot(snapshot);
            try {
                insertSessionHeader(conn, targetHeader, targetHeader.createdAt(), title,
                        leafId, 0L, windowStartId, 0L, snapshotJson, branch.size(), 0L);
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    throw new SessionException("Target session already exists: " + targetHeader.id(), e);
                }
                throw e;
            }
            long lastSeq = 0L;
            long windowStartSeq = 0L;
            for (SessionEntry entry : branch) {
                long seq = insertEntry(conn, targetHeader.id(), entry);
                lastSeq = seq;
                if (windowStartId != null && windowStartId.equals(entry.id())) {
                    windowStartSeq = seq;
                }
            }
            if (!branch.isEmpty()) {
                String updSeqSql = "UPDATE " + sessionsTable
                        + " SET active_leaf_seq = ?, window_start_seq = ? WHERE session_id = ?";
                try (PreparedStatement ps = conn.prepareStatement(updSeqSql)) {
                    ps.setLong(1, lastSeq);
                    ps.setLong(2, windowStartSeq);
                    ps.setString(3, targetHeader.id());
                    ps.executeUpdate();
                }
            }
            return targetHeader.id();
        }, "Failed to fork session " + sourceSessionId);
    }

    @Override
    public List<SessionSummary> list(SessionQuery query) {
        return queryExecutor.list(query);
    }

    @Override
    public boolean delete(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        boolean deleted = inTransaction(conn -> {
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
        clearPendingEpoch(sessionId);
        return deleted;
    }

    private long readGuardEpoch(Connection conn, String sessionId) throws SQLException {
        if (fencingGuard == null) {
            return 0L;
        }
        return Math.max(0L, fencingGuard.lockAndReadAuthoritativeEpoch(conn, sessionId));
    }

    private long pendingEpoch(String sessionId) {
        pendingEpochsLock.lock();
        try {
            return pendingFencingEpochs.getOrDefault(sessionId, 0L);
        } finally {
            pendingEpochsLock.unlock();
        }
    }

    private void clearPendingEpoch(String sessionId) {
        pendingEpochsLock.lock();
        try {
            pendingFencingEpochs.remove(sessionId);
        } finally {
            pendingEpochsLock.unlock();
        }
    }

    private void clearPendingEpochIfAtMost(String sessionId, long floorEpoch) {
        pendingEpochsLock.lock();
        try {
            Long existing = pendingFencingEpochs.get(sessionId);
            if (existing != null && existing <= floorEpoch) {
                pendingFencingEpochs.remove(sessionId);
            }
        } finally {
            pendingEpochsLock.unlock();
        }
    }

    private SessionLockState lockSessionRow(Connection conn, String sessionId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT active_leaf_id, fencing_epoch, head_snapshot_json FROM ")
                .append(SqlDialect.formatTableWithLockHint(sessionsTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new SessionLockState(false, null, 0L, null);
                }
                return new SessionLockState(true, rs.getString(1), rs.getLong(2), rs.getString(3));
            }
        }
    }

    private void insertSessionHeader(
            Connection conn,
            SessionHeader header,
            Instant updatedAt,
            String title,
            String leafEntryId,
            long activeLeafSeq,
            String windowStartEntryId,
            long windowStartSeq,
            String headSnapshotJson,
            int entryCount,
            long fencingEpoch
    ) throws SQLException {
        String sql = "INSERT INTO " + sessionsTable + " ("
                + "session_id, version, tenant_id, principal_id, agent_id, session_key, "
                + "parent_session_id, parent_entry_id, title, active_leaf_id, active_leaf_seq, "
                + "window_start_entry_id, window_start_seq, head_snapshot_json, entry_count, "
                + "fencing_epoch, metadata_json, created_at, updated_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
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
            ps.setLong(11, activeLeafSeq);
            ps.setString(12, windowStartEntryId);
            ps.setLong(13, windowStartSeq);
            ps.setString(14, headSnapshotJson);
            ps.setInt(15, entryCount);
            ps.setLong(16, fencingEpoch);
            ps.setString(17, SessionJsonCodec.encodeMetadata(header.metadata()));
            JdbcSupport.setTimestampUtc(ps, 18, toTimestamp(header.createdAt()));
            JdbcSupport.setTimestampUtc(ps, 19, toTimestamp(updatedAt != null ? updatedAt : header.createdAt()));
            ps.executeUpdate();
        }
    }

    private long insertEntry(Connection conn, String sessionId, SessionEntry entry) throws SQLException {
        String payloadJson = SessionJsonCodec.encodeEntry(entry);
        String searchable = SessionProjector.searchableText(entry);
        String approvalId = entry instanceof SessionEntry.PendingApprovalEntry pa ? pa.approvalId() : null;
        String sql = "INSERT INTO " + entriesTable + " ("
                + "entry_id, session_id, parent_id, entry_type, approval_id, payload_json, searchable_text, created_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = dialect.usesColumnNameForGeneratedKey()
                ? conn.prepareStatement(sql, new String[]{"seq_no"})
                : conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, entry.id());
            ps.setString(2, sessionId);
            ps.setString(3, entry.parentId());
            ps.setString(4, entryTypeName(entry));
            ps.setString(5, approvalId);
            ps.setString(6, payloadJson);
            ps.setString(7, searchable.isBlank() ? null : searchable);
            JdbcSupport.setTimestampUtc(ps, 8, toTimestamp(entry.timestamp()));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
            return queryExecutor.findEntrySeq(conn, sessionId, entry.id());
        } catch (SQLException e) {
            if (dialect.isDuplicateKeyException(e)) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId, e);
            }
            throw e;
        }
    }

    private int updateSessionAfterAppend(
            Connection conn,
            String sessionId,
            SessionEntry entry,
            long insertedSeq,
            SessionLockState prevState,
            long targetEpoch,
            boolean checkEpochInWhere
    ) throws SQLException {
        String newTitle = entry instanceof SessionEntry.SessionInfoEntry si ? si.title() : null;
        boolean updateWindow = false;
        String newWindowStartId = null;
        long newWindowStartSeq = 0L;
        if (entry instanceof SessionEntry.CompactionEntry ce) {
            updateWindow = true;
            long firstKeptSeq = queryExecutor.findEntrySeq(conn, sessionId, ce.firstKeptEntryId());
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
            BranchSnapshot current = prevState.exists()
                    ? SessionJsonCodec.decodeBranchSnapshot(prevState.headSnapshotJson())
                    : BranchSnapshot.EMPTY;
            newSnapshotJson = SessionJsonCodec.encodeBranchSnapshot(current.apply(entry));
        }

        Timestamp entryTs = toTimestamp(entry.timestamp());
        StringBuilder sql = new StringBuilder("UPDATE " + sessionsTable + " SET "
                + "active_leaf_id = ?, "
                + "active_leaf_seq = ?, "
                + "entry_count = entry_count + 1, "
                + "updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END, "
                + "fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END");
        if (newTitle != null) {
            sql.append(", title = ?");
        }
        if (updateWindow) {
            sql.append(", window_start_entry_id = ?, window_start_seq = ?");
        }
        if (updateSnapshot) {
            sql.append(", head_snapshot_json = ?");
        }
        sql.append(" WHERE session_id = ?");
        if (checkEpochInWhere) {
            sql.append(" AND fencing_epoch <= ?");
        }

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            ps.setString(idx++, entry.id());
            ps.setLong(idx++, insertedSeq);
            JdbcSupport.setTimestampUtc(ps, idx++, entryTs);
            JdbcSupport.setTimestampUtc(ps, idx++, entryTs);
            ps.setLong(idx++, targetEpoch);
            ps.setLong(idx++, targetEpoch);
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
            ps.setString(idx++, sessionId);
            if (checkEpochInWhere) {
                ps.setLong(idx, targetEpoch);
            }
            return ps.executeUpdate();
        }
    }

    private void recomputeAndUpdateSessionAfterBranchAppend(
            Connection conn,
            String sessionId,
            SessionEntry entry,
            long insertedSeq,
            long targetEpoch
    ) throws SQLException {
        List<SessionEntry> branch = queryExecutor.extractBranch(conn, sessionId, entry.id());
        SessionProjection projection = SessionProjector.project(branch);
        BranchSnapshot snapshot = BranchSnapshot.fromProjection(projection);
        String windowStartId = SessionProjector.resolveWindowStartEntryId(branch);
        long windowStartSeq = windowStartId != null
                ? queryExecutor.findEntrySeq(conn, sessionId, windowStartId)
                : 0L;
        Timestamp entryTs = toTimestamp(entry.timestamp());
        String sql = "UPDATE " + sessionsTable + " SET "
                + "active_leaf_id = ?, active_leaf_seq = ?, "
                + "window_start_entry_id = ?, window_start_seq = ?, "
                + "title = ?, head_snapshot_json = ?, "
                + "entry_count = entry_count + 1, "
                + "updated_at = CASE WHEN updated_at < ? THEN ? ELSE updated_at END, "
                + "fencing_epoch = CASE WHEN fencing_epoch < ? THEN ? ELSE fencing_epoch END "
                + "WHERE session_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setLong(2, insertedSeq);
            ps.setString(3, windowStartId);
            ps.setLong(4, windowStartSeq);
            ps.setString(5, projection.title());
            ps.setString(6, SessionJsonCodec.encodeBranchSnapshot(snapshot));
            JdbcSupport.setTimestampUtc(ps, 7, entryTs);
            JdbcSupport.setTimestampUtc(ps, 8, entryTs);
            ps.setLong(9, targetEpoch);
            ps.setLong(10, targetEpoch);
            ps.setString(11, sessionId);
            ps.executeUpdate();
        }
    }

    private <T> T inTransaction(JdbcSupport.SqlWork<T> work, String errorMessage) {
        return JdbcSupport.inTransaction(dataSource, work, e -> wrapException(errorMessage, e));
    }

    private boolean isDuplicateKeyException(Exception e) {
        return e instanceof SQLException se && dialect.isDuplicateKeyException(se);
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

    private static Timestamp toTimestamp(Instant instant) {
        return Timestamp.from(Objects.requireNonNull(instant, "instant"));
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

    private record SessionLockState(
            boolean exists,
            String activeLeafId,
            long fencingEpoch,
            String headSnapshotJson
    ) {}

    private record EpochAdvanceResult(long epoch, boolean persisted) {}

    private record AppendCommitResult(SessionEntry entry, long epoch) {}

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private boolean schemaAutoInit = false;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private JdbcFencingGuard fencingGuard;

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

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = SqlDialect.normalizeTablePrefix(tablePrefix);
            return this;
        }

        public Builder fencingGuard(JdbcFencingGuard fencingGuard) {
            this.fencingGuard = fencingGuard;
            return this;
        }

        public JdbcSessionStore build() {
            return new JdbcSessionStore(this);
        }
    }
}
