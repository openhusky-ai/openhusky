package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.artifact.ArtifactException;
import dev.openhusky.core.artifact.ArtifactListQuery;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.ArtifactTooLargeException;
import dev.openhusky.core.artifact.ArtifactVisibility;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDBC multi-Pod {@link ArtifactStore} backed by {@code openhusky_artifacts}
 * with bounded payload buffering, idempotent puts, and zero blob over-fetching on metadata queries.
 */
public final class JdbcArtifactStore implements ArtifactStore {

    public static final long DEFAULT_MAX_OBJECT_BYTES = 10L * 1024L * 1024L;

    private static final int STREAM_BUFFER_SIZE = 8192;
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String META_COLUMNS =
            "artifact_id, tenant_id, principal_id, session_id, visibility, idempotency_key, "
                    + "name, content_type, byte_size, sha256, attributes_json, created_at, expires_at";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String artifactsTable;
    private final long maxObjectBytes;
    private final Clock clock;

    private JdbcArtifactStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.artifactsTable = this.tablePrefix + "artifacts";
        this.maxObjectBytes = builder.maxObjectBytes;
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initArtifactTable(this.dataSource, this.dialect, this.tablePrefix);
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
    public ArtifactMetadata put(ArtifactPutRequest request, InputStream content) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(content, "content");

        if (request.idempotencyKey() != null) {
            Optional<ArtifactMetadata> existing = findByIdempotency(request.scope(), request.idempotencyKey(), clock.instant());
            if (existing.isPresent()) {
                return existing.get();
            }
        }

        PayloadRead payload = readBoundedPayload(content, maxObjectBytes);
        String attrJson = encodeAttributes(request.attributes());
        String principalCol = sentinel(request.scope().principalId());
        String sessionCol = sentinel(request.scope().sessionId());

        return JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    Instant now = truncateMicros(clock.instant());
                    Instant expiresAt = request.ttl() != null ? truncateMicros(now.plus(request.ttl())) : null;
                    validateMaxTimestamp(expiresAt);

                    if (request.idempotencyKey() != null) {
                        Optional<ArtifactMetadata> existing = findByIdempotencyInTx(
                                conn, request.scope(), request.idempotencyKey());
                        if (existing.isPresent()) {
                            ArtifactMetadata found = existing.get();
                            if (!found.isExpired(now)) {
                                return found;
                            }
                            deleteById(conn, found.id());
                        }
                    }

