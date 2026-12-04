package dev.openhusky.session;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Shared contract test suite executed against {@link InMemorySessionStore},
 * {@link JsonlSessionStore}, and {@code SqliteSessionStore}.
 */
public abstract class SessionStoreContractTest {

    protected abstract SessionStore createStore(Path tempDir) throws Exception;

    @Test
    void createGetHeaderAppendBranchAndAllEntries(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            Instant t0 = Instant.parse("2026-11-28T09:00:00Z");
            SessionHeader header = SessionHeader.builder("s-contract-1")
                    .createdAt(t0)
                    .tenantId("tenant-a")
                    .principalId("user-1")
                    .agentId("assistant-main")
                    .sessionKey("web:conv-1")
                    .metadata(Map.of("channel", "web"))
                    .build();

            assertEquals(header, store.create(header));
            assertEquals(header, store.getHeader("s-contract-1").orElseThrow());
            assertThrows(SessionException.class, () -> store.create(header));

            // Implicit header creation on append for a new session
            SessionEntry autoEntry = new SessionEntry.MessageEntry(
                    "auto-1", null, t0, Message.UserMessage.of("implicit"));
            store.append("s-auto", autoEntry);
            SessionHeader autoHeader = store.getHeader("s-auto").orElseThrow();
            assertEquals("s-auto", autoHeader.id());
            assertEquals(SessionHeader.DEFAULT_TENANT_ID, autoHeader.tenantId());
            assertEquals(SessionHeader.DEFAULT_PRINCIPAL_ID, autoHeader.principalId());

            // Explicit session append + branch ordering
            store.append("s-contract-1", new SessionEntry.MessageEntry(
                    "e1", null, t0.plusSeconds(1), Message.UserMessage.of("Hello")));
            store.append("s-contract-1", new SessionEntry.MessageEntry(
                    "e2", "e1", t0.plusSeconds(2), Message.AssistantMessage.text("Hi there")));

            assertEquals("e2", store.currentLeafId("s-contract-1").orElseThrow());
            assertEquals(2, store.getActiveBranch("s-contract-1").size());
            assertEquals(2, store.getAllEntries("s-contract-1").size());
        } finally {
            closeQuietly(store);
        }
    }

    @Test
    void treeBranchingAndSetLeafRewindPreserveAllNodes(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            Instant t0 = Instant.parse("2026-11-28T09:10:00Z");
            store.append("s-tree", new SessionEntry.MessageEntry("e1", null, t0, Message.UserMessage.of("root")));
            store.append("s-tree", new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(1), Message.AssistantMessage.text("branch A")));
            store.append("s-tree", new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(2), Message.UserMessage.of("follow A")));

            // Rewind to e1 without deleting e2/e3
            store.setLeaf("s-tree", "e1");
            assertEquals("e1", store.currentLeafId("s-tree").orElseThrow());
            assertEquals(List.of("e1"), store.getActiveBranch("s-tree").stream().map(SessionEntry::id).toList());

            // Append alternate branch B from e1
            store.append("s-tree", new SessionEntry.MessageEntry("e4", "e1", t0.plusSeconds(3), Message.AssistantMessage.text("branch B")));

            assertEquals("e4", store.currentLeafId("s-tree").orElseThrow());
            assertEquals(List.of("e1", "e4"), store.getActiveBranch("s-tree").stream().map(SessionEntry::id).toList());
            assertEquals(List.of("e1", "e2", "e3"), store.getBranch("s-tree", "e3").stream().map(SessionEntry::id).toList());
            assertEquals(4, store.getAllEntries("s-tree").size());

            assertThrows(SessionException.class, () -> store.setLeaf("s-tree", "does-not-exist"));
            assertThrows(SessionException.class, () -> store.setLeaf("missing-session", "e1"));
        } finally {
            closeQuietly(store);
        }
    }

    @Test
    void forkWithDefaultAndCustomHeader(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            Instant t0 = Instant.parse("2026-11-28T09:20:00Z");
            store.create(SessionHeader.builder("src")
                    .createdAt(t0)
                    .tenantId("t1")
                    .principalId("p1")
                    .agentId("agent-x")
                    .sessionKey("slack:1")
                    .build());
            store.append("src", new SessionEntry.SessionInfoEntry("i1", null, t0.plusSeconds(1), "Main Thread", Map.of()));
            store.append("src", new SessionEntry.MessageEntry("e1", "i1", t0.plusSeconds(2), Message.UserMessage.of("step 1")));
            store.append("src", new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(3), Message.AssistantMessage.text("step 2")));

            // 3-arg fork inherits tenant/principal/agent/sessionKey and records parentSessionId
            String forkedId = store.fork("src", "e1", "child-default");
            assertEquals("child-default", forkedId);
            SessionHeader childHeader = store.getHeader(forkedId).orElseThrow();
            assertEquals("t1", childHeader.tenantId());
            assertEquals("p1", childHeader.principalId());
            assertEquals("src", childHeader.parentSessionId());
            assertEquals("e1", childHeader.parentEntryId());
            assertEquals(List.of("i1", "e1"), store.getActiveBranch(forkedId).stream().map(SessionEntry::id).toList());

            // Fork with custom header
            SessionHeader customHeader = SessionHeader.builder("child-custom")
                    .createdAt(t0.plusSeconds(4))
                    .tenantId("t2")
                    .principalId("p2")
                    .agentId("subagent")
                    .metadata(Map.of("delegationDepth", 1))
                    .build();
            String customId = store.fork("src", "e2", customHeader);
            SessionHeader storedCustom = store.getHeader(customId).orElseThrow();
            assertEquals("t2", storedCustom.tenantId());
            assertEquals("p2", storedCustom.principalId());
            assertEquals("src", storedCustom.parentSessionId());
            assertEquals("e2", storedCustom.parentEntryId());
            assertEquals(1, storedCustom.metadata().get("delegationDepth"));
            assertEquals(3, store.getActiveBranch(customId).size());
        } finally {
            closeQuietly(store);
        }
    }

    @Test
    void multiTenantListQueryAndDelete(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            Instant t0 = Instant.parse("2026-11-28T09:30:00Z");
            store.create(SessionHeader.builder("s1").createdAt(t0).tenantId("acme").principalId("u1")
                    .agentId("guide").sessionKey("feishu:1").build());
            store.append("s1", new SessionEntry.SessionInfoEntry("i1", null, t0.plusSeconds(1), "Nike Running Shoes", Map.of()));
            store.append("s1", new SessionEntry.MessageEntry("m1", "i1", t0.plusSeconds(2),
                    Message.UserMessage.of("Recommend marathon shoes")));

            store.create(SessionHeader.builder("s2").createdAt(t0.plusSeconds(3)).tenantId("acme").principalId("u2")
                    .agentId("guide").sessionKey("feishu:2").build());
            store.append("s2", new SessionEntry.MessageEntry("m2", null, t0.plusSeconds(4),
                    Message.UserMessage.of("Check billing invoice")));

            store.create(SessionHeader.builder("s3").createdAt(t0.plusSeconds(5)).tenantId("globex").principalId("u1")
                    .agentId("coder").sessionKey("cli:1").build());
            store.append("s3", new SessionEntry.MessageEntry("m3", null, t0.plusSeconds(6),
                    Message.UserMessage.of("Refactor marathon runner")));

            store.fork("s1", "m1", "s1-child");

            // Tenant filter
            assertEquals(3, store.list(SessionQuery.builder().tenantId("acme").build()).size());

            // Exclude forked children
            List<SessionSummary> acmeRoots = store.list(SessionQuery.builder()
                    .tenantId("acme")
                    .includeForkedChildren(false)
                    .build());
            assertEquals(2, acmeRoots.size());
            assertEquals(List.of("s2", "s1"), acmeRoots.stream().map(SessionSummary::id).toList());

            // Principal + sessionKey filter
            List<SessionSummary> u1Acme = store.list(SessionQuery.builder()
                    .tenantId("acme")
                    .principalId("u1")
                    .sessionKey("feishu:1")
                    .includeForkedChildren(false)
                    .build());
            assertEquals(1, u1Acme.size());
            assertEquals("Nike Running Shoes", u1Acme.get(0).title());
            assertEquals(2, u1Acme.get(0).entryCount());

            // Text query + tenant isolation
            List<SessionSummary> marathonAcme = store.list(SessionQuery.builder()
                    .tenantId("acme")
                    .textQuery("marathon")
                    .includeForkedChildren(false)
                    .build());
            assertEquals(List.of("s1"), marathonAcme.stream().map(SessionSummary::id).toList());

            // Pagination
            List<SessionSummary> page1 = store.list(SessionQuery.builder().limit(1).offset(0).build());
            List<SessionSummary> page2 = store.list(SessionQuery.builder().limit(1).offset(1).build());
            assertEquals(1, page1.size());
            assertEquals(1, page2.size());
            assertNotEquals(page1.get(0).id(), page2.get(0).id());

            // Delete removes session & entries cleanly
            assertTrue(store.delete("s2"));
            assertFalse(store.delete("s2"));
            assertTrue(store.getHeader("s2").isEmpty());
            assertTrue(store.getAllEntries("s2").isEmpty());
            assertEquals(1, store.list(SessionQuery.builder()
                    .tenantId("acme")
                    .includeForkedChildren(false)
                    .build()).size());
        } finally {
            closeQuietly(store);
        }
    }

    @Test
    void appendToLeafMaintainsStrictLinearChainUnderConcurrency(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            String sid = "concurrent-leaf-session";
            store.create(SessionHeader.defaults(sid));
            int workers = 16;
            java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(workers);
                for (int i = 0; i < workers; i++) {
                    final int idx = i;
                    futures.add(exec.submit(() -> {
                        try {
                            startGate.await();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(ie);
                        }
                        store.appendToLeaf(sid, parentId -> new SessionEntry.StatePatchEntry(
                                "patch-" + idx,
                                parentId,
                                Instant.now(),
                                "parallel",
                                Map.of("k" + idx, idx)
                        ));
                    }));
                }
                startGate.countDown();
                for (var f : futures) {
                    f.get();
                }
            } finally {
                HuskyExecutors.close(exec);
            }

            List<SessionEntry> all = store.getAllEntries(sid);
            List<SessionEntry> branch = store.getActiveBranch(sid);
            assertEquals(workers, all.size(), "All entries must be stored");
            assertEquals(workers, branch.size(), "Active branch must include every entry with zero sibling forks");
            Map<String, Object> ns = SessionProjector.project(branch).state().get("parallel");
            assertNotNull(ns);
            assertEquals(workers, ns.size(), "Projected state must preserve every concurrent state patch");
        } finally {
            closeQuietly(store);
        }
    }

    @Test
    void appendToLeafIfMatchAndFencedEnforceOptimisticAndMonotonicFencing(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            String sid = "fenced-session";
            Instant t0 = Instant.parse("2026-12-04T10:00:00Z");
            store.create(SessionHeader.defaults(sid));

            // appendToLeafIfMatch succeeds on null for empty session
            SessionEntry e1 = store.appendToLeafIfMatch(sid, null, parent ->
                    new SessionEntry.MessageEntry("e1", parent, t0, Message.UserMessage.of("first")));
            assertEquals("e1", e1.id());

            // appendToLeafIfMatch throws StaleSessionWriteException on mismatched leaf
            StaleSessionWriteException leafConflict = assertThrows(StaleSessionWriteException.class, () ->
                    store.appendToLeafIfMatch(sid, "wrong-leaf", parent ->
                            new SessionEntry.MessageEntry("e-bad", parent, t0.plusSeconds(1), Message.UserMessage.of("stale"))));
            assertEquals(sid, leafConflict.sessionId());
            assertEquals("wrong-leaf", leafConflict.expectedLeafId());

            // appendToLeafIfMatch succeeds on matching leaf
            SessionEntry e2 = store.appendToLeafIfMatch(sid, "e1", parent ->
                    new SessionEntry.ApprovalGrantEntry("e2", parent, t0.plusSeconds(2), "write_file", "fp-1", false));
            assertEquals("e2", e2.id());

            // appendToLeafFenced advances epoch to 5 and allows repeated writes at epoch 5
            SessionEntry e3 = store.appendToLeafFenced(sid, 5L, parent ->
                    new SessionEntry.MessageEntry("e3", parent, t0.plusSeconds(3), Message.UserMessage.of("epoch5-a")));
            assertEquals("e3", e3.id());
            SessionEntry e4 = store.appendToLeafFenced(sid, 5L, parent ->
                    new SessionEntry.MessageEntry("e4", parent, t0.plusSeconds(4), Message.UserMessage.of("epoch5-b")));
            assertEquals("e4", e4.id());

            // Advance epoch to 7
            SessionEntry e5 = store.appendToLeafFenced(sid, 7L, parent ->
                    new SessionEntry.PendingApprovalEntry(
                            "e5", parent, t0.plusSeconds(5), "appr-1", "run-1", 1, 1,
                            SessionEntry.PendingApprovalEntry.STATUS_PENDING, "e4",
                            "tc-1", "refund", "{\"amount\":50}", "Confirm refund",
                            List.of(), List.of(), Map.of(), Map.of(),
                            "gpt-4o", "openai", "fp-1", Map.of("source", "test")));
            assertEquals("e5", e5.id());

            // Zombie pod writing with stale epoch 5 MUST fail with StaleSessionWriteException
            StaleSessionWriteException epochConflict = assertThrows(StaleSessionWriteException.class, () ->
                    store.appendToLeafFenced(sid, 5L, parent ->
                            new SessionEntry.MessageEntry("e-zombie", parent, t0.plusSeconds(6), Message.UserMessage.of("zombie"))));
            assertEquals(sid, epochConflict.sessionId());
            assertEquals(5L, epochConflict.expectedEpoch());

            // Leaf remains untouched at e5 and projection reflects ApprovalGrant + PendingApproval
            assertEquals("e5", store.currentLeafId(sid).orElseThrow());
            SessionProjection projection = SessionProjector.project(store.getActiveBranch(sid));
            assertTrue(projection.approvedToolsByPolicy().get("fp-1").contains("write_file"));
            assertTrue(projection.activePendingApproval().isPresent());
            assertEquals("appr-1", projection.activePendingApproval().get().approvalId());
        } finally {
            closeQuietly(store);
        }
    }

    private static void closeQuietly(SessionStore store) throws Exception {
        if (store instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }
}
