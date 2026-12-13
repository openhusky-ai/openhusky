package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Unified pure-JDBC assembly facade wiring all core OpenHusky cluster stores from a single
 * {@link DataSource} with guaranteed dialect, table-prefix, and transactional fencing alignment.
 *
 * <p>{@link #sessionStore()} is always wired with {@link JdbcSessionLeaseManager#fencingGuard()}
 * from {@link #leaseManager()} and shares the same {@link #sessionTablePrefix()}, eliminating
 * split-brain misconfiguration before the first session row is created.</p>
 *
 * <p>{@link #controlPlane()}, {@link #scheduleStore()}, {@link #backgroundTaskStore()},
 * {@link #artifactStore()}, and {@link #memoryStore()} are initialized lazily on first access
 * using virtual-thread-safe {@link ReentrantLock} synchronization. Calling {@link #close()}
 * idempotently shuts down the control plane if it was initialized and rejects subsequent store
 * accessors with {@link IllegalStateException}.</p>
 *
 * <p>Optional protocol-specific stores ({@code dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog}
 * and {@code dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore}) remain outside this facade so
 * {@code openhusky-agui} and {@code openhusky-a2a} stay optional dependencies; callers can build
 * them directly using {@link #dataSource()}, {@link #dialect()}, and {@link #tablePrefix()}.</p>
 */
public final class JdbcCluster implements AutoCloseable {

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String sessionTablePrefix;
    private final boolean schemaAutoInit;
    private final Clock clock;
    private final Clock explicitClock;
    private final Duration controlPollInterval;
    private final String pgNotifyChannel;
    private final Supplier<Connection> pgListenConnectionSupplier;

    private final JdbcSessionLeaseManager leaseManager;
    private final JdbcSessionStore sessionStore;

    private final ReentrantLock lock = new ReentrantLock();
    private volatile boolean closed;
    private volatile JdbcApprovalStore approvalStore;
    private volatile JdbcRunControlPlane controlPlane;
    private volatile JdbcTurnStore turnStore;
    private volatile JdbcToolExecutionJournal toolExecutionJournal;
    private volatile JdbcScheduleStore scheduleStore;
    private volatile JdbcBackgroundTaskStore backgroundTaskStore;
    private volatile JdbcArtifactStore artifactStore;
    private volatile JdbcMemoryStore memoryStore;

    private JdbcCluster(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.sessionTablePrefix = builder.sessionTablePrefix != null
                ? SqlDialect.normalizeTablePrefix(builder.sessionTablePrefix)
                : this.tablePrefix;
        this.schemaAutoInit = builder.schemaAutoInit;
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        this.explicitClock = builder.clock;
        this.controlPollInterval = builder.controlPollInterval;
        this.pgNotifyChannel = builder.pgNotifyChannel;
        this.pgListenConnectionSupplier = builder.pgListenConnectionSupplier;

        JdbcSessionLeaseManager.Builder leaseBuilder = JdbcSessionLeaseManager.builder(this.dataSource)
                .dialect(this.dialect)
                .tablePrefix(this.tablePrefix)
                .sessionTablePrefix(this.sessionTablePrefix)
                .schemaAutoInit(this.schemaAutoInit);
        if (this.explicitClock != null) {
            leaseBuilder.clock(this.explicitClock);
        }
        this.leaseManager = leaseBuilder.build();
        this.sessionStore = JdbcSessionStore.builder(this.dataSource)
                .dialect(this.dialect)
                .tablePrefix(this.sessionTablePrefix)
                .schemaAutoInit(this.schemaAutoInit)
                .fencingGuard(this.leaseManager.fencingGuard())
                .build();
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public SqlDialect dialect() {
        return dialect;
    }

    public String tablePrefix() {
        return tablePrefix;
    }

    public String sessionTablePrefix() {
        return sessionTablePrefix;
    }

    public boolean schemaAutoInit() {
        return schemaAutoInit;
    }

    public Clock clock() {
        return clock;
    }

    /**
     * Returns non-owning references for direct execution. Keep this cluster open
     * until all runtimes using its stores have closed.
     *
     * @throws IllegalStateException if this cluster has been closed
     */
    public RuntimeInfrastructure infrastructure() {
        ensureOpen();
        return new RuntimeInfrastructure(sessionStore(), leaseManager(), controlPlane(), approvalStore());
    }

    /**
     * Includes the turn queue and journal for the same storage namespace.
     * Independent agents sharing a data source must use separate table and session prefixes.
     *
     * @throws IllegalStateException if this cluster has been closed
     */
    public DurableInfrastructure durableInfrastructure() {
        return new DurableInfrastructure(infrastructure(), turnStore(), toolExecutionJournal());
    }

    /**
     * Returns the cluster {@link JdbcSessionLeaseManager}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcSessionLeaseManager leaseManager() {
        ensureOpen();
        return leaseManager;
    }

    /**
     * Returns the cluster {@link JdbcSessionStore}, always wired with
     * {@link JdbcSessionLeaseManager#fencingGuard()} and {@link #sessionTablePrefix()}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcSessionStore sessionStore() {
        ensureOpen();
        return sessionStore;
    }

    /**
     * Lazily creates and returns the unified cluster {@link JdbcApprovalStore}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcApprovalStore approvalStore() {
        JdbcApprovalStore existing = approvalStore;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (approvalStore == null) {
                approvalStore = buildApprovalStoreLocked();
            }
            return approvalStore;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcRunControlPlane}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcRunControlPlane controlPlane() {
        JdbcRunControlPlane existing = controlPlane;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (controlPlane == null) {
                if (approvalStore == null) {
                    approvalStore = buildApprovalStoreLocked();
                }
                JdbcRunControlPlane.Builder builder = JdbcRunControlPlane.builder(dataSource)
                        .dialect(dialect)
                        .tablePrefix(tablePrefix)
                        .schemaAutoInit(schemaAutoInit)
                        .approvalStore(approvalStore);
                if (explicitClock != null) {
                    builder.clock(explicitClock);
                }
                if (controlPollInterval != null) {
                    builder.pollInterval(controlPollInterval);
                }
                if (pgNotifyChannel != null) {
                    builder.pgNotifyChannel(pgNotifyChannel);
                }
                if (pgListenConnectionSupplier != null) {
                    builder.pgListenConnectionSupplier(pgListenConnectionSupplier);
                }
                controlPlane = builder.build();
            }
            return controlPlane;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcTurnStore} wired with {@link #leaseManager()},
     * {@link #sessionStore()}, and {@link #approvalStore()}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcTurnStore turnStore() {
        JdbcTurnStore existing = turnStore;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (turnStore == null) {
                if (approvalStore == null) {
                    approvalStore = buildApprovalStoreLocked();
                }
                turnStore = buildTurnStoreLocked(approvalStore);
            }
            return turnStore;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcToolExecutionJournal} wired with
     * {@link #turnStore()} and {@link #sessionStore()}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcToolExecutionJournal toolExecutionJournal() {
        JdbcToolExecutionJournal existing = toolExecutionJournal;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (toolExecutionJournal == null) {
                if (approvalStore == null) {
                    approvalStore = buildApprovalStoreLocked();
                }
                if (turnStore == null) {
                    turnStore = buildTurnStoreLocked(approvalStore);
                }
                JdbcToolExecutionJournal.Builder builder = JdbcToolExecutionJournal.builder(dataSource, turnStore)
                        .dialect(dialect)
                        .tablePrefix(tablePrefix)
                        .schemaAutoInit(schemaAutoInit)
                        .sessionStore(sessionStore);
                if (explicitClock != null) {
                    builder.clock(explicitClock);
                }
                toolExecutionJournal = builder.build();
            }
            return toolExecutionJournal;
        } finally {
            lock.unlock();
        }
    }

    private JdbcApprovalStore buildApprovalStoreLocked() {
        JdbcApprovalStore.Builder builder = JdbcApprovalStore.builder(dataSource)
                .dialect(dialect)
                .tablePrefix(tablePrefix)
                .schemaAutoInit(schemaAutoInit);
        if (explicitClock != null) {
            builder.clock(explicitClock);
        }
        return builder.build();
    }

    private JdbcTurnStore buildTurnStoreLocked(JdbcApprovalStore store) {
        JdbcTurnStore.Builder builder = JdbcTurnStore.builder(dataSource)
                .dialect(dialect)
                .tablePrefix(tablePrefix)
                .schemaAutoInit(schemaAutoInit)
                .leaseManager(leaseManager)
                .approvalStore(store)
                .sessionStore(sessionStore);
        if (explicitClock != null) {
            builder.clock(explicitClock);
        }
        return builder.build();
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcScheduleStore}.
     *
     * <p>When no explicit {@link Clock} was supplied to {@link Builder#clock(Clock)}, the
     * schedule store preserves its default {@code null} clock so {@code claimDue} uses database
     * server {@code CURRENT_TIMESTAMP} for multi-pod clock-skew resistance.</p>
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcScheduleStore scheduleStore() {
        JdbcScheduleStore existing = scheduleStore;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (scheduleStore == null) {
                JdbcScheduleStore.Builder builder = JdbcScheduleStore.builder(dataSource)
                        .dialect(dialect)
                        .tablePrefix(tablePrefix)
                        .schemaAutoInit(schemaAutoInit);
                if (explicitClock != null) {
                    builder.clock(explicitClock);
                }
                scheduleStore = builder.build();
            }
            return scheduleStore;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcBackgroundTaskStore}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcBackgroundTaskStore backgroundTaskStore() {
        JdbcBackgroundTaskStore existing = backgroundTaskStore;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (backgroundTaskStore == null) {
                backgroundTaskStore = JdbcBackgroundTaskStore.builder(dataSource)
                        .dialect(dialect)
                        .tablePrefix(tablePrefix)
                        .schemaAutoInit(schemaAutoInit)
                        .clock(clock)
                        .build();
            }
            return backgroundTaskStore;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcArtifactStore}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcArtifactStore artifactStore() {
        JdbcArtifactStore existing = artifactStore;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (artifactStore == null) {
                artifactStore = JdbcArtifactStore.builder(dataSource)
                        .dialect(dialect)
                        .tablePrefix(tablePrefix)
                        .schemaAutoInit(schemaAutoInit)
                        .clock(clock)
                        .build();
            }
            return artifactStore;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lazily creates and returns the cluster {@link JdbcMemoryStore}.
     *
     * @throws IllegalStateException if this {@code JdbcCluster} has been closed
     */
    public JdbcMemoryStore memoryStore() {
        JdbcMemoryStore existing = memoryStore;
        if (existing != null) {
            ensureOpen();
            return existing;
        }
        lock.lock();
        try {
            ensureOpen();
            if (memoryStore == null) {
                memoryStore = JdbcMemoryStore.builder(dataSource)
                        .dialect(dialect)
                        .tablePrefix(tablePrefix)
                        .schemaAutoInit(schemaAutoInit)
                        .clock(clock)
                        .build();
            }
            return memoryStore;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Idempotently closes this cluster facade and shuts down {@link #controlPlane()} if it was
     * initialized. Closing releases the internal lock before invoking {@link JdbcRunControlPlane#close()}.
     */
    @Override
    public void close() {
        JdbcRunControlPlane controlPlaneToClose;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            controlPlaneToClose = controlPlane;
            controlPlane = null;
        } finally {
            lock.unlock();
        }
        if (controlPlaneToClose != null) {
            controlPlaneToClose.close();
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("JdbcCluster is closed");
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private String sessionTablePrefix;
        private boolean schemaAutoInit = false;
        private Clock clock;
        private Duration controlPollInterval;
        private String pgNotifyChannel;
        private Supplier<Connection> pgListenConnectionSupplier;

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

        public Builder sessionTablePrefix(String sessionTablePrefix) {
            this.sessionTablePrefix = sessionTablePrefix == null
                    ? null
                    : SqlDialect.normalizeTablePrefix(sessionTablePrefix);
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

        public Builder controlPollInterval(Duration pollInterval) {
            Objects.requireNonNull(pollInterval, "pollInterval");
            if (pollInterval.isZero() || pollInterval.isNegative()) {
                throw new IllegalArgumentException("controlPollInterval must be positive: " + pollInterval);
            }
            this.controlPollInterval = pollInterval;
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

        public JdbcCluster build() {
            return new JdbcCluster(this);
        }
    }
}