                    String id = ArtifactStore.generateArtifactId();
                    String sql = "INSERT INTO " + artifactsTable
                            + " (artifact_id, tenant_id, principal_id, session_id, visibility, idempotency_key, "
                            + "name, content_type, byte_size, sha256, attributes_json, content_bytes, created_at, expires_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, id);
                        ps.setString(2, request.scope().tenantId());
                        ps.setString(3, principalCol);
                        ps.setString(4, sessionCol);
                        ps.setString(5, request.scope().visibility().name());
                        ps.setString(6, request.idempotencyKey());
                        ps.setString(7, request.name());
                        ps.setString(8, request.contentType());
                        ps.setLong(9, payload.bytes.length);
                        ps.setString(10, payload.sha256);
                        ps.setString(11, attrJson);
                        ps.setBytes(12, payload.bytes);
                        JdbcSupport.setTimestampUtc(ps, 13, now);
                        JdbcSupport.setTimestampUtc(ps, 14, expiresAt);
                        ps.executeUpdate();
                    }
                    return new ArtifactMetadata(
                            id,
                            request.scope(),
                            request.name(),
                            request.contentType(),
                            payload.bytes.length,
                            payload.sha256,
                            request.idempotencyKey(),
                            now,
                            expiresAt,
                            request.attributes()
                    );
                },
                3,
                e -> e instanceof SQLException sqle && dialect.isDuplicateKeyException(sqle),
                e -> e instanceof RuntimeException re ? re : new ArtifactException("Failed to store artifact in JDBC store", e),
                () -> new ArtifactException("Failed to store artifact after duplicate-key retries")
        );
    }

    @Override
    public Optional<ArtifactMetadata> getMetadata(ArtifactScope caller, String artifactId) {
        Objects.requireNonNull(caller, "caller");
        if (!ArtifactStore.isValidArtifactId(artifactId)) {
            return Optional.empty();
        }
        String sql = "SELECT " + META_COLUMNS + " FROM " + artifactsTable + " WHERE artifact_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, artifactId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                ArtifactMetadata meta = mapMetadata(rs);
                if (meta.isExpired(clock.instant()) || !caller.canAccess(meta.scope())) {
                    return Optional.empty();
                }
                return Optional.of(meta);
            }
        } catch (SQLException e) {
            throw new ArtifactException("JDBC error reading artifact metadata '" + artifactId + "'", e);
        }
    }

    @Override
    public Optional<InputStream> openStream(ArtifactScope caller, String artifactId) {
        Objects.requireNonNull(caller, "caller");
        if (!ArtifactStore.isValidArtifactId(artifactId)) {
            return Optional.empty();
        }
        String sql = "SELECT tenant_id, principal_id, session_id, visibility, expires_at, content_bytes FROM "
                + artifactsTable + " WHERE artifact_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, artifactId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                ArtifactScope owner = readScope(rs, 1, 2, 3, 4);
                Instant expiresAt = JdbcSupport.getInstantUtc(rs, 5);
                if (expiresAt != null && !clock.instant().isBefore(expiresAt)) {
                    return Optional.empty();
                }
                if (!caller.canAccess(owner)) {
                    return Optional.empty();
                }
                byte[] bytes = rs.getBytes(6);
                return Optional.of(new ByteArrayInputStream(bytes != null ? bytes : new byte[0]));
            }
        } catch (SQLException e) {
            throw new ArtifactException("JDBC error opening artifact stream '" + artifactId + "'", e);
        }
    }

    @Override
    public List<ArtifactMetadata> list(ArtifactScope scope, ArtifactListQuery query) {
        Objects.requireNonNull(scope, "scope");
        ArtifactListQuery effective = query != null ? query : ArtifactListQuery.defaults();
        Instant now = truncateMicros(clock.instant());

        StringBuilder sql = new StringBuilder("SELECT ").append(META_COLUMNS)
                .append(" FROM ").append(artifactsTable)
                .append(" WHERE tenant_id = ? AND visibility = ? AND principal_id = ? AND session_id = ?")
                .append(" AND (expires_at IS NULL OR expires_at > ?)");
        if (effective.namePrefix() != null) {
            sql.append(" AND name LIKE ? ESCAPE '!'");
        }
        sql.append(" ORDER BY created_at DESC, artifact_id ASC");
        dialect.appendLimitOffset(sql, false);

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            ps.setString(idx++, scope.tenantId());
            ps.setString(idx++, scope.visibility().name());
            ps.setString(idx++, sentinel(scope.principalId()));
            ps.setString(idx++, sentinel(scope.sessionId()));
            JdbcSupport.setTimestampUtc(ps, idx++, now);
            if (effective.namePrefix() != null) {
                ps.setString(idx++, escapeLike(effective.namePrefix()) + "%");
            }
            ps.setInt(idx, effective.limit());

            List<ArtifactMetadata> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ArtifactMetadata meta = mapMetadata(rs);
                    if (scope.equals(meta.scope())) {
                        results.add(meta);
                    }
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new ArtifactException("JDBC error listing artifacts", e);
        }
    }

    @Override
    public boolean delete(ArtifactScope caller, String artifactId) {
        Objects.requireNonNull(caller, "caller");
        if (!ArtifactStore.isValidArtifactId(artifactId)) {
            return false;
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            String selectSql = "SELECT tenant_id, principal_id, session_id, visibility, expires_at FROM "
                    + artifactsTable + " WHERE artifact_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, artifactId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    ArtifactScope owner = readScope(rs, 1, 2, 3, 4);
                    Instant expiresAt = JdbcSupport.getInstantUtc(rs, 5);
                    if (expiresAt != null && !clock.instant().isBefore(expiresAt)) {
                        deleteById(conn, artifactId);
                        return false;
                    }
                    if (!caller.canAccess(owner)) {
                        return false;
                    }
                }
            }
            return deleteById(conn, artifactId) > 0;
        }, e -> new ArtifactException("JDBC error deleting artifact '" + artifactId + "'", e));
    }

    @Override
    public int deleteByScope(ArtifactScope scope) {
        Objects.requireNonNull(scope, "scope");
        String sql = "DELETE FROM " + artifactsTable
                + " WHERE tenant_id = ? AND visibility = ? AND principal_id = ? AND session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, scope.visibility().name());
            ps.setString(3, sentinel(scope.principalId()));
            ps.setString(4, sentinel(scope.sessionId()));
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new ArtifactException("JDBC error deleting artifacts by scope", e);
        }
    }

    @Override
    public int deleteExpired(Instant now) {
        Instant effectiveNow = truncateMicros(now != null ? now : clock.instant());
        String sql = "DELETE FROM " + artifactsTable + " WHERE expires_at IS NOT NULL AND expires_at <= ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            JdbcSupport.setTimestampUtc(ps, 1, effectiveNow);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new ArtifactException("JDBC error purging expired artifacts", e);
        }
    }

    private Optional<ArtifactMetadata> findByIdempotency(ArtifactScope scope, String idempotencyKey, Instant now) {
        try (Connection conn = dataSource.getConnection()) {
            Optional<ArtifactMetadata> found = findByIdempotencyInTx(conn, scope, idempotencyKey);
            if (found.isPresent() && !found.get().isExpired(now)) {
                return found;
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new ArtifactException("JDBC error checking artifact idempotency key", e);
        }
    }

    private Optional<ArtifactMetadata> findByIdempotencyInTx(
            Connection conn,
            ArtifactScope scope,
            String idempotencyKey
    ) throws SQLException {
        String sql = "SELECT " + META_COLUMNS + " FROM " + artifactsTable
                + " WHERE tenant_id = ? AND principal_id = ? AND session_id = ? AND visibility = ? AND idempotency_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, sentinel(scope.principalId()));
            ps.setString(3, sentinel(scope.sessionId()));
            ps.setString(4, scope.visibility().name());
            ps.setString(5, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ArtifactMetadata meta = mapMetadata(rs);
                    if (scope.equals(meta.scope()) && Objects.equals(idempotencyKey, meta.idempotencyKey())) {
                        return Optional.of(meta);
                    }
                }
                return Optional.empty();
            }
        }
    }

    private int deleteById(Connection conn, String artifactId) throws SQLException {
        String sql = "DELETE FROM " + artifactsTable + " WHERE artifact_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, artifactId);
            return ps.executeUpdate();
        }
    }

    private ArtifactMetadata mapMetadata(ResultSet rs) throws SQLException {
        String id = rs.getString(1);
        ArtifactScope scope = readScope(rs, 2, 3, 4, 5);
        String idempotencyKey = rs.getString(6);
        String name = rs.getString(7);
        String contentType = rs.getString(8);
        long byteSize = rs.getLong(9);
        String sha256 = rs.getString(10);
        Map<String, Object> attrs = decodeAttributes(rs.getString(11));
        Instant createdAt = JdbcSupport.getInstantUtc(rs, 12);
        Instant expiresAt = JdbcSupport.getInstantUtc(rs, 13);
        return new ArtifactMetadata(id, scope, name, contentType, byteSize, sha256, idempotencyKey, createdAt, expiresAt, attrs);
    }

    private static ArtifactScope readScope(ResultSet rs, int tenantIdx, int principalIdx, int sessionIdx, int visIdx)
            throws SQLException {
        String tenantId = rs.getString(tenantIdx);
        String principalCol = rs.getString(principalIdx);
        String sessionCol = rs.getString(sessionIdx);
        ArtifactVisibility visibility = ArtifactVisibility.valueOf(rs.getString(visIdx));
        String principalId = (principalCol == null || principalCol.isEmpty()) ? null : principalCol;
        String sessionId = (sessionCol == null || sessionCol.isEmpty()) ? null : sessionCol;
        return new ArtifactScope(tenantId, principalId, sessionId, visibility);
    }

    private static String sentinel(String value) {
        return value == null ? "" : value;
    }

    private void validateMaxTimestamp(Instant value) {
        if (value == null) {
            return;
        }
        Optional<Instant> maxTs = dialect.maxTimestamp();
        if (maxTs.isPresent() && value.isAfter(maxTs.get())) {
            throw new IllegalArgumentException(
                    "expiresAt exceeds dialect TIMESTAMP upper bound (" + maxTs.get() + "): " + value);
        }
    }

    private static Instant truncateMicros(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static String escapeLike(String raw) {
        return raw.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String encodeAttributes(Map<String, Object> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(attrs);
        } catch (JsonProcessingException e) {
            throw new ArtifactException("Failed to serialize artifact attributes", e);
        }
    }

    private static Map<String, Object> decodeAttributes(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new ArtifactException("Failed to deserialize artifact attributes", e);
        }
    }

    private static PayloadRead readBoundedPayload(InputStream content, long maxBytes) {
        try (InputStream in = content) {
            MessageDigest digest = sha256Digest();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[STREAM_BUFFER_SIZE];
            long total = 0L;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new ArtifactTooLargeException(maxBytes, -1L);
                }
                digest.update(buf, 0, n);
                baos.write(buf, 0, n);
            }
            return new PayloadRead(baos.toByteArray(), HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            throw new ArtifactException("Failed to read artifact payload stream", e);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record PayloadRead(byte[] bytes, String sha256) {}

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit;
        private long maxObjectBytes = DEFAULT_MAX_OBJECT_BYTES;
        private Clock clock = Clock.systemUTC();

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder dialect(SqlDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder dialect(JdbcDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = tablePrefix;
            return this;
        }

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        public Builder maxObjectBytes(long maxObjectBytes) {
            if (maxObjectBytes <= 0) {
                throw new IllegalArgumentException("maxObjectBytes must be > 0: " + maxObjectBytes);
            }
            this.maxObjectBytes = maxObjectBytes;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcArtifactStore build() {
            return new JdbcArtifactStore(this);
        }
    }
}
