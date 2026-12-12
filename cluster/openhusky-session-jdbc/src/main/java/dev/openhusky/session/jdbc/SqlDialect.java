package dev.openhusky.session.jdbc;

import dev.openhusky.session.SessionException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Extensible SQL dialect SPI for OpenHusky's pure-JDBC session and cluster modules.
 *
 * <p>Built-in dialects are provided by {@link JdbcDialect} ({@code POSTGRESQL}, {@code MYSQL}, {@code H2}).
 * Enterprise/community dialects (Oracle, SQL Server, Dameng DM8, OceanBase, KingbaseES, etc.)
 * can be registered via {@link ServiceLoader}
 * ({@code META-INF/services/dev.openhusky.session.jdbc.SqlDialect}) or passed explicitly to
 * store builders via {@code .dialect(SqlDialect)}.</p>
 */
public interface SqlDialect {

    // --- Identity & Auto-Detection ---

    /**
     * Canonical lowercase identifier, e.g. {@code "postgresql"}, {@code "mysql"}, {@code "h2"},
     * {@code "oracle"}, {@code "sqlserver"}, {@code "dm8"}.
     */
    String name();

    /**
     * Returns {@code true} when this dialect handles the given JDBC {@code DatabaseMetaData} product name / URL.
     */
    boolean matches(String databaseProductName, String jdbcUrl);

    /**
     * Higher priority wins when multiple {@link ServiceLoader} dialects match (built-in {@link JdbcDialect} uses {@code 0}).
     */
    default int priority() {
        return 0;
    }

    // --- DDL Type & Syntax Hooks ---

    /**
     * Auto-incrementing 64-bit primary key column definition.
     */
    String identityPrimaryKeySql();

    /**
     * Unbounded / medium text column type (PostgreSQL/H2: {@code TEXT}, MySQL: {@code LONGTEXT},
     * Oracle: {@code CLOB}, SQL Server: {@code NVARCHAR(MAX)}).
     */
    String textTypeSql();

    /**
     * Large text / JSON payload column type (defaults to {@link #textTypeSql()}; allows distinct {@code CLOB}/{@code LONGTEXT} override).
     */
    default String longTextTypeSql() {
        return textTypeSql();
    }

    /**
     * Binary large object column type for artifact payloads
     * (PostgreSQL: {@code BYTEA}, MySQL: {@code LONGBLOB}, H2/Oracle: {@code BLOB},
     * SQL Server: {@code VARBINARY(MAX)}).
     */
    default String binaryTypeSql() {
        return "BLOB";
    }

    /**
     * Timestamp column type preserving sub-second precision (PostgreSQL/H2: {@code TIMESTAMP}, MySQL: {@code TIMESTAMP(6)}).
     */
    String timestampTypeSql();

    /**
     * Boolean column type (PostgreSQL/MySQL/H2: {@code BOOLEAN}, Oracle: {@code NUMBER(1)}, SQL Server: {@code BIT}).
     */
    default String booleanTypeSql() {
        return "BOOLEAN";
    }

    /**
     * SQL literal for boolean true (PostgreSQL/MySQL/H2: {@code TRUE}, Oracle/SQL Server: {@code 1}).
     */
    default String booleanTrueLiteral() {
        return "TRUE";
    }

    /**
     * SQL literal for boolean false (PostgreSQL/MySQL/H2: {@code FALSE}, Oracle/SQL Server: {@code 0}).
     */
    default String booleanFalseLiteral() {
        return "FALSE";
    }

    /**
     * Whether {@code CREATE INDEX IF NOT EXISTS} is natively supported.
     */
    boolean supportsCreateIndexIfNotExists();

    /**
     * Prefix for idempotent table creation (default: {@code "CREATE TABLE IF NOT EXISTS "}).
     */
    default String createTableIfNotExistsPrefix() {
        return "CREATE TABLE IF NOT EXISTS ";
    }

    /**
     * Optional dialect-specific suffix appended after the closing parenthesis of {@code CREATE TABLE (...)}
     * (empty by default; MySQL returns {@code " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin"}).
     */
    default String createTableSuffixSql() {
        return "";
    }

