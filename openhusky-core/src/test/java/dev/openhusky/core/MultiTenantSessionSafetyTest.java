package dev.openhusky.core;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MultiTenantSessionSafetyTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mt-model", 32_000, 2048);

    private static LlmProvider echoProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ack:" + req.messages().get(req.messages().size() - 1).plainText()),
                StopReason.END_TURN,
                TokenUsage.ZERO,
                MODEL.id()
        );
    }

    @Test
    void lazyHeaderCreationPopulatesTenantAndPrincipalAcrossAllStores(@TempDir Path tempDir) {
        List<SessionStore> stores = List.of(
                new InMemorySessionStore(),
                JsonlSessionStore.open(tempDir.resolve("jsonl")),
                SqliteSessionStore.open(tempDir.resolve("sessions.db"))
        );

        for (int i = 0; i < stores.size(); i++) {
            SessionStore store = stores.get(i);
            try {
                AgentRuntime runtime = AgentRuntime.builder()
                        .provider(echoProvider())
                        .model(MODEL)
                        .sessionStore(store)
                        .build();
                assertEquals(SessionAccessPolicy.TENANT_ISOLATED, runtime.sessionAccessPolicy());

                Principal alice = Principal.of("alice", "acme-corp");
                String sid = "lazy-sid-" + i;
                AgentSession session = runtime.openSession(sid, alice);

                // Constructor must NOT eagerly create an empty session header
                assertTrue(store.getHeader(sid).isEmpty(), "openSession must be lazy");
                assertEquals(List.of(), session.history());
                assertEquals(Map.of(), session.projectedState());
                assertTrue(store.getHeader(sid).isEmpty(), "read on absent session must remain lazy");

                RunResult result = session.prompt("hello");
                assertEquals(StopReason.END_TURN, result.stopReason());

                SessionHeader persisted = store.getHeader(sid).orElseThrow();
                assertEquals("acme-corp", persisted.tenantId());
                assertEquals("alice", persisted.principalId());
            } finally {
                if (store instanceof AutoCloseable closeable) {
                    try {
                        closeable.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    @Test
    void concurrentFirstWriteRaceBetweenTwoTenantsAllowsOneAndRejectsOther() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(store)
                .build()) {

            Principal tenantA = Principal.of("user-a", "secret-tenant-alpha");
            Principal tenantB = Principal.of("user-b", "secret-tenant-beta");

            // Both open handles before the session exists in the store
            AgentSession handleA = runtime.openSession("race-sid", tenantA);
            AgentSession handleB = runtime.openSession("race-sid", tenantB);

            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<Throwable> outcomeA = exec.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    handleA.prompt("from alpha");
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            Future<Throwable> outcomeB = exec.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    handleB.prompt("from beta");
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });

            Throwable errA = outcomeA.get(5, TimeUnit.SECONDS);
            Throwable errB = outcomeB.get(5, TimeUnit.SECONDS);

            assertTrue((errA == null) ^ (errB == null), "Exactly one tenant must win the first-write race");
            Throwable loser = errA != null ? errA : errB;
            SessionAccessDeniedException denied = assertInstanceOf(SessionAccessDeniedException.class, loser);
            assertEquals("race-sid", denied.sessionId());
            assertEquals(SessionAccessPolicy.TENANT_ISOLATED, denied.policy());
            assertFalse(denied.getMessage().contains("secret-tenant-alpha"));
            assertFalse(denied.getMessage().contains("secret-tenant-beta"));
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void crossTenantDenialsOnOpenReadPromptSetModelRewindCompactAndFork() {
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(store)
                .build()) {

            Principal owner = Principal.of("owner-secret-id", "owner-secret-tenant");
            Principal attacker = Principal.of("attacker-id", "attacker-tenant");

            String sid = "owned-session";
            AgentSession ownerSession = runtime.openSession(sid, owner);
            // Open an attacker handle BEFORE first write so we can also test post-creation method guards
            AgentSession staleAttackerHandle = runtime.openSession(sid, attacker);

            ownerSession.prompt("turn 1");
            ownerSession.prompt("turn 2");
            List<SessionEntry> entries = ownerSession.history();
            String checkpointId = entries.get(0).id();

            // 1. Fail-fast on openSession
            SessionAccessDeniedException openErr = assertThrows(
                    SessionAccessDeniedException.class,
                    () -> runtime.openSession(sid, attacker)
            );
            assertNonLeaking(openErr, sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");

            // 2. Stale handle opened before creation is blocked across all read & mutation operations
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class, staleAttackerHandle::history),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class, staleAttackerHandle::projectedState),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class, () -> staleAttackerHandle.prompt("steal")),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class, () -> staleAttackerHandle.rewindTo(checkpointId)),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class, () -> staleAttackerHandle.compactNow()),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class, () -> staleAttackerHandle.fork(checkpointId, "hijack-fork")),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertTrue(store.getHeader("hijack-fork").isEmpty(), "Rejected fork must not create target session");

            ModelSpec altModel = ModelSpec.custom("alt-model", 32_000, 2048);
            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class,
                            () -> staleAttackerHandle.setModel(altModel, LlmClient.of(echoProvider()))),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");
            assertEquals(MODEL.id(), staleAttackerHandle.activeModel().id(),
                    "Denied setModel must not mutate in-memory modelBinding");

            assertNonLeaking(
                    assertThrows(SessionAccessDeniedException.class,
                            () -> staleAttackerHandle.setReasoningEffort(ReasoningEffort.HIGH)),
                    sid, SessionAccessPolicy.TENANT_ISOLATED, "owner-secret-tenant", "owner-secret-id");

            // Same tenant, different user IS permitted under default TENANT_ISOLATED
            Principal colleague = Principal.of("colleague-id", "owner-secret-tenant");
            AgentSession colleagueSession = runtime.openSession(sid, colleague);
            assertEquals(entries.size(), colleagueSession.history().size());
        }
    }

    @Test
    void principalIsolatedAndUnrestrictedPoliciesAndListSessionsEnforcement() {
        InMemorySessionStore store = new InMemorySessionStore();

        Principal acmeAlice = Principal.of("alice", "acme");
        Principal acmeBob = Principal.of("bob", "acme");
        Principal globexMallory = Principal.of("mallory", "globex");

        // Seed sessions via PRINCIPAL_ISOLATED runtime
        try (AgentRuntime principalIsolated = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(store)
                .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED)
                .build()) {

            principalIsolated.openSession("sid-1", acmeAlice).prompt("alice msg");
            principalIsolated.openSession("sid-2", acmeBob).prompt("bob msg");
            principalIsolated.openSession("sid-3", globexMallory).prompt("mallory msg");

            // Same tenant, different principal denied under PRINCIPAL_ISOLATED
            SessionAccessDeniedException sameTenantOtherUser = assertThrows(
                    SessionAccessDeniedException.class,
                    () -> principalIsolated.openSession("sid-1", acmeBob)
            );
            assertEquals(SessionAccessPolicy.PRINCIPAL_ISOLATED, sameTenantOtherUser.policy());
            assertFalse(sameTenantOtherUser.getMessage().contains("alice"));
            assertFalse(sameTenantOtherUser.getMessage().contains("acme"));

            // listSessions(principal) scopes to both tenant and principal
            List<SessionSummary> aliceList = principalIsolated.listSessions(acmeAlice);
            assertEquals(1, aliceList.size());
            assertEquals("sid-1", aliceList.get(0).id());

            // Explicit mismatch in query throws SessionAccessDeniedException
            assertThrows(SessionAccessDeniedException.class,
                    () -> principalIsolated.listSessions(acmeAlice, SessionQuery.builder().tenantId("globex").build()));
            assertThrows(SessionAccessDeniedException.class,
                    () -> principalIsolated.listSessions(acmeAlice, SessionQuery.builder().principalId("bob").build()));

            // Matching explicit filter preserves other query attributes
            List<SessionSummary> aliceTextHit = principalIsolated.listSessions(
                    acmeAlice,
                    SessionQuery.builder().tenantId("acme").principalId("alice").textQuery("alice msg").build());
            assertEquals(1, aliceTextHit.size());
        }

        // TENANT_ISOLATED listSessions
        try (AgentRuntime tenantIsolated = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(store)
                .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                .build()) {
            List<SessionSummary> acmeSessions = tenantIsolated.listSessions(acmeAlice);
            assertEquals(2, acmeSessions.size());
            assertTrue(acmeSessions.stream().allMatch(s -> "acme".equals(s.tenantId())));

            assertThrows(SessionAccessDeniedException.class,
                    () -> tenantIsolated.listSessions(acmeAlice, SessionQuery.builder().tenantId("globex").build()));
        }

        // UNRESTRICTED allows cross-tenant open and cross-tenant list
        try (AgentRuntime unrestricted = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(store)
                .sessionAccessPolicy(SessionAccessPolicy.UNRESTRICTED)
                .build()) {
            AgentSession cross = unrestricted.openSession("sid-1", globexMallory);
            assertFalse(cross.history().isEmpty());
            assertEquals(3, unrestricted.listSessions(globexMallory).size());
        }
    }

    @Test
    void backwardCompatibilityForAnonymousAndSingleTenantCallers() {
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(store)
                .build()) {

            AgentSession anon = runtime.openSession("compat-sid", Principal.anonymous());
            anon.prompt("one");

            AgentSession singleTenantUser = runtime.openSession("compat-sid", Principal.of("u1"));
            assertFalse(singleTenantUser.history().isEmpty());
            singleTenantUser.prompt("two");

            List<SessionSummary> listed = runtime.listSessions(Principal.of("u1"));
            assertEquals(1, listed.size());
            assertEquals("default", listed.get(0).tenantId());
        }
    }

    @Test
    void subagentToolPropagatesTenantIdAndRejectsCrossTenantResume() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger calls = new AtomicInteger();
        LlmProvider childProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("child-turn-" + calls.incrementAndGet()),
                StopReason.END_TURN,
                TokenUsage.ZERO,
                MODEL.id()
        );

        try (AgentRuntime childRuntime = AgentRuntime.builder()
                .provider(childProvider)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            SubagentTool subagent = SubagentTool.builder("worker", "worker", childRuntime).build();
            Principal acmeAlice = Principal.of("alice", "acme");
            Principal globexAlice = Principal.of("alice", "globex");

            ToolContext acmeCtx = new ToolContext("parent-1", "run-1", "tc-1", acmeAlice, null, null, Map.of());
            ToolResult created = subagent.execute(acmeCtx, Map.of("task", "inspect"));
            assertFalse(created.isError(), created.plainText());
            String childSessionId = (String) created.details().get("childSessionId");
            assertNotNull(childSessionId);

            SessionHeader childHeader = store.getHeader(childSessionId).orElseThrow();
            assertEquals("acme", childHeader.tenantId());
            assertEquals("alice", childHeader.principalId());
            assertEquals("parent-1", childHeader.parentSessionId());

            // Same principalId ("alice") & same parentSessionId, DIFFERENT tenantId ("globex") -> MUST be rejected!
            ToolContext crossTenantCtx = new ToolContext("parent-1", "run-2", "tc-2", globexAlice, null, null, Map.of());
            ToolResult crossTenantResume = subagent.execute(crossTenantCtx, Map.of(
                    "task", "hijack",
                    "session_id", childSessionId
            ));
            assertTrue(crossTenantResume.isError());
            assertTrue(crossTenantResume.plainText().contains("different tenant"));

            // Same tenant & principal & parent resumes cleanly
            ToolResult sameTenantResume = subagent.execute(acmeCtx, Map.of(
                    "task", "continue",
                    "session_id", childSessionId
            ));
            assertFalse(sameTenantResume.isError(), sameTenantResume.plainText());
            assertEquals(true, sameTenantResume.details().get("resumed"));
        }
    }

    private static void assertNonLeaking(
            SessionAccessDeniedException ex,
            String expectedSessionId,
            SessionAccessPolicy expectedPolicy,
            String forbiddenTenantId,
            String forbiddenPrincipalId
    ) {
        assertEquals(expectedSessionId, ex.sessionId());
        assertEquals(expectedPolicy, ex.policy());
        String msg = ex.getMessage();
        assertNotNull(msg);
        assertFalse(msg.contains(forbiddenTenantId), "Exception message leaked owning tenantId: " + msg);
        assertFalse(msg.contains(forbiddenPrincipalId), "Exception message leaked owning principalId: " + msg);
    }
}
