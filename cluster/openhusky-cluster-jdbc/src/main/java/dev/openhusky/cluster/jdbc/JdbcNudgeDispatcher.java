package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Cross-pod nudge dispatcher for {@link JdbcRunControlPlane}.
 *
 * <p>Exclusively owns {@code lifecycleLock}, the active nudge listener registry, the daemon
 * polling scheduler, and the optional reflection-based PostgreSQL {@code LISTEN/NOTIFY}
 * listener thread.</p>
 */
final class JdbcNudgeDispatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcRunControlPlane.class);

    private final DataSource dataSource;
    private final JdbcDialect dialect;
    private final String commandsTable;
    private final Duration pollInterval;
    private final String pgNotifyChannel;
    private final Supplier<Connection> pgListenConnectionSupplier;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> nudgeListeners = new ConcurrentHashMap<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private volatile ScheduledExecutorService poller;
    private volatile Thread pgListenerThread;
    private volatile boolean closed;

    JdbcNudgeDispatcher(
            DataSource dataSource,
            JdbcDialect dialect,
            String commandsTable,
            Duration pollInterval,
            String pgNotifyChannel,
            Supplier<Connection> pgListenConnectionSupplier
    ) {
        this.dataSource = dataSource;
        this.dialect = dialect;
        this.commandsTable = commandsTable;
        this.pollInterval = pollInterval;
        this.pgNotifyChannel = pgNotifyChannel;
        this.pgListenConnectionSupplier = pgListenConnectionSupplier;
    }

    AutoCloseable subscribe(String sessionId, Runnable onNudge) {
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

    void emitPgNotifyBestEffort(Connection conn, String payload) {
        if (pgNotifyChannel == null || dialect != JdbcDialect.POSTGRESQL) {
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
}
