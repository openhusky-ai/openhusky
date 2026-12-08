package dev.openhusky.session.jdbc;

import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionFormatException;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionJsonCodec;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Read-side SQL query executor for {@link JdbcSessionStore}.
 */
final class JdbcSessionQueryExecutor {

    private final DataSource dataSource;
    private final String sessionsTable;
    private final String entriesTable;

    JdbcSessionQueryExecutor(DataSource dataSource, String sessionsTable, String entriesTable) {
        this.dataSource = dataSource;
        this.sessionsTable = sessionsTable;
        this.entriesTable = entriesTable;
    }

    List<SessionSummary> list(SessionQuery query) {
        SessionQuery effective = query == null ? SessionQuery.all() : query;
        StringBuilder sql = new StringBuilder(
                "SELECT s.session_id, s.title, s.tenant_id, s.principal_id, s.agent_id, s.session_key, "
                        + "s.created_at, s.updated_at, s.entry_count, s.active_leaf_id, s.parent_session_id "
                        + "FROM " + sessionsTable + " s WHERE 1=1");
        List<Object> params = new ArrayList<>();

        if (!effective.includeForkedChildren()) {
            sql.append(" AND s.parent_session_id IS NULL");
        }
        if (effective.tenantId() != null) {
            sql.append(" AND s.tenant_id = ?");
            params.add(effective.tenantId());
        }
        if (effective.principalId() != null) {
            sql.append(" AND s.principal_id = ?");
            params.add(effective.principalId());
        }
        if (effective.agentId() != null) {
            sql.append(" AND s.agent_id = ?");
            params.add(effective.agentId());
        }
        if (effective.sessionKey() != null) {
            sql.append(" AND s.session_key = ?");
            params.add(effective.sessionKey());
        }
        if (effective.textQuery() != null) {
            String likePattern = "%" + escapeLike(effective.textQuery().toLowerCase(Locale.ROOT)) + "%";
            sql.append(" AND (LOWER(COALESCE(s.title, '')) LIKE ? ESCAPE '!' "
                    + "OR EXISTS (SELECT 1 FROM " + entriesTable + " e "
                    + "WHERE e.session_id = s.session_id "
                    + "AND LOWER(COALESCE(e.searchable_text, '')) LIKE ? ESCAPE '!'))");
            params.add(likePattern);
            params.add(likePattern);
        }
        sql.append(" ORDER BY s.updated_at DESC, s.created_at DESC, s.session_id ASC LIMIT ? OFFSET ?");
        params.add(effective.limit());
        params.add(effective.offset());

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            List<SessionSummary> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new SessionSummary(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getString(6),
                            JdbcSupport.getInstantUtc(rs, 7),
                            JdbcSupport.getInstantUtc(rs, 8),
                            rs.getInt(9),
                            rs.getString(10),
                            rs.getString(11)
                    ));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new SessionException("JDBC error listing sessions", e);
        }
    }

    Optional<String> currentLeafId(String sessionId) {
        String sql = "SELECT active_leaf_id FROM " + sessionsTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading leaf for session " + sessionId, e);
        }
    }

    List<SessionEntry> getAllEntries(String sessionId) {
        String sql = "SELECT payload_json FROM " + entriesTable + " WHERE session_id = ? ORDER BY seq_no ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            List<SessionEntry> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(SessionJsonCodec.decodeEntry(rs.getString(1)));
                }
            }
            return List.copyOf(result);
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error reading entries for session " + sessionId, e);
        }
    }

    Optional<SessionHeader> readHeader(Connection conn, String sessionId) throws SQLException {
        String sql = "SELECT version, session_id, created_at, tenant_id, principal_id, agent_id, "
                + "session_key, parent_session_id, parent_entry_id, metadata_json "
                + "FROM " + sessionsTable + " WHERE session_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                int version = rs.getInt(1);
                if (version > SessionHeader.CURRENT_FORMAT_VERSION) {
                    throw new SessionFormatException("Unsupported session version: " + version);
                }
                return Optional.of(new SessionHeader(
                        version,
                        rs.getString(2),
                        JdbcSupport.getInstantUtc(rs, 3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8),
                        rs.getString(9),
                        SessionJsonCodec.decodeMetadata(rs.getString(10))
                ));
            }
        }
    }

    boolean entryExists(Connection conn, String sessionId, String entryId) throws SQLException {
        String sql = "SELECT 1 FROM " + entriesTable + " WHERE session_id = ? AND entry_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    long findEntrySeq(Connection conn, String sessionId, String entryId) throws SQLException {
        if (entryId == null || entryId.isBlank()) {
            return 0L;
        }
        String sql = "SELECT seq_no FROM " + entriesTable + " WHERE session_id = ? AND entry_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    String readHeadSnapshotJson(Connection conn, String sessionId) throws SQLException {
        String sql = "SELECT head_snapshot_json FROM " + sessionsTable + " WHERE session_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    Optional<SessionHead> loadHead(String sessionId) {
        String sql = "SELECT version, session_id, created_at, tenant_id, principal_id, agent_id, "
                + "session_key, parent_session_id, parent_entry_id, metadata_json, "
                + "active_leaf_id, active_leaf_seq, fencing_epoch, head_snapshot_json "
                + "FROM " + sessionsTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection()) {
            final SessionHeader header;
            final String activeLeafId;
            final long activeLeafSeq;
            final long fencingEpoch;
            final String rawSnapshotJson;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    header = decodeHeaderRow(rs);
                    activeLeafId = rs.getString(11);
                    activeLeafSeq = rs.getLong(12);
                    fencingEpoch = rs.getLong(13);
                    rawSnapshotJson = rs.getString(14);
                }
            }
            BranchSnapshot snapshot;
            if (activeLeafId != null && rawSnapshotJson == null && activeLeafSeq == 0L) {
                // Legacy pre-migration row: active_leaf_seq & head_snapshot_json not backfilled yet.
                snapshot = BranchSnapshot.fromProjection(
                        SessionProjector.project(extractBranch(conn, sessionId, activeLeafId)));
            } else {
                snapshot = SessionJsonCodec.decodeBranchSnapshot(rawSnapshotJson);
            }
            return Optional.of(new SessionHead(header, activeLeafId, fencingEpoch, snapshot));
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error loading head for session " + sessionId, e);
        }
    }

    Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
        String headSql = "SELECT version, session_id, created_at, tenant_id, principal_id, agent_id, "
                + "session_key, parent_session_id, parent_entry_id, metadata_json, "
                + "active_leaf_id, active_leaf_seq, window_start_entry_id, window_start_seq, fencing_epoch "
                + "FROM " + sessionsTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection()) {
            final SessionHeader header;
            final String activeLeafId;
            final long activeLeafSeq;
            final String windowStartEntryId;
            final long windowStartSeq;
            final long fencingEpoch;
            try (PreparedStatement ps = conn.prepareStatement(headSql)) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    header = decodeHeaderRow(rs);
                    activeLeafId = rs.getString(11);
                    activeLeafSeq = rs.getLong(12);
                    windowStartEntryId = rs.getString(13);
                    windowStartSeq = rs.getLong(14);
                    fencingEpoch = rs.getLong(15);
                }
            }
            if (activeLeafId == null) {
                return Optional.of(new ActiveSessionWindow(header, null, fencingEpoch, List.of()));
            }
            Map<String, SessionEntry> byId = new HashMap<>();
            if (activeLeafSeq > 0L) {
                String rangeSql = "SELECT entry_id, payload_json FROM " + entriesTable
                        + " WHERE session_id = ? AND seq_no >= ? AND seq_no <= ? ORDER BY seq_no ASC";
                try (PreparedStatement ps = conn.prepareStatement(rangeSql)) {
                    ps.setString(1, sessionId);
                    ps.setLong(2, windowStartSeq);
                    ps.setLong(3, activeLeafSeq);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            byId.put(rs.getString(1), SessionJsonCodec.decodeEntry(rs.getString(2)));
                        }
                    }
                }
            } else {
                String fullSql = "SELECT entry_id, payload_json FROM " + entriesTable
                        + " WHERE session_id = ? ORDER BY seq_no ASC";
                try (PreparedStatement ps = conn.prepareStatement(fullSql)) {
                    ps.setString(1, sessionId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            byId.put(rs.getString(1), SessionJsonCodec.decodeEntry(rs.getString(2)));
                        }
                    }
                }
            }
            List<SessionEntry> reversed = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            String cursor = activeLeafId;
            while (cursor != null && visited.add(cursor)) {
                SessionEntry current = byId.get(cursor);
                if (current == null) {
                    break;
                }
                reversed.add(current);
                if (windowStartEntryId != null && windowStartEntryId.equals(current.id())) {
                    break;
                }
                cursor = current.parentId();
            }
            Collections.reverse(reversed);
            return Optional.of(new ActiveSessionWindow(header, activeLeafId, fencingEpoch, List.copyOf(reversed)));
        } catch (SessionException se) {
            throw se;
        } catch (SQLException e) {
            throw new SessionException("JDBC error loading active window for session " + sessionId, e);
        }
    }

    Optional<String> findSessionIdByApprovalId(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT session_id FROM " + entriesTable
                + " WHERE approval_id = ? ORDER BY seq_no ASC LIMIT 1";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, approvalId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new SessionException("JDBC error looking up session for approvalId " + approvalId, e);
        }
    }

    private static SessionHeader decodeHeaderRow(ResultSet rs) throws SQLException {
        int version = rs.getInt(1);
        if (version > SessionHeader.CURRENT_FORMAT_VERSION) {
            throw new SessionFormatException("Unsupported session version: " + version);
        }
        return new SessionHeader(
                version,
                rs.getString(2),
                JdbcSupport.getInstantUtc(rs, 3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                SessionJsonCodec.decodeMetadata(rs.getString(10))
        );
    }

    List<SessionEntry> extractBranch(Connection conn, String sessionId, String leafEntryId) throws SQLException {
        String targetLeaf = leafEntryId;
        if (targetLeaf == null) {
            String leafSql = "SELECT active_leaf_id FROM " + sessionsTable + " WHERE session_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(leafSql)) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return List.of();
                    }
                    targetLeaf = rs.getString(1);
                }
            }
        }
        if (targetLeaf == null) {
            return List.of();
        }

        Map<String, SessionEntry> byId = new HashMap<>();
        String entriesSql = "SELECT entry_id, payload_json FROM " + entriesTable + " WHERE session_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(entriesSql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byId.put(rs.getString(1), SessionJsonCodec.decodeEntry(rs.getString(2)));
                }
            }
        }

        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String cursor = targetLeaf;
        while (cursor != null && visited.add(cursor)) {
            SessionEntry current = byId.get(cursor);
            if (current == null) {
                break;
            }
            reversed.add(current);
            cursor = current.parentId();
        }
        Collections.reverse(reversed);
        return List.copyOf(reversed);
    }

    private static String escapeLike(String value) {
        return value.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }
}
