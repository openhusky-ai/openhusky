package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JdbcRunControlPlaneTest {

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void durableInboxSteerFollowUpAbortAndCrossPodNudge(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_inbox");

        try (JdbcRunControlPlane podA = JdbcRunControlPlane.builder(ds)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofMillis(25))
                .build();
             JdbcRunControlPlane podB = JdbcRunControlPlane.builder(ds)
                     .schemaAutoInit(true)
                     .pollInterval(Duration.ofMillis(25))
                     .build()) {

            assertEquals(mode, podA.dialect());

            // 1. Steer FIFO drain across pods (exactly-once claim)
            Instant t0 = Instant.parse("2026-12-04T11:00:00Z");
            podB.publish(new RunControlPlane.Command.Steer("st-1", "s1", "first steer", "u1", t0));
            podB.publish(new RunControlPlane.Command.Steer("st-2", "s1", "second steer", "u1", t0.plusSeconds(1)));

            List<RunControlPlane.Command.Steer> drained = podA.drainSteer("s1");
            assertEquals(List.of("first steer", "second steer"),
                    drained.stream().map(RunControlPlane.Command.Steer::text).toList());
            assertTrue(podA.drainSteer("s1").isEmpty(), "Claimed steers must not be re-delivered");

            // 2. Follow-up FIFO single-item poll across pods
            podB.publish(new RunControlPlane.Command.FollowUp("fu-1", "s1", "follow 1", "u1", t0));
            podB.publish(new RunControlPlane.Command.FollowUp("fu-2", "s1", "follow 2", "u1", t0.plusSeconds(1)));

            assertEquals("follow 1", podA.pollFollowUp("s1").orElseThrow().text());
            assertEquals("follow 2", podA.pollFollowUp("s1").orElseThrow().text());
            assertTrue(podA.pollFollowUp("s1").isEmpty());

            // 3. Abort runId matching (null runId matches any run; specific runId matches only itself)
            podB.publish(new RunControlPlane.Command.Abort("ab-1", "s1", "run-target", "stop specific", "u1", t0));
            assertTrue(podA.pollAbort("s1", "run-other").isEmpty());
            Optional<RunControlPlane.Command.Abort> matched = podA.pollAbort("s1", "run-target");
            assertTrue(matched.isPresent());
            assertEquals("stop specific", matched.get().reason());
            assertTrue(podA.pollAbort("s1", "run-target").isEmpty());

            podB.publish(new RunControlPlane.Command.Abort("ab-2", "s1", null, "stop any", "u1", t0));
            assertEquals("stop any", podA.pollAbort("s1", "run-any").orElseThrow().reason());

            // 4. Cross-pod nudge delivery via background JDBC poller
            CountDownLatch nudged = new CountDownLatch(1);
            try (AutoCloseable sub = podA.subscribeNudge("s-nudge", nudged::countDown)) {
                podB.publish(new RunControlPlane.Command.Abort("ab-nudge", "s-nudge", null, "wake up", "u1", Instant.now()));
                assertTrue(nudged.await(3, TimeUnit.SECONDS), "Pod A must receive nudge published by Pod B");
                assertTrue(podA.pollAbort("s-nudge", "r1").isPresent());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void tryClaimApprovalEnforcesClusterWideExactlyOnceUnderConcurrency(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_claim");
        JdbcClusterSchema.initControlPlaneTables(ds, mode, null);

        int threads = 16;
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final String podId = "pod-" + i;
                JdbcRunControlPlane cp = JdbcRunControlPlane.builder(ds).build();
                futures.add(exec.submit(() -> {
                    try {
                        gate.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    if (cp.tryClaimApproval("s-hitl", "approval-123", podId)) {
                        winners.incrementAndGet();
                    }
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            HuskyExecutors.close(exec);
        }

        assertEquals(1, winners.get(), "Exactly one pod must win tryClaimApproval across the cluster");
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void publishIdempotentIgnoresDuplicateCommandIdAcrossPods(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_idem");
        try (JdbcRunControlPlane podA = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build();
             JdbcRunControlPlane podB = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build()) {

            Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
            RunControlPlane.Command.Inject first = new RunControlPlane.Command.Inject(
                    "sched:s1:1", "s-idem", "First delivery", "SCHEDULE",
                    Map.of("scheduleId", "s1"), false, "u1", t0);
            RunControlPlane.Command.Inject dup = new RunControlPlane.Command.Inject(
                    "sched:s1:1", "s-idem", "Duplicate retry", "SCHEDULE",
                    Map.of("scheduleId", "s1"), false, "u1", t0.plusSeconds(1));

            assertTrue(podA.publishIdempotent(first));
            assertFalse(podB.publishIdempotent(dup), "Duplicate commandId across pods must return false");
            podB.publish(dup); // void publish must also be a silent no-op

            List<RunControlPlane.Command.Inject> drained = podA.drainInject("s-idem");
            assertEquals(1, drained.size());
            assertEquals("First delivery", drained.get(0).text());
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void injectFifoMetadataAndDiscardAbortablePreservesDurableInjects(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_inject");
        try (JdbcRunControlPlane podA = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build();
             JdbcRunControlPlane podB = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build()) {

            Instant t0 = Instant.parse("2026-12-09T14:00:00Z");

            // Publish mixed abortable & durable injects from Pod B
            podB.publish(new RunControlPlane.Command.Inject(
                    "inj-1", "s-inj", "subagent finished", "SUBAGENT",
                    Map.of("taskId", "t-1", "step", 1), false, "subagent-mgr", t0));
            podB.publish(new RunControlPlane.Command.Inject(
                    "inj-2", "s-inj", "ephemeral reminder", "SCHEDULE",
                    Map.of("scheduleId", "sc-1"), true, "scheduler", t0.plusSeconds(1)));
            podB.publish(new RunControlPlane.Command.Inject(
                    "inj-3", "s-inj", "durable alert", "SCHEDULE",
                    Map.of("scheduleId", "sc-2"), false, "scheduler", t0.plusSeconds(2)));
            podB.publish(new RunControlPlane.Command.Inject(
                    "inj-4", "s-inj", "another abortable", "TIMER",
                    Map.of(), true, "scheduler", t0.plusSeconds(3)));

            // discardAbortableInjects must remove ONLY discardOnAbort == true items
            podA.discardAbortableInjects("s-inj");

            List<RunControlPlane.Command.Inject> remaining = podA.drainInject("s-inj");
            assertEquals(2, remaining.size());
            assertEquals("inj-1", remaining.get(0).commandId());
            assertEquals("subagent finished", remaining.get(0).text());
            assertEquals("SUBAGENT", remaining.get(0).source());
            assertFalse(remaining.get(0).discardOnAbort());
            assertEquals("t-1", remaining.get(0).metadata().get("taskId"));
            assertEquals(1, ((Number) remaining.get(0).metadata().get("step")).intValue());

            assertEquals("inj-3", remaining.get(1).commandId());
            assertEquals("durable alert", remaining.get(1).text());
            assertEquals("SCHEDULE", remaining.get(1).source());
            assertFalse(remaining.get(1).discardOnAbort());
            assertEquals("sc-2", remaining.get(1).metadata().get("scheduleId"));

            // Already drained injects must not be returned again
            assertTrue(podB.drainInject("s-inj").isEmpty());
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void releaseConsumedInjectAndUnclaimInjectsManageInjectLifecycleCleanly(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_inj_lifecycle");
        try (JdbcRunControlPlane podA = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build();
             JdbcRunControlPlane podB = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build()) {

            Instant t0 = Instant.parse("2026-12-10T12:00:00Z");
            RunControlPlane.Command.Inject inj1 = new RunControlPlane.Command.Inject(
                    "inj-lc-1", "s-lc", "first", "SCHEDULE", Map.of(), false, "scheduler", t0);
            RunControlPlane.Command.Inject inj2 = new RunControlPlane.Command.Inject(
                    "inj-lc-2", "s-lc", "second", "SUBAGENT", Map.of(), false, "subagent", t0.plusSeconds(1));
            RunControlPlane.Command.Inject unclaimed = new RunControlPlane.Command.Inject(
                    "inj-lc-3", "s-lc", "still-unclaimed", "EXTERNAL", Map.of(), false, "u1", t0.plusSeconds(2));

            assertTrue(podA.publishIdempotent(inj1));
            assertTrue(podA.publishIdempotent(inj2));

            // Drain claims inj1 and inj2
            List<RunControlPlane.Command.Inject> drained = podA.drainInject("s-lc");
            assertEquals(List.of("inj-lc-1", "inj-lc-2"),
                    drained.stream().map(RunControlPlane.Command.Inject::commandId).toList());
            assertTrue(podB.drainInject("s-lc").isEmpty());

            // unclaimInjects restores inj1 & inj2 so Pod B can drain them again in FIFO order
            podA.unclaimInjects("s-lc", drained);
            List<RunControlPlane.Command.Inject> redrained = podB.drainInject("s-lc");
            assertEquals(List.of("inj-lc-1", "inj-lc-2"),
                    redrained.stream().map(RunControlPlane.Command.Inject::commandId).toList());

            // Publish an unclaimed inject and verify releaseConsumedInject does NOT delete unclaimed rows
            assertTrue(podA.publishIdempotent(unclaimed));
            podA.releaseConsumedInject("s-lc", "inj-lc-3");
            assertEquals(List.of("inj-lc-3"),
                    podB.drainInject("s-lc").stream().map(RunControlPlane.Command.Inject::commandId).toList());

            // While inj-lc-1 is claimed, duplicate publishIdempotent returns false
            assertFalse(podA.publishIdempotent(inj1));

            // releaseConsumedInject deletes the claimed row so commandId is no longer retained
            podB.releaseConsumedInject("s-lc", "inj-lc-1");
            assertTrue(podA.publishIdempotent(inj1), "Released consumed inject commandId should be re-publishable");
            assertEquals(List.of("inj-lc-1"),
                    podA.drainInject("s-lc").stream().map(RunControlPlane.Command.Inject::commandId).toList());
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void markApprovalCancelledRacesAtomicallyWithTryClaimApprovalAcrossPods(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_cancel_approval");
        try (JdbcRunControlPlane podA = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build();
             JdbcRunControlPlane podB = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build()) {

            // 1. Initially not cancelled
            assertFalse(podA.isApprovalCancelled("s-1", "apr-1"));
            assertFalse(podB.isApprovalCancelled("s-1", "apr-1"));

            // 2. Marking cancelled succeeds and is visible across pods
            assertTrue(podA.markApprovalCancelled("s-1", "apr-1", "actor-a"));
            assertTrue(podA.isApprovalCancelled("s-1", "apr-1"));
            assertTrue(podB.isApprovalCancelled("s-1", "apr-1"));

            // 3. Subsequent tryClaimApproval fails (cannot claim a cancelled approval)
            assertFalse(podB.tryClaimApproval("s-1", "apr-1", "pod-b"));
            assertTrue(podB.isApprovalCancelled("s-1", "apr-1"));

            // 4. Repeated markApprovalCancelled is idempotent across pods
            assertTrue(podB.markApprovalCancelled("s-1", "apr-1", "actor-b"));
            assertTrue(podA.isApprovalCancelled("s-1", "apr-1"));

            // 5. Different approvalId or different sessionId does NOT match
            assertFalse(podA.isApprovalCancelled("s-1", "apr-other"));
            assertFalse(podA.isApprovalCancelled("s-other", "apr-1"));

            // 6. Already-claimed approval is NOT overwritten by markApprovalCancelled
            assertTrue(podA.tryClaimApproval("s-1", "apr-claimed", "pod-a"));
            assertFalse(podB.markApprovalCancelled("s-1", "apr-claimed", "actor-cancel"));
            assertFalse(podA.isApprovalCancelled("s-1", "apr-claimed"));
            assertFalse(podB.isApprovalCancelled("s-1", "apr-claimed"));

            // 7. Long actorId is safely truncated to fit VARCHAR(128)
            String longActor = "x".repeat(200);
            assertTrue(podA.markApprovalCancelled("s-1", "apr-long", longActor));
            assertTrue(podB.isApprovalCancelled("s-1", "apr-long"));
            assertFalse(podB.tryClaimApproval("s-1", "apr-long", "pod-b"));
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void publishIdempotentCommitsControlCommandsWhenAutoCommitIsFalse(JdbcDialect mode) throws Exception {
        DataSource rawDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_autocommit_false");
        JdbcClusterSchema.initControlPlaneTables(rawDs, mode, null);

        DataSource manualCommitDs = (DataSource) Proxy.newProxyInstance(
                JdbcRunControlPlaneTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection conn = (Connection) method.invoke(rawDs, args);
                        conn.setAutoCommit(false);
                        return conn;
                    }
                    return method.invoke(rawDs, args);
                });

        try (JdbcRunControlPlane cp = JdbcRunControlPlane.builder(manualCommitDs)
                .dialect(mode)
                .schemaAutoInit(false)
                .build()) {

            Instant t0 = Instant.parse("2026-12-23T15:00:00Z");
            RunControlPlane.Command.Steer steer = new RunControlPlane.Command.Steer(
                    "steer-ac-false", "s-ac", "adjust course", "u1", t0);
            RunControlPlane.Command.Abort abort = new RunControlPlane.Command.Abort(
                    "abort-ac-false", "s-ac", "run-1", "stop now", "u1", t0.plusSeconds(1));

            assertTrue(cp.publishIdempotent(steer));
            assertTrue(cp.publishIdempotent(abort));
            assertFalse(cp.publishIdempotent(steer), "Duplicate STEER commandId must return false cleanly");
            assertFalse(cp.publishIdempotent(abort), "Duplicate ABORT commandId must return false cleanly");

            try (Connection reader = rawDs.getConnection();
                 PreparedStatement ps = reader.prepareStatement(
                         "SELECT COUNT(*) FROM openhusky_control_commands WHERE command_id = ?")) {
                for (String id : List.of("steer-ac-false", "abort-ac-false")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(1, rs.getInt(1),
                                "Command " + id + " must be committed and visible on a fresh connection when autoCommit=false");
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL"})
    void publishIdempotentCommitsInsertEvenWhenPostCommitPgNotifyFails(JdbcDialect mode) throws Exception {
        DataSource rawDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_pg_notify_fail");
        JdbcClusterSchema.initControlPlaneTables(rawDs, mode, null);

        DataSource flakyNotifyDs = (DataSource) Proxy.newProxyInstance(
                JdbcRunControlPlaneTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection conn = (Connection) method.invoke(rawDs, args);
                        conn.setAutoCommit(false);
                        return Proxy.newProxyInstance(
                                JdbcRunControlPlaneTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, ca) -> {
                                    if ("prepareStatement".equals(cm.getName()) && ca != null && ca.length > 0
                                            && String.valueOf(ca[0]).startsWith("SELECT pg_notify")) {
                                        throw new SQLException("simulated pg_notify failure");
                                    }
                                    return cm.invoke(conn, ca);
                                });
                    }
                    return method.invoke(rawDs, args);
                });

        try (JdbcRunControlPlane cp = JdbcRunControlPlane.builder(flakyNotifyDs)
                .dialect(mode)
                .schemaAutoInit(false)
                .pgNotifyChannel("oh_ctrl_test")
                .build()) {

            RunControlPlane.Command.Steer steer = new RunControlPlane.Command.Steer(
                    "steer-notify-fail", "s-nf", "keep going", "u1", Instant.parse("2026-12-23T15:05:00Z"));
            assertTrue(cp.publishIdempotent(steer));

            try (Connection reader = rawDs.getConnection();
                 PreparedStatement ps = reader.prepareStatement(
                         "SELECT COUNT(*) FROM openhusky_control_commands WHERE command_id = ?")) {
                ps.setString(1, "steer-notify-fail");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1),
                            "Post-commit pg_notify failure must never roll back the committed control command");
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL"})
    void publishIdempotentSwallowsRuntimeExceptionFromPostCommitPgNotifyAndFiresLocalNudge(JdbcDialect mode) throws Exception {
        DataSource rawDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "ctrl_pg_notify_rt_fail");
        JdbcClusterSchema.initControlPlaneTables(rawDs, mode, null);
        java.util.concurrent.atomic.AtomicBoolean insertSeen = new java.util.concurrent.atomic.AtomicBoolean();
        Thread testThread = Thread.currentThread();

        DataSource flakyNotifyDs = (DataSource) Proxy.newProxyInstance(
                JdbcRunControlPlaneTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        if (Thread.currentThread() == testThread && insertSeen.get()) {
                            throw new IllegalStateException("pool exhausted during post-commit pg_notify");
                        }
                        Connection conn = (Connection) method.invoke(rawDs, args);
                        return Proxy.newProxyInstance(
                                JdbcRunControlPlaneTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, ca) -> {
                                    if ("prepareStatement".equals(cm.getName()) && ca != null && ca.length > 0
                                            && String.valueOf(ca[0]).startsWith("INSERT INTO")) {
                                        insertSeen.set(true);
                                    }
                                    return cm.invoke(conn, ca);
                                });
                    }
                    return method.invoke(rawDs, args);
                });

        try (JdbcRunControlPlane cp = JdbcRunControlPlane.builder(flakyNotifyDs)
                .dialect(mode)
                .schemaAutoInit(false)
                .pgNotifyChannel("oh_ctrl_rt_test")
                .pgListenConnectionSupplier(() -> {
                    try {
                        return rawDs.getConnection();
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .build()) {

            CountDownLatch localNudge = new CountDownLatch(1);
            try (AutoCloseable ignored = cp.subscribeNudge("s-rt-nf", localNudge::countDown)) {
                RunControlPlane.Command.Steer steer = new RunControlPlane.Command.Steer(
                        "steer-notify-rt-fail", "s-rt-nf", "keep going", "u1",
                        Instant.parse("2026-12-23T15:10:00Z"));
                assertTrue(cp.publishIdempotent(steer));
                assertTrue(localNudge.await(1, TimeUnit.SECONDS),
                        "Local nudge listener must still fire when post-commit pg_notify throws RuntimeException");
            }

            try (Connection reader = rawDs.getConnection();
                 PreparedStatement ps = reader.prepareStatement(
                         "SELECT COUNT(*) FROM openhusky_control_commands WHERE command_id = ?")) {
                ps.setString(1, "steer-notify-rt-fail");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1),
                            "Committed control command must remain persisted when post-commit pg_notify throws RuntimeException");
                }
            }
        }
    }
}
