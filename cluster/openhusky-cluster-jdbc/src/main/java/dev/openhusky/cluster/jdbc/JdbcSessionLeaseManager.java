package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcFencingGuard;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDBC distributed {@link SessionLeaseManager} backed by {@code openhusky_session_leases}
 * (RFC-014 upgraded by RFC-028 §1, §4.1).
 *
 * <p>Guarantees cluster-wide mutual exclusion, DB-clock authority when {@code clock == null},
 * and immediate monotonic {@code fencing_token = max(leaseEpoch, sessionEpoch) + 1} advancement
 * on every acquisition, {@link SessionLease#close() release}, {@link #releaseAllForOwner},
 * yield, and stale reclamation — immediately fencing late writers across {@code SessionStore},
 * {@code TurnStore}, and {@code ToolExecutionJournal}.</p>
 */
public final class JdbcSessionLeaseManager implements SessionLeaseManager {

    /**
     * Safe past timestamp valid across PostgreSQL, H2, and MySQL TIMESTAMP columns
     * (MySQL requires >= 1970-01-01 00:00:01 UTC).
     */
    private static final Instant SAFE_RELEASED_EPOCH = Instant.parse("1970-01-02T00:00:00Z");
    private static final int MAX_ADOPTION_LOCK_RETRIES = 5;

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String sessionTablePrefix;
    private final String leasesTable;
    private final String sessionsTable;
    private final Clock clock;
    private volatile boolean sessionsTableVerified;

    private JdbcSessionLeaseManager(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.sessionTablePrefix = builder.sessionTablePrefix != null
                ? SqlDialect.normalizeTablePrefix(builder.sessionTablePrefix)
                : this.tablePrefix;
        this.leasesTable = this.tablePrefix + "session_leases";
        this.sessionsTable = this.sessionTablePrefix + "sessions";
        this.clock = builder.clock;
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initLeaseTable(this.dataSource, this.dialect, this.tablePrefix);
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

    public String tablePrefix() {
        return tablePrefix;
    }

    public String sessionTablePrefix() {
        return sessionTablePrefix;
    }

    /**
     * Returns the explicit test {@link Clock}, or {@code null} when using authoritative DB server
     * {@code CURRENT_TIMESTAMP} (the production default).
     */
    public Clock clock() {
        return clock;
    }

    /**
     * Returns a transactional {@link JdbcFencingGuard} that locks and reads this lease manager's
     * authoritative {@code fencing_token} on the caller's active JDBC transaction BEFORE
     * {@code openhusky_sessions} is locked (enforcing strict {@code leases -> sessions} lock order).
     */
    public JdbcFencingGuard fencingGuard() {
        return this::lockAndReadFencingTokenInTransaction;
    }

    /**
     * Resolves the authoritative current timestamp on {@code conn}: uses {@code nowOverride} if
     * supplied, else the explicit test {@link Clock} if configured, else DB server
     * {@code CURRENT_TIMESTAMP}.
     */
    public Instant resolveNow(Connection conn, Instant nowOverride) throws SQLException {
        return JdbcDurableSupport.resolveNow(conn, dialect, clock, nowOverride);
    }

    @Override
    public Optional<SessionLease> tryAcquire(String sessionId, String ownerId, String operation, Duration ttl) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            if (originalAutoCommit) {
                conn.setAutoCommit(false);
            }
            try {
                Instant now = resolveNow(conn, null);
                Optional<SessionLease> acquired = tryAcquireInTransaction(
                        conn, sessionId, ownerId, operation, ttl, now);
                conn.commit();
                return acquired;
            } catch (Exception e) {
                JdbcSupport.rollbackQuietly(conn);
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("Failed to acquire JDBC lease for session " + sessionId, e);
            } finally {
                if (originalAutoCommit) {
                    JdbcSupport.restoreAutoCommitQuietly(conn);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error acquiring lease for session " + sessionId, e);
        }
    }

    /**
     * Caller-managed transactional lease acquisition (RFC-028 §4.1): acquires {@code openhusky_session_leases}
     * on {@code conn} without committing, rolling back, or closing {@code conn}, preserving
     * {@code max(leaseEpoch, sessionEpoch) + 1} and canonical {@code leases -> sessions} lock order.
     */
    public Optional<SessionLease> tryAcquireInTransaction(
            Connection conn,
            String sessionId,
            String ownerId,
            String operation,
            Duration ttl,
            Instant nowOverride
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }

        Instant now = resolveNow(conn, nowOverride);
        Instant newExpiresAt = JdbcDurableSupport.truncateMicros(now.plus(ttl));
        Timestamp nowTs = Timestamp.from(now);
        Timestamp newExpiresTs = Timestamp.from(newExpiresAt);

        boolean rowExists = false;
        long currentToken = 0L;
        Instant currentExpiresAt = null;

        StringBuilder selectSql = new StringBuilder("SELECT fencing_token, expires_at FROM ")
                .append(SqlDialect.formatTableWithLockHint(leasesTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(selectSql);
        try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    rowExists = true;
                    currentToken = rs.getLong(1);
                    currentExpiresAt = JdbcSupport.getInstantUtc(rs, 2);
                }
            }
        }

        if (rowExists) {
            if (currentExpiresAt != null && currentExpiresAt.isAfter(now)) {
                return Optional.empty();
            }
            SessionEpochProbe sessionProbe = probeAndLockSessionEpoch(conn, sessionId);
            long currentSessionEpoch = sessionProbe.rowExists() ? sessionProbe.fencingEpoch() : 0L;
            long nextToken = Math.max(currentToken, currentSessionEpoch) + 1L;
            String updateSql = "UPDATE " + leasesTable
                    + " SET owner_id = ?, operation = ?, fencing_token = ?, expires_at = ?, updated_at = ?"
                    + " WHERE session_id = ? AND fencing_token = ?";
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, ownerId);
                ps.setString(2, operation);
                ps.setLong(3, nextToken);
                JdbcSupport.setTimestampUtc(ps, 4, newExpiresTs);
                JdbcSupport.setTimestampUtc(ps, 5, nowTs);
                ps.setString(6, sessionId);
                ps.setLong(7, currentToken);
                updated = ps.executeUpdate();
            }
            if (updated == 1) {
                if (sessionProbe.rowExists()) {
                    advanceSessionFencingEpoch(conn, sessionId, nextToken);
                }
                return Optional.of(new JdbcSessionLease(
                        this, sessionId, ownerId, operation, nextToken, newExpiresAt));
            }
            return Optional.empty();
        } else {
            SessionEpochProbe sessionProbe = probeAndLockSessionEpoch(conn, sessionId);
            long currentSessionEpoch = sessionProbe.rowExists() ? sessionProbe.fencingEpoch() : 0L;
            long nextToken = Math.max(0L, currentSessionEpoch) + 1L;
            String insertSql = "INSERT INTO " + leasesTable
                    + " (session_id, owner_id, operation, fencing_token, expires_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?)";
            Savepoint sp = conn.setSavepoint();
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, sessionId);
                ps.setString(2, ownerId);
                ps.setString(3, operation);
                ps.setLong(4, nextToken);
                JdbcSupport.setTimestampUtc(ps, 5, newExpiresTs);
                JdbcSupport.setTimestampUtc(ps, 6, nowTs);
                ps.executeUpdate();
                JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    JdbcDurableSupport.rollbackToSavepointQuietly(conn, sp);
                    JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                    return Optional.empty();
                }
                throw e;
            }
            if (sessionProbe.rowExists()) {
                advanceSessionFencingEpoch(conn, sessionId, nextToken);
            }
            return Optional.of(new JdbcSessionLease(
                    this, sessionId, ownerId, operation, nextToken, newExpiresAt));
        }
    }

    /**
     * Caller-managed transactional lease expiration and immediate fencing epoch advancement
     * ({@code max(leaseEpoch, sessionEpoch) + 1}, RFC-028 §4.1).
     *
     * <p>When {@code expectedOwnerId != null} or {@code expectedFencingToken > 0}, verifies ownership
     * before advancing. When {@code requireExpired == true}, also verifies {@code expires_at <= now}
     * (for {@code reclaimStaleRunning}). Returns the newly persisted fencing token, or {@code -1L}
     * if any predicate failed.</p>
     */
    public long advanceFencingEpochInTransaction(
            Connection conn,
            String sessionId,
            String expectedOwnerId,
            long expectedFencingToken,
            boolean requireExpired,
            Instant nowOverride
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(sessionId, "sessionId");
        Instant now = resolveNow(conn, nowOverride);
        Timestamp nowTs = Timestamp.from(now);
        Timestamp releasedTs = Timestamp.from(releasedTimestampFor(now));

        StringBuilder selectSql = new StringBuilder("SELECT owner_id, fencing_token, expires_at FROM ")
                .append(SqlDialect.formatTableWithLockHint(leasesTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(selectSql);

        boolean rowExists = false;
        String currentOwner = null;
        long currentToken = 0L;
        Instant currentExpiresAt = null;
        try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    rowExists = true;
                    currentOwner = rs.getString(1);
                    currentToken = rs.getLong(2);
                    currentExpiresAt = JdbcSupport.getInstantUtc(rs, 3);
                }
            }
        }

        if (rowExists) {
            if (expectedOwnerId != null && !expectedOwnerId.equals(currentOwner)) {
                return -1L;
            }
            if (expectedFencingToken > 0L && currentToken != expectedFencingToken) {
                return -1L;
            }
            if (requireExpired && currentExpiresAt != null && currentExpiresAt.isAfter(now)) {
                return -1L;
            }
            SessionEpochProbe sessionProbe = probeAndLockSessionEpoch(conn, sessionId);
            long currentSessionEpoch = sessionProbe.rowExists() ? sessionProbe.fencingEpoch() : 0L;
            long nextToken = Math.max(currentToken, currentSessionEpoch) + 1L;
            String updateSql = "UPDATE " + leasesTable
                    + " SET fencing_token = ?, expires_at = ?, updated_at = ?"
                    + " WHERE session_id = ? AND fencing_token = ?";
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setLong(1, nextToken);
                JdbcSupport.setTimestampUtc(ps, 2, releasedTs);
                JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                ps.setString(4, sessionId);
                ps.setLong(5, currentToken);
                updated = ps.executeUpdate();
            }
            if (updated != 1) {
                return -1L;
            }
            if (sessionProbe.rowExists()) {
                advanceSessionFencingEpoch(conn, sessionId, nextToken);
            }
            return nextToken;
        } else {
            if (expectedOwnerId != null || (expectedFencingToken > 0L && !requireExpired)) {
                return -1L;
            }
            SessionEpochProbe sessionProbe = probeAndLockSessionEpoch(conn, sessionId);
            long currentSessionEpoch = sessionProbe.rowExists() ? sessionProbe.fencingEpoch() : 0L;
            long nextToken = Math.max(Math.max(0L, expectedFencingToken), currentSessionEpoch) + 1L;
            String insertSql = "INSERT INTO " + leasesTable
                    + " (session_id, owner_id, operation, fencing_token, expires_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?)";
            Savepoint sp = conn.setSavepoint();
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, sessionId);
                ps.setString(2, "fenced");
                ps.setString(3, "fence");
                ps.setLong(4, nextToken);
                JdbcSupport.setTimestampUtc(ps, 5, releasedTs);
                JdbcSupport.setTimestampUtc(ps, 6, nowTs);
                ps.executeUpdate();
                JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    JdbcDurableSupport.rollbackToSavepointQuietly(conn, sp);
                    JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                    return -1L;
                }
                throw e;
            }
            if (sessionProbe.rowExists()) {
                advanceSessionFencingEpoch(conn, sessionId, nextToken);
            }
            return nextToken;
        }
    }

    /**
     * Unconditionally advances the fencing epoch and expires any active lease on {@code conn}.
     */
    public long advanceFencingEpochInTransaction(Connection conn, String sessionId, Instant nowOverride)
            throws SQLException {
        return advanceFencingEpochInTransaction(conn, sessionId, null, 0L, false, nowOverride);
    }

    /**
     * Caller-managed transactional lease renewal verifying {@code (sessionId, ownerId, fencingToken)}
     * and {@code expires_at > now}.
     */
    public boolean renewInTransaction(
            Connection conn,
            String sessionId,
            String ownerId,
            long fencingToken,
            Duration ttl,
            Instant nowOverride
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }
        Instant now = resolveNow(conn, nowOverride);
        Instant newExpiresAt = JdbcDurableSupport.truncateMicros(now.plus(ttl));
        String sql = "UPDATE " + leasesTable
                + " SET expires_at = ?, updated_at = ?"
                + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ? AND expires_at > ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(newExpiresAt));
            JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
            ps.setString(3, sessionId);
            ps.setString(4, ownerId);
            ps.setLong(5, fencingToken);
            JdbcSupport.setTimestampUtc(ps, 6, Timestamp.from(now));
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * Locks {@code openhusky_session_leases} for {@code sessionId} during first-time durable
     * adoption (RFC-028 §3.2) without leaving an active lease after commit:
     * <ul>
     *   <li>If an unexpired lease row exists, throws {@link SessionBusyException}.</li>
     *   <li>If no lease row exists yet, inserts an already-expired sentinel row (seeded with the
     *       session's current {@code fencing_epoch}) so concurrent inline acquisitions and concurrent
     *       durable adoptions strictly serialize on this row lock.</li>
     * </ul>
     */
    public void lockForDurableAdoptionInTransaction(
            Connection conn,
            String sessionId,
            Instant nowOverride
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(sessionId, "sessionId");
        Instant now = resolveNow(conn, nowOverride);
        Timestamp nowTs = Timestamp.from(now);
        Timestamp releasedTs = Timestamp.from(releasedTimestampFor(now));

        StringBuilder selectSql = new StringBuilder("SELECT expires_at FROM ")
                .append(SqlDialect.formatTableWithLockHint(leasesTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(selectSql);

        for (int attempt = 0; attempt < MAX_ADOPTION_LOCK_RETRIES; attempt++) {
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        Instant expiresAt = JdbcSupport.getInstantUtc(rs, 1);
                        if (expiresAt != null && expiresAt.isAfter(now)) {
                            throw new SessionBusyException(sessionId, "durable-adopt",
                                    "Session '" + sessionId + "' currently holds an active inline lease");
                        }
                        return; // Row exists, is expired, and is now exclusively locked by this TX
                    }
                }
            }
            SessionEpochProbe sessionProbe = probeAndLockSessionEpoch(conn, sessionId);
            long initialToken = sessionProbe.rowExists() ? sessionProbe.fencingEpoch() : 0L;
            String insertSql = "INSERT INTO " + leasesTable
                    + " (session_id, owner_id, operation, fencing_token, expires_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?)";
            Savepoint sp = conn.setSavepoint();
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, sessionId);
                ps.setString(2, "durable-adopt");
                ps.setString(3, "adopt");
                ps.setLong(4, initialToken);
                JdbcSupport.setTimestampUtc(ps, 5, releasedTs);
                JdbcSupport.setTimestampUtc(ps, 6, nowTs);
                ps.executeUpdate();
                JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                return;
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    JdbcDurableSupport.rollbackToSavepointQuietly(conn, sp);
                    JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                    continue;
                }
                throw e;
            }
        }
        throw new SessionBusyException(sessionId, "durable-adopt",
                "Concurrent lease contention while adopting session '" + sessionId + "'");
    }

    /**
     * Locks the lease row {@code FOR UPDATE} on {@code conn} and returns its authoritative
     * {@code fencing_token}, or {@code 0L} if no row exists.
     */
    public long lockAndReadFencingTokenInTransaction(Connection conn, String sessionId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT fencing_token FROM ")
                .append(SqlDialect.formatTableWithLockHint(leasesTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    @Override
    public boolean isLeased(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String sql = "SELECT 1 FROM " + leasesTable + " WHERE session_id = ? AND expires_at > ?";
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, null);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sessionId);
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error checking lease for session " + sessionId, e);
        }
    }

    @Override
    public void releaseAllForOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            if (originalAutoCommit) {
                conn.setAutoCommit(false);
            }
            try {
                Instant now = resolveNow(conn, null);
                Timestamp nowTs = Timestamp.from(now);
                Timestamp releasedTs = Timestamp.from(releasedTimestampFor(now));

                StringBuilder selectSql = new StringBuilder("SELECT session_id, fencing_token FROM ")
                        .append(SqlDialect.formatTableWithLockHint(leasesTable, dialect))
                        .append(" WHERE owner_id = ? AND expires_at > ? ORDER BY session_id ASC");
                dialect.appendForUpdate(selectSql);

                List<OwnedLeaseRow> owned = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                    ps.setString(1, ownerId);
                    JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            owned.add(new OwnedLeaseRow(rs.getString(1), rs.getLong(2)));
                        }
                    }
                }

                String updateSql = "UPDATE " + leasesTable
                        + " SET fencing_token = ?, expires_at = ?, updated_at = ?"
                        + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ?";
                for (OwnedLeaseRow row : owned) {
                    SessionEpochProbe sessionProbe = probeAndLockSessionEpoch(conn, row.sessionId());
                    long currentSessionEpoch = sessionProbe.rowExists() ? sessionProbe.fencingEpoch() : 0L;
                    long nextToken = Math.max(row.fencingToken(), currentSessionEpoch) + 1L;
                    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                        ps.setLong(1, nextToken);
                        JdbcSupport.setTimestampUtc(ps, 2, releasedTs);
                        JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                        ps.setString(4, row.sessionId());
                        ps.setString(5, ownerId);
                        ps.setLong(6, row.fencingToken());
                        int updated = ps.executeUpdate();
                        if (updated == 1 && sessionProbe.rowExists()) {
                            advanceSessionFencingEpoch(conn, row.sessionId(), nextToken);
                        }
                    }
                }
                conn.commit();
            } catch (Exception e) {
                JdbcSupport.rollbackQuietly(conn);
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("JDBC error releasing leases for owner " + ownerId, e);
            } finally {
                if (originalAutoCommit) {
                    JdbcSupport.restoreAutoCommitQuietly(conn);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error releasing leases for owner " + ownerId, e);
        }
    }

    private boolean renewLease(JdbcSessionLease lease, Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }
        if (lease.released) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, null);
            Instant newExpiresAt = JdbcDurableSupport.truncateMicros(now.plus(ttl));
            String sql = "UPDATE " + leasesTable
                    + " SET expires_at = ?, updated_at = ?"
                    + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ? AND expires_at > ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(newExpiresAt));
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.setString(3, lease.sessionId);
                ps.setString(4, lease.ownerId);
                ps.setLong(5, lease.fencingToken);
                JdbcSupport.setTimestampUtc(ps, 6, Timestamp.from(now));
                int updated = ps.executeUpdate();
                if (updated == 1) {
                    lease.expiresAt = newExpiresAt;
                    return true;
                }
                return false;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error renewing lease for session " + lease.sessionId, e);
        }
    }

    private boolean isLeaseValid(JdbcSessionLease lease) {
        if (lease.released) {
            return false;
        }
        String sql = "SELECT 1 FROM " + leasesTable
                + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ? AND expires_at > ?";
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, null);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, lease.sessionId);
                ps.setString(2, lease.ownerId);
                ps.setLong(3, lease.fencingToken);
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error validating lease for session " + lease.sessionId, e);
        }
    }

    private void releaseLease(JdbcSessionLease lease) {
        if (lease.released) {
            return;
        }
        lease.released = true;
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            if (originalAutoCommit) {
                conn.setAutoCommit(false);
            }
            try {
                Instant now = resolveNow(conn, null);
                advanceFencingEpochInTransaction(
                        conn, lease.sessionId, lease.ownerId, lease.fencingToken, false, now);
                conn.commit();
            } catch (Exception e) {
                JdbcSupport.rollbackQuietly(conn);
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("JDBC error releasing lease for session " + lease.sessionId, e);
            } finally {
                if (originalAutoCommit) {
                    JdbcSupport.restoreAutoCommitQuietly(conn);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error releasing lease for session " + lease.sessionId, e);
        }
    }

    private SessionEpochProbe probeAndLockSessionEpoch(Connection conn, String sessionId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT fencing_epoch FROM ")
                .append(SqlDialect.formatTableWithLockHint(sessionsTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(sql);
        if (sessionsTableVerified) {
            return querySessionEpoch(conn, sql.toString(), sessionId);
        }
        Savepoint savepoint = conn.setSavepoint();
        try {
            SessionEpochProbe result = querySessionEpoch(conn, sql.toString(), sessionId);
            sessionsTableVerified = true;
            JdbcDurableSupport.releaseSavepointQuietly(conn, savepoint);
            return result;
        } catch (SQLException e) {
            if (isMissingTableException(e)) {
                JdbcDurableSupport.rollbackToSavepointQuietly(conn, savepoint);
                JdbcDurableSupport.releaseSavepointQuietly(conn, savepoint);
                return SessionEpochProbe.TABLE_ABSENT;
            }
            throw e;
        }
    }

    private static SessionEpochProbe querySessionEpoch(Connection conn, String sql, String sessionId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return SessionEpochProbe.ROW_ABSENT;
                }
                return new SessionEpochProbe(true, true, rs.getLong(1));
            }
        }
    }

    private void advanceSessionFencingEpoch(Connection conn, String sessionId, long nextToken) throws SQLException {
        String sql = "UPDATE " + sessionsTable
                + " SET fencing_epoch = ? WHERE session_id = ? AND fencing_epoch < ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextToken);
            ps.setString(2, sessionId);
            ps.setLong(3, nextToken);
            ps.executeUpdate();
        }
    }

    private static boolean isMissingTableException(SQLException e) {
        SQLException current = e;
        while (current != null) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if ("42P01".equals(state) || "42S02".equals(state)
                    || code == 1146 || code == 42102 || code == 42104 || code == 942 || code == 208) {
                return true;
            }
            if (state != null && state.startsWith("42")) {
                String msg = current.getMessage() == null ? "" : current.getMessage().toLowerCase(Locale.ROOT);
                if (msg.contains("not found") || msg.contains("does not exist") || msg.contains("doesn't exist")) {
                    return true;
                }
            }
            current = current.getNextException();
        }
        return false;
    }

    private record OwnedLeaseRow(String sessionId, long fencingToken) {}

    private record SessionEpochProbe(boolean tablePresent, boolean rowExists, long fencingEpoch) {
        static final SessionEpochProbe TABLE_ABSENT = new SessionEpochProbe(false, false, 0L);
        static final SessionEpochProbe ROW_ABSENT = new SessionEpochProbe(true, false, 0L);
    }

    private static Instant releasedTimestampFor(Instant now) {
        return now.isAfter(SAFE_RELEASED_EPOCH) ? SAFE_RELEASED_EPOCH : now.minusSeconds(1);
    }

    private static final class JdbcSessionLease implements SessionLease {
        private final JdbcSessionLeaseManager manager;
        private final String sessionId;
        private final String ownerId;
        private final String operation;
        private final long fencingToken;
        private volatile Instant expiresAt;
        private volatile boolean released;

        private JdbcSessionLease(
                JdbcSessionLeaseManager manager,
                String sessionId,
                String ownerId,
                String operation,
                long fencingToken,
                Instant expiresAt
        ) {
            this.manager = manager;
            this.sessionId = sessionId;
            this.ownerId = ownerId;
            this.operation = operation;
            this.fencingToken = fencingToken;
            this.expiresAt = expiresAt;
        }

        @Override
        public String sessionId() {
            return sessionId;
        }

        @Override
        public String ownerId() {
            return ownerId;
        }

        @Override
        public String operation() {
            return operation;
        }

        @Override
        public long fencingToken() {
            return fencingToken;
        }

        @Override
        public Instant expiresAt() {
            return expiresAt;
        }

        @Override
        public boolean renew(Duration ttl) {
            return manager.renewLease(this, ttl);
        }

        @Override
        public boolean isValid() {
            return manager.isLeaseValid(this);
        }

        @Override
        public void close() {
            manager.releaseLease(this);
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private String sessionTablePrefix;
        private boolean schemaAutoInit = false;
        private Clock clock;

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

        public Builder sessionTablePrefix(String sessionTablePrefix) {
            this.sessionTablePrefix = sessionTablePrefix == null
                    ? null
                    : SqlDialect.normalizeTablePrefix(sessionTablePrefix);
            return this;
        }

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        /**
         * Explicit test {@link Clock}. Leave unset (default {@code null}) in production to use
         * database server {@code CURRENT_TIMESTAMP}.
         */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcSessionLeaseManager build() {
            return new JdbcSessionLeaseManager(this);
        }
    }
}
