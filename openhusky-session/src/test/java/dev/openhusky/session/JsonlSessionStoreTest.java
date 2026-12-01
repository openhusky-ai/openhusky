package dev.openhusky.session;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class JsonlSessionStoreTest extends SessionStoreContractTest {

    @Override
    protected SessionStore createStore(Path tempDir) {
        return JsonlSessionStore.open(tempDir);
    }

    @Test
    void persistsAndRestoresLeafPointerAndStateAcrossReopen(@TempDir Path tempDir) {
        Instant t0 = Instant.parse("2026-11-28T10:00:00Z");
        JsonlSessionStore store1 = JsonlSessionStore.open(tempDir);
        store1.create(SessionHeader.builder("s-reopen").createdAt(t0).tenantId("t1").build());
        store1.append("s-reopen", new SessionEntry.MessageEntry("e1", null, t0.plusSeconds(1), Message.UserMessage.of("first")));
        store1.append("s-reopen", new SessionEntry.StatePatchEntry("e2", "e1", t0.plusSeconds(2), "cart", Map.of("count", 3)));
        store1.append("s-reopen", new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(3), Message.AssistantMessage.text("dead end")));
        store1.setLeaf("s-reopen", "e2");

        // Reopen a brand new store instance against the same directory
        JsonlSessionStore store2 = JsonlSessionStore.open(tempDir);
        assertEquals("e2", store2.currentLeafId("s-reopen").orElseThrow());
        assertEquals(3, store2.getAllEntries("s-reopen").size());

        SessionProjection proj = SessionProjector.project(store2.getActiveBranch("s-reopen"));
        assertEquals(1, proj.messages().size());
        assertEquals("first", proj.messages().get(0).plainText());
        assertEquals(Map.of("count", 3), proj.state().get("cart"));
    }

    @Test
    void rejectsUnsupportedFutureFormatVersion(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("s-future.jsonl");
        String futureHeader = "{\"recordType\":\"header\",\"header\":{\"version\":99,\"id\":\"s-future\",\"createdAt\":\"2026-11-28T10:00:00Z\",\"tenantId\":\"default\",\"principalId\":\"anonymous\",\"metadata\":{}}}\n";
        Files.writeString(file, futureHeader, StandardCharsets.UTF_8);

        // Even a structurally changed v99 header missing v1 fields must still fail with SessionFormatException
        Path changedSchema = tempDir.resolve("s-future-schema.jsonl");
        Files.writeString(changedSchema,
                "{\"recordType\":\"header\",\"header\":{\"version\":99,\"newSchemaPayload\":[1,2,3]}}\n",
                StandardCharsets.UTF_8);

        JsonlSessionStore store = JsonlSessionStore.open(tempDir);
        assertThrows(SessionFormatException.class, () -> store.getHeader("s-future"));
        assertThrows(SessionFormatException.class, () -> store.getAllEntries("s-future"));
        assertThrows(SessionFormatException.class, () -> store.getHeader("s-future-schema"));
    }

    @Test
    void strictVsLenientTrailingLineCorruptionHandling(@TempDir Path tempDir) throws Exception {
        Instant t0 = Instant.parse("2026-11-28T10:05:00Z");
        JsonlSessionStore strict = JsonlSessionStore.open(tempDir, false);
        strict.append("s-corrupt", new SessionEntry.MessageEntry("e1", null, t0, Message.UserMessage.of("valid line")));

        // Simulate abrupt power loss mid-write at the trailing line
        Path file = tempDir.resolve("s-corrupt.jsonl");
        Files.writeString(file, "{\"recordType\":\"entry\",\"entry\":{\"entryType\":\"message\",\"id\":\"e2\"",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertThrows(SessionCorruptionException.class, () -> strict.getAllEntries("s-corrupt"));

        JsonlSessionStore lenient = JsonlSessionStore.open(tempDir, true);
        List<SessionEntry> recovered = lenient.getAllEntries("s-corrupt");
        assertEquals(1, recovered.size());
        assertEquals("e1", recovered.get(0).id());

        // Mid-file corruption MUST still fail even in lenient mode
        Path midCorrupt = tempDir.resolve("s-mid.jsonl");
        String headerLine = Files.readAllLines(file, StandardCharsets.UTF_8).get(0);
        String validEntryLine = Files.readAllLines(file, StandardCharsets.UTF_8).get(1);
        Files.writeString(midCorrupt,
                headerLine + "\n{broken-middle-line}\n" + validEntryLine + "\n",
                StandardCharsets.UTF_8);
        assertThrows(SessionCorruptionException.class, () -> lenient.getAllEntries("s-mid"));
    }

    @Test
    void blocksPathTraversalSessionIds(@TempDir Path tempDir) {
        JsonlSessionStore store = JsonlSessionStore.open(tempDir);
        List<String> badIds = List.of("../evil", "..\\evil", "a/b", "a\\b", "..", ".", " ", "bad\0id");
        for (String bad : badIds) {
            assertThrows(SessionCorruptionException.class, () -> store.getHeader(bad), "Should reject: " + bad);
            assertThrows(SessionCorruptionException.class, () -> store.getAllEntries(bad), "Should reject: " + bad);
            assertThrows(SessionCorruptionException.class, () -> store.delete(bad), "Should reject: " + bad);
        }
    }

    @Test
    void handlesConcurrentVirtualThreadWritesAcrossSessions(@TempDir Path tempDir) throws Exception {
        JsonlSessionStore store = JsonlSessionStore.open(tempDir);
        int sessions = 12;
        int entriesPerSession = 15;

        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int s = 0; s < sessions; s++) {
                final String sid = "vt-session-" + s;
                futures.add(executor.submit(() -> {
                    String parent = null;
                    for (int e = 0; e < entriesPerSession; e++) {
                        String eid = sid + "-e" + e;
                        store.append(sid, new SessionEntry.MessageEntry(
                                eid, parent, Instant.now(), Message.UserMessage.of("msg-" + e)));
                        parent = eid;
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            HuskyExecutors.close(executor);
        }

        assertEquals(sessions, store.list(SessionQuery.all()).size());
        for (int s = 0; s < sessions; s++) {
            String sid = "vt-session-" + s;
            assertEquals(entriesPerSession, store.getAllEntries(sid).size());
            assertEquals(entriesPerSession, store.getActiveBranch(sid).size());
        }
    }
}
