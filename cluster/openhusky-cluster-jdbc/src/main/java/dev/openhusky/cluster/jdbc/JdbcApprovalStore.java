package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDBC unified {@link ApprovalStore} backed by {@code openhusky_approvals} (RFC-028 §6.3),
 * shared by both inline {@link JdbcRunControlPlane} and durable {@link JdbcTurnStore}.
 */
public final class JdbcApprovalStore implements ApprovalStore {

    private static final String SELECT_COLUMNS =
            "approval_id, session_id, turn_id, decision_kind, reason, modified_arguments_json, "
                    + "grant_scope, actor_principal_id, policy_fingerprint, applied_entry_id, decided_at";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String approvalsTable;
    private final Clock clock;

    private JdbcApprovalStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.approvalsTable = this.tablePrefix + "approvals";
        this.clock = builder.clock;
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initApprovalTable(this.dataSource, this.dialect, this.tablePrefix);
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

    @Override
    public DurableApprovalRecord recordDecision(DurableApprovalRecord decision) {
        Objects.requireNonNull(decision, "decision");
        return JdbcDurableSupport.inRetryableTransaction(
                dataSource,
                conn -> recordDecisionInTransaction(conn, decision),
                "Failed to record approval decision " + decision.approvalId());
    }

    @Override
    public boolean tryRecordIfAbsent(DurableApprovalRecord decision) {
        Objects.requireNonNull(decision, "decision");
        return JdbcDurableSupport.inRetryableTransaction(
                dataSource,
                conn -> tryInsertApprovalInTransaction(conn, decision),
                "Failed to claim approval " + decision.approvalId());
    }

