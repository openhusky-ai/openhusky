package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.SqlDialect;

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
import java.util.Calendar;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;

/**
 * Pure-JDBC distributed {@link SessionLeaseManager} backed by {@code openhusky_session_leases}.
 *
 * <p>Guarantees cluster-wide mutual exclusion and strictly monotonic {@link SessionLease#fencingToken()}
 * values per {@code sessionId}. Releasing a lease expires its timestamp in place rather than deleting
 * the row, preserving monotonic token progression across re-acquisitions and takeovers.</p>
 */
public final class JdbcSessionLeaseManager implements SessionLeaseManager {

    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);
    /**
     * Safe past timestamp valid across PostgreSQL, H2, and MySQL TIMESTAMP columns (MySQL requires >= 1970-01-01 00:00:01 UTC).
     */
    private static final Instant SAFE_RELEASED_EPOCH = Instant.parse("1970-01-02T00:00:00Z");

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String leasesTable;
    private final Clock clock;

    private JdbcSessionLeaseManager(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.leasesTable = this.tablePrefix + "session_leases";
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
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

    @Override
    public Optional<SessionLease> tryAcquire(String sessionId, String ownerId, String operation, Duration ttl) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive: " + ttl);
        }

        Instant now = clock.instant();
        Instant newExpiresAt = now.plus(ttl);
        Timestamp nowTs = Timestamp.from(now);
        Timestamp newExpiresTs = Timestamp.from(newExpiresAt);

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            if (originalAutoCommit) {
                conn.setAutoCommit(false);
            }
            try {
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
                            currentExpiresAt = getInstantUtc(rs, 2);
                        }
                    }
                }

                if (rowExists) {
                    if (currentExpiresAt != null && currentExpiresAt.isAfter(now)) {
                        conn.commit();
                        return Optional.empty();
                    }
                    long nextToken = currentToken + 1L;
                    String updateSql = "UPDATE " + leasesTable
                            + " SET owner_id = ?, operation = ?, fencing_token = ?, expires_at = ?, updated_at = ?"
                            + " WHERE session_id = ? AND fencing_token = ?";
                    int updated;
                    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                        ps.setString(1, ownerId);
                        ps.setString(2, operation);
                        ps.setLong(3, nextToken);
                        setTimestampUtc(ps, 4, newExpiresTs);
                        setTimestampUtc(ps, 5, nowTs);
                        ps.setString(6, sessionId);
                        ps.setLong(7, currentToken);
                        updated = ps.executeUpdate();
                    }
                    conn.commit();
                    if (updated == 1) {
                        return Optional.of(new JdbcSessionLease(
                                this, sessionId, ownerId, operation, nextToken, newExpiresAt));
                    }
                    return Optional.empty();
                } else {
                    long nextToken = 1L;
                    String insertSql = "INSERT INTO " + leasesTable
                            + " (session_id, owner_id, operation, fencing_token, expires_at, updated_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                        ps.setString(1, sessionId);
                        ps.setString(2, ownerId);
                        ps.setString(3, operation);
                        ps.setLong(4, nextToken);
                        setTimestampUtc(ps, 5, newExpiresTs);
                        setTimestampUtc(ps, 6, nowTs);
                        ps.executeUpdate();
                    } catch (SQLException e) {
                        if (dialect.isDuplicateKeyException(e)) {
                            rollbackQuietly(conn);
                            return Optional.empty();
                        }
                        throw e;
                    }
                    conn.commit();
                    return Optional.of(new JdbcSessionLease(
                            this, sessionId, ownerId, operation, nextToken, newExpiresAt));
                }
            } catch (Exception e) {
                rollbackQuietly(conn);
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("Failed to acquire JDBC lease for session " + sessionId, e);
            } finally {
                if (originalAutoCommit) {
                    restoreAutoCommitQuietly(conn);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error acquiring lease for session " + sessionId, e);
        }
    }

    @Override
    public boolean isLeased(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        Instant now = clock.instant();
        String sql = "SELECT 1 FROM " + leasesTable + " WHERE session_id = ? AND expires_at > ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            setTimestampUtc(ps, 2, Timestamp.from(now));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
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
        Instant now = clock.instant();
        Timestamp releasedTs = Timestamp.from(releasedTimestampFor(now));
        Timestamp nowTs = Timestamp.from(now);
        String sql = "UPDATE " + leasesTable
                + " SET expires_at = ?, updated_at = ?"
                + " WHERE owner_id = ? AND expires_at > ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            setTimestampUtc(ps, 1, releasedTs);
            setTimestampUtc(ps, 2, nowTs);
            ps.setString(3, ownerId);
            setTimestampUtc(ps, 4, nowTs);
            ps.executeUpdate();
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
        Instant now = clock.instant();
        Instant newExpiresAt = now.plus(ttl);
        String sql = "UPDATE " + leasesTable
                + " SET expires_at = ?, updated_at = ?"
                + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ? AND expires_at > ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            setTimestampUtc(ps, 1, Timestamp.from(newExpiresAt));
            setTimestampUtc(ps, 2, Timestamp.from(now));
            ps.setString(3, lease.sessionId);
            ps.setString(4, lease.ownerId);
            ps.setLong(5, lease.fencingToken);
            setTimestampUtc(ps, 6, Timestamp.from(now));
            int updated = ps.executeUpdate();
            if (updated == 1) {
                lease.expiresAt = newExpiresAt;
                return true;
            }
            return false;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error renewing lease for session " + lease.sessionId, e);
        }
    }

    private boolean isLeaseValid(JdbcSessionLease lease) {
        if (lease.released) {
            return false;
        }
        Instant now = clock.instant();
        String sql = "SELECT 1 FROM " + leasesTable
                + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ? AND expires_at > ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, lease.sessionId);
            ps.setString(2, lease.ownerId);
            ps.setLong(3, lease.fencingToken);
            setTimestampUtc(ps, 4, Timestamp.from(now));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error validating lease for session " + lease.sessionId, e);
        }
    }

    private void releaseLease(JdbcSessionLease lease) {
        lease.released = true;
        Instant now = clock.instant();
        Timestamp releasedTs = Timestamp.from(releasedTimestampFor(now));
        String sql = "UPDATE " + leasesTable
                + " SET expires_at = ?, updated_at = ?"
                + " WHERE session_id = ? AND owner_id = ? AND fencing_token = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            setTimestampUtc(ps, 1, releasedTs);
            setTimestampUtc(ps, 2, Timestamp.from(now));
            ps.setString(3, lease.sessionId);
            ps.setString(4, lease.ownerId);
            ps.setLong(5, lease.fencingToken);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error releasing lease for session " + lease.sessionId, e);
        }
    }

    private static Instant releasedTimestampFor(Instant now) {
        return now.isAfter(SAFE_RELEASED_EPOCH) ? SAFE_RELEASED_EPOCH : now.minusSeconds(1);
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
        private boolean schemaAutoInit = false;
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

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcSessionLeaseManager build() {
            return new JdbcSessionLeaseManager(this);
        }
    }
}
