package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
}
