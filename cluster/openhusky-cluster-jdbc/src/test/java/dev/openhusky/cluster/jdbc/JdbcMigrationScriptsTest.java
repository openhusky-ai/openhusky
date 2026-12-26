package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.durable.ClaimedTurn;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class JdbcMigrationScriptsTest {

    private static final Pattern FLYWAY_VERSION_PATTERN = Pattern.compile("^V(\\d+)__.+\\.sql$");

    private static final List<String> EXPECTED_UNIFIED_SCRIPTS = List.of(
            "V1__openhusky_session.sql",
            "V2__openhusky_cluster.sql",
            "V3__openhusky_scheduling.sql",
            "V4__openhusky_artifacts_and_memory.sql",
            "V5__openhusky_durable_turns.sql",
            "V6__openhusky_turn_interactions.sql"
    );

    private static final List<String> OBSOLETE_SCRIPTS = List.of(
            "V1__openhusky_cluster.sql",
            "V2__openhusky_wakeup.sql",
            "V3__openhusky_wakeup_counters.sql",
            "V5__openhusky_schedule_quota_locks.sql"
    );

    private static final String SQL_ROOT_DIR = "META-INF/openhusky/sql";

    private static final List<String> MIGRATION_DIRS = List.of(
            "META-INF/openhusky/sql/generic",
            "META-INF/openhusky/sql/postgresql",
            "META-INF/openhusky/sql/mysql"
    );

    @Test
    void unifiedFlywayMigrationsHaveStrictlyUniqueVersionsAndNoObsoleteScriptsAcrossClasspath() throws Exception {
        ClassLoader cl = JdbcMigrationScriptsTest.class.getClassLoader();

        List<String> rootSqlFiles = discoverSqlFilesInDirectory(cl, SQL_ROOT_DIR, false);
        assertTrue(rootSqlFiles.isEmpty(),
                "Root " + SQL_ROOT_DIR + " directory must contain ZERO direct .sql files to avoid "
                        + "Flyway recursive version collisions across dialect subdirectories, found: " + rootSqlFiles);
        for (String script : EXPECTED_UNIFIED_SCRIPTS) {
            assertNull(cl.getResource(SQL_ROOT_DIR + "/" + script),
                    "SQL migration script must not live directly under root " + SQL_ROOT_DIR + ": " + script);
        }
        for (String obsolete : OBSOLETE_SCRIPTS) {
            assertNull(cl.getResource(SQL_ROOT_DIR + "/" + obsolete),
                    "Obsolete migration script must not exist under root " + SQL_ROOT_DIR + ": " + obsolete);
        }

        for (String dir : MIGRATION_DIRS) {
            List<String> discovered = discoverSqlFilesInDirectory(cl, dir, true);
            assertFalse(discovered.isEmpty(), "Expected SQL migration scripts in " + dir);

            Map<Integer, String> byVersion = new TreeMap<>();
            for (String fileName : discovered) {
                Matcher matcher = FLYWAY_VERSION_PATTERN.matcher(fileName);
                assertTrue(matcher.matches(),
                        "SQL script must follow flat Flyway V<n>__<description>.sql naming in " + dir + ": " + fileName);
                int version = Integer.parseInt(matcher.group(1));
                String previous = byVersion.put(version, fileName);
                assertNull(previous, "Duplicate Flyway migration version V" + version + " in " + dir
                        + ": " + previous + " collides with " + fileName);
            }

            assertEquals(List.of(1, 2, 3, 4, 5, 6), new ArrayList<>(byVersion.keySet()),
                    "Expected contiguous Flyway versions V1..V6 in " + dir);
            assertEquals(EXPECTED_UNIFIED_SCRIPTS, new ArrayList<>(byVersion.values()),
                    "Unexpected Flyway script set in " + dir);
            assertEquals(EXPECTED_UNIFIED_SCRIPTS.size(), discovered.size(),
                    "Duplicate SQL script filename discovered across classpath entries in " + dir + ": " + discovered);

            for (String obsolete : OBSOLETE_SCRIPTS) {
                assertNull(cl.getResource(dir + "/" + obsolete),
                        "Obsolete migration script must not exist on classpath: " + dir + "/" + obsolete);
            }
        }
    }

    @Test
    void genericUnifiedMigrationScriptsExecuteAndPowerAllStoresWithSchemaAutoInitFalse() throws Exception {
        String schedulingSql = readSqlResource("META-INF/openhusky/sql/generic/V3__openhusky_scheduling.sql");
        assertTrue(schedulingSql.contains("openhusky_background_tasks"));
        assertTrue(schedulingSql.contains("openhusky_schedules"));
        assertTrue(schedulingSql.contains("openhusky_session_wakeup_counters"));
        assertTrue(schedulingSql.contains("openhusky_schedule_quota_locks"));

        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "mig_unified_generic");
        for (String script : EXPECTED_UNIFIED_SCRIPTS) {
            executeSqlScript(ds, "META-INF/openhusky/sql/generic/" + script);
        }
        verifyAllSessionAndClusterStores(ds, JdbcDialect.POSTGRESQL);
        verifyConcurrentScheduleQuotas(ds);
    }

    @Test
    void postgresqlUnifiedMigrationScriptsExecuteAndPowerAllStoresWithSchemaAutoInitFalse() throws Exception {
        String schedulingSql = readSqlResource("META-INF/openhusky/sql/postgresql/V3__openhusky_scheduling.sql");
        assertTrue(schedulingSql.contains("openhusky_schedule_quota_locks"));

        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "mig_unified_pg");
        for (String script : EXPECTED_UNIFIED_SCRIPTS) {
            executeSqlScript(ds, "META-INF/openhusky/sql/postgresql/" + script);
        }
        verifyAllSessionAndClusterStores(ds, JdbcDialect.POSTGRESQL);
        verifyConcurrentScheduleQuotas(ds);
    }

    @Test
    void mysqlUnifiedMigrationScriptsExecuteAndPowerAllStoresWithSchemaAutoInitFalse() throws Exception {
        for (String script : EXPECTED_UNIFIED_SCRIPTS) {
            String path = "META-INF/openhusky/sql/mysql/" + script;
            String sql = readSqlResource(path);
            assertTrue(sql.contains("COLLATE=utf8mb4_bin"), "Expected COLLATE=utf8mb4_bin in " + path);
            assertFalse(sql.contains("utf8mb4_unicode_ci"), "Must not contain utf8mb4_unicode_ci in " + path);
        }
        assertTrue(readSqlResource("META-INF/openhusky/sql/mysql/V3__openhusky_scheduling.sql")
                .contains("openhusky_schedule_quota_locks"));

        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.MYSQL, "mig_unified_mysql");
        for (String script : EXPECTED_UNIFIED_SCRIPTS) {
            executeSqlScript(ds, "META-INF/openhusky/sql/mysql/" + script);
        }
        verifyAllSessionAndClusterStores(ds, JdbcDialect.MYSQL);
        verifyConcurrentScheduleQuotas(ds);
    }

    @ParameterizedTest
    @ValueSource(strings = {"generic", "postgresql", "mysql"})
    void combinedFlywayLocationPassPowersAllStoresAndEnforcesConcurrentScheduleQuotas(String dialectDir)
            throws Exception {
        ClassLoader cl = JdbcMigrationScriptsTest.class.getClassLoader();
        String dir = SQL_ROOT_DIR + "/" + dialectDir;
        JdbcDialect dialect = "mysql".equals(dialectDir) ? JdbcDialect.MYSQL : JdbcDialect.POSTGRESQL;

        List<String> discovered = discoverSqlFilesInDirectory(cl, dir, true);
        Map<Integer, String> orderedByVersion = new TreeMap<>();
        for (String fileName : discovered) {
            Matcher m = FLYWAY_VERSION_PATTERN.matcher(fileName);
            assertTrue(m.matches(), "Unexpected non-Flyway script: " + fileName);
            int version = Integer.parseInt(m.group(1));
            assertNull(orderedByVersion.put(version, fileName),
                    "Duplicate Flyway version V" + version + " in " + dir);
        }
        assertEquals(EXPECTED_UNIFIED_SCRIPTS, new ArrayList<>(orderedByVersion.values()));

        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(dialect, "mig_flyway_" + dialectDir);
        for (String script : orderedByVersion.values()) {
            executeSqlScript(ds, dir + "/" + script);
        }

        verifyAllSessionAndClusterStores(ds, dialect);
        verifyConcurrentScheduleQuotas(ds);
    }

    @Test
    void schemaAutoInitEmitsUtf8mb4BinCollationForAllClusterTablesOnMysqlDialect() {
        DataSource rawDs = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.MYSQL, "cluster_collation");
        List<String> executedDdl = new ArrayList<>();
        DataSource capturingDs = captureStatementsDataSource(rawDs, executedDdl);

        JdbcClusterSchema.initAll(capturingDs, JdbcDialect.MYSQL, JdbcDialect.DEFAULT_TABLE_PREFIX);

        List<String> createTables = executedDdl.stream()
                .filter(sql -> sql.toUpperCase().startsWith("CREATE TABLE"))
                .toList();
        assertTrue(createTables.size() >= 15, "Expected all cluster CREATE TABLE statements, got " + createTables.size());
        for (String ddl : createTables) {
            assertTrue(ddl.contains("COLLATE=utf8mb4_bin"), "Expected COLLATE=utf8mb4_bin in DDL: " + ddl);
            assertFalse(ddl.contains("utf8mb4_unicode_ci"), "Must not emit utf8mb4_unicode_ci: " + ddl);
        }
    }

    private static List<String> discoverSqlFilesInDirectory(ClassLoader cl, String dir, boolean recursive)
            throws Exception {
        String normalizedDir = dir.endsWith("/") ? dir.substring(0, dir.length() - 1) : dir;
        String entryPrefix = normalizedDir + "/";
        List<String> files = new ArrayList<>();
        Set<String> seenRoots = new LinkedHashSet<>();

        List<URL> urls = new ArrayList<>();
        urls.addAll(Collections.list(cl.getResources(normalizedDir)));
        urls.addAll(Collections.list(cl.getResources(entryPrefix)));

        for (URL url : urls) {
            String canonical = url.toString();
            if (canonical.endsWith("/")) {
                canonical = canonical.substring(0, canonical.length() - 1);
            }
            if (!seenRoots.add(canonical)) {
                continue;
            }
            String protocol = url.getProtocol();
            if ("file".equals(protocol)) {
                Path dirPath = Path.of(url.toURI());
                if (Files.isDirectory(dirPath)) {
                    try (Stream<Path> stream = recursive ? Files.walk(dirPath) : Files.list(dirPath)) {
                        stream.filter(Files::isRegularFile)
                                .map(p -> recursive
                                        ? dirPath.relativize(p).toString().replace('\\', '/')
                                        : p.getFileName().toString())
                                .filter(name -> name.endsWith(".sql"))
                                .sorted()
                                .forEach(files::add);
                    }
                }
            } else if ("jar".equals(protocol)) {
                JarURLConnection conn = (JarURLConnection) url.openConnection();
                JarFile jarFile = conn.getJarFile();
                List<String> jarSqlFiles = new ArrayList<>();
                Enumeration<JarEntry> entries = jarFile.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.isDirectory()) {
                        continue;
                    }
                    String name = entry.getName();
                    if (name.startsWith(entryPrefix)) {
                        String relative = name.substring(entryPrefix.length());
                        if ((recursive || !relative.contains("/")) && relative.endsWith(".sql")) {
                            jarSqlFiles.add(relative);
                        }
                    }
                }
                Collections.sort(jarSqlFiles);
                files.addAll(jarSqlFiles);
            } else {
                fail("Unsupported classpath URL protocol for " + dir + ": " + url);
            }
        }
        return files;
    }

    private static void verifyConcurrentScheduleQuotas(DataSource ds) throws Exception {
        Instant now = Instant.parse("2026-04-01T08:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JdbcScheduleStore scheduleStore = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();

        int threads = 8;
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    gate.await();
                    try {
                        scheduleStore.create(
                                new ScheduleRecord("sch-quota-" + idx, "s-quota-" + idx, "t-quota", "u-quota",
                                        ScheduleKind.ONCE_DELAY, null, 60L, "UTC", "wake-" + idx,
                                        ScheduleDeliveryMode.WAKEUP, OverlapPolicy.INJECT_AT_STEP,
                                        false, false, TimerCondition.TYPE_NONE, null, ScheduleStatus.ACTIVE,
                                        now.plusSeconds(60), null, 0, 1, now.plusSeconds(300), 0L, 0, 5, null,
                                        null, null, null, Map.of(), now, now),
                                new ScheduleQuotas(1, 1));
                        return true;
                    } catch (IllegalStateException quotaExceeded) {
                        return false;
                    }
                }));
            }
            gate.countDown();
            int winners = 0;
            for (Future<Boolean> f : futures) {
                if (Boolean.TRUE.equals(f.get(10, TimeUnit.SECONDS))) {
                    winners++;
                }
            }
            assertEquals(1, winners, "Exactly 1 concurrent create must win under ScheduleQuotas(1, 1)");
            assertEquals(1, scheduleStore.countActiveByTenant("t-quota"),
                    "Exact active schedule count must equal 1 under unified V1-V4 Flyway migration");
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    private static DataSource captureStatementsDataSource(DataSource delegate, List<String> executedSql) {
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return wrapConnection(delegate.getConnection(), executedSql);
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return wrapConnection(delegate.getConnection(username, password), executedSql);
            }

            @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
            @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
            @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
            @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
            @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return delegate.getParentLogger(); }
            @Override public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
            @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
        };
    }

    private static Connection wrapConnection(Connection delegate, List<String> executedSql) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    try {
                        Object res = method.invoke(delegate, args);
                        if ("createStatement".equals(method.getName()) && res instanceof Statement st) {
                            return wrapStatement(st, executedSql);
                        }
                        return res;
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }

    private static Statement wrapStatement(Statement delegate, List<String> executedSql) {
        return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    if ("execute".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String sql) {
                        executedSql.add(sql);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }

    private static void verifyAllSessionAndClusterStores(DataSource ds, JdbcDialect expectedDialect) {
        Instant now = Instant.parse("2026-04-01T08:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        JdbcSessionStore sessionStore = JdbcSessionStore.builder(ds)
                .schemaAutoInit(false)
                .build();
        assertEquals(expectedDialect, sessionStore.dialect());
        sessionStore.create(SessionHeader.builder("s1")
                .tenantId("t1")
                .principalId("u1")
                .build());
        sessionStore.appendToLeaf("s1", parentId -> new SessionEntry.MessageEntry(
                "e1", parentId, now, Message.UserMessage.of("hello v1")));
        assertEquals(1, sessionStore.getActiveBranch("s1").size());
        assertTrue(sessionStore.loadHead("s1").isPresent());

        JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, leaseManager.dialect());
        try (SessionLease lease = leaseManager.tryAcquire("s1", "pod-1", "prompt", Duration.ofSeconds(30)).orElseThrow()) {
            assertTrue(lease.isValid());
        }

        try (JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build()) {
            assertEquals(expectedDialect, controlPlane.dialect());
            assertTrue(controlPlane.publishIdempotent(new RunControlPlane.Command.Steer("c1", "s1", "steer", "u1", now)));
            assertEquals(1, controlPlane.drainSteer("s1").size());
            var targeted = new RunControlPlane.Command.Steer("c2", "s1", "steer", "u1", now, "turn", "first");
            controlPlane.publish(targeted);
            assertTrue(controlPlane.claimSteerInFlight("s1", "turn", "second", 1).isEmpty());
            assertEquals("first", controlPlane.claimSteerInFlight("s1", "turn", "first", 1).get(0).targetIncarnation());
            assertTrue(controlPlane.tryClaimApproval("s1", "ap-1", "pod-1"));
            assertFalse(controlPlane.tryClaimApproval("s1", "ap-1", "pod-2"));
        }

        try (JdbcEventStreamLog eventLog = JdbcEventStreamLog.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build()) {
            assertEquals(expectedDialect, eventLog.dialect());
            eventLog.registerRunThread("r1", "t1");
            assertEquals("r1", eventLog.activeRunIdForThread("t1").orElseThrow());
            eventLog.append("r1", new AgUiEvent.RunStarted("t1", "r1", 1L, Map.of()));
            assertEquals(1, eventLog.readAfter("r1", 0L, 10).size());
            eventLog.markTerminal("r1");
            assertTrue(eventLog.isTerminal("r1"));
            eventLog.registerRunThread("r1", "t1", "fresh");
            var reset = eventLog.streamMetadata("r1").orElseThrow();
            assertEquals("fresh", reset.incarnation());
            assertFalse(reset.isTerminal());
            assertEquals(0, reset.lastSequenceId());
            assertTrue(eventLog.readAfter("r1", 0, 10).isEmpty());
        }

        JdbcA2aTaskStore a2aStore = JdbcA2aTaskStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, a2aStore.dialect());
        a2aStore.save(new A2aTask("t-1", "ctx-1", new A2aTaskStatus(A2aTaskState.SUBMITTED,
                new A2aMessage("m1", A2aMessage.ROLE_USER, List.of(A2aPart.text("hi")),
                        "ctx-1", "t-1", Map.of()), now),
                List.of(), List.of(), Map.of()), Principal.of("u1", "t1"));
        assertTrue(a2aStore.findLatestByContextId("ctx-1").isPresent());

        JdbcBackgroundTaskStore bgStore = JdbcBackgroundTaskStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, bgStore.dialect());
        bgStore.create(new BackgroundTaskRecord("bg-1", "s1", "cs1", "sub", "t1", "u1",
                "do work", BackgroundTaskStatus.RUNNING, SubagentDeliveryMode.WAKEUP,
                ParentClosePolicy.CANCEL_ON_PARENT_ABORT, null, null, Map.of(), "pod-1",
                now, now, now, null, 0));
        assertTrue(bgStore.markTerminalIfRunning("bg-1", BackgroundTaskStatus.COMPLETED, "done", null, Map.of(), now));

        JdbcScheduleStore scheduleStore = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, scheduleStore.dialect());
        scheduleStore.create(new ScheduleRecord("sch-1", "s1", "t1", "u1", ScheduleKind.ONCE_DELAY,
                null, 10L, "UTC", "wake", ScheduleDeliveryMode.WAKEUP, OverlapPolicy.INJECT_AT_STEP,
                false, false, TimerCondition.TYPE_NONE, null, ScheduleStatus.ACTIVE,
                now.minusSeconds(1), null, 0, 1, now.plusSeconds(60), 0L, 0, 5, null,
                null, null, "d1", Map.of(), now, now), new ScheduleQuotas(10, 10));
        List<ScheduleRecord> claimed = scheduleStore.claimDue(now, "pod-1", Duration.ofSeconds(30), 5);
        assertEquals(1, claimed.size());
        Instant occurrence = claimed.get(0).nextRunAt();
        assertTrue(scheduleStore.reservedDurableWakeup(claimed.get(0)).isEmpty());
        assertEquals(occurrence, scheduleStore.reserveDurableWakeup(claimed.get(0), 1, now).orElseThrow());
        assertTrue(scheduleStore.recordFailure("sch-1", "pod-1", ScheduleStatus.ACTIVE, 1,
                now.plusSeconds(5), "lost reply", now));
        var retry = scheduleStore.claimDue(now.plusSeconds(6), "pod-2", Duration.ofSeconds(30), 5).get(0);
        assertNotEquals(occurrence, retry.nextRunAt());
        assertEquals(occurrence, scheduleStore.reservedDurableWakeup(retry).orElseThrow());
        assertEquals(occurrence, scheduleStore.reserveDurableWakeup(retry, 1, now.plusSeconds(6)).orElseThrow());
        assertTrue(scheduleStore.completeFire("sch-1", "pod-2", ScheduleStatus.COMPLETED, now, null, 1, now));
        assertEquals(1, scheduleStore.getAutonomousWakeupCount("s1"));

        JdbcArtifactStore artifactStore = JdbcArtifactStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, artifactStore.dialect());
        ArtifactScope artScope = ArtifactScope.forSession(Principal.of("u1", "t1"), "s1");
        ArtifactMetadata art = artifactStore.putText(
                ArtifactPutRequest.builder(artScope, "v4.txt").idempotencyKey("k1").build(), "hello v4");
        assertTrue(artifactStore.getMetadata(artScope, art.id()).isPresent());

        JdbcMemoryStore memoryStore = JdbcMemoryStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, memoryStore.dialect());
        MemoryScope memScope = MemoryScope.forPrincipal(Principal.of("u1", "t1"));
        memoryStore.upsert(memScope, MemoryPutRequest.builder("k", "v4 memory").tag("v4").build());
        assertEquals(1, memoryStore.list(memScope, 10).size());

        // V5 Durable Turn Runtime stores (with schemaAutoInit=false against V1..V6 Flyway SQL)
        JdbcApprovalStore approvalStore = JdbcApprovalStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, approvalStore.dialect());
        approvalStore.recordDecision(DurableApprovalRecord.fromDecision(
                "v5-apr-1", "s-v5", "v5-turn-1", ApprovalDecision.approveOnce(), "u1", "fp-1", now));
        assertTrue(approvalStore.getDecision("v5-apr-1").isPresent());

        JdbcTurnStore turnStore = JdbcTurnStore.builder(ds)
                .schemaAutoInit(false)
                .leaseManager(leaseManager)
                .approvalStore(approvalStore)
                .sessionStore(sessionStore)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, turnStore.dialect());
        TurnRecord submitted = turnStore.submit(
                Principal.of("u1", "t1"),
                TurnSubmission.builder("s-v5", "hello v5").turnId("v5-turn-1").idempotencyKey("v5-k1").build(),
                new TurnQuotas(1, 1),
                now);
        assertEquals(Principal.of("u1", "t1"), turnStore.getSessionOwner("s-v5").orElseThrow());
        assertEquals(submitted.executionIncarnation(), turnStore.getTurn("v5-turn-1").orElseThrow().executionIncarnation());
        assertEquals(TurnStatus.QUEUED, submitted.status());
        ClaimedTurn claimedTurn = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();
        assertEquals("v5-turn-1", claimedTurn.turn().turnId());

        JdbcToolExecutionJournal journal = JdbcToolExecutionJournal.builder(ds, turnStore)
                .schemaAutoInit(false)
                .sessionStore(sessionStore)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, journal.dialect());
        ToolInvocationId invId = new ToolInvocationId("v5-turn-1", "asst-v5-1", "call_0");
        journal.recordDispatched("s-v5", claimedTurn.ownership(), invId, 1, "write_tool", null, "{}",
                ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, now);
        journal.recordFinishedAtomic("s-v5", claimedTurn.ownership(), invId, 1, "write_tool", null, "{}",
                ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                JournalEntryStatus.COMPLETED, JournalResultPayload.okText("ok"), null, now);
        var entry = journal.get(invId).orElseThrow();
        assertEquals(JournalEntryStatus.COMPLETED, entry.status());
        assertNull(entry.statePatchEntryId());
        assertFalse(entry.statePatchApplied());

        TurnRecord completed = turnStore.markTerminal(
                "v5-turn-1", claimedTurn.ownership(), TurnStatus.COMPLETED,
                claimedTurn.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, now);
        assertEquals(TurnStatus.COMPLETED, completed.status());
    }

    private static String readSqlResource(String resourcePath) throws Exception {
        try (InputStream in = JdbcMigrationScriptsTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "Missing SQL script resource: " + resourcePath);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void executeSqlScript(DataSource ds, String resourcePath) throws Exception {
        String sql = readSqlResource(resourcePath);
        String stripped = sql.replaceAll("(?m)^--.*$", "");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            for (String stmt : stripped.split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }
}
