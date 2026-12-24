package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.session.jdbc.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Cross-pod nudge and wakeup dispatcher for {@link JdbcRunControlPlane} and
 * {@link JdbcPgTurnWakeupChannel}.
 *
 * <p>Exclusively owns {@code lifecycleLock}, the active control-plane nudge and durable-wakeup
 * listener registries, the adaptive control-plane poller thread, and the optional reflection-based
 * PostgreSQL {@code LISTEN/NOTIFY} listener thread multiplexing {@code __oh:turn:work},
 * {@code __oh:turn:term:<turnId>}, and legacy bare {@code <sessionId>} payloads.</p>
 */
final class JdbcNudgeDispatcher implements AutoCloseable {

    static final Duration DEFAULT_PG_FALLBACK_POLL_INTERVAL = Duration.ofSeconds(3);
    static final String TURN_WORK_PAYLOAD = "__oh:turn:work";
    static final String TURN_TERM_PREFIX = "__oh:turn:term:";
    static final String SCHEDULE_CHANGED_PAYLOAD = "__oh:schedule:changed";

    private static final Logger LOG = LoggerFactory.getLogger(JdbcRunControlPlane.class);

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String commandsTable;
    private final Duration pollInterval;
    private final Duration pgFallbackPollInterval;
    private final String pgNotifyChannel;
    private final Supplier<Connection> pgListenConnectionSupplier;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> nudgeListeners = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Runnable> workWakeupListeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> terminalWakeupListeners = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Runnable> scheduleWakeupListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Runnable> pgHealthListeners = new CopyOnWriteArrayList<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final ReentrantLock pollerLock = new ReentrantLock();
    private final Condition pollerWakeup = pollerLock.newCondition();
    private volatile boolean pollerWakeupPending;
    private volatile boolean pgListenHealthy;
    private volatile Thread controlPollerThread;
    private volatile Thread pgListenerThread;
    private volatile boolean closed;

    static Connection openPgListenConnection(DataSource dataSource) {
        try {
            return dataSource.getConnection();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to open PostgreSQL LISTEN connection", ex);
        }
    }

    JdbcNudgeDispatcher(
            DataSource dataSource,
            SqlDialect dialect,
            String commandsTable,
            Duration pollInterval,
            Duration pgFallbackPollInterval,
            String pgNotifyChannel,
            Supplier<Connection> pgListenConnectionSupplier
    ) {
        this.dataSource = dataSource;
        this.dialect = dialect;
        this.commandsTable = commandsTable;
        this.pollInterval = pollInterval;
        this.pgFallbackPollInterval = pgFallbackPollInterval != null
                ? pgFallbackPollInterval
                : DEFAULT_PG_FALLBACK_POLL_INTERVAL;
        this.pgNotifyChannel = pgNotifyChannel;
        this.pgListenConnectionSupplier = pgListenConnectionSupplier;
    }

    AutoCloseable subscribe(String sessionId, Runnable onNudge) {
        CopyOnWriteArrayList<Runnable> listeners = nudgeListeners.computeIfAbsent(
                sessionId, ignored -> new CopyOnWriteArrayList<>());
        listeners.add(onNudge);
        ensureControlPollerRunning();
        ensurePgListenerRunning();
        return () -> {
            listeners.remove(onNudge);
            if (listeners.isEmpty()) {
                nudgeListeners.remove(sessionId, listeners);
            }
        };
    }

    AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
        Objects.requireNonNull(onWorkAvailable, "onWorkAvailable");
        workWakeupListeners.add(onWorkAvailable);
        ensurePgListenerRunning();
        return () -> workWakeupListeners.remove(onWorkAvailable);
    }

    AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(onTerminal, "onTerminal");
        CopyOnWriteArrayList<Runnable> listeners = terminalWakeupListeners.computeIfAbsent(
                turnId, ignored -> new CopyOnWriteArrayList<>());
        listeners.add(onTerminal);
        ensurePgListenerRunning();
        return () -> {
            listeners.remove(onTerminal);
            if (listeners.isEmpty()) {
                terminalWakeupListeners.remove(turnId, listeners);
            }
        };
    }

    AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
        Objects.requireNonNull(onChanged, "onChanged");
        scheduleWakeupListeners.add(onChanged);
        ensurePgListenerRunning();
        return () -> scheduleWakeupListeners.remove(onChanged);
    }

    AutoCloseable onPgHealthChange(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        pgHealthListeners.add(listener);
        return () -> pgHealthListeners.remove(listener);
    }

    boolean isPgNotifyEnabled() {
        return pgNotifyChannel != null && dialect.supportsPgNotify();
    }

    void emitPgNotifyBestEffort(Connection conn, String payload) {
        if (!isPgNotifyEnabled()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_notify(?, ?)")) {
            ps.setString(1, pgNotifyChannel);
            ps.setString(2, payload);
            ps.execute();
        } catch (SQLException ex) {
            LOG.debug("Best-effort pg_notify('{}') skipped: {}", pgNotifyChannel, ex.getMessage());
        }
    }

    void handlePgNotification(String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        if (TURN_WORK_PAYLOAD.equals(payload)) {
            fireWorkWakeups();
            return;
        }
        if (SCHEDULE_CHANGED_PAYLOAD.equals(payload)) {
            fireScheduleWakeups();
            return;
        }
        if (payload.startsWith(TURN_TERM_PREFIX)) {
            String turnId = payload.substring(TURN_TERM_PREFIX.length());
            if (!turnId.isBlank()) {
                fireTurnTerminal(turnId);
            }
            return;
        }
        if (!payload.startsWith("__oh:")) {
            fireNudges(payload);
        }
    }

    void fireNudges(String sessionId) {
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

    void fireWorkWakeups() {
        for (Runnable listener : workWakeupListeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.warn("Turn work-available listener threw exception: {}", ex.getMessage(), ex);
            }
        }
    }

    void fireTurnTerminal(String turnId) {
        CopyOnWriteArrayList<Runnable> listeners = terminalWakeupListeners.get(turnId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.warn("Turn terminal wakeup listener threw exception for turn '{}': {}",
                        turnId, ex.getMessage(), ex);
            }
        }
    }

    void fireScheduleWakeups() {
        for (Runnable listener : scheduleWakeupListeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.debug("Schedule wakeup listener threw exception: {}", ex.getMessage());
            }
        }
    }

    private void firePgHealthListeners() {
        for (Runnable listener : pgHealthListeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.debug("PostgreSQL LISTEN health listener threw exception: {}", ex.getMessage());
            }
        }
    }

    boolean isPgListenHealthy() {
        return pgListenHealthy;
    }

    Duration effectiveControlPollInterval() {
        if (pgListenHealthy && pgFallbackPollInterval.compareTo(pollInterval) > 0) {
            return pgFallbackPollInterval;
        }
        return pollInterval;
    }

    void setPgListenHealthyForTest(boolean healthy) {
        boolean wasHealthy = this.pgListenHealthy;
        this.pgListenHealthy = healthy;
        if (wasHealthy != healthy) {
            signalControlPoller();
            firePgHealthListeners();
        }
    }

    @Override
    public void close() {
        closed = true;
        boolean wasHealthy = pgListenHealthy;
        pgListenHealthy = false;
        lifecycleLock.lock();
        try {
            Thread poller = this.controlPollerThread;
            this.controlPollerThread = null;
            if (poller != null) {
                poller.interrupt();
            }
            Thread listener = this.pgListenerThread;
            this.pgListenerThread = null;
            if (listener != null) {
                listener.interrupt();
            }
        } finally {
            lifecycleLock.unlock();
        }
        signalControlPoller();
        if (wasHealthy) {
            firePgHealthListeners();
        }
        nudgeListeners.clear();
        workWakeupListeners.clear();
        terminalWakeupListeners.clear();
        scheduleWakeupListeners.clear();
        pgHealthListeners.clear();
    }

    private void ensureControlPollerRunning() {
        if (closed || controlPollerThread != null) {
            return;
        }
        lifecycleLock.lock();
        try {
            if (!closed && controlPollerThread == null) {
                this.controlPollerThread = HuskyExecutors.startThread(
                        "openhusky-jdbc-control-poller",
                        this::pollControlLoop);
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void ensurePgListenerRunning() {
        if (closed || pgListenerThread != null || pgNotifyChannel == null
                || pgListenConnectionSupplier == null || !dialect.supportsPgNotify()) {
            return;
        }
        lifecycleLock.lock();
        try {
            if (!closed && pgListenerThread == null && pgNotifyChannel != null
                    && pgListenConnectionSupplier != null && dialect.supportsPgNotify()) {
                this.pgListenerThread = HuskyExecutors.startThread(
                        "openhusky-jdbc-pg-listen-" + pgNotifyChannel,
                        this::runPgListenLoop);
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void pollControlLoop() {
        while (!closed && !Thread.currentThread().isInterrupted()) {
            pollerWakeupPending = false;
            pollSubscribedSessionsSafe();
            if (closed) {
                break;
            }
            Duration waitDuration = effectiveControlPollInterval();
            awaitNextControlPoll(waitDuration);
        }
    }

    private void awaitNextControlPoll(Duration waitDuration) {
        long waitNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1), waitDuration.toNanos());
        pollerLock.lock();
        try {
            if (!closed && !pollerWakeupPending) {
                pollerWakeup.awaitNanos(waitNanos);
            }
            pollerWakeupPending = false;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            pollerLock.unlock();
        }
    }

    private void signalControlPoller() {
        pollerLock.lock();
        try {
            pollerWakeupPending = true;
            pollerWakeup.signalAll();
        } finally {
            pollerLock.unlock();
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
                    markPgListenUnhealthy();
                    return;
                }
                if (!conn.getAutoCommit()) {
                    conn.setAutoCommit(true);
                }
                try (Statement st = conn.createStatement()) {
                    st.execute("LISTEN \"" + pgNotifyChannel + "\"");
                }
                Class<?> pgConnClass = Class.forName("org.postgresql.PGConnection");
                Object pgConn = conn.unwrap(pgConnClass);
                Method getNotifications = pgConnClass.getMethod("getNotifications", int.class);
                Method getParameter = null;
                boolean wasHealthy = pgListenHealthy;
                pgListenHealthy = true;
                signalControlPoller();
                if (!wasHealthy) {
                    firePgHealthListeners();
                }

                while (!closed && !Thread.currentThread().isInterrupted()) {
                    Object[] notifications = (Object[]) getNotifications.invoke(pgConn, 500);
                    if (notifications != null) {
                        for (Object notif : notifications) {
                            if (getParameter == null) {
                                getParameter = notif.getClass().getMethod("getParameter");
                            }
                            Object param = getParameter.invoke(notif);
                            if (param instanceof String payload && !payload.isBlank()) {
                                handlePgNotification(payload);
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                markPgListenUnhealthy();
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
            } finally {
                markPgListenUnhealthy();
            }
        }
    }

    private void markPgListenUnhealthy() {
        boolean wasHealthy = pgListenHealthy;
        pgListenHealthy = false;
        if (wasHealthy && !closed) {
            signalControlPoller();
            firePgHealthListeners();
        }
    }
}