    @Override
    public boolean markCancelledIfNotDecided(
            String sessionId,
            String approvalId,
            String turnId,
            String actorPrincipalId,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        return JdbcDurableSupport.inRetryableTransaction(
                dataSource,
                conn -> {
                    Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, nowOverride);
                    return markCancelledInTransaction(conn, sessionId, approvalId, turnId, actorPrincipalId, now);
                },
                "Failed to mark approval cancelled " + approvalId);
    }

    @Override
    public Optional<DurableApprovalRecord> getDecision(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        try (Connection conn = dataSource.getConnection()) {
            return getDecisionInTransaction(conn, approvalId);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading approval " + approvalId, e);
        }
    }

    @Override
    public Optional<DurableApprovalRecord> getDecision(String sessionId, String approvalId) {
        if (sessionId == null || sessionId.isBlank() || approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + approvalsTable
                + " WHERE approval_id = ? AND session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, approvalId);
            ps.setString(2, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading approval " + approvalId, e);
        }
    }

    @Override
    public List<DurableApprovalRecord> listByTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + approvalsTable
                + " WHERE turn_id = ? ORDER BY decided_at ASC, approval_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, turnId);
            List<DurableApprovalRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapRow(rs));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error listing approvals for turn " + turnId, e);
        }
    }

    @Override
    public boolean markApplied(String approvalId, String appliedEntryId) {
        if (approvalId == null || approvalId.isBlank() || appliedEntryId == null || appliedEntryId.isBlank()) {
            return false;
        }
        return JdbcDurableSupport.inRetryableTransaction(
                dataSource,
                conn -> {
                    String updateSql = "UPDATE " + approvalsTable
                            + " SET applied_entry_id = ? WHERE approval_id = ? AND applied_entry_id IS NULL";
                    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                        ps.setString(1, appliedEntryId);
                        ps.setString(2, approvalId);
                        if (ps.executeUpdate() == 1) {
                            return true;
                        }
                    }
                    Optional<DurableApprovalRecord> existing = getDecisionInTransaction(conn, approvalId);
                    return existing.isPresent() && appliedEntryId.equals(existing.get().appliedEntryId());
                },
                "Failed to mark approval applied " + approvalId);
    }

    @Override
    public int deleteByTurnIds(Collection<String> turnIds) {
        if (turnIds == null || turnIds.isEmpty()) {
            return 0;
        }
        List<String> ids = new ArrayList<>(turnIds);
        return JdbcDurableSupport.inRetryableTransaction(
                dataSource,
                conn -> deleteByTurnIdsInTransaction(conn, ids),
                "Failed to delete approvals by turnIds");
    }

    // --- Package-private caller-managed transaction helpers for JdbcTurnStore ---

    DurableApprovalRecord recordDecisionInTransaction(Connection conn, DurableApprovalRecord decision)
            throws SQLException {
        if (tryInsertApprovalInTransaction(conn, decision)) {
            return decision;
        }
        Optional<DurableApprovalRecord> existingOpt = getDecisionInTransaction(conn, decision.approvalId());
        if (existingOpt.isPresent()) {
            DurableApprovalRecord existing = existingOpt.get();
            if (existing.matchesDecision(decision)) {
                return existing;
            }
            throw new DurableSessionConflictException(
                    decision.sessionId(),
                    "Approval '" + decision.approvalId() + "' already resolved as " + existing.decisionKind());
        }
        throw new DurableInfrastructureException(
                "Duplicate key inserting approval '" + decision.approvalId() + "' but row not readable");
    }

    boolean tryInsertApprovalInTransaction(Connection conn, DurableApprovalRecord decision) throws SQLException {
        String sql = "INSERT INTO " + approvalsTable + " ("
                + "approval_id, session_id, turn_id, decision_kind, reason, modified_arguments_json, "
                + "grant_scope, actor_principal_id, policy_fingerprint, applied_entry_id, decided_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Savepoint sp = conn.setSavepoint();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, decision.approvalId());
            ps.setString(2, decision.sessionId());
            ps.setString(3, decision.turnId());
            ps.setString(4, decision.decisionKind().name());
            ps.setString(5, decision.reason());
            ps.setString(6, decision.modifiedArgumentsJson());
            ps.setString(7, decision.grantScope());
            ps.setString(8, decision.actorPrincipalId());
            ps.setString(9, decision.policyFingerprint());
            ps.setString(10, decision.appliedEntryId());
            JdbcSupport.setTimestampUtc(ps, 11, JdbcDurableSupport.truncateMicros(decision.decidedAt()));
            ps.executeUpdate();
            JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
            return true;
        } catch (SQLException e) {
            if (dialect.isDuplicateKeyException(e)) {
                JdbcDurableSupport.rollbackToSavepointQuietly(conn, sp);
                JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                return false;
            }
            throw e;
        }
    }

    boolean markCancelledInTransaction(
            Connection conn,
            String sessionId,
            String approvalId,
            String turnId,
            String actorPrincipalId,
            Instant now
    ) throws SQLException {
        DurableApprovalRecord cancelled = DurableApprovalRecord.cancelled(
                approvalId, sessionId, turnId, "Cancelled", actorPrincipalId, now);
        if (tryInsertApprovalInTransaction(conn, cancelled)) {
            return true;
        }
        Optional<DurableApprovalRecord> existing = getDecisionInTransaction(conn, approvalId);
        return existing.isPresent()
                && sessionId.equals(existing.get().sessionId())
                && existing.get().decisionKind() == ApprovalDecisionKind.CANCELLED;
    }

    Optional<DurableApprovalRecord> getDecisionInTransaction(Connection conn, String approvalId) throws SQLException {
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + approvalsTable + " WHERE approval_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, approvalId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        }
    }

    int deleteByTurnIdsInTransaction(Connection conn, List<String> turnIds) throws SQLException {
        if (turnIds.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(approvalsTable).append(" WHERE turn_id IN (");
        for (int i = 0; i < turnIds.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < turnIds.size(); i++) {
                ps.setString(i + 1, turnIds.get(i));
            }
            return ps.executeUpdate();
        }
    }

    private static DurableApprovalRecord mapRow(ResultSet rs) throws SQLException {
        return new DurableApprovalRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                ApprovalDecisionKind.valueOf(rs.getString(4)),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                JdbcSupport.getInstantUtc(rs, 11)
        );
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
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

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcApprovalStore build() {
            return new JdbcApprovalStore(this);
        }
    }
}
