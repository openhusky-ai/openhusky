package dev.openhusky.core;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FencingEpochRestartTest {

    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void sqliteBackedRuntimeSucceedsAcrossRepeatedRestartsAndRejectsPreRestartTokens(@TempDir Path tempDir) {
        Path dbPath = tempDir.resolve("restart-fencing.db");
        String sessionId = "sess-restart-1";
        Principal principal = Principal.of("user-1", "tenant-1");

        long epochAfterBoot1;
        try (SqliteSessionStore store1 = SqliteSessionStore.open(dbPath);
             AgentRuntime runtime1 = newRuntime(store1)) {
            AgentSession session1 = runtime1.openSession(sessionId, principal);
            RunResult r1 = session1.prompt("turn-1");
            assertEquals(RunTerminationReason.COMPLETED, r1.terminationReason());
            RunResult r2 = session1.prompt("turn-2");
            assertEquals(RunTerminationReason.COMPLETED, r2.terminationReason());
            epochAfterBoot1 = store1.loadHead(sessionId).orElseThrow().fencingEpoch();
            assertTrue(epochAfterBoot1 >= 2L, "Expected fencing epoch >= 2 after 2 prompts");
        }

        // Restart #1: fresh SqliteSessionStore + fresh AgentRuntime (in-memory lease manager resets)
        long epochAfterBoot2;
        try (SqliteSessionStore store2 = SqliteSessionStore.open(dbPath);
             AgentRuntime runtime2 = newRuntime(store2)) {
            AgentSession session2 = runtime2.openSession(sessionId, principal);
            RunResult r3 = session2.prompt("turn-3");
            assertEquals(RunTerminationReason.COMPLETED, r3.terminationReason());
            epochAfterBoot2 = store2.loadHead(sessionId).orElseThrow().fencingEpoch();
            assertTrue(epochAfterBoot2 > epochAfterBoot1,
                    "Post-restart fencing epoch must strictly exceed pre-restart epoch");
            List<SessionEntry> history = session2.history();
            assertEquals(6, history.size(), "All 3 user/assistant pairs must be preserved across restart #1");

            // Zombie write with old pre-restart token MUST be rejected
            assertThrows(StaleSessionWriteException.class, () ->
                    store2.appendToLeafFenced(sessionId, epochAfterBoot1,
                            p -> new SessionEntry.MessageEntry("zombie-1", p, Instant.now(),
                                    Message.UserMessage.of("zombie"))));
        }

        // Restart #2: second restart continues advancing epoch and preserves full history
        try (SqliteSessionStore store3 = SqliteSessionStore.open(dbPath);
             AgentRuntime runtime3 = newRuntime(store3)) {
            AgentSession session3 = runtime3.openSession(sessionId, principal);
            RunResult r4 = session3.prompt("turn-4");
            assertEquals(RunTerminationReason.COMPLETED, r4.terminationReason());
            long epochAfterBoot3 = store3.loadHead(sessionId).orElseThrow().fencingEpoch();
            assertTrue(epochAfterBoot3 > epochAfterBoot2);
            List<SessionEntry> history = session3.history();
            assertEquals(8, history.size(), "All 4 user/assistant pairs must be preserved across restart #2");

            assertThrows(StaleSessionWriteException.class, () ->
                    store3.appendToLeafFenced(sessionId, epochAfterBoot2,
                            p -> new SessionEntry.MessageEntry("zombie-2", p, Instant.now(),
                                    Message.UserMessage.of("zombie2"))));
        }
    }

    @Test
    void inMemoryLeaseManagerAdvancesStoreEpochWithoutCreatingPhantomSession(@TempDir Path tempDir) {
        InMemorySessionStore memStore = new InMemorySessionStore();
        InMemorySessionLeaseManager memLeases = new InMemorySessionLeaseManager(memStore);
        try (SessionLease lease = memLeases.tryAcquire("s-phantom", "pod-1", "prompt", Duration.ofSeconds(30))
                .orElseThrow()) {
            assertEquals(1L, lease.fencingToken());
            assertTrue(memStore.getHeader("s-phantom").isEmpty(),
                    "Lease acquisition must not create a phantom SessionTree");
        }

        Path dbPath = tempDir.resolve("no-phantom.db");
        try (SqliteSessionStore sqlStore = SqliteSessionStore.open(dbPath)) {
            InMemorySessionLeaseManager sqlLeases = new InMemorySessionLeaseManager(sqlStore);
            try (SessionLease lease = sqlLeases.tryAcquire("s-phantom-sql", "pod-1", "prompt", Duration.ofSeconds(30))
                    .orElseThrow()) {
                assertEquals(1L, lease.fencingToken());
                assertTrue(sqlStore.getHeader("s-phantom-sql").isEmpty(),
                        "Lease acquisition must not create a phantom SQLite row");
            }
        }
    }

    private static AgentRuntime newRuntime(SqliteSessionStore store) {
        AtomicInteger counter = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = counter.incrementAndGet();
            return new ChatResponse(
                    Message.AssistantMessage.text("reply-" + n),
                    StopReason.END_TURN,
                    new TokenUsage(10, 5, 0, 0),
                    TEST_MODEL.id()
            );
        };
        return AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .sessionStore(store)
                .build();
    }
}
