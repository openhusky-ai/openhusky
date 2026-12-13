package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.*;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.RunControlPlane.Command.Inject;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.*;
import dev.openhusky.session.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ScheduleInjectionTest {
    private final Principal principal = Principal.of("user");
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger tools = new AtomicInteger();

    static SessionStore countingStore(SessionStore delegate, AtomicInteger reads) {
        return (SessionStore) Proxy.newProxyInstance(SessionStore.class.getClassLoader(),
                new Class<?>[]{SessionStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getActiveBranch")) reads.incrementAndGet();
                    return method.invoke(delegate, args);
                });
    }

    private AgentRuntime runtime(boolean useTool) {
        store.create(SessionHeader.builder("s").principalId(principal.id()).tenantId(principal.tenantId()).build());
        var builder = AgentRuntime.builder().sessionStore(countingStore(store, reads))
                .model(ModelSpec.custom("local", 64000, 512))
                .contextStrategy(ContextPipeline.builder().protectedTailMessages(2).keepRecentTokens(0)
                        .compactor(req -> new ContextPipeline.CompactionOutcome("summary", List.of())).build())
                .provider((req, signal, sink) -> {
                    int n = calls.incrementAndGet();
                    if (useTool && req.messages().get(req.messages().size() - 1) instanceof Message.UserMessage) {
                        var message = new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock("t" + n, "op", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                        return new ChatResponse(message, StopReason.TOOL_USE, TokenUsage.ZERO, "local");
                    }
                    return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "local");
                });
        if (useTool) builder.permissionPolicy(PermissionPolicy.allowAll()).tool(new AgentTool() {
            public ToolSpec spec() {
                return new ToolSpec("op", "op", ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            public ToolResult execute(ToolContext context, Map<String, Object> args) {
                tools.incrementAndGet();
                return ToolResult.ok("done");
            }
        });
        return builder.build();
    }

    private static Inject command(String id, String name, int count) {
        return new Inject(id, "s", id, id.equals("external") ? "CUSTOM" : "SCHEDULE",
                Map.of("scheduleId", name, "fireCount", count), false, "user", Instant.now());
    }

    private void deliver(AgentRuntime runtime, Inject command, int expectedCalls) {
        int before = calls.get();
        var outcome = runtime.deliverInjectAsync("s", principal, command, true).join();
        assertEquals(expectedCalls, calls.get() - before, command.commandId() + " " + outcome);
    }

    @Test
    void businessMetadataIsNotScheduleEvidence() {
        try (var runtime = runtime(false)) {
            deliver(runtime, command("external", "daily", 1), 1);
            deliver(runtime, command("sched:daily:1:a0", "daily", 1), 1);
            deliver(runtime, command("sched:other:1:a0", "other", 1), 1);
            deliver(runtime, command("sched:daily:1:a1", "daily", 1), 0);
            deliver(runtime, command("sched:daily:2:a0", "daily", 2), 1);
            assertEquals(0, reads.get());
        }
    }

    @Test
    void mixedBatchRetainsEachOccurrenceEvenWithConflictingMetadata() {
        try (var runtime = runtime(false)) {
            runtime.controlPlane().publish(command("external", "daily", 1));
            runtime.controlPlane().publish(command("sched:daily:1:a0", "daily", 1));
            deliver(runtime, command("sched:other:1:a0", "daily", 1), 1);
            var first = (SessionEntry.MessageEntry) store.getActiveBranch("s").get(0);
            assertEquals("external\n\nsched:daily:1:a0\n\nsched:other:1:a0", first.message().plainText());
            assertEquals(List.of("external", "sched:daily:1:a0", "sched:other:1:a0"),
                    first.message().metadata().get(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS));
            for (String name : List.of("daily", "other")) {
                deliver(runtime, command("sched:" + name + ":1:a1", name, 1), 0);
                deliver(runtime, command("sched:" + name + ":2:a0", name, 2), 1);
            }
            assertEquals(0, reads.get());
        }
    }

    @Test
    void repeatedCompactionAndRewindRespectActiveBranch() {
        try (var runtime = runtime(true)) {
            var session = runtime.openSession("s", principal);
            session.prompt("base");
            String base = store.loadActiveWindow("s").orElseThrow().activeLeafId();
            deliver(runtime, command("sched:daily:1:a0", "daily", 1), 2);
            assertEquals(2, tools.get());
            for (int i = 0; i < 2; i++) {
                session.prompt("tail " + i);
                assertTrue(session.compactNow());
            }
            int before = tools.get();
            deliver(runtime, command("sched:daily:1:a1", "daily", 1), 0);
            assertEquals(before, tools.get());
            deliver(runtime, command("sched:daily:2:a0", "daily", 2), 2);
            assertEquals(before + 1, tools.get());
            session.rewindTo(base);
            deliver(runtime, command("sched:daily:1:a2", "daily", 1), 2);
            assertEquals(before + 2, tools.get());
            assertEquals(0, reads.get());
        }
    }

    @Test
    void legacyAnchorOnlyNeedsFullReadForUnknownOccurrences() {
        try (var runtime = runtime(false)) {
            deliver(runtime, command("sched:daily:1:a0", "daily", 1), 1);
            store.appendToLeaf("s", parent -> new SessionEntry.CompactionEntry("legacy", parent, Instant.now(),
                    "old", null, 0, Map.of(), BranchSnapshot.EMPTY));
            deliver(runtime, command("sched:daily:1:a1", "daily", 1), 0);
            assertEquals(1, reads.get());
            deliver(runtime, command("sched:daily:2:a0", "daily", 2), 1);
            assertEquals(2, reads.get());
            deliver(runtime, command("sched:daily:2:a1", "daily", 2), 0);
            assertEquals(2, reads.get());
        }
    }

    @Test
    void keptUserCanBeAnsweredAcrossCompactionAndOldCommandIdsStillWork() {
        try (var runtime = runtime(false)) {
            store.appendToLeaf("s", parent -> new SessionEntry.MessageEntry("base", parent, Instant.now(),
                    Message.UserMessage.of("base")));
            store.appendToLeaf("s", parent -> new SessionEntry.MessageEntry("kept", parent, Instant.now(),
                    Message.UserMessage.of("run", Map.of("openhusky.durable.consumedCommandIds",
                            List.of("sched:a:b:3:a0")))));
            store.appendToLeaf("s", parent -> new SessionEntry.CompactionEntry("cut", parent, Instant.now(),
                    "summary", "kept", 0, Map.of("openhusky.committedSchedules", Map.of()), BranchSnapshot.EMPTY));
            deliver(runtime, command("sched:a:b:3:a1", "a:b", 3), 1);
            store.setLeaf("s", "cut");
            store.appendToLeaf("s", parent -> new SessionEntry.MessageEntry("reply", parent, Instant.now(),
                    Message.AssistantMessage.text("done")));
            deliver(runtime, command("sched:a:b:3:a2", "a:b", 3), 0);
            deliver(runtime, command("sched:a:b:2:a0", "a:b", 2), 1);
            assertEquals(0, reads.get());
        }
    }

    @Test
    void compactionCapsRecentIdsAndNeverPromotesIncompleteOrSuppliedEvidence() {
        String marks = "openhusky.committedSchedules";
        String truncated = "openhusky.committedSchedulesTruncated";
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put(marks, Map.of("fake", 99));
        metadata.put(truncated, true);
        ControlPlaneBridge.foldCommittedSchedules(List.of(), metadata);
        assertEquals(Map.of(marks, Map.of()), metadata);
        var branch = new ArrayList<SessionEntry>();
        String parent = null;
        for (int i = 0; i <= 512; i++) {
            branch.add(new SessionEntry.MessageEntry("u" + i, parent, Instant.now(),
                    Message.UserMessage.of("go", Map.of(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, List.of("sched:s" + i + ":2:a0")))));
            parent = "a" + i;
            branch.add(new SessionEntry.MessageEntry(parent, "u" + i, Instant.now(), Message.AssistantMessage.text("ok")));
        }
        ControlPlaneBridge.foldCommittedSchedules(branch, metadata);
        assertEquals(true, metadata.get(truncated));
        var recent = (Map<?, ?>) metadata.get(marks);
        assertEquals(512, recent.size());
        assertFalse(recent.containsKey("s0"));
        assertEquals(2L, recent.get("s512"));
        var cut = new SessionEntry.CompactionEntry("cut", parent, Instant.now(), "summary", null, 0,
                metadata, BranchSnapshot.EMPTY);
        ControlPlaneBridge.foldCommittedSchedules(List.of(cut), metadata);
        assertTrue(metadata.isEmpty());
    }

    @Test
    void truncatedAnchorProvesLowerCountsButUnknownTargetsRequireFallback() {
        try (var runtime = runtime(false)) {
            deliver(runtime, command("sched:old:1:a0", "old", 1), 1);
            store.appendToLeaf("s", parent -> new SessionEntry.CompactionEntry("cut", parent, Instant.now(),
                    "summary", null, 0, Map.of("openhusky.committedSchedules", Map.of("recent", 3),
                    "openhusky.committedSchedulesTruncated", true), BranchSnapshot.EMPTY));
            deliver(runtime, command("sched:recent:2:a1", "recent", 2), 0);
            assertEquals(0, reads.get());
            deliver(runtime, command("sched:old:1:a1", "old", 1), 0);
            assertEquals(1, reads.get());
        }
    }
}
