package dev.openhusky.session.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Stateless pure-JDBC transaction and UTC timestamp utilities shared across OpenHusky's
 * JDBC session and cluster modules.
 */
public final class JdbcSupport {

    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);

    private JdbcSupport() {}

    @FunctionalInterface
    public interface SqlWork<T> {
        T run(Connection conn) throws Exception;
    }

    public static <T> T inTransaction(DataSource dataSource, SqlWork<T> work, String errorMessage) {
        return inTransaction(dataSource, work, defaultExceptionMapper(errorMessage));
    }

    public static <T> T inTransaction(
            DataSource dataSource,
            SqlWork<T> work,
            Function<Exception, RuntimeException> exceptionMapper
    ) {
        return inTransaction(dataSource, work, 1, null, exceptionMapper, null);
    }

    public static <T> T inTransaction(
            DataSource dataSource,
            SqlWork<T> work,
            int maxAttempts,
            Predicate<Exception> retryOn,
            String errorMessage,
            Supplier<RuntimeException> retriesExhausted
    ) {
        return inTransaction(dataSource, work, maxAttempts, retryOn,
                defaultExceptionMapper(errorMessage), retriesExhausted);
    }

    public static <T> T inTransaction(
            DataSource dataSource,
            SqlWork<T> work,
            int maxAttempts,
            Predicate<Exception> retryOn,
            Function<Exception, RuntimeException> exceptionMapper,
            Supplier<RuntimeException> retriesExhausted
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(exceptionMapper, "exceptionMapper");
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive: " + maxAttempts);
        }

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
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
                    rollbackQuietly(conn);
                    if (retryOn != null && retryOn.test(e)) {
                        if (attempt == maxAttempts - 1) {
                            if (retriesExhausted != null) {
                                throw retriesExhausted.get();
                            }
                            return null;
                        }
                        continue;
                    }
                    throw exceptionMapper.apply(e);
                } finally {
                    if (originalAutoCommit) {
                        restoreAutoCommitQuietly(conn);
                    }
                }
            } catch (SQLException e) {
                throw exceptionMapper.apply(e);
            }
        }
        if (retriesExhausted != null) {
            throw retriesExhausted.get();
        }
        return null;
    }

    public static void setTimestampUtc(PreparedStatement ps, int index, Timestamp ts) throws SQLException {
        ps.setTimestamp(index, ts, Calendar.getInstance(UTC));
    }

    public static void setTimestampUtc(PreparedStatement ps, int index, Instant instant) throws SQLException {
        setTimestampUtc(ps, index, instant == null ? null : Timestamp.from(instant));
    }

    public static Instant getInstantUtc(ResultSet rs, int index) throws SQLException {
        Timestamp ts = rs.getTimestamp(index, Calendar.getInstance(UTC));
        return ts == null ? null : ts.toInstant();
    }

    /**
     * Returns {@code true} when {@code conn} is connected to a real MySQL or MariaDB server
     * (and NOT an H2 compatibility-mode database).
     */
    public static boolean isMysqlOrMariaDbServer(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        DatabaseMetaData meta = conn.getMetaData();
        String product = meta != null ? meta.getDatabaseProductName() : null;
        if (product == null) {
            return false;
        }
        String lower = product.toLowerCase(Locale.ROOT);
        return (lower.contains("mysql") || lower.contains("mariadb")) && !lower.contains("h2");
    }

    public static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Preserve original exception
        }
    }

    public static void restoreAutoCommitQuietly(Connection conn) {
        try {
            conn.setAutoCommit(true);
        } catch (SQLException ignored) {
            // Best-effort pool hygiene
        }
    }

    private static Function<Exception, RuntimeException> defaultExceptionMapper(String errorMessage) {
        return e -> e instanceof RuntimeException re ? re : new IllegalStateException(errorMessage, e);
    }
}
