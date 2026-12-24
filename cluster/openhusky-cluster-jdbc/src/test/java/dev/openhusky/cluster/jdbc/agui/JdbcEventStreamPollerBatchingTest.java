package dev.openhusky.cluster.jdbc.agui;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class JdbcEventStreamPollerBatchingTest {

    private static final class CountingDataSource {
        final DataSource proxy;
        final AtomicInteger prepareCount = new AtomicInteger();

        CountingDataSource(DataSource delegate) {
            this.proxy = (DataSource) Proxy.newProxyInstance(
                    CountingDataSource.class.getClassLoader(),
                    new Class<?>[]{DataSource.class},
                    (p, method, args) -> {
                        if ("getConnection".equals(method.getName())) {
                            Connection conn = (Connection) method.invoke(delegate, args);
                            return wrapConnection(conn);
                        }
                        return method.invoke(delegate, args);
                    });
        }

        private Connection wrapConnection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(
                    CountingDataSource.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (p, method, args) -> {
                        if ("prepareStatement".equals(method.getName())) {
                            prepareCount.incrementAndGet();
                        }
                        return method.invoke(delegate, args);
                    });
        }
    }

    private static JdbcDataSource newH2DataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void batchesMetadataAndDirtyRunsAcross50StreamsInFewQueries() throws Exception {
        JdbcDataSource rawDs = newH2DataSource("batch_50");
        CountingDataSource countingDs = new CountingDataSource(rawDs);

        try (JdbcEventStreamLog writer = JdbcEventStreamLog.builder(rawDs)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofSeconds(10))
                .build();
             JdbcEventStreamLog reader = JdbcEventStreamLog.builder(countingDs.proxy)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .pollInterval(Duration.ofMillis(60))
                     .build()) {

            // Create 50 runs: 45 caught-up runs and 5 dirty runs (with new events written after subscribe)
            List<String> runIds = new ArrayList<>();
            List<AutoCloseable> subs = new ArrayList<>();
            List<List<Long>> received = new ArrayList<>();
            CountDownLatch dirtyDelivered = new CountDownLatch(5);

            for (int i = 0; i < 50; i++) {
                String runId = String.format("run-batch-%02d", i);
                runIds.add(runId);
                writer.registerRunThread(runId, "sess-" + i);
                writer.append(runId, new AgUiEvent.RunStarted("sess-" + i, runId, 1L, Map.of()));
                List<Long> seqs = new CopyOnWriteArrayList<>();
                received.add(seqs);
                int idx = i;
                subs.add(reader.subscribe(runId, se -> {
                    seqs.add(se.sequenceId());
                    if (idx < 5 && se.sequenceId() == 2L) {
                        dirtyDelivered.countDown();
                    }
                }));
            }

            // Pause polling briefly, reset counter, append 1 new event to 5 dirty runs, then measure SQL queries
            reader.pausePollingForTest();
            countingDs.prepareCount.set(0);
            for (int i = 0; i < 5; i++) {
                String runId = runIds.get(i);
                writer.append(runId, new AgUiEvent.TextMessageContent("m-" + i, "delta", 2L, Map.of()));
            }
            reader.resumePollingForTest();
            assertTrue(dirtyDelivered.await(3, TimeUnit.SECONDS));

            // Allow one scheduled poll tick to settle as well
            Thread.sleep(100);
            int totalSqlPrepared = countingDs.prepareCount.get();
            // Without batching, 50 runs = >= 50 queries per tick; with batching, 1 meta IN query + 1 dirty batch + 5 immediate polls <= 15
            // Even more strictly, test a single scheduled tick directly with counting reset after catchup:
            countingDs.prepareCount.set(0);
            Thread.sleep(150);
            int steadyTickQueries = countingDs.prepareCount.get();
            assertTrue(steadyTickQueries <= 4,
                    "Steady tick across 50 caught-up streams should execute <= 4 SQL queries (<=2 per tick), got "
                            + steadyTickQueries + " (initial catchup total=" + totalSqlPrepared + ")");

            for (int i = 0; i < 5; i++) {
                assertEquals(List.of(2L), received.get(i));
            }
            for (int i = 5; i < 50; i++) {
                assertTrue(received.get(i).isEmpty());
            }
            for (AutoCloseable sub : subs) {
                sub.close();
            }
        }
    }

    @Test
    void handlesBatchLimitTruncationWithoutDroppingFramesOrPrematureTerminal() throws Exception {
        JdbcDataSource ds = newH2DataSource("batch_trunc");

        try (JdbcEventStreamLog writer = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .maxEventsPerRun(2000)
                .pollInterval(Duration.ofSeconds(10))
                .build();
             JdbcEventStreamLog reader = JdbcEventStreamLog.builder(ds)
                     .dialect(JdbcDialect.H2)
                     .schemaAutoInit(false)
                     .maxEventsPerRun(2000)
                     .pollInterval(Duration.ofMillis(40))
                     .build()) {

            // 2 runs each with 350 events => 700 total events > POLL_BATCH_SIZE (500)
            String runA = "run-trunc-a";
            String runB = "run-trunc-b";
            writer.registerRunThread(runA, "s-a");
            writer.registerRunThread(runB, "s-b");

            List<Long> seqsA = new CopyOnWriteArrayList<>();
            List<Long> seqsB = new CopyOnWriteArrayList<>();
            CountDownLatch termA = new CountDownLatch(1);
            CountDownLatch termB = new CountDownLatch(1);

            try (AutoCloseable sA = reader.subscribe(runA, se -> seqsA.add(se.sequenceId()));
                 AutoCloseable sB = reader.subscribe(runB, se -> seqsB.add(se.sequenceId()));
                 AutoCloseable tA = reader.onTerminal(runA, termA::countDown);
                 AutoCloseable tB = reader.onTerminal(runB, termB::countDown)) {

                reader.pausePollingForTest();
                for (int i = 1; i <= 350; i++) {
                    writer.append(runA, new AgUiEvent.TextMessageContent("ma", "a-" + i, i, Map.of()));
                    writer.append(runB, new AgUiEvent.TextMessageContent("mb", "b-" + i, i, Map.of()));
                }
                writer.markTerminal(runA);
                writer.markTerminal(runB);
                reader.resumePollingForTest();

                assertTrue(termA.await(5, TimeUnit.SECONDS), "runA must notify terminal after full catch-up");
                assertTrue(termB.await(5, TimeUnit.SECONDS), "runB must notify terminal after full catch-up");
                assertEquals(350, seqsA.size());
                assertEquals(350, seqsB.size());
                assertEquals(350L, seqsA.get(349));
                assertEquals(350L, seqsB.get(349));
            }
        }
    }

    @Test
    void detectsIdentityChangeBetweenStage1AndStage2AndFallsBackSafely() throws Exception {
        JdbcDataSource ds = newH2DataSource("batch_identity");

        try (JdbcEventStreamLog log = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofMillis(40))
                .build()) {

            String runId = "run-reused-batch";
            log.claimWriterGeneration(runId, "sess-old", 1L, "inc-old");
            log.appendFenced(runId, 1L, "inc-old",
                    new AgUiEvent.RunStarted("sess-old", runId, 1L, Map.of()), null);

            EventStreamLog.StreamIdentity oldId = new EventStreamLog.StreamIdentity("sess-old", "inc-old");
            EventStreamLog.StreamIdentity newId = new EventStreamLog.StreamIdentity("sess-new", "inc-new");

            // Simulate Stage 1 seeing inc-old, then incarnation changing to inc-new before Stage 2 runs
            log.purgeIncarnation(runId, "inc-old");
            log.claimWriterGeneration(runId, "sess-new", 1L, "inc-new");
            log.appendFenced(runId, 1L, "inc-new",
                    new AgUiEvent.RunStarted("sess-new", runId, 2L, Map.of()), null);

            JdbcEventStreamLog.BatchedEventBatch batch = log.readEventsBatch(
                    List.of(new JdbcEventStreamLog.DirtyRunCursor(runId, oldId, 0L, false, 1L, 0L)),
                    500);
            assertTrue(batch.identityMismatchedRunIds().contains(runId));
            assertFalse(batch.eventsByRunId().containsKey(runId));

            // Matching identity reads normally
            JdbcEventStreamLog.BatchedEventBatch cleanBatch = log.readEventsBatch(
                    List.of(new JdbcEventStreamLog.DirtyRunCursor(runId, newId, 0L, false, 1L, 0L)),
                    500);
            assertTrue(cleanBatch.identityMismatchedRunIds().isEmpty());
            assertEquals(1, cleanBatch.eventsByRunId().get(runId).size());
        }
    }

    @Test
    void localDirectDeliveryAndPollerCooperateWithoutGapsOrDuplicates() throws Exception {
        JdbcDataSource ds = newH2DataSource("batch_local_coop");

        try (JdbcEventStreamLog log = JdbcEventStreamLog.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofMillis(25))
                .build()) {

            String runId = "run-local-coop";
            log.registerRunThread(runId, "sess-local");
            List<Long> received = new CopyOnWriteArrayList<>();
            CountDownLatch terminalLatch = new CountDownLatch(1);

            try (AutoCloseable sub = log.subscribe(runId, se -> received.add(se.sequenceId()));
                 AutoCloseable term = log.onTerminal(runId, terminalLatch::countDown)) {
                for (long i = 1; i <= 10; i++) {
                    log.append(runId, new AgUiEvent.TextMessageContent("m", "d-" + i, i, Map.of()));
                }
                log.markTerminal(runId);
                assertTrue(terminalLatch.await(3, TimeUnit.SECONDS));
                Thread.sleep(80);
                assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), received);
            }
        }
    }
}