    // --- DML / Pagination / Locking / Clock / Driver Hooks ---

    /**
     * SQL expression returning DB server current timestamp (default: {@code "CURRENT_TIMESTAMP"}).
     */
    default String currentTimestampSql() {
        return "CURRENT_TIMESTAMP";
    }

    /**
     * Complete single-row query returning DB server current timestamp
     * (Oracle/DM8 override: {@code "SELECT CURRENT_TIMESTAMP FROM DUAL"}).
     */
    default String currentTimestampQuerySql() {
        return "SELECT " + currentTimestampSql();
    }

    /**
     * Appends parameterized pagination clause to a {@code SELECT ... ORDER BY ...} query.
     * Default: {@code " LIMIT ? OFFSET ?"} (when {@code hasOffset=true}) or {@code " LIMIT ?"} (when {@code hasOffset=false}).
     * SQL:2008 dialects (Oracle 12c+, SQL Server 2012+) override to
     * {@code " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY"} (with {@link #offsetBeforeLimit()} {@code == true}).
     */
    default void appendLimitOffset(StringBuilder sql, boolean hasOffset) {
        if (hasOffset) {
            sql.append(" LIMIT ? OFFSET ?");
        } else {
            sql.append(" LIMIT ?");
        }
    }

    /**
     * Parameter binding order for {@link #appendLimitOffset(StringBuilder, boolean)} when {@code hasOffset == true}.
     * {@code false} (default): bind {@code (limit, offset)}.
     * {@code true} (SQL:2008 {@code OFFSET ... FETCH NEXT ...}): bind {@code (offset, limit)}.
     */
    default boolean offsetBeforeLimit() {
        return false;
    }

    /**
     * Appends a fixed row limit clause (e.g. {@code " LIMIT 1"} or {@code " FETCH FIRST 1 ROWS ONLY"}).
     */
    default void appendLimit(StringBuilder sql, int limit) {
        sql.append(" LIMIT ").append(limit);
    }

    /**
     * Appends row-level exclusive lock clause (default: {@code " FOR UPDATE"}).
     */
    default void appendForUpdate(StringBuilder sql) {
        sql.append(" FOR UPDATE");
    }

    /**
     * Appends non-blocking skip-locked row-level lock clause (default: {@code " FOR UPDATE SKIP LOCKED"}).
     */
    default void appendForUpdateSkipLocked(StringBuilder sql) {
        sql.append(" FOR UPDATE SKIP LOCKED");
    }

    /**
     * Appends combined row limit + row lock clause (handles clause ordering differences cleanly).
     * If {@code fixedLimit > 0}, embeds the constant; if {@code fixedLimit <= 0}, emits a {@code ?} placeholder.
     */
    default void appendLimitForUpdate(StringBuilder sql, int fixedLimit, boolean skipLocked) {
        if (fixedLimit > 0) {
            appendLimit(sql, fixedLimit);
        } else {
            appendLimitOffset(sql, false);
        }
        if (skipLocked) {
            appendForUpdateSkipLocked(sql);
        } else {
            appendForUpdate(sql);
        }
    }

    /**
     * Optional table lock hint placed after table name in {@code FROM}
     * (empty by default; e.g. SQL Server {@code "WITH (UPDLOCK, ROWLOCK)"}).
     */
    default String tableLockHintSql() {
        return "";
    }

    /**
     * Whether {@code INSERT} returning generated keys should use {@code conn.prepareStatement(sql, new String[]{keyColumn})}
     * instead of {@code Statement.RETURN_GENERATED_KEYS} ({@code true} for PostgreSQL and Oracle).
     */
    default boolean usesColumnNameForGeneratedKey() {
        return false;
    }

    /**
     * Whether PostgreSQL {@code SELECT pg_notify(?, ?)} / {@code LISTEN} fast path is supported.
     */
    default boolean supportsPgNotify() {
        return false;
    }

    /**
     * Optional upper bound on representable {@code TIMESTAMP} values (MySQL returns {@code 2038-01-19T00:00:00Z}).
     */
    default Optional<Instant> maxTimestamp() {
        return Optional.empty();
    }

