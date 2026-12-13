package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.jdbc.JdbcDialect;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Package-private pure-JDBC helpers for DB-server clock resolution, bounded deadlock/serialization
 * retries (RFC-028 §4.1), and savepoint hygiene.
 */
final class JdbcDurableSupport {

    static final int MAX_DEADLOCK_RETRIES = 3;

    private JdbcDurableSupport() {}

    static Instant resolveNow(Connection conn, SqlDialect dialect, Clock clock, Instant nowOverride)
            throws SQLException {
        if (nowOverride != null) {
            return truncateMicros(nowOverride);
        }
        if (clock != null) {
            return truncateMicros(clock.instant());
        }
        return queryDbCurrentTimestamp(conn, dialect);
    }

    static boolean usesMysqlUtcTimestamp(Connection conn, SqlDialect dialect) throws SQLException {
        return dialect == JdbcDialect.MYSQL && JdbcSupport.isMysqlOrMariaDbServer(conn);
    }

    static String currentTimestampExprSql(Connection conn, SqlDialect dialect) throws SQLException {
        return usesMysqlUtcTimestamp(conn, dialect) ? "UTC_TIMESTAMP(6)" : dialect.currentTimestampSql();
    }

    static String currentTimestampQuerySql(Connection conn, SqlDialect dialect) throws SQLException {
        return usesMysqlUtcTimestamp(conn, dialect) ? "SELECT UTC_TIMESTAMP(6)" : dialect.currentTimestampQuerySql();
    }

    static Instant readDbCurrentTimestamp(ResultSet rs, int index, boolean useUtcDecode) throws SQLException {
        if (useUtcDecode) {
            return JdbcSupport.getInstantUtc(rs, index);
        }
        Timestamp ts = rs.getTimestamp(index);
        return ts == null ? null : ts.toInstant();
    }

    static Instant queryDbCurrentTimestamp(Connection conn, SqlDialect dialect) throws SQLException {
        boolean useUtcDecode = usesMysqlUtcTimestamp(conn, dialect);
        String sql = useUtcDecode ? "SELECT UTC_TIMESTAMP(6)" : dialect.currentTimestampQuerySql();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                Instant dbNow = readDbCurrentTimestamp(rs, 1, useUtcDecode);
                if (dbNow != null) {
                    return truncateMicros(dbNow);
                }
            }
        }
        throw new SQLException("Database current timestamp query returned no value: " + sql);
    }

    static Instant truncateMicros(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    static <T> T inRetryableTransaction(
            DataSource dataSource,
            JdbcSupport.SqlWork<T> work,
            String errorMessage
    ) {
        for (int attempt = 0; attempt < MAX_DEADLOCK_RETRIES; attempt++) {
            try (Connection conn = dataSource.getConnection()) {
                boolean originalAutoCommit = conn.getAutoCommit();
                if (originalAutoCommit) {
                    conn.setAutoCommit(false);
                }
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (Exception e) {
                    JdbcSupport.rollbackQuietly(conn);
                    if (isRetryableDeadlockOrSerialization(e) && attempt < MAX_DEADLOCK_RETRIES - 1) {
                        backoffBeforeRetry();
                        continue;
                    }
                    throw mapDurableException(errorMessage, e);
                } finally {
                    if (originalAutoCommit) {
                        JdbcSupport.restoreAutoCommitQuietly(conn);
                    }
                }
            } catch (SQLException e) {
                if (isRetryableDeadlockOrSerialization(e) && attempt < MAX_DEADLOCK_RETRIES - 1) {
                    backoffBeforeRetry();
                    continue;
                }
                throw mapDurableException(errorMessage, e);
            }
        }
        throw new DurableInfrastructureException(errorMessage + " (deadlock/serialization retries exhausted)");
    }

    static boolean isRetryableDeadlockOrSerialization(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException se) {
                SQLException chain = se;
                while (chain != null) {
                    String state = chain.getSQLState();
                    int code = chain.getErrorCode();
                    if ("40001".equals(state)
                            || "40P01".equals(state)
                            || code == 1213
                            || code == 1205
                            || code == 50200) {
                        return true;
                    }
                    chain = chain.getNextException();
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    static RuntimeException mapDurableException(String message, Exception e) {
        if (e instanceof DurableException de) {
            return de;
        }
        if (e instanceof SessionBusyException sbe) {
            return sbe;
        }
        if (e instanceof SessionException se) {
            return se;
        }
        if (e instanceof IllegalArgumentException iae) {
            return iae;
        }
        if (e instanceof SQLException) {
            return new DurableInfrastructureException(message + ": " + e.getMessage(), e);
        }
        if (e instanceof RuntimeException re) {
            return re;
        }
        return new DurableInfrastructureException(message, e);
    }

    static void rollbackToSavepointQuietly(Connection conn, Savepoint savepoint) {
        if (savepoint == null) {
            return;
        }
        try {
            conn.rollback(savepoint);
        } catch (SQLException ignored) {
            // Best-effort savepoint rollback
        }
    }

    static void releaseSavepointQuietly(Connection conn, Savepoint savepoint) {
        if (savepoint == null) {
            return;
        }
        try {
            conn.releaseSavepoint(savepoint);
        } catch (SQLException ignored) {
            // Some drivers auto-release or omit releaseSavepoint
        }
    }

    private static void backoffBeforeRetry() {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(5, 25));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
