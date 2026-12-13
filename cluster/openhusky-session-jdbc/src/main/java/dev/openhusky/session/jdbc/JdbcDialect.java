package dev.openhusky.session.jdbc;

import dev.openhusky.session.SessionException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Supported SQL dialects for OpenHusky's pure-JDBC storage and cluster modules.
 */
public enum JdbcDialect implements SqlDialect {

    POSTGRESQL,
    MYSQL,
    H2;

    public static final String DEFAULT_TABLE_PREFIX = "openhusky_";
    private static final Instant MYSQL_MAX_TIMESTAMP = Instant.parse("2038-01-19T00:00:00Z");
    private static final String MYSQL_CREATE_TABLE_SUFFIX = " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin";

    private static final Pattern SAFE_TABLE_PREFIX = Pattern.compile("^([a-zA-Z_][a-zA-Z0-9_]*)?$");

    /**
     * Detects the SQL dialect from a {@link DataSource} by opening a connection and inspecting
     * {@link DatabaseMetaData#getDatabaseProductName()} (and JDBC URL for H2 compatibility modes).
     */
    public static JdbcDialect detect(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection conn = dataSource.getConnection()) {
            return detect(conn);
        } catch (SQLException e) {
            throw new SessionException("Failed to detect JDBC dialect from DataSource", e);
        }
    }

    /**
     * Detects the SQL dialect from an existing {@link Connection}.
     * For H2 databases running in {@code MODE=PostgreSQL} or {@code MODE=MySQL}, returns
     * {@link #POSTGRESQL} or {@link #MYSQL} respectively so dialect-specific SQL is exercised faithfully.
     */
    public static JdbcDialect detect(Connection connection) {
        Objects.requireNonNull(connection, "connection");
        try {
            DatabaseMetaData meta = connection.getMetaData();
            String product = meta.getDatabaseProductName();
            String url = meta.getURL();
            JdbcDialect classified = classify(product, url);
            if (classified == H2) {
                return detectH2CompatibilityMode(connection);
            }
            return classified;
        } catch (SQLException e) {
            throw new SessionException("Failed to inspect JDBC DatabaseMetaData", e);
        }
    }

    private static JdbcDialect detectH2CompatibilityMode(Connection connection) {
        try (Statement st = connection.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'MODE'")) {
            if (rs.next()) {
                String mode = rs.getString(1);
                if (mode != null) {
                    String lower = mode.toLowerCase(Locale.ROOT);
                    if (lower.contains("postgres")) {
                        return POSTGRESQL;
                    }
                    if (lower.contains("mysql") || lower.contains("mariadb")) {
                        return MYSQL;
                    }
                }
            }
        } catch (SQLException ignored) {
            // Fall back to H2 dialect if INFORMATION_SCHEMA.SETTINGS is unavailable
        }
        return H2;
    }

    static JdbcDialect classify(String productName, String jdbcUrl) {
        String normalizedProduct = productName == null ? "" : productName.toLowerCase(Locale.ROOT);
        String normalizedUrl = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(Locale.ROOT);

        if (normalizedProduct.contains("postgres")) {
            return POSTGRESQL;
        }
        if (normalizedProduct.contains("mysql") || normalizedProduct.contains("mariadb")) {
            return MYSQL;
        }
        if (normalizedProduct.contains("h2")) {
            if (normalizedUrl.contains("mode=postgresql")) {
                return POSTGRESQL;
            }
            if (normalizedUrl.contains("mode=mysql") || normalizedUrl.contains("mode=mariadb")) {
                return MYSQL;
            }
            return H2;
        }
        return POSTGRESQL;
    }

    @Override
    public boolean matches(String databaseProductName, String jdbcUrl) {
        String normalizedProduct = databaseProductName == null ? "" : databaseProductName.toLowerCase(Locale.ROOT);
        String normalizedUrl = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(Locale.ROOT);
        if (this == POSTGRESQL) {
            return normalizedProduct.contains("postgres")
                    || (normalizedProduct.contains("h2") && normalizedUrl.contains("mode=postgresql"));
        }
        if (this == MYSQL) {
            return normalizedProduct.contains("mysql")
                    || normalizedProduct.contains("mariadb")
                    || (normalizedProduct.contains("h2")
                    && (normalizedUrl.contains("mode=mysql") || normalizedUrl.contains("mode=mariadb")));
        }
        return normalizedProduct.contains("h2")
                && !normalizedUrl.contains("mode=postgresql")
                && !normalizedUrl.contains("mode=mysql")
                && !normalizedUrl.contains("mode=mariadb");
    }

    /**
     * Returns the dialect-appropriate auto-incrementing 64-bit primary key column definition.
     */
    @Override
    public String identityPrimaryKeySql() {
        if (this == MYSQL) {
            return "BIGINT AUTO_INCREMENT PRIMARY KEY";
        }
        return "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
    }

    /**
     * Returns the dialect-appropriate unbounded text column type ({@code LONGTEXT} on MySQL to avoid the 64 KB limit).
     */
    @Override
    public String textTypeSql() {
        return this == MYSQL ? "LONGTEXT" : "TEXT";
    }

    /**
     * Returns the dialect-appropriate binary large object column type for artifact payloads.
     */
    @Override
    public String binaryTypeSql() {
        if (this == POSTGRESQL) {
            return "BYTEA";
        }
        if (this == MYSQL) {
            return "LONGBLOB";
        }
        return "BLOB";
    }

    /**
     * Returns the dialect-appropriate timestamp column type preserving sub-second precision.
     */
    @Override
    public String timestampTypeSql() {
        return this == MYSQL ? "TIMESTAMP(6)" : "TIMESTAMP";
    }

    /**
     * Returns the dialect-appropriate current-timestamp SQL expression preserving sub-second precision.
     */
    @Override
    public String currentTimestampSql() {
        return this == MYSQL ? "CURRENT_TIMESTAMP(6)" : "CURRENT_TIMESTAMP";
    }

    /**
     * Returns {@code true} when the dialect supports {@code CREATE INDEX IF NOT EXISTS}.
     */
    @Override
    public boolean supportsCreateIndexIfNotExists() {
        return this != MYSQL;
    }

    @Override
    public String createTableSuffixSql() {
        return this == MYSQL ? MYSQL_CREATE_TABLE_SUFFIX : "";
    }

    @Override
    public boolean usesColumnNameForGeneratedKey() {
        return this == POSTGRESQL;
    }

    @Override
    public boolean supportsPgNotify() {
        return this == POSTGRESQL;
    }

    @Override
    public Optional<Instant> maxTimestamp() {
        return this == MYSQL ? Optional.of(MYSQL_MAX_TIMESTAMP) : Optional.empty();
    }

    /**
     * Validates and normalizes an optional table name prefix (defaults to {@value #DEFAULT_TABLE_PREFIX}).
     */
    public static String normalizeTablePrefix(String tablePrefix) {
        if (tablePrefix == null) {
            return DEFAULT_TABLE_PREFIX;
        }
        if (!SAFE_TABLE_PREFIX.matcher(tablePrefix).matches()) {
            throw new IllegalArgumentException(
                    "Invalid SQL table prefix (only ASCII letters, digits, underscore allowed): " + tablePrefix);
        }
        return tablePrefix;
    }

    /**
     * Creates an index idempotently across PostgreSQL, H2, and MySQL.
     */
    public static void createIndexIdempotent(
            Statement statement,
            JdbcDialect dialect,
            String indexName,
            String tableName,
            String columnsSql
    ) throws SQLException {
        SqlDialect.createIndexIdempotent(statement, dialect, indexName, tableName, columnsSql);
    }

    /**
     * Returns {@code true} if {@code e} (or any chained {@link SQLException}) represents a
     * primary-key or unique-constraint violation across PostgreSQL, MySQL, and H2.
     */
    public static boolean isDuplicateKey(SQLException e) {
        SQLException current = e;
        while (current != null) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if ("23505".equals(state) || code == 1062 || code == 23505) {
                return true;
            }
            if ("23000".equals(state)) {
                String msg = current.getMessage() == null ? "" : current.getMessage().toLowerCase(Locale.ROOT);
                if (msg.contains("unique") || msg.contains("primary key") || msg.contains("duplicate")) {
                    return true;
                }
            }
            current = current.getNextException();
        }
        return false;
    }

    /**
     * Returns {@code true} if {@code e} represents a duplicate-index error (e.g., MySQL 1061 / H2 42111).
     */
    public static boolean isIndexAlreadyExists(SQLException e) {
        SQLException current = e;
        while (current != null) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if (code == 1061 || "42S11".equals(state) || "42111".equals(state)) {
                return true;
            }
            String msg = current.getMessage() == null ? "" : current.getMessage().toLowerCase(Locale.ROOT);
            if (msg.contains("already exists") || msg.contains("duplicate key name")) {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }
}