    /**
     * Returns {@code true} if {@code e} (or any chained {@link SQLException}) represents a PK/unique violation.
     */
    default boolean isDuplicateKeyException(SQLException e) {
        return JdbcDialect.isDuplicateKey(e);
    }

    /**
     * Returns {@code true} if {@code e} represents a duplicate-index error.
     */
    default boolean isIndexAlreadyExistsException(SQLException e) {
        return JdbcDialect.isIndexAlreadyExists(e);
    }

    // --- Static Discovery & Utility Methods ---

    static SqlDialect detect(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection conn = dataSource.getConnection()) {
            return detect(conn);
        } catch (SQLException e) {
            throw new SessionException("Failed to detect SQL dialect from DataSource", e);
        }
    }

    static SqlDialect detect(Connection connection) {
        Objects.requireNonNull(connection, "connection");
        try {
            DatabaseMetaData meta = connection.getMetaData();
            String product = meta.getDatabaseProductName();
            String url = meta.getURL();
            for (SqlDialect candidate : loadServiceDialects()) {
                if (candidate.matches(product, url)) {
                    return candidate;
                }
            }
            return JdbcDialect.detect(connection);
        } catch (SQLException e) {
            throw new SessionException("Failed to inspect JDBC DatabaseMetaData", e);
        }
    }

    static Optional<SqlDialect> findByName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String normalized = name.trim().toLowerCase(Locale.ROOT);
        for (SqlDialect spi : loadServiceDialects()) {
            if (spi.name() != null && spi.name().trim().toLowerCase(Locale.ROOT).equals(normalized)) {
                return Optional.of(spi);
            }
        }
        for (JdbcDialect builtIn : JdbcDialect.values()) {
            if (builtIn.name().toLowerCase(Locale.ROOT).equals(normalized)) {
                return Optional.of(builtIn);
            }
        }
        return Optional.empty();
    }

    static void createIndexIdempotent(
            Statement statement,
            SqlDialect dialect,
            String indexName,
            String tableName,
            String columnsSql
    ) throws SQLException {
        Objects.requireNonNull(statement, "statement");
        Objects.requireNonNull(dialect, "dialect");
        if (dialect.supportsCreateIndexIfNotExists()) {
            statement.execute("CREATE INDEX IF NOT EXISTS " + indexName + " ON " + tableName + " (" + columnsSql + ")");
            return;
        }
        try {
            statement.execute("CREATE INDEX " + indexName + " ON " + tableName + " (" + columnsSql + ")");
        } catch (SQLException e) {
            if (!dialect.isIndexAlreadyExistsException(e)) {
                throw e;
            }
        }
    }

    static String normalizeTablePrefix(String tablePrefix) {
        return JdbcDialect.normalizeTablePrefix(tablePrefix);
    }

    static String formatTableWithLockHint(String tableName, SqlDialect dialect) {
        String hint = dialect.tableLockHintSql();
        if (hint == null || hint.isBlank()) {
            return tableName;
        }
        return tableName + " " + hint.trim();
    }

    private static List<SqlDialect> loadServiceDialects() {
        Map<String, SqlDialect> byClass = new LinkedHashMap<>();
        collectProviders(ServiceLoader.load(SqlDialect.class), byClass);
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        ClassLoader own = SqlDialect.class.getClassLoader();
        if (own != null && own != tccl) {
            collectProviders(ServiceLoader.load(SqlDialect.class, own), byClass);
        }
        if (byClass.isEmpty()) {
            return List.of();
        }
        List<SqlDialect> sorted = new ArrayList<>(byClass.values());
        sorted.sort(Comparator.comparingInt(SqlDialect::priority).reversed());
        return List.copyOf(sorted);
    }

    private static void collectProviders(ServiceLoader<SqlDialect> loader, Map<String, SqlDialect> byClass) {
        for (SqlDialect dialect : loader) {
            if (dialect != null) {
                byClass.putIfAbsent(dialect.getClass().getName(), dialect);
            }
        }
    }
}
