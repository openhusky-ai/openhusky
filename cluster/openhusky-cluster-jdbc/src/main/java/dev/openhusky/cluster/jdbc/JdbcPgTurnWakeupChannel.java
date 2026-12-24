package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.session.jdbc.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PostgreSQL {@code LISTEN/NOTIFY}-backed {@link TurnWakeupChannel} multiplexing durable worker and
 * terminal hints over the shared {@link JdbcNudgeDispatcher} connection.
 */
final class JdbcPgTurnWakeupChannel implements TurnWakeupChannel {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcPgTurnWakeupChannel.class);
    static final long DEFAULT_WORK_THROTTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final int MAX_PG_NOTIFY_PAYLOAD_BYTES = 7900;

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final JdbcNudgeDispatcher nudgeDispatcher;
    private final String pgNotifyChannel;
    private final long workThrottleNanos;
    private final AtomicLong lastWorkNotifyNanos;
    private volatile boolean closed;

    JdbcPgTurnWakeupChannel(
            DataSource dataSource,
            SqlDialect dialect,
            JdbcNudgeDispatcher nudgeDispatcher,
            String pgNotifyChannel
    ) {
        this(dataSource, dialect, nudgeDispatcher, pgNotifyChannel, DEFAULT_WORK_THROTTLE_NANOS);
    }

    JdbcPgTurnWakeupChannel(
            DataSource dataSource,
            SqlDialect dialect,
            JdbcNudgeDispatcher nudgeDispatcher,
            String pgNotifyChannel,
            long workThrottleNanos
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.nudgeDispatcher = Objects.requireNonNull(nudgeDispatcher, "nudgeDispatcher");
        this.pgNotifyChannel = pgNotifyChannel;
        this.workThrottleNanos = Math.max(0L, workThrottleNanos);
        this.lastWorkNotifyNanos = new AtomicLong(System.nanoTime() - this.workThrottleNanos - 1L);
    }

    @Override
    public void publishWorkAvailable() {
        publishWorkAvailableAt(System.nanoTime());
    }

    void publishWorkAvailableAt(long now) {
        if (closed || pgNotifyChannel == null || !dialect.supportsPgNotify()) {
            return;
        }
        if (workThrottleNanos > 0L) {
            long prev = lastWorkNotifyNanos.get();
            if ((now - prev) >= 0L && (now - prev) < workThrottleNanos) {
                return;
            }
            if (!lastWorkNotifyNanos.compareAndSet(prev, now)) {
                return;
            }
        }
        emitNotify(JdbcNudgeDispatcher.TURN_WORK_PAYLOAD);
    }

    @Override
    public void publishTurnTerminal(String turnId) {
        if (closed || turnId == null || turnId.isBlank() || pgNotifyChannel == null || !dialect.supportsPgNotify()) {
            return;
        }
        String payload = JdbcNudgeDispatcher.TURN_TERM_PREFIX + turnId;
        if (payload.length() > MAX_PG_NOTIFY_PAYLOAD_BYTES) {
            return;
        }
        emitNotify(payload);
    }

    @Override
    public AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
        Objects.requireNonNull(onWorkAvailable, "onWorkAvailable");
        return nudgeDispatcher.subscribeWorkAvailable(onWorkAvailable);
    }

    @Override
    public AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(onTerminal, "onTerminal");
        return nudgeDispatcher.subscribeTurnTerminal(turnId, onTerminal);
    }

    @Override
    public void close() {
        closed = true;
    }

    private void emitNotify(String payload) {
        try (Connection conn = dataSource.getConnection()) {
            nudgeDispatcher.emitPgNotifyBestEffort(conn, payload);
            if (!conn.getAutoCommit()) {
                conn.commit();
            }
        } catch (SQLException | RuntimeException ex) {
            LOG.debug("Best-effort pg_notify('{}') skipped for wakeup payload: {}",
                    pgNotifyChannel, ex.getMessage());
        }
    }
}
