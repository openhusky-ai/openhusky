package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryQuery;
import dev.openhusky.core.memory.MemoryQueryScorer;
import dev.openhusky.core.memory.MemoryRecord;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.memory.MemoryStore;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDBC multi-Pod {@link MemoryStore} backed by {@code openhusky_memories} with
 * dialect-agnostic key upsert, pipe-delimited exact tag filtering, SQL keyword pushdown,
 * and shared {@link MemoryQueryScorer} ranking.
 */
public final class JdbcMemoryStore implements MemoryStore {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String SELECT_COLUMNS =
            "memory_id, tenant_id, principal_id, agent_id, namespace, memory_key, content, "
                    + "tags_json, metadata_json, created_at, updated_at, expires_at";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String memoriesTable;
    private final Clock clock;

    private JdbcMemoryStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.memoriesTable = this.tablePrefix + "memories";
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initMemoryTable(this.dataSource, this.dialect, this.tablePrefix);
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
    public MemoryRecord upsert(MemoryScope scope, MemoryPutRequest request) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(request, "request");

        String tagsJson = encodeTagsJson(request.tags());
        String tagsSearch = encodeTagsSearch(request.tags());
        String metadataJson = encodeMetadata(request.metadata());
        Instant expiresAt = truncateMicros(request.expiresAt());
        validateMaxTimestamp(expiresAt);

