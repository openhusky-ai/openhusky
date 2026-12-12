package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JdbcSessionLeaseManagerTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    static DataSource createDataSource(JdbcDialect mode, String prefix) {
        String dbName = prefix + "_" + mode.name().toLowerCase() + "_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        if (mode == JdbcDialect.POSTGRESQL) {
            ds.setURL("jdbc:h2:mem:" + dbName
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        } else if (mode == JdbcDialect.MYSQL) {
            ds.setURL("jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        } else {
            ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        }
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void acquireRenewExpiredTakeoverMonotonicTokenAndStaleOwnerIsolation(JdbcDialect mode) {
        DataSource ds = createDataSource(mode, "lease_core");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));

        // Two completely separate manager instances sharing only the DataSource (simulating Pod A & Pod B)
        JdbcSessionLeaseManager podA = JdbcSessionLeaseManager.builder(ds)
                .schemaAutoInit(true)
                .clock(clock)
                .build();
        JdbcSessionLeaseManager podB = JdbcSessionLeaseManager.builder(ds)
                .schemaAutoInit(true)
                .clock(clock)
                .build();
        assertEquals(mode, podA.dialect());

        // Pod A acquires lease -> token = 1
        SessionLease leaseA = podA.tryAcquire("s1", "pod-a", "prompt", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(1L, leaseA.fencingToken());
        assertEquals("pod-a", leaseA.ownerId());
        assertEquals("prompt", leaseA.operation());
        assertTrue(leaseA.isValid());
        assertTrue(podB.isLeased("s1"));

        // Mutual exclusion: Pod B cannot acquire while unexpired
        assertTrue(podB.tryAcquire("s1", "pod-b", "prompt", Duration.ofSeconds(30)).isEmpty());

        // Pod A renews at +20s -> extends expiry to +50s
        clock.advance(Duration.ofSeconds(20));
        assertTrue(leaseA.renew(Duration.ofSeconds(30)));
        assertEquals(Instant.parse("2026-12-04T10:00:50Z"), leaseA.expiresAt());

        // Advance past expiry (+31s -> 10:00:51Z): Pod B takes over with fencingToken == 2!
        clock.advance(Duration.ofSeconds(31));
        assertFalse(leaseA.isValid());
        assertFalse(podB.isLeased("s1"));

        SessionLease leaseB = podB.tryAcquire("s1", "pod-b", "resume", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2L, leaseB.fencingToken());
        assertTrue(leaseB.isValid());

        // Stale Pod A renew MUST fail and stale Pod A close() MUST NOT clobber Pod B's lease!
        assertFalse(leaseA.renew(Duration.ofSeconds(30)));
        leaseA.close();
        assertTrue(leaseB.isValid(), "Stale owner close() must never release a newer owner's lease");
        assertTrue(podA.isLeased("s1"));

        // Pod B closes cleanly -> RFC-028 immediately advances fencing_token (2 -> 3),
        // so the next acquisition gets strictly monotonic token == 4!
        leaseB.close();
        assertFalse(leaseB.isValid());
        assertFalse(podA.isLeased("s1"));

        SessionLease leaseA2 = podA.tryAcquire("s1", "pod-a", "prompt", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(4L, leaseA2.fencingToken());

        // releaseAllForOwner releases only that owner's sessions and immediately advances fencing_token
        SessionLease leaseB2 = podB.tryAcquire("s2", "pod-b", "prompt", Duration.ofSeconds(30)).orElseThrow();
        podA.releaseAllForOwner("pod-a");
        assertFalse(podA.isLeased("s1"));
        assertFalse(leaseA2.isValid());
        assertTrue(podB.isLeased("s2"));
        assertTrue(leaseB2.isValid());
        SessionLease leaseAfterReleaseAll = podB.tryAcquire("s1", "pod-b", "prompt", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(6L, leaseAfterReleaseAll.fencingToken(),
                "releaseAllForOwner must advance fencing_token (4 -> 5) before next acquire (6)");
        leaseAfterReleaseAll.close();
        leaseB2.close();
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void concurrentTryAcquireAllowsExactlyOneWinner(JdbcDialect mode) throws Exception {
        DataSource ds = createDataSource(mode, "lease_race");
        JdbcClusterSchema.initLeaseTable(ds, mode, null);

        int contenders = 12;
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<Optional<SessionLease>>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                final String podId = "pod-" + i;
                JdbcSessionLeaseManager mgr = JdbcSessionLeaseManager.builder(ds).build();
                futures.add(exec.submit(() -> {
                    gate.await();
                    Optional<SessionLease> lease = mgr.tryAcquire("hot-session", podId, "prompt", Duration.ofSeconds(30));
                    if (lease.isPresent()) {
                        winners.incrementAndGet();
                    }
                    return lease;
                }));
            }
            gate.countDown();
            SessionLease winningLease = null;
            for (Future<Optional<SessionLease>> f : futures) {
                Optional<SessionLease> opt = f.get();
                if (opt.isPresent()) {
                    winningLease = opt.get();
                }
            }
            assertEquals(1, winners.get(), "Exactly one contender must win the distributed lease");
            assertNotNull(winningLease);
            assertEquals(1L, winningLease.fencingToken());
            winningLease.close();
        } finally {
            HuskyExecutors.close(exec);
        }
    }
}
