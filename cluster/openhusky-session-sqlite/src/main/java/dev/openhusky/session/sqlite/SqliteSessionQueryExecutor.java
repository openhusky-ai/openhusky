package dev.openhusky.session.sqlite;

import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionFormatException;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionJsonCodec;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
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
 * Read-side SQL and FTS5 query executor for {@link SqliteSessionStore}.
 */
final class SqliteSessionQueryExecutor {

    private SqliteSessionQueryExecutor() {}

    static List<SessionSummary> list(Connection conn, SessionQuery query) throws SQLException {
        SessionQuery effective = query == null ? SessionQuery.all() : query;
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.title, s.tenant_id, s.principal_id, s.agent_id, s.session_key,
                       s.created_at, s.updated_at, s.entry_count, s.leaf_entry_id, s.parent_session_id
                FROM sessions s
                WHERE 1=1
                """);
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
            String ftsQuery = buildFtsMatchQuery(effective.textQuery());
            String likePattern = "%" + escapeLike(effective.textQuery().toLowerCase(Locale.ROOT)) + "%";
            if (ftsQuery != null) {
                sql.append("""
                         AND (
                            EXISTS (
                                SELECT 1 FROM session_entries_fts f
                                WHERE f.session_id = s.id AND f.session_entries_fts MATCH ?
                            )
                            OR EXISTS (
                                SELECT 1 FROM session_entries_fts f
                                WHERE f.session_id = s.id AND lower(f.content) LIKE ? ESCAPE '\\'
                            )
                            OR lower(COALESCE(s.title, '')) LIKE ? ESCAPE '\\'
                         )
                        """);
                params.add(ftsQuery);
                params.add(likePattern);
                params.add(likePattern);
            } else {
                sql.append("""
                         AND (
                            EXISTS (
                                SELECT 1 FROM session_entries_fts f
                                WHERE f.session_id = s.id AND lower(f.content) LIKE ? ESCAPE '\\'
                            )
                            OR lower(COALESCE(s.title, '')) LIKE ? ESCAPE '\\'
                         )
                        """);
                params.add(likePattern);
                params.add(likePattern);
            }
        }
        sql.append(" ORDER BY s.updated_at DESC, s.created_at DESC, s.id ASC LIMIT ? OFFSET ?");
        params.add(effective.limit());
        params.add(effective.offset());

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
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
                            Instant.parse(rs.getString(7)),
                            Instant.parse(rs.getString(8)),
                            rs.getInt(9),
                            rs.getString(10),
                            rs.getString(11)
                    ));
                }
            }
            return List.copyOf(results);
        }
    }

    static boolean sessionExists(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sessions WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static boolean entryExists(Connection conn, String sessionId, String entryId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM session_entries WHERE session_id = ? AND entry_id = ?")) {
            ps.setString(1, sessionId);
            ps.setString(2, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static long findEntrySeq(Connection conn, String sessionId, String entryId) throws SQLException {
        if (entryId == null || entryId.isBlank()) {
            return 0L;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT seq FROM session_entries WHERE session_id = ? AND entry_id = ?")) {
            ps.setString(1, sessionId);
            ps.setString(2, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    static String readHeadSnapshotJson(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT head_snapshot_json FROM sessions WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    static Optional<SessionHead> loadHead(Connection conn, String sessionId) throws SQLException {
        final SessionHeader header;
        final String activeLeafId;
        final long activeLeafSeq;
        final long fencingEpoch;
        final String rawSnapshotJson;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT version, id, created_at, tenant_id, principal_id, agent_id,
                       session_key, parent_session_id, parent_entry_id, metadata_json,
                       leaf_entry_id, active_leaf_seq, fencing_epoch, head_snapshot_json
                FROM sessions
                WHERE id = ?
                """)) {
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
            snapshot = BranchSnapshot.fromProjection(
                    SessionProjector.project(extractBranch(conn, sessionId, activeLeafId)));
        } else {
            snapshot = SessionJsonCodec.decodeBranchSnapshot(rawSnapshotJson);
        }
        return Optional.of(new SessionHead(header, activeLeafId, fencingEpoch, snapshot));
    }

    static Optional<ActiveSessionWindow> loadActiveWindow(Connection conn, String sessionId) throws SQLException {
        final SessionHeader header;
        final String activeLeafId;
        final long activeLeafSeq;
        final String windowStartEntryId;
        final long windowStartSeq;
        final long fencingEpoch;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT version, id, created_at, tenant_id, principal_id, agent_id,
                       session_key, parent_session_id, parent_entry_id, metadata_json,
                       leaf_entry_id, active_leaf_seq, window_start_entry_id, window_start_seq, fencing_epoch
                FROM sessions
                WHERE id = ?
                """)) {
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
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT entry_id, payload_json FROM session_entries WHERE session_id = ? AND seq >= ? AND seq <= ? ORDER BY seq ASC")) {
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
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT entry_id, payload_json FROM session_entries WHERE session_id = ? ORDER BY seq ASC")) {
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
    }

    static Optional<String> findSessionIdByApprovalId(Connection conn, String approvalId) throws SQLException {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT session_id FROM session_entries WHERE approval_id = ? ORDER BY seq ASC LIMIT 1")) {
            ps.setString(1, approvalId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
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
                Instant.parse(rs.getString(3)),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                SessionJsonCodec.decodeMetadata(rs.getString(10))
        );
    }

    static Optional<SessionHeader> readHeader(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT version, id, created_at, tenant_id, principal_id, agent_id,
                       session_key, parent_session_id, parent_entry_id, metadata_json
                FROM sessions
                WHERE id = ?
                """)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                int version = rs.getInt(1);
                if (version > SessionHeader.CURRENT_FORMAT_VERSION) {
                    throw new SessionFormatException("Unsupported session version: " + version);
                }
                SessionHeader header = new SessionHeader(
                        version,
                        rs.getString(2),
                        Instant.parse(rs.getString(3)),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8),
                        rs.getString(9),
                        SessionJsonCodec.decodeMetadata(rs.getString(10))
                );
                return Optional.of(header);
            }
        }
    }

    static Optional<String> currentLeafId(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT leaf_entry_id FROM sessions WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(rs.getString(1));
            }
        }
    }

    static List<SessionEntry> getAllEntries(Connection conn, String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT payload_json FROM session_entries WHERE session_id = ? ORDER BY seq ASC")) {
            ps.setString(1, sessionId);
            List<SessionEntry> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(SessionJsonCodec.decodeEntry(rs.getString(1)));
                }
            }
            return List.copyOf(result);
        }
    }

    static List<SessionEntry> extractBranch(Connection conn,
                                            String sessionId,
                                            String leafEntryId) throws SQLException {
        String targetLeaf = leafEntryId;
        if (targetLeaf == null) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT leaf_entry_id FROM sessions WHERE id = ?")) {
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
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT entry_id, payload_json FROM session_entries WHERE session_id = ?")) {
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

    static String buildFtsMatchQuery(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] tokens = raw.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            if (token.isEmpty() || token.codePoints().noneMatch(Character::isLetterOrDigit)) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(" AND ");
            }
            sb.append('"').append(token.replace("\"", "\"\"")).append('"').append('*');
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    static String escapeLike(String value) {
        return value.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
