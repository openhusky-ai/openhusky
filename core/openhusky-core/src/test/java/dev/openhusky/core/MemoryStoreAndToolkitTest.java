package dev.openhusky.core;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryQuery;
import dev.openhusky.core.memory.MemoryRecord;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MemoryStoreAndToolkitTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        MutableClock(Instant initial) { this.current = new AtomicReference<>(initial); }
        void advance(Duration d) { current.updateAndGet(t -> t.plus(d)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }

    @Test
    void keyedUpsertPreservesIdAndCreatedAtAndEnforcesScopeIsolation() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        InMemoryMemoryStore store = InMemoryMemoryStore.builder().clock(clock).maxEntries(100).build();

        MemoryScope s1 = MemoryScope.forPrincipal(Principal.of("u1", "t1"), "agent-a", "prefs");
        MemoryScope s2 = MemoryScope.forPrincipal(Principal.of("u1", "t1"), "agent-b", "prefs");
        MemoryScope s3 = MemoryScope.forPrincipal(Principal.of("u2", "t1"), "agent-a", "prefs");
        MemoryScope s4 = MemoryScope.forPrincipal(Principal.of("u1", "t2"), "agent-a", "prefs");

        MemoryRecord first = store.upsert(s1, MemoryPutRequest.builder("user.lang", "Prefers Chinese")
                .tags(List.of("Profile", "Locale", "profile"))
                .meta("confidence", 0.9)
                .build());
        assertTrue(first.id().startsWith("mem_"));
        assertEquals(List.of("profile", "locale"), first.tags());

        clock.advance(Duration.ofSeconds(30));
        MemoryRecord updated = store.upsert(s1, MemoryPutRequest.builder("user.lang", "Prefers English")
                .tag("locale")
                .build());
        assertEquals(first.id(), updated.id());
        assertEquals(first.createdAt(), updated.createdAt());
        assertTrue(updated.updatedAt().isAfter(first.updatedAt()));
        assertEquals("Prefers English", store.getByKey(s1, "user.lang").orElseThrow().content());

        // Strict isolation across agentId, principalId, and tenantId
        assertTrue(store.get(s2, first.id()).isEmpty());
        assertTrue(store.getByKey(s3, "user.lang").isEmpty());
        assertTrue(store.getByKey(s4, "user.lang").isEmpty());

        // Wildcard scope rejected
        assertThrows(IllegalArgumentException.class, () -> new MemoryScope("*", "u1", "a1", "default"));
        assertThrows(IllegalArgumentException.class, () -> MemoryPutRequest.builder("k", "v").tag("bad|tag").build());
    }

    @Test
    void lexicalCjkTagAndRecencyScoringAndGdprErasure() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        InMemoryMemoryStore store = InMemoryMemoryStore.builder().clock(clock).build();

        MemoryScope scope = MemoryScope.forPrincipal(Principal.of("u1", "t1"), "assistant", "default");
        MemoryScope otherNs = MemoryScope.forPrincipal(Principal.of("u1", "t1"), "assistant", "notes");

        store.upsert(scope, MemoryPutRequest.builder("coffee.pref", "用户喜欢美式咖啡")
                .tags(List.of("drink", "ai")).build());
        clock.advance(Duration.ofSeconds(10));
        store.upsert(scope, MemoryPutRequest.builder("tea.pref", "用户喜欢乌龙茶")
                .tags(List.of("drink", "agentic-ai")).build());
        clock.advance(Duration.ofSeconds(10));
        store.upsert(scope, MemoryPutRequest.builder("refund.rule", "Enterprise refund policy allows 30 days")
                .tags(List.of("billing")).expiresAt(clock.instant().plusSeconds(60)).build());
        store.upsert(otherNs, MemoryPutRequest.builder("other", "secret in another namespace").build());

        // CJK + tag AND search
        List<MemoryRecord> coffeeHits = store.search(scope, MemoryQuery.builder()
                .query("喜欢 咖啡")
                .tag("ai")
                .build());
        assertEquals(1, coffeeHits.size());
        assertEquals("coffee.pref", coffeeHits.get(0).key());

        // Exact key match ranks highest
        List<MemoryRecord> keyHits = store.search(scope, MemoryQuery.of("tea.pref"));
        assertFalse(keyHits.isEmpty());
        assertEquals("tea.pref", keyHits.get(0).key());

        // Expiry removes refund.rule
        clock.advance(Duration.ofSeconds(120));
        assertTrue(store.search(scope, MemoryQuery.of("refund")).isEmpty());

        // GDPR deleteByPrincipal wipes across all agents & namespaces for (t1, u1)
        assertEquals(3, store.deleteByPrincipal("t1", "u1"));
        assertTrue(store.list(scope, 10).isEmpty());
        assertTrue(store.list(otherNs, 10).isEmpty());
    }

    @Test
    void memoryToolkitBindsScopeStrictlyFromToolContext() {
        InMemoryMemoryStore store = InMemoryMemoryStore.create();
        List<AgentTool> tools = MemoryToolkit.builder(store)
                .agentId("billing-agent")
                .namespace("facts")
                .maxContentChars(200)
                .build()
                .tools();

        AgentTool remember = tools.stream().filter(t -> "memory_remember".equals(t.spec().name())).findFirst().orElseThrow();
        AgentTool recall = tools.stream().filter(t -> "memory_recall".equals(t.spec().name())).findFirst().orElseThrow();
        AgentTool forget = tools.stream().filter(t -> "memory_forget".equals(t.spec().name())).findFirst().orElseThrow();

        assertEquals(ToolExecutionMode.SEQUENTIAL, remember.executionMode());
        assertFalse(remember.readOnly());
        assertEquals(ToolExecutionMode.PARALLEL_SAFE, recall.executionMode());
        assertTrue(recall.readOnly());
        assertEquals(ToolExecutionMode.SEQUENTIAL, forget.executionMode());
        assertFalse(forget.readOnly());

        // Tool schemas expose zero tenant/user/agent parameters
        assertFalse(remember.spec().inputSchema().get("properties").has("tenant_id"));
        assertFalse(recall.spec().inputSchema().get("properties").has("principal_id"));

        ToolContext u1Ctx = new ToolContext("s1", "r1", "c1", Principal.of("u1", "t1"), AbortSignal.none(), null, Map.of());
        ToolContext u2Ctx = new ToolContext("s2", "r2", "c2", Principal.of("u2", "t1"), AbortSignal.none(), null, Map.of());

        ToolResult saved = remember.execute(u1Ctx, Map.of(
                "key", "timezone",
                "content", "Asia/Shanghai",
                "tags", List.of("profile")
        ));
        assertFalse(saved.isError());
        assertEquals("timezone", saved.details().get("key"));

        // Overlong content rejected
        assertTrue(remember.execute(u1Ctx, Map.of("key", "k", "content", "x".repeat(201))).isError());

        // u1 recalls it, u2 cannot see it
        ToolResult u1Recall = recall.execute(u1Ctx, Map.of("query", "Shanghai"));
        assertEquals(1, u1Recall.details().get("count"));
        ToolResult u2Recall = recall.execute(u2Ctx, Map.of("query", "Shanghai"));
        assertEquals(0, u2Recall.details().get("count"));

        // u2 cannot forget u1's memory
        ToolResult u2Forget = forget.execute(u2Ctx, Map.of("key", "timezone"));
        assertEquals(false, u2Forget.details().get("deleted"));

        // u1 forgets it
        ToolResult u1Forget = forget.execute(u1Ctx, Map.of("key", "timezone"));
        assertEquals(true, u1Forget.details().get("deleted"));
        assertEquals(0, recall.execute(u1Ctx, Map.of()).details().get("count"));
    }
}