        return JdbcSupport.inTransaction(
                dataSource,
                conn -> {
                    Instant now = truncateMicros(clock.instant());
                    String updateSql = "UPDATE " + memoriesTable
                            + " SET content = ?, tags_json = ?, tags_search = ?, metadata_json = ?, "
                            + "updated_at = ?, expires_at = ? "
                            + "WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ? AND memory_key = ?";
                    int updatedRows;
                    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                        ps.setString(1, request.content());
                        ps.setString(2, tagsJson);
                        ps.setString(3, tagsSearch);
                        ps.setString(4, metadataJson);
                        JdbcSupport.setTimestampUtc(ps, 5, now);
                        JdbcSupport.setTimestampUtc(ps, 6, expiresAt);
                        ps.setString(7, scope.tenantId());
                        ps.setString(8, scope.principalId());
                        ps.setString(9, scope.agentId());
                        ps.setString(10, scope.namespace());
                        ps.setString(11, request.key());
                        updatedRows = ps.executeUpdate();
                    }

                    if (updatedRows == 1) {
                        String selectSql = "SELECT memory_id, created_at FROM " + memoriesTable
                                + " WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ? AND memory_key = ?";
                        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                            ps.setString(1, scope.tenantId());
                            ps.setString(2, scope.principalId());
                            ps.setString(3, scope.agentId());
                            ps.setString(4, scope.namespace());
                            ps.setString(5, request.key());
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    String existingId = rs.getString(1);
                                    Instant createdAt = JdbcSupport.getInstantUtc(rs, 2);
                                    return new MemoryRecord(
                                            existingId,
                                            scope,
                                            request.key(),
                                            request.content(),
                                            request.tags(),
                                            request.metadata(),
                                            createdAt,
                                            now,
                                            expiresAt
                                    );
                                }
                            }
                        }
                    }

                    String id = MemoryStore.generateMemoryId();
                    String insertSql = "INSERT INTO " + memoriesTable
                            + " (memory_id, tenant_id, principal_id, agent_id, namespace, memory_key, "
                            + "content, tags_json, tags_search, metadata_json, created_at, updated_at, expires_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                        ps.setString(1, id);
                        ps.setString(2, scope.tenantId());
                        ps.setString(3, scope.principalId());
                        ps.setString(4, scope.agentId());
                        ps.setString(5, scope.namespace());
                        ps.setString(6, request.key());
                        ps.setString(7, request.content());
                        ps.setString(8, tagsJson);
                        ps.setString(9, tagsSearch);
                        ps.setString(10, metadataJson);
                        JdbcSupport.setTimestampUtc(ps, 11, now);
                        JdbcSupport.setTimestampUtc(ps, 12, now);
                        JdbcSupport.setTimestampUtc(ps, 13, expiresAt);
                        ps.executeUpdate();
                    }
                    return new MemoryRecord(
                            id,
                            scope,
                            request.key(),
                            request.content(),
                            request.tags(),
                            request.metadata(),
                            now,
                            now,
                            expiresAt
                    );
                },
                3,
                e -> e instanceof SQLException sqle && dialect.isDuplicateKeyException(sqle),
                "JDBC error upserting memory record",
                () -> new IllegalStateException("Failed to upsert memory record after duplicate-key retries")
        );
    }

    @Override
    public Optional<MemoryRecord> get(MemoryScope scope, String id) {
        Objects.requireNonNull(scope, "scope");
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String trimmedId = id.trim();
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + memoriesTable
                + " WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ? AND memory_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, scope.principalId());
            ps.setString(3, scope.agentId());
            ps.setString(4, scope.namespace());
            ps.setString(5, trimmedId);
            try (ResultSet rs = ps.executeQuery()) {
                Instant now = clock.instant();
                while (rs.next()) {
                    MemoryRecord record = mapRecord(rs);
                    if (!record.scope().equals(scope) || !record.id().equals(trimmedId)) {
                        continue;
                    }
                    if (record.isExpired(now)) {
                        return Optional.empty();
                    }
                    return Optional.of(record);
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading memory '" + id + "'", e);
        }
    }

    @Override
    public Optional<MemoryRecord> getByKey(MemoryScope scope, String key) {
        Objects.requireNonNull(scope, "scope");
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        String trimmedKey = key.trim();
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + memoriesTable
                + " WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ? AND memory_key = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, scope.principalId());
            ps.setString(3, scope.agentId());
            ps.setString(4, scope.namespace());
            ps.setString(5, trimmedKey);
            try (ResultSet rs = ps.executeQuery()) {
                Instant now = clock.instant();
                while (rs.next()) {
                    MemoryRecord record = mapRecord(rs);
                    if (!record.scope().equals(scope) || !record.key().equals(trimmedKey)) {
                        continue;
                    }
                    if (record.isExpired(now)) {
                        return Optional.empty();
                    }
                    return Optional.of(record);
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading memory by key '" + key + "'", e);
        }
    }

    @Override
    public List<MemoryRecord> search(MemoryScope scope, MemoryQuery query) {
        Objects.requireNonNull(scope, "scope");
        MemoryQuery effectiveQuery = query != null ? query : MemoryQuery.of(null);
        Instant effectiveNow = truncateMicros(effectiveQuery.now() != null ? effectiveQuery.now() : clock.instant());

        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLUMNS)
                .append(" FROM ").append(memoriesTable)
                .append(" WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ?")
                .append(" AND (expires_at IS NULL OR expires_at > ?)");

        List<String> tagParams = new ArrayList<>(effectiveQuery.tags().size());
        for (String tag : effectiveQuery.tags()) {
            sql.append(" AND tags_search LIKE ? ESCAPE '!'");
            tagParams.add("%|" + escapeLike(tag) + "|%");
        }

        List<String> keywordTokens = MemoryQueryScorer.tokenize(effectiveQuery.query());
        if (!keywordTokens.isEmpty()) {
            sql.append(" AND (");
            for (int i = 0; i < keywordTokens.size(); i++) {
                if (i > 0) {
                    sql.append(" OR ");
                }
                sql.append("(LOWER(memory_key) LIKE ? ESCAPE '!' OR LOWER(content) LIKE ? ESCAPE '!' OR tags_search LIKE ? ESCAPE '!')");
            }
            sql.append(')');
        }

        sql.append(" ORDER BY updated_at DESC, memory_id ASC");
        dialect.appendLimitOffset(sql, false);
        int candidateLimit = Math.min(Math.max(effectiveQuery.limit() * 5, 50), 500);

        List<MemoryRecord> candidates = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            ps.setString(idx++, scope.tenantId());
            ps.setString(idx++, scope.principalId());
            ps.setString(idx++, scope.agentId());
            ps.setString(idx++, scope.namespace());
            JdbcSupport.setTimestampUtc(ps, idx++, effectiveNow);
            for (String tagParam : tagParams) {
                ps.setString(idx++, tagParam);
            }
            for (String token : keywordTokens) {
                String pattern = "%" + escapeLike(token.toLowerCase(Locale.ROOT)) + "%";
                ps.setString(idx++, pattern);
                ps.setString(idx++, pattern);
                ps.setString(idx++, pattern);
            }
            ps.setInt(idx, candidateLimit);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    MemoryRecord record = mapRecord(rs);
                    if (record.scope().equals(scope)) {
                        candidates.add(record);
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error searching memory records", e);
        }

        return MemoryQueryScorer.rank(candidates, effectiveQuery, effectiveNow);
    }

    @Override
    public List<MemoryRecord> list(MemoryScope scope, int limit) {
        Objects.requireNonNull(scope, "scope");
        int effectiveLimit = limit <= 0 ? MemoryQuery.DEFAULT_LIMIT : Math.min(limit, MemoryQuery.MAX_LIMIT);
        Instant now = truncateMicros(clock.instant());

        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLUMNS)
                .append(" FROM ").append(memoriesTable)
                .append(" WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ?")
                .append(" AND (expires_at IS NULL OR expires_at > ?)")
                .append(" ORDER BY updated_at DESC, memory_id ASC");
        dialect.appendLimitOffset(sql, false);

        List<MemoryRecord> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, scope.principalId());
            ps.setString(3, scope.agentId());
            ps.setString(4, scope.namespace());
            JdbcSupport.setTimestampUtc(ps, 5, now);
            ps.setInt(6, effectiveLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    MemoryRecord record = mapRecord(rs);
                    if (record.scope().equals(scope)) {
                        result.add(record);
                    }
                }
            }
            return List.copyOf(result);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error listing memory records", e);
        }
    }

    @Override
    public boolean delete(MemoryScope scope, String idOrKey) {
        Objects.requireNonNull(scope, "scope");
        if (idOrKey == null || idOrKey.isBlank()) {
            return false;
        }
        String trimmed = idOrKey.trim();
        String sql = "DELETE FROM " + memoriesTable
                + " WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ? "
                + "AND (memory_id = ? OR memory_key = ?)";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, scope.principalId());
            ps.setString(3, scope.agentId());
            ps.setString(4, scope.namespace());
            ps.setString(5, trimmed);
            ps.setString(6, trimmed);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error deleting memory '" + idOrKey + "'", e);
        }
    }

    @Override
    public int deleteByScope(MemoryScope scope) {
        Objects.requireNonNull(scope, "scope");
        String sql = "DELETE FROM " + memoriesTable
                + " WHERE tenant_id = ? AND principal_id = ? AND agent_id = ? AND namespace = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scope.tenantId());
            ps.setString(2, scope.principalId());
            ps.setString(3, scope.agentId());
            ps.setString(4, scope.namespace());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error deleting memories by scope", e);
        }
    }

    @Override
    public int deleteByPrincipal(String tenantId, String principalId) {
        if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()) {
            return 0;
        }
        String sql = "DELETE FROM " + memoriesTable + " WHERE tenant_id = ? AND principal_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId.trim());
            ps.setString(2, principalId.trim());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error deleting memories by principal", e);
        }
    }

    @Override
    public int deleteExpired(Instant now) {
        Instant effectiveNow = truncateMicros(now != null ? now : clock.instant());
        String sql = "DELETE FROM " + memoriesTable + " WHERE expires_at IS NOT NULL AND expires_at <= ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            JdbcSupport.setTimestampUtc(ps, 1, effectiveNow);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error purging expired memories", e);
        }
    }

    private MemoryRecord mapRecord(ResultSet rs) throws SQLException {
        String id = rs.getString(1);
        MemoryScope scope = new MemoryScope(
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5)
        );
        String key = rs.getString(6);
        String content = rs.getString(7);
        List<String> tags = decodeTagsJson(rs.getString(8));
        Map<String, Object> metadata = decodeMetadata(rs.getString(9));
        Instant createdAt = JdbcSupport.getInstantUtc(rs, 10);
        Instant updatedAt = JdbcSupport.getInstantUtc(rs, 11);
        Instant expiresAt = JdbcSupport.getInstantUtc(rs, 12);
        return new MemoryRecord(id, scope, key, content, tags, metadata, createdAt, updatedAt, expiresAt);
    }

    static String encodeTagsSearch(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return "";
        }
        String encoded = "|" + String.join("|", tags) + "|";
        if (encoded.length() > 1024) {
            throw new IllegalArgumentException("Encoded tags exceed 1024-char search index limit");
        }
        return encoded;
    }

    private static String encodeTagsJson(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(tags);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize memory tags", e);
        }
    }

    private static List<String> decodeTagsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, LIST_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize memory tags", e);
        }
    }

    private static String encodeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize memory metadata", e);
        }
    }

    private static Map<String, Object> decodeMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize memory metadata", e);
        }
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

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit;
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

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcMemoryStore build() {
            return new JdbcMemoryStore(this);
        }
    }
}
