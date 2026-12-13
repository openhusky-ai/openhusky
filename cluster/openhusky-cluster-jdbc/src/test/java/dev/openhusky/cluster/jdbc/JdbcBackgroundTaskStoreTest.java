package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JdbcBackgroundTaskStoreTest {

    private static BackgroundTaskRecord newTask(String taskId,
                                                String parentSessionId,
                                                String ownerInstanceId,
                                                Instant createdAt,
                                                Instant heartbeatAt) {
        return new BackgroundTaskRecord(
                taskId,
                parentSessionId,
                "child-" + taskId,
                "researcher",
                "tenant-1",
                "user-1",
                "Investigate " + taskId,
                BackgroundTaskStatus.RUNNING,
                SubagentDeliveryMode.WAKEUP,
                ParentClosePolicy.CANCEL_ON_PARENT_ABORT,
                null,
                null,
                Map.of("origin", "unit-test", "priority", 2),
                ownerInstanceId,
                heartbeatAt,
                createdAt,
                createdAt,
                null,
                1
        );
    }

    @org.junit.jupiter.api.Test
    void delayedObserversCannotTransitionReplacementBinding() {
        var ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "bound");
        var now = Instant.parse("2026-12-09T10:00:00Z");
        for (var store : List.of(JdbcBackgroundTaskStore.builder(ds).schemaAutoInit(true).build(),
                new dev.openhusky.core.subagent.InMemoryBackgroundTaskStore())) {
            store.create(newTask("task", "parent", "pod1", now, now));
            assertTrue(store.markSuspendedIfRunning("task", "approval", null, now));
            assertTrue(store.markResumedRunning("task", "pod1", now, Map.of("durableTurnId", "one")));
            String old = (String) store.get("task").orElseThrow().details().get("durableTurnId");
            assertTrue(store.markTerminalIfRunningAndBound("task", old, BackgroundTaskStatus.COMPLETED,
                    "done", null, Map.of(), now));
            assertTrue(store.markResumedRunning("task", "pod2", now, Map.of("durableTurnId", "two")));
            var replacement = store.get("task").orElseThrow();
            assertFalse(store.markTerminalIfRunningAndBound("task", old, BackgroundTaskStatus.FAILED,
                    null, "late", Map.of(), now));
            assertFalse(store.markSuspendedIfRunningAndBound("task", old, "late", null, now));
            assertEquals(replacement, store.get("task").orElseThrow());
            assertTrue(store.markSuspendedIfRunningAndBound("task", "two", "approval2", null, now));
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void crudScopingHeartbeatAndStaleDetectionAcrossAllDialects(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "bg_tasks_crud");
        Instant t0 = Instant.parse("2026-12-09T10:00:00.123456789Z");
        Instant t0Micros = Instant.parse("2026-12-09T10:00:00.123456Z");

        JdbcBackgroundTaskStore store = JdbcBackgroundTaskStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();
        assertEquals(mode, store.dialect());

        // Create tasks across two parent sessions
        store.create(newTask("task-2", "parent-A", "pod-1", t0.plusSeconds(2), t0.plusSeconds(2)));
        store.create(newTask("task-1", "parent-A", "pod-1", t0, t0));
        store.create(newTask("task-3", "parent-B", "pod-2", t0.plusSeconds(1), t0.plusSeconds(1)));

        // Duplicate taskId must fail
        assertThrows(IllegalStateException.class,
                () -> store.create(newTask("task-1", "parent-A", "pod-1", t0, t0)));

        // Get + microsecond truncation + JSON details round-trip
        BackgroundTaskRecord loaded = store.get("task-1").orElseThrow();
        assertEquals("parent-A", loaded.parentSessionId());
        assertEquals("child-task-1", loaded.childSessionId());
        assertEquals("researcher", loaded.subagentName());
        assertEquals("tenant-1", loaded.tenantId());
        assertEquals("user-1", loaded.principalId());
        assertEquals(BackgroundTaskStatus.RUNNING, loaded.status());
        assertEquals(SubagentDeliveryMode.WAKEUP, loaded.deliveryMode());
        assertEquals(ParentClosePolicy.CANCEL_ON_PARENT_ABORT, loaded.parentClosePolicy());
        assertEquals("unit-test", loaded.details().get("origin"));
        assertEquals(2, ((Number) loaded.details().get("priority")).intValue());
        assertEquals(t0Micros, loaded.createdAt());
        assertEquals(t0Micros, loaded.heartbeatAt());
        assertEquals(1, loaded.delegationDepth());
        assertTrue(store.get("nonexistent").isEmpty());
        assertTrue(store.get("  ").isEmpty());

        // Parent-session scoping & createdAt ordering
        List<BackgroundTaskRecord> parentATasks = store.listByParentSession("parent-A");
        assertEquals(List.of("task-1", "task-2"),
                parentATasks.stream().map(BackgroundTaskRecord::taskId).toList());
        assertEquals(2, store.countRunningByParentSession("parent-A"));
        assertEquals(2, store.countTotalByParentSession("parent-A"));
        assertEquals(1, store.countRunningByParentSession("parent-B"));
        assertEquals(3, store.countRunningGlobal());

        // Heartbeat owner fencing
        Instant hb1 = t0.plusSeconds(30);
        assertFalse(store.updateHeartbeat("task-1", "pod-wrong", hb1));
        assertTrue(store.updateHeartbeat("task-1", "pod-1", hb1));
        assertEquals(hb1.truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                store.get("task-1").orElseThrow().heartbeatAt());

        // Stale running detection: task-3 (t0+1s) and task-2 (t0+2s) are before t0+10s; task-1 (t0+30s) is fresh
        List<BackgroundTaskRecord> stale = store.findStaleRunning(t0.plusSeconds(10), 10);
        assertEquals(List.of("task-3", "task-2"),
                stale.stream().map(BackgroundTaskRecord::taskId).toList());

        List<BackgroundTaskRecord> staleLimited = store.findStaleRunning(t0.plusSeconds(10), 1);
        assertEquals(List.of("task-3"),
                staleLimited.stream().map(BackgroundTaskRecord::taskId).toList());
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void atomicCasTransitionsSuspendResumeAndConcurrentTerminalRace(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "bg_tasks_cas");
        Instant t0 = Instant.parse("2026-12-09T11:00:00Z");

        JdbcBackgroundTaskStore store = JdbcBackgroundTaskStore.builder(ds)
                .tablePrefix("custom_")
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        // Non-terminal status rejected by markTerminalIfRunning
        store.create(newTask("t-flow", "parent-1", "pod-1", t0, t0));
        assertThrows(IllegalArgumentException.class, () -> store.markTerminalIfRunning(
                "t-flow", BackgroundTaskStatus.RUNNING, null, null, Map.of(), t0));

        // RUNNING -> SUSPENDED_WAITING_APPROVAL
        assertTrue(store.markSuspendedIfRunning("t-flow", "appr-42", "shell_exec", t0.plusSeconds(5)));
        assertFalse(store.markSuspendedIfRunning("t-flow", "appr-43", "shell_exec", t0.plusSeconds(6)),
                "Cannot suspend an already-suspended task");
        assertEquals(0, store.countRunningByParentSession("parent-1"));
        assertEquals(1, store.countTotalByParentSession("parent-1"));

        BackgroundTaskRecord suspended = store.get("t-flow").orElseThrow();
        assertEquals(BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL, suspended.status());
        assertEquals("appr-42", suspended.details().get("approvalId"));
        assertEquals("shell_exec", suspended.details().get("approvalToolName"));
        assertEquals("unit-test", suspended.details().get("origin"), "Existing details must be preserved");

        // SUSPENDED_WAITING_APPROVAL cannot transition to COMPLETED, only CANCELLED
        assertFalse(store.markTerminalIfRunning(
                "t-flow", BackgroundTaskStatus.COMPLETED, "done", null, Map.of(), t0.plusSeconds(7)));

        // SUSPENDED_WAITING_APPROVAL -> RUNNING via markResumedRunning
        assertTrue(store.markResumedRunning("t-flow", "pod-2", t0.plusSeconds(10)));
        assertFalse(store.markResumedRunning("t-flow", "pod-3", t0.plusSeconds(11)),
                "Cannot resume an already RUNNING task");
        BackgroundTaskRecord resumed = store.get("t-flow").orElseThrow();
        assertEquals(BackgroundTaskStatus.RUNNING, resumed.status());
        assertEquals("pod-2", resumed.ownerInstanceId());
        assertEquals(t0.plusSeconds(10), resumed.heartbeatAt());
        assertNull(resumed.completedAt());

        // RUNNING -> COMPLETED merges details
        assertTrue(store.markTerminalIfRunning(
                "t-flow", BackgroundTaskStatus.COMPLETED, "All clear", null,
                Map.of("tokens", 120), t0.plusSeconds(20)));
        assertFalse(store.markTerminalIfRunning(
                "t-flow", BackgroundTaskStatus.FAILED, null, "late error", Map.of(), t0.plusSeconds(21)),
                "Second terminal CAS transition must fail");
        BackgroundTaskRecord completed = store.get("t-flow").orElseThrow();
        assertEquals(BackgroundTaskStatus.COMPLETED, completed.status());
        assertEquals("All clear", completed.resultText());
        assertEquals(120, ((Number) completed.details().get("tokens")).intValue());
        assertEquals("appr-42", completed.details().get("approvalId"));
        assertEquals(t0.plusSeconds(20), completed.completedAt());

        // Heartbeat on terminal task must fail
        assertFalse(store.updateHeartbeat("t-flow", "pod-2", t0.plusSeconds(25)));

        // COMPLETED -> RUNNING via markResumedRunning (send_subagent follow-up)
        assertTrue(store.markResumedRunning("t-flow", "pod-3", t0.plusSeconds(30),
                Map.of("durableTurnId", "new-turn")));
        assertEquals("new-turn", store.get("t-flow").orElseThrow().details().get("durableTurnId"));
        assertEquals(BackgroundTaskStatus.RUNNING, store.get("t-flow").orElseThrow().status());

        // SUSPENDED_WAITING_APPROVAL -> CANCELLED is permitted
        store.create(newTask("t-susp-cancel", "parent-1", "pod-1", t0, t0));
        assertTrue(store.markSuspendedIfRunning("t-susp-cancel", "appr-99", "write_file", t0.plusSeconds(1)));
        assertTrue(store.markTerminalIfRunning(
                "t-susp-cancel", BackgroundTaskStatus.CANCELLED, null, "Parent aborted",
                Map.of("cancelledBy", "u1"), t0.plusSeconds(2)));
        assertEquals(BackgroundTaskStatus.CANCELLED, store.get("t-susp-cancel").orElseThrow().status());

        // Concurrent terminal CAS race: exactly one winner
        store.create(newTask("t-race", "parent-1", "pod-1", t0, t0));
        int threads = 12;
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    try {
                        gate.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    BackgroundTaskStatus target = (idx % 2 == 0)
                            ? BackgroundTaskStatus.COMPLETED
                            : BackgroundTaskStatus.ORPHANED;
                    if (store.markTerminalIfRunning("t-race", target, "res-" + idx, null,
                            Map.of("winner", idx), t0.plusSeconds(40))) {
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

        assertEquals(1, winners.get(), "Exactly one thread must win markTerminalIfRunning CAS");
        Optional<BackgroundTaskRecord> raced = store.get("t-race");
        assertTrue(raced.isPresent());
        assertTrue(raced.get().status().isTerminal());
    }
}
