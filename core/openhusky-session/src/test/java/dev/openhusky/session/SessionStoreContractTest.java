package dev.openhusky.session;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    @Test
    void activeWindowCompactionParityRewindForkAndApprovalIndex(@TempDir Path tempDir) throws Exception {
        SessionStore store = createStore(tempDir);
        try {
            String sid = "compaction-window-session";
            Instant t0 = Instant.parse("2026-12-08T10:00:00Z");
            store.create(SessionHeader.builder(sid).createdAt(t0).tenantId("acme").principalId("u1").build());

            // Empty session head & window
            SessionHead emptyHead = store.loadHead(sid).orElseThrow();
            assertNull(emptyHead.activeLeafId());
            assertEquals(BranchSnapshot.EMPTY, emptyHead.snapshot());
            ActiveSessionWindow emptyWin = store.loadActiveWindow(sid).orElseThrow();
            assertTrue(emptyWin.entries().isEmpty());
            assertTrue(store.loadHead("non-existent-session").isEmpty());
            assertTrue(store.loadActiveWindow("non-existent-session").isEmpty());

            // Pre-compaction entries: title, model1, state patches (with empty namespace & deletion), grants, messages
            store.appendToLeaf(sid, p -> new SessionEntry.SessionInfoEntry("i1", p, t0.plusSeconds(1), "Original Title", Map.of()));
            store.appendToLeaf(sid, p -> new SessionEntry.ModelChangeEntry("mc1", p, t0.plusSeconds(2), "openai", "gpt-4o", "medium"));
            Map<String, Object> cartInit = new LinkedHashMap<>();
            cartInit.put("item", "shoe");
            cartInit.put("coupon", "SAVE10");
            cartInit.put("qty", 1);
            store.appendToLeaf(sid, p -> new SessionEntry.StatePatchEntry("sp1", p, t0.plusSeconds(3), "cart", cartInit));
            store.appendToLeaf(sid, p -> new SessionEntry.StatePatchEntry("sp2", p, t0.plusSeconds(4), "flags", Map.of("beta", true)));
            store.appendToLeaf(sid, p -> new SessionEntry.ApprovalGrantEntry("ag1", p, t0.plusSeconds(5), "write_file", "fp-A", false));
            store.appendToLeaf(sid, p -> new SessionEntry.ApprovalGrantEntry("ag2", p, t0.plusSeconds(6), "refund", "fp-B", false));
            store.appendToLeaf(sid, p -> new SessionEntry.MessageEntry("m1", p, t0.plusSeconds(7), Message.UserMessage.of("turn 1")));
            store.appendToLeaf(sid, p -> new SessionEntry.MessageEntry("m2", p, t0.plusSeconds(8), Message.AssistantMessage.text("reply 1")));
            store.appendToLeaf(sid, p -> new SessionEntry.MessageEntry("m3", p, t0.plusSeconds(9), Message.UserMessage.of("turn 2")));
            store.appendToLeaf(sid, p -> new SessionEntry.MessageEntry("m4", p, t0.plusSeconds(10), Message.UserMessage.of("kept before comp1")));

            // Compaction #1 with self-contained baseSnapshot strictly before m4
            List<SessionEntry> branchBeforeComp1 = store.getActiveBranch(sid);
            BranchSnapshot base1 = SessionProjector.computeBaseSnapshot(branchBeforeComp1, "m4");
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.CompactionEntry(
                    "comp1", p, t0.plusSeconds(11), "Summary 1", "m4", 1200, Map.of("round", 1), base1));

            // Verify O(window) after compaction #1: only [m4, comp1]
            ActiveSessionWindow win1 = store.loadActiveWindow(sid).orElseThrow();
            assertEquals(List.of("m4", "comp1"), win1.entries().stream().map(SessionEntry::id).toList());
            assertEquals(SessionProjector.project(store.getActiveBranch(sid)), win1.project());
            assertEquals(SessionHead.fromWindow(win1), store.loadHead(sid).orElseThrow());

            // Post-comp1 mutations: state deletion, empty namespace, model switch, title update, grant revocation, pending approval
            Map<String, Object> cartPatch = new LinkedHashMap<>();
            cartPatch.put("coupon", null);
            cartPatch.put("qty", 2);
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.StatePatchEntry("sp3", p, t0.plusSeconds(12), "cart", cartPatch));
            Map<String, Object> clearFlags = new LinkedHashMap<>();
            clearFlags.put("beta", null);
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.StatePatchEntry("sp4", p, t0.plusSeconds(13), "flags", clearFlags));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.ModelChangeEntry("mc2", p, t0.plusSeconds(14), "anthropic", "claude-sonnet-4-5", "high"));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.SessionInfoEntry("i2", p, t0.plusSeconds(15), "Updated Title", Map.of()));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.ApprovalGrantEntry("ag3", p, t0.plusSeconds(16), null, "fp-B", true));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.ApprovalGrantEntry("ag4", p, t0.plusSeconds(17), "deploy", "fp-C", false));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.PendingApprovalEntry(
                    "pa1", p, t0.plusSeconds(18), "appr-old", "run-1", 1, 1,
                    SessionEntry.PendingApprovalEntry.STATUS_PENDING, "m2",
                    "tc-1", "deploy", "{}", "Confirm deploy",
                    List.of(), List.of(), Map.of(), Map.of(),
                    "claude-sonnet-4-5", "anthropic", "fp-C", Map.of()));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.MessageEntry("m5", p, t0.plusSeconds(19), Message.UserMessage.of("turn 3")));
            store.appendToLeafFenced(sid, 3L, p -> new SessionEntry.MessageEntry("m6", p, t0.plusSeconds(20), Message.UserMessage.of("kept before comp2")));

            // Compaction #2 computed inductively from win1 + post-comp1 window (not full history!)
            ActiveSessionWindow winBeforeComp2 = store.loadActiveWindow(sid).orElseThrow();
            BranchSnapshot base2 = SessionProjector.computeBaseSnapshot(winBeforeComp2.entries(), "m6");
            store.appendToLeafFenced(sid, 4L, p -> new SessionEntry.CompactionEntry(
                    "comp2", p, t0.plusSeconds(21), "Summary 2", "m6", 2400, Map.of("round", 2), base2));

            // Resolve appr-old and create appr-active after comp2
            store.appendToLeafFenced(sid, 4L, p -> new SessionEntry.PendingApprovalEntry(
                    "pa2", p, t0.plusSeconds(22), "appr-old", "run-1", 1, 1,
                    SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, "m2",
                    "tc-1", "deploy", "{}", "Resolved",
                    List.of(), List.of(), Map.of(), Map.of(),
                    "claude-sonnet-4-5", "anthropic", "fp-C", Map.of()));
            store.appendToLeafFenced(sid, 4L, p -> new SessionEntry.PendingApprovalEntry(
                    "pa3", p, t0.plusSeconds(23), "appr-active", "run-2", 2, 1,
                    SessionEntry.PendingApprovalEntry.STATUS_PENDING, "m6",
                    "tc-2", "delete_all", "{}", "Confirm delete",
                    List.of(), List.of(), Map.of(), Map.of(),
                    "claude-sonnet-4-5", "anthropic", "fp-C", Map.of()));
            store.appendToLeafFenced(sid, 4L, p -> new SessionEntry.MessageEntry("m7", p, t0.plusSeconds(24), Message.UserMessage.of("latest")));

            // 1. O(window) check: only [m6, comp2, pa2, pa3, m7] = 5 entries out of 24 total!
            List<SessionEntry> fullBranch = store.getActiveBranch(sid);
            ActiveSessionWindow win2 = store.loadActiveWindow(sid).orElseThrow();
            assertEquals(5, win2.entries().size());
            assertTrue(win2.entries().size() < fullBranch.size());
            assertEquals(List.of("m6", "comp2", "pa2", "pa3", "m7"),
                    win2.entries().stream().map(SessionEntry::id).toList());

            // 2. Mathematical parity: project(window) == project(fullBranch) and loadHead matches
            SessionProjection fullProj = SessionProjector.project(fullBranch);
            SessionProjection winProj = win2.project();
            assertEquals(fullProj, winProj);
            assertEquals(Map.of("item", "shoe", "qty", 2), winProj.state().get("cart"));
            assertTrue(winProj.state().containsKey("flags"));
            assertTrue(winProj.state().get("flags").isEmpty());
            assertEquals("Updated Title", winProj.title());
            assertEquals("claude-sonnet-4-5", winProj.activeModel().modelId());
            assertEquals(java.util.Set.of("write_file"), winProj.approvedToolsByPolicy().get("fp-A"));
            assertFalse(winProj.approvedToolsByPolicy().containsKey("fp-B"));
            assertEquals(java.util.Set.of("deploy"), winProj.approvedToolsByPolicy().get("fp-C"));
            assertEquals("appr-active", winProj.activePendingApproval().orElseThrow().approvalId());

            SessionHead head2 = store.loadHead(sid).orElseThrow();
            assertEquals(SessionHead.fromWindow(win2), head2);
            assertEquals("m7", head2.activeLeafId());

            // 3. O(1) approval lookup
            assertEquals(Optional.of(sid), store.findSessionIdByApprovalId("appr-old"));
            assertEquals(Optional.of(sid), store.findSessionIdByApprovalId("appr-active"));
            assertTrue(store.findSessionIdByApprovalId("non-existent-appr").isEmpty());

            // 4. Fork preserves full ancestry + target head/window
            String forkedId = store.fork(sid, null, "forked-compaction-session");
            assertEquals(fullBranch.size(), store.getActiveBranch(forkedId).size());
            ActiveSessionWindow forkedWin = store.loadActiveWindow(forkedId).orElseThrow();
            assertEquals(5, forkedWin.entries().size());
            assertEquals(fullProj, forkedWin.project());
            assertEquals(BranchSnapshot.fromProjection(fullProj), store.loadHead(forkedId).orElseThrow().snapshot());

            // 5. Rewind BEFORE comp1 restores exact pre-compaction history & resets window/head
            store.setLeaf(sid, "m3");
            List<SessionEntry> rewoundFull = store.getActiveBranch(sid);
            ActiveSessionWindow rewoundWin = store.loadActiveWindow(sid).orElseThrow();
            assertEquals(rewoundFull.size(), rewoundWin.entries().size(),
                    "Rewinding before compaction must reset window start to root");
            SessionProjection rewoundProj = SessionProjector.project(rewoundFull);
            assertEquals(rewoundProj, rewoundWin.project());
            SessionHead rewoundHead = store.loadHead(sid).orElseThrow();
            assertEquals("m3", rewoundHead.activeLeafId());
            assertEquals("Original Title", rewoundHead.snapshot().title());
            assertEquals("gpt-4o", rewoundHead.snapshot().activeModel().modelId());
            assertEquals("SAVE10", rewoundHead.snapshot().state().get("cart").get("coupon"));
            assertEquals(java.util.Set.of("refund"), rewoundHead.snapshot().approvedToolsByPolicy().get("fp-B"));
            assertTrue(rewoundHead.snapshot().activePendingApproval().isEmpty());

            // 6. Compaction with null firstKeptEntryId anchors window at compaction entry itself
            BranchSnapshot nullKeptSnap = SessionProjector.computeBaseSnapshot(rewoundWin.entries(), null);
            store.appendToLeaf(sid, p -> new SessionEntry.CompactionEntry(
                    "comp-null-kept", p, t0.plusSeconds(30), "All compacted", null, 500, Map.of(), nullKeptSnap));
            ActiveSessionWindow nullKeptWin = store.loadActiveWindow(sid).orElseThrow();
            assertEquals(List.of("comp-null-kept"), nullKeptWin.entries().stream().map(SessionEntry::id).toList());
            assertEquals(SessionProjector.project(store.getActiveBranch(sid)), nullKeptWin.project());

            // 7. Delete cleans up approval index
            assertTrue(store.delete(sid));
            assertEquals(Optional.of(forkedId), store.findSessionIdByApprovalId("appr-active"));
            assertTrue(store.delete(forkedId));
            assertTrue(store.findSessionIdByApprovalId("appr-active").isEmpty());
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
