package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import dev.openhusky.session.jdbc.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 复用 {@link JdbcNudgeDispatcher} 共享 PostgreSQL {@code LISTEN/NOTIFY} 连接的定时任务变更通道（RFC-031 §3.3.1）。
 */
final class JdbcPgScheduleWakeupChannel implements ScheduleWakeupChannel {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcPgScheduleWakeupChannel.class);

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final JdbcNudgeDispatcher nudgeDispatcher;
    private final String pgNotifyChannel;
    private volatile boolean closed;

    JdbcPgScheduleWakeupChannel(
            DataSource dataSource,
            SqlDialect dialect,
            JdbcNudgeDispatcher nudgeDispatcher,
            String pgNotifyChannel
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.nudgeDispatcher = Objects.requireNonNull(nudgeDispatcher, "nudgeDispatcher");
        this.pgNotifyChannel = pgNotifyChannel;
    }

    @Override
    public void publishScheduleChanged() {
        if (closed || pgNotifyChannel == null || !dialect.supportsPgNotify()) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            nudgeDispatcher.emitPgNotifyBestEffort(conn, JdbcNudgeDispatcher.SCHEDULE_CHANGED_PAYLOAD);
            if (!conn.getAutoCommit()) {
                conn.commit();
            }
        } catch (SQLException | RuntimeException ex) {
            LOG.debug("Best-effort pg_notify('{}') skipped for schedule change: {}",
                    pgNotifyChannel, ex.getMessage());
        }
    }

    @Override
    public AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
        Objects.requireNonNull(onChanged, "onChanged");
        if (closed) {
            return () -> {};
        }
        return nudgeDispatcher.subscribeScheduleChanged(onChanged);
    }

    @Override
    public boolean isHealthy() {
        return !closed && pgNotifyChannel != null && dialect.supportsPgNotify()
                && nudgeDispatcher.isPgListenHealthy();
    }

    @Override
    public AutoCloseable onHealthChange(Runnable onHealthChange) {
        Objects.requireNonNull(onHealthChange, "onHealthChange");
        if (closed) {
            return () -> {};
        }
        return nudgeDispatcher.onPgHealthChange(onHealthChange);
    }

    @Override
    public void close() {
        closed = true;
    }
}
