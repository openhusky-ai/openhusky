package dev.openhusky.cluster.jdbc.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.a2a.server.A2aTaskStore;
import dev.openhusky.cluster.jdbc.JdbcClusterSchema;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.jdbc.JdbcDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;
import java.util.function.UnaryOperator;

/**
 * Pure-JDBC distributed {@link A2aTaskStore} enabling stateless multi-pod OpenHusky A2A servers.
 *
 * <p>Lives in {@code dev.openhusky.cluster.jdbc.a2a} so {@code openhusky-a2a} remains
 * {@code <optional>true</optional>} for non-A2A callers of {@code openhusky-cluster-jdbc}.
 * All state/artifact/history/metadata mutations run inside database transactions with row-level
 * {@code SELECT ... FOR UPDATE} locks so concurrent pods never lose artifacts or race over
 * terminal task states.</p>
 */
public final class JdbcA2aTaskStore implements A2aTaskStore {

    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);
    private static final int MAX_UPSERT_RETRIES = 5;
    private static final ObjectMapper MAPPER = A2aJsonRpcCodec.objectMapper();

    private final DataSource dataSource;
    private final JdbcDialect dialect;
    private final String tablePrefix;
    private final String tasksTable;
    private final Clock clock;

    private JdbcA2aTaskStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : JdbcDialect.detect(this.dataSource);
        this.tablePrefix = JdbcDialect.normalizeTablePrefix(builder.tablePrefix);
        this.tasksTable = this.tablePrefix + "a2a_tasks";
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initA2aTaskTable(this.dataSource, this.dialect, this.tablePrefix);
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

    @Override
    public void save(A2aTask task, Principal owner) {
        Objects.requireNonNull(task, "task");
        if (task.id().isBlank()) {
            throw new IllegalArgumentException("task.id must not be blank");
        }
        Principal effectiveOwner = owner == null ? Principal.anonymous() : owner;
        String ownerJson = serializePrincipal(effectiveOwner);
        String taskJson = serializeTask(task);
        String state = task.status().state().wireValue();
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);

        for (int attempt = 0; attempt < MAX_UPSERT_RETRIES; attempt++) {
            try {
                inTransaction(conn -> {
                    LockedOwner existing = lockExistingOwner(conn, task.id());
                    if (!existing.exists()) {
                        String insertSql = "INSERT INTO " + tasksTable
                                + " (task_id, context_id, state, owner_principal_json, task_json, created_at, updated_at)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?)";
                        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                            ps.setString(1, task.id());
                            ps.setString(2, task.contextId());
                            ps.setString(3, state);
                            ps.setString(4, ownerJson);
                            ps.setString(5, taskJson);
                            setTimestampUtc(ps, 6, nowTs);
                            setTimestampUtc(ps, 7, nowTs);
                            ps.executeUpdate();
                        } catch (SQLException e) {
                            if (JdbcDialect.isDuplicateKey(e)) {
                                throw new ConcurrentUpsertRetry();
                            }
                            throw e;
                        }
                    } else if (existing.ownerJson() == null || existing.ownerJson().isBlank()) {
                        String updateSql = "UPDATE " + tasksTable
                                + " SET context_id = ?, state = ?, owner_principal_json = ?, task_json = ?, updated_at = ?"
                                + " WHERE task_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                            ps.setString(1, task.contextId());
                            ps.setString(2, state);
                            ps.setString(3, ownerJson);
                            ps.setString(4, taskJson);
                            setTimestampUtc(ps, 5, nowTs);
                            ps.setString(6, task.id());
                            ps.executeUpdate();
                        }
                    } else {
                        // Preserve existing owner principal across saves (matches InMemoryA2aTaskStore)
                        String updateSql = "UPDATE " + tasksTable
                                + " SET context_id = ?, state = ?, task_json = ?, updated_at = ?"
                                + " WHERE task_id = ?";
                        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                            ps.setString(1, task.contextId());
                            ps.setString(2, state);
                            ps.setString(3, taskJson);
                            setTimestampUtc(ps, 4, nowTs);
                            ps.setString(5, task.id());
                            ps.executeUpdate();
                        }
                    }
                    return null;
                }, "Failed to save A2A task " + task.id());
                return;
            } catch (ConcurrentUpsertRetry retry) {
                if (attempt == MAX_UPSERT_RETRIES - 1) {
                    throw new IllegalStateException("Exceeded retries saving A2A task " + task.id());
                }
            }
        }
    }

    @Override
    public Optional<A2aTask> get(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT task_json FROM " + tasksTable + " WHERE task_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(deserializeTask(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading A2A task " + taskId, e);
        }
    }

    @Override
    public Optional<Principal> getOwner(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT owner_principal_json FROM " + tasksTable + " WHERE task_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String ownerJson = rs.getString(1);
                if (ownerJson == null || ownerJson.isBlank()) {
                    return Optional.of(Principal.anonymous());
                }
                return Optional.of(deserializePrincipal(ownerJson));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading owner for A2A task " + taskId, e);
        }
    }

    @Override
    public Optional<A2aTask> findLatestByContextId(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT task_json FROM " + tasksTable
                + " WHERE context_id = ? ORDER BY updated_at DESC, created_at DESC LIMIT 1";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, contextId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(deserializeTask(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error finding latest A2A task for contextId=" + contextId, e);
        }
    }

    @Override
    public Optional<A2aTask> updateStatus(String taskId, A2aTaskStatus status) {
        Objects.requireNonNull(status, "status");
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return updateTaskAtomically(taskId, current -> {
            // Do not allow racing updates across pods to overwrite an already-terminal state.
            if (current.status().state().isTerminal()) {
                return current;
            }
            List<A2aMessage> history = appendMessageIfNew(current.history(), status.message());
            return new A2aTask(
                    current.id(),
                    current.contextId(),
                    status,
                    current.artifacts(),
                    history,
                    current.metadata()
            );
        }, "Failed to update status for A2A task " + taskId);
    }

    @Override
    public Optional<A2aTask> appendArtifact(String taskId, A2aArtifact artifact, boolean append) {
        Objects.requireNonNull(artifact, "artifact");
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return updateTaskAtomically(taskId, current -> {
            List<A2aArtifact> artifacts = new ArrayList<>(current.artifacts());
            int matchIndex = -1;
            for (int i = 0; i < artifacts.size(); i++) {
                if (artifacts.get(i).artifactId().equals(artifact.artifactId())) {
                    matchIndex = i;
                    break;
                }
            }
            if (matchIndex >= 0) {
                A2aArtifact merged = append ? artifacts.get(matchIndex).mergeAppend(artifact) : artifact;
                artifacts.set(matchIndex, merged);
            } else {
                artifacts.add(artifact);
            }
            return new A2aTask(
                    current.id(),
                    current.contextId(),
                    current.status(),
                    artifacts,
                    current.history(),
                    current.metadata()
            );
        }, "Failed to append artifact for A2A task " + taskId);
    }

    @Override
    public Optional<A2aTask> appendHistory(String taskId, A2aMessage message) {
        if (taskId == null || taskId.isBlank() || message == null) {
            return Optional.empty();
        }
        return updateTaskAtomically(taskId, current -> {
            List<A2aMessage> history = appendMessageIfNew(current.history(), message);
            if (history == current.history()) {
                return current;
            }
            return new A2aTask(
                    current.id(),
                    current.contextId(),
                    current.status(),
                    current.artifacts(),
                    history,
                    current.metadata()
            );
        }, "Failed to append history for A2A task " + taskId);
    }

    @Override
    public Optional<A2aTask> mergeMetadata(String taskId, Map<String, Object> extraMetadata) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return updateTaskAtomically(taskId, current -> current.withMetadata(extraMetadata),
                "Failed to merge metadata for A2A task " + taskId);
    }

    private Optional<A2aTask> updateTaskAtomically(
            String taskId,
            UnaryOperator<A2aTask> mutator,
            String errorMessage
    ) {
        return inTransaction(conn -> {
            String selectSql = "SELECT task_json FROM " + tasksTable + " WHERE task_id = ? FOR UPDATE";
            String existingJson;
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, taskId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    existingJson = rs.getString(1);
                }
            }

            A2aTask current = deserializeTask(existingJson);
            A2aTask updated = mutator.apply(current);
            if (updated == current) {
                return Optional.of(current);
            }

            String updatedJson = serializeTask(updated);
            Timestamp nowTs = Timestamp.from(clock.instant());
            String updateSql = "UPDATE " + tasksTable
                    + " SET context_id = ?, state = ?, task_json = ?, updated_at = ? WHERE task_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, updated.contextId());
                ps.setString(2, updated.status().state().wireValue());
                ps.setString(3, updatedJson);
                setTimestampUtc(ps, 4, nowTs);
                ps.setString(5, taskId);
                ps.executeUpdate();
            }
            return Optional.of(updated);
        }, errorMessage);
    }

    private LockedOwner lockExistingOwner(Connection conn, String taskId) throws SQLException {
        String sql = "SELECT owner_principal_json FROM " + tasksTable + " WHERE task_id = ? FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return LockedOwner.ABSENT;
                }
                return new LockedOwner(true, rs.getString(1));
            }
        }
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
            } catch (ConcurrentUpsertRetry retry) {
                rollbackQuietly(conn);
                throw retry;
            } catch (Exception e) {
                rollbackQuietly(conn);
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException(errorMessage, e);
            } finally {
                if (originalAutoCommit) {
                    restoreAutoCommitQuietly(conn);
                }
            }
        } catch (ConcurrentUpsertRetry retry) {
            throw retry;
        } catch (SQLException e) {
            throw new IllegalStateException(errorMessage, e);
        }
    }

    private static List<A2aMessage> appendMessageIfNew(List<A2aMessage> existing, A2aMessage message) {
        if (message == null) {
            return existing;
        }
        if (!existing.isEmpty()) {
            A2aMessage last = existing.get(existing.size() - 1);
            if (message.messageId() != null && message.messageId().equals(last.messageId())) {
                return existing;
            }
        }
        List<A2aMessage> copy = new ArrayList<>(existing.size() + 1);
        copy.addAll(existing);
        copy.add(message);
        return copy;
    }

    private static String serializeTask(A2aTask task) {
        try {
            return MAPPER.writeValueAsString(task);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize A2aTask " + task.id(), e);
        }
    }

    private static A2aTask deserializeTask(String json) {
        try {
            return MAPPER.readValue(json, A2aTask.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize A2aTask JSON", e);
        }
    }

    private static String serializePrincipal(Principal principal) {
        try {
            return MAPPER.writeValueAsString(principal);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize Principal " + principal.id(), e);
        }
    }

    private static Principal deserializePrincipal(String json) {
        try {
            return MAPPER.readValue(json, Principal.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize Principal JSON", e);
        }
    }

    private static void setTimestampUtc(PreparedStatement ps, int index, Timestamp ts) throws SQLException {
        ps.setTimestamp(index, ts, Calendar.getInstance(UTC));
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

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws Exception;
    }

    private record LockedOwner(boolean exists, String ownerJson) {
        static final LockedOwner ABSENT = new LockedOwner(false, null);
    }

    private static final class ConcurrentUpsertRetry extends RuntimeException {
        ConcurrentUpsertRetry() {
            super(null, null, false, false);
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private JdbcDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private Clock clock = Clock.systemUTC();

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder dialect(JdbcDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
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

        public JdbcA2aTaskStore build() {
            return new JdbcA2aTaskStore(this);
        }
    }
}
