package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Pure-JDBC durable {@link RunControlPlane} implementing the Durable Write + Ephemeral Fast Nudge
 * architecture (RFC-014 §3.2.2 &amp; §3.4.2).
 *
 * <p>Commands ({@code ABORT}, {@code STEER}, {@code FOLLOW_UP}) are persisted in
 * {@code openhusky_control_commands} and claimed atomically via {@code SELECT ... FOR UPDATE}.
 * Exactly-once approval consumption is enforced cluster-wide via primary-key insertion into
 * {@code openhusky_approval_claims}.</p>
 *
 * <p>Cross-pod wakeups ({@link #subscribeNudge}) are driven by a lightweight configurable daemon
 * poller (default 200 ms) with an optional reflection-based PostgreSQL {@code LISTEN/NOTIFY}
 * fast path requiring zero compile-time PostgreSQL driver dependencies.</p>
 */
public final class JdbcRunControlPlane implements RunControlPlane, AutoCloseable {

    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(200);

    private static final Logger LOG = LoggerFactory.getLogger(JdbcRunControlPlane.class);
    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Pattern SAFE_CHANNEL = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");

    private static final String TYPE_ABORT = "ABORT";
    private static final String TYPE_STEER = "STEER";
    private static final String TYPE_FOLLOW_UP = "FOLLOW_UP";

    private final DataSource dataSource;
    private final JdbcDialect dialect;
    private final String tablePrefix;
    private final String commandsTable;
    private final String claimsTable;
    private final Clock clock;
    private final Duration pollInterval;
    private final String pgNotifyChannel;
    private final Supplier<Connection> pgListenConnectionSupplier;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> nudgeListeners = new ConcurrentHashMap<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private volatile ScheduledExecutorService poller;
    private volatile Thread pgListenerThread;
    private volatile boolean closed;

    private JdbcRunControlPlane(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : JdbcDialect.detect(this.dataSource);
        this.tablePrefix = JdbcDialect.normalizeTablePrefix(builder.tablePrefix);
        this.commandsTable = this.tablePrefix + "control_commands";
        this.claimsTable = this.tablePrefix + "approval_claims";
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        this.pollInterval = builder.pollInterval != null ? builder.pollInterval : DEFAULT_POLL_INTERVAL;
        if (this.pollInterval.isZero() || this.pollInterval.isNegative()) {
            throw new IllegalArgumentException("pollInterval must be positive: " + this.pollInterval);
        }
        if (builder.pgNotifyChannel != null && !SAFE_CHANNEL.matcher(builder.pgNotifyChannel).matches()) {
            throw new IllegalArgumentException("Invalid PostgreSQL NOTIFY channel: " + builder.pgNotifyChannel);
        }
        this.pgNotifyChannel = builder.pgNotifyChannel;
        this.pgListenConnectionSupplier = builder.pgListenConnectionSupplier;

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initControlPlaneTables(this.dataSource, this.dialect, this.tablePrefix);
        }
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    public JdbcDialect dialect() {
        return dialect;
    }

    @Override
    public void publish(Command command) {
        Objects.requireNonNull(command, "command");
        String commandType;
        String runId = null;
        String payloadJson;

        if (command instanceof Command.Abort abort) {
            commandType = TYPE_ABORT;
            runId = abort.runId();
            Map<String, Object> payload = new LinkedHashMap<>();
            if (abort.reason() != null) {
                payload.put("reason", abort.reason());
            }
            payloadJson = encodeJson(payload);
        } else if (command instanceof Command.Steer steer) {
            commandType = TYPE_STEER;
            payloadJson = encodeJson(Map.of("text", steer.text()));
        } else if (command instanceof Command.FollowUp followUp) {
            commandType = TYPE_FOLLOW_UP;
            payloadJson = encodeJson(Map.of("text", followUp.text()));
        } else {
            throw new IllegalStateException("Unhandled RunControlPlane.Command: " + command);
        }

        String insertSql = "INSERT INTO " + commandsTable
                + " (command_id, session_id, run_id, command_type, actor_id, payload_json, claimed_at, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, NULL, ?)";

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, command.commandId());
                ps.setString(2, command.sessionId());
                ps.setString(3, runId);
                ps.setString(4, commandType);
                ps.setString(5, command.actorId());
                ps.setString(6, payloadJson);
                setTimestampUtc(ps, 7, Timestamp.from(command.createdAt()));
                ps.executeUpdate();
            }
            if (pgNotifyChannel != null && dialect == JdbcDialect.POSTGRESQL) {
                emitPgNotifyBestEffort(conn, pgNotifyChannel, command.sessionId());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error publishing control command " + command.commandId(), e);
        }

        fireNudges(command.sessionId());
    }

    @Override
    public List<Command.Steer> drainSteer(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return inTransaction(conn -> {
            String selectSql = "SELECT seq_no, command_id, actor_id, payload_json, created_at FROM " + commandsTable
                    + " WHERE session_id = ? AND command_type = ? AND claimed_at IS NULL"
                    + " ORDER BY seq_no ASC FOR UPDATE";
            List<Long> seqNos = new ArrayList<>();
            List<Command.Steer> drained = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_STEER);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        seqNos.add(rs.getLong(1));
                        String cmdId = rs.getString(2);
                        String actorId = rs.getString(3);
                        String text = readJsonField(rs.getString(4), "text");
                        Instant createdAt = getInstantUtc(rs, 5);
                        drained.add(new Command.Steer(cmdId, sessionId, text == null ? "" : text, actorId, createdAt));
                    }
                }
            }
            if (!seqNos.isEmpty()) {
                markClaimed(conn, seqNos, clock.instant());
            }
            return drained.isEmpty() ? List.of() : List.copyOf(drained);
        }, "Failed to drain steer commands for session " + sessionId);
    }

    @Override
    public Optional<Command.FollowUp> pollFollowUp(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return inTransaction(conn -> {
            String selectSql = "SELECT seq_no, command_id, actor_id, payload_json, created_at FROM " + commandsTable
                    + " WHERE session_id = ? AND command_type = ? AND claimed_at IS NULL"
                    + " ORDER BY seq_no ASC LIMIT 1 FOR UPDATE";
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_FOLLOW_UP);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    long seqNo = rs.getLong(1);
                    String cmdId = rs.getString(2);
                    String actorId = rs.getString(3);
                    String text = readJsonField(rs.getString(4), "text");
                    Instant createdAt = getInstantUtc(rs, 5);
                    markClaimed(conn, List.of(seqNo), clock.instant());
                    return Optional.of(new Command.FollowUp(
                            cmdId, sessionId, text == null ? "" : text, actorId, createdAt));
                }
            }
        }, "Failed to poll follow-up command for session " + sessionId);
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return inTransaction(conn -> {
            String selectSql = runId != null
                    ? "SELECT seq_no, command_id, run_id, actor_id, payload_json, created_at FROM " + commandsTable
                            + " WHERE session_id = ? AND command_type = ? AND claimed_at IS NULL"
                            + " AND (run_id IS NULL OR run_id = ?)"
                            + " ORDER BY seq_no ASC LIMIT 1 FOR UPDATE"
                    : "SELECT seq_no, command_id, run_id, actor_id, payload_json, created_at FROM " + commandsTable
                            + " WHERE session_id = ? AND command_type = ? AND claimed_at IS NULL"
                            + " AND run_id IS NULL"
                            + " ORDER BY seq_no ASC LIMIT 1 FOR UPDATE";
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_ABORT);
                if (runId != null) {
                    ps.setString(3, runId);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    long seqNo = rs.getLong(1);
                    String cmdId = rs.getString(2);
                    String cmdRunId = rs.getString(3);
                    String actorId = rs.getString(4);
                    String reason = readJsonField(rs.getString(5), "reason");
                    Instant createdAt = getInstantUtc(rs, 6);
                    markClaimed(conn, List.of(seqNo), clock.instant());
                    return Optional.of(new Command.Abort(cmdId, sessionId, cmdRunId, reason, actorId, createdAt));
                }
            }
        }, "Failed to poll abort command for session " + sessionId);
    }

    @Override
    public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(ownerId, "ownerId");

        String sql = "INSERT INTO " + claimsTable
                + " (approval_id, session_id, claimed_by, claimed_at) VALUES (?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, approvalId);
            ps.setString(2, sessionId);
            ps.setString(3, ownerId);
            setTimestampUtc(ps, 4, Timestamp.from(clock.instant()));
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            if (JdbcDialect.isDuplicateKey(e)) {
                return false;
            }
            throw new IllegalStateException("JDBC error claiming approval " + approvalId, e);
        }
    }

    @Override
    public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(onNudge, "onNudge");
        CopyOnWriteArrayList<Runnable> listeners = nudgeListeners.computeIfAbsent(
                sessionId, ignored -> new CopyOnWriteArrayList<>());
        listeners.add(onNudge);
        ensureBackgroundNudgeRunning();
        return () -> {
            listeners.remove(onNudge);
            if (listeners.isEmpty()) {
                nudgeListeners.remove(sessionId, listeners);
            }
        };
    }

    @Override
    public void close() {
        closed = true;
        lifecycleLock.lock();
        try {
            ScheduledExecutorService exec = this.poller;
            this.poller = null;
            if (exec != null) {
                exec.shutdownNow();
            }
            Thread listener = this.pgListenerThread;
            this.pgListenerThread = null;
            if (listener != null) {
                listener.interrupt();
            }
        } finally {
            lifecycleLock.unlock();
        }
        nudgeListeners.clear();
    }

    private void ensureBackgroundNudgeRunning() {
        if (closed) {
            return;
        }
        if (poller == null) {
            lifecycleLock.lock();
            try {
                if (closed) {
                    return;
                }
                if (poller == null) {
                    ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "openhusky-jdbc-control-poller");
                        t.setDaemon(true);
                        return t;
                    });
                    long intervalMs = Math.max(1L, pollInterval.toMillis());
                    exec.scheduleWithFixedDelay(this::pollSubscribedSessionsSafe, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
                    this.poller = exec;
                }
                if (pgListenerThread == null && pgNotifyChannel != null && pgListenConnectionSupplier != null) {
                    this.pgListenerThread = HuskyExecutors.startThread(
                            "openhusky-jdbc-pg-listen-" + pgNotifyChannel,
                            this::runPgListenLoop);
                }
            } finally {
                lifecycleLock.unlock();
            }
        }
    }

    private void pollSubscribedSessionsSafe() {
        if (closed || nudgeListeners.isEmpty()) {
            return;
        }
        List<String> subscribedIds = new ArrayList<>(nudgeListeners.keySet());
        if (subscribedIds.isEmpty()) {
            return;
        }
        try {
            List<String> sessionsWithPending = findSessionsWithUnclaimedCommands(subscribedIds);
            for (String sid : sessionsWithPending) {
                fireNudges(sid);
            }
        } catch (RuntimeException ex) {
            if (!closed) {
                LOG.debug("JDBC control-plane nudge poll error: {}", ex.getMessage(), ex);
            }
        }
    }

    private List<String> findSessionsWithUnclaimedCommands(List<String> sessionIds) {
        if (sessionIds.isEmpty()) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        // Query in bounded chunks to keep IN-clause parameter counts portable across DBs
        int chunkSize = 100;
        for (int start = 0; start < sessionIds.size(); start += chunkSize) {
            int end = Math.min(sessionIds.size(), start + chunkSize);
            List<String> chunk = sessionIds.subList(start, end);
            StringBuilder sql = new StringBuilder(
                    "SELECT DISTINCT session_id FROM " + commandsTable + " WHERE claimed_at IS NULL AND session_id IN (");
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('?');
            }
            sql.append(')');

            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < chunk.size(); i++) {
                    ps.setString(i + 1, chunk.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        found.add(rs.getString(1));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("JDBC error polling unclaimed control commands", e);
            }
        }
        return found;
    }

    private void runPgListenLoop() {
        while (!closed && !Thread.currentThread().isInterrupted()) {
            try (Connection conn = pgListenConnectionSupplier.get()) {
                if (conn == null) {
                    return;
                }
                try (Statement st = conn.createStatement()) {
                    st.execute("LISTEN " + pgNotifyChannel);
                }
                Class<?> pgConnClass = Class.forName("org.postgresql.PGConnection");
                Object pgConn = conn.unwrap(pgConnClass);
                Method getNotifications = pgConnClass.getMethod("getNotifications", int.class);
                Method getParameter = null;

                while (!closed && !Thread.currentThread().isInterrupted()) {
                    Object[] notifications = (Object[]) getNotifications.invoke(pgConn, 500);
                    if (notifications != null) {
                        for (Object notif : notifications) {
                            if (getParameter == null) {
                                getParameter = notif.getClass().getMethod("getParameter");
                            }
                            Object param = getParameter.invoke(notif);
                            if (param instanceof String sid && !sid.isBlank()) {
                                fireNudges(sid);
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                if (!closed) {
                    LOG.debug("PostgreSQL LISTEN loop interrupted or failed (polling fallback active): {}",
                            ex.getMessage());
                    try {
                        Thread.sleep(Math.max(100L, pollInterval.toMillis()));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private static void emitPgNotifyBestEffort(Connection conn, String channel, String payload) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_notify(?, ?)")) {
            ps.setString(1, channel);
            ps.setString(2, payload);
            ps.execute();
        } catch (SQLException ex) {
            LOG.debug("Best-effort pg_notify('{}') skipped: {}", channel, ex.getMessage());
        }
    }

    private void markClaimed(Connection conn, List<Long> seqNos, Instant claimedAt) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "UPDATE " + commandsTable + " SET claimed_at = ? WHERE seq_no IN (");
        for (int i = 0; i < seqNos.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            setTimestampUtc(ps, 1, Timestamp.from(claimedAt));
            for (int i = 0; i < seqNos.size(); i++) {
                ps.setLong(i + 2, seqNos.get(i));
            }
            ps.executeUpdate();
        }
    }

    private void fireNudges(String sessionId) {
        CopyOnWriteArrayList<Runnable> listeners = nudgeListeners.get(sessionId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.warn("Control-plane nudge listener threw exception for session '{}': {}",
                        sessionId, ex.getMessage(), ex);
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
        } catch (SQLException e) {
            throw new IllegalStateException(errorMessage, e);
        }
    }

    private static String encodeJson(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize control command payload", e);
        }
    }

    private static String readJsonField(String payloadJson, String fieldName) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(payloadJson);
            JsonNode field = node.get(fieldName);
            return (field == null || field.isNull()) ? null : field.asText();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupted control command payload JSON", e);
        }
    }

    private static void setTimestampUtc(PreparedStatement ps, int index, Timestamp ts) throws SQLException {
        ps.setTimestamp(index, ts, Calendar.getInstance(UTC));
    }

    private static Instant getInstantUtc(ResultSet rs, int index) throws SQLException {
        Timestamp ts = rs.getTimestamp(index, Calendar.getInstance(UTC));
        return ts == null ? null : ts.toInstant();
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

    public static final class Builder {
        private final DataSource dataSource;
        private JdbcDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private Clock clock = Clock.systemUTC();
        private Duration pollInterval = DEFAULT_POLL_INTERVAL;
        private String pgNotifyChannel;
        private Supplier<Connection> pgListenConnectionSupplier;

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

        public Builder pollInterval(Duration pollInterval) {
            this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
            return this;
        }

        public Builder pgNotifyChannel(String pgNotifyChannel) {
            this.pgNotifyChannel = pgNotifyChannel;
            return this;
        }

        public Builder pgListenConnectionSupplier(Supplier<Connection> pgListenConnectionSupplier) {
            this.pgListenConnectionSupplier = pgListenConnectionSupplier;
            return this;
        }

        public JdbcRunControlPlane build() {
            return new JdbcRunControlPlane(this);
        }
    }
}
