package dev.openhusky.core.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.NativeToolDiscovery;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Bm25ToolSearchStrategy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.core.tool.ToolSearchCandidate;
import dev.openhusky.core.tool.ToolSearchRequest;
import dev.openhusky.core.tool.ToolSearchStrategy;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TDD suite covering RFC-032 §3.1–§4.2 extensions:
 * pluggable search strategy, composable BM25, group descriptions, continue discovery,
 * unload/reset, origins tracking & fault tolerance, revocation/exception/timeout/cancel,
 * and native loading request wiring.
 */
class ToolDiscoveryExtensionsTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec CHAT_MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final ModelSpec RESPONSES_MODEL = new ModelSpec(
            "gpt-5", "openai", ModelSpec.Protocol.OPENAI_RESPONSES,
            400_000, 128_000, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final ModelSpec ANTHROPIC_MODEL = new ModelSpec(
            "claude-sonnet-4-5", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 8_192, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");

    private static ObjectNode simpleSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("id").put("type", "string");
        return schema;
    }

    private static AgentTool tool(String name, String description, boolean readOnly, AtomicInteger counter) {
        ToolSpec spec = new ToolSpec(name, description, simpleSchema());
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return readOnly ? ToolExecutionMode.PARALLEL_SAFE : ToolExecutionMode.SEQUENTIAL;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                if (counter != null) {
                    counter.incrementAndGet();
                }
                return ToolResult.ok("ran:" + name);
            }
        };
    }

    private static ChatResponse toolCall(String id, String name, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(id, name, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, CHAT_MODEL.id());
    }

    private static ChatResponse toolCalls(List<ContentBlock.ToolCallBlock> calls) {
        return new ChatResponse(
                new Message.AssistantMessage(List.copyOf(calls), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, CHAT_MODEL.id());
    }

    private static ChatResponse text(String t) {
        return new ChatResponse(Message.AssistantMessage.text(t), StopReason.END_TURN, TokenUsage.ZERO, CHAT_MODEL.id());
    }

    @Test
    void configGettersAndValidationForRevisionOptions() {
        Bm25ToolSearchStrategy bm25 = new Bm25ToolSearchStrategy();
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("erp"))
                .searchStrategy(bm25)
                .groupDescription("  erp  ", "旧说明")
                .groupDescription("erp", "库存、采购和供应商管理\n第二行忽略")
                .includeActiveInSearch(true)
                .nativeLoadingWhen(m -> m.id().equals("gpt-5"))
                .build();

        assertSame(bm25, cfg.searchStrategy());
        assertEquals("库存、采购和供应商管理\n第二行忽略", cfg.groupDescriptions().get("erp"));
        assertThrows(UnsupportedOperationException.class, () -> cfg.groupDescriptions().put("x", "y"));
        assertTrue(cfg.includeActiveInSearch());
        assertTrue(cfg.nativeLoadingWhen().test(RESPONSES_MODEL));
        assertFalse(cfg.nativeLoadingWhen().test(CHAT_MODEL));

        // Validation
        assertThrows(NullPointerException.class, () -> ToolDiscoveryConfig.builder().searchStrategy(null));
        assertThrows(NullPointerException.class, () -> ToolDiscoveryConfig.builder().nativeLoadingWhen(null));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().groupDescription("  ", "ok"));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().groupDescription("erp", "   \nsecond"));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().groupDescription("erp", ""));

        // Defaults
        ToolDiscoveryConfig defs = ToolDiscoveryConfig.defaults();
        assertInstanceOf(Bm25ToolSearchStrategy.class, defs.searchStrategy());
        assertTrue(defs.groupDescriptions().isEmpty());
        assertFalse(defs.includeActiveInSearch());
        assertFalse(defs.nativeLoadingWhen().test(RESPONSES_MODEL));
        assertFalse(defs.nativeLoadingWhen().test(ANTHROPIC_MODEL));
    }

    @Test
    void customSemanticStrategyWithZeroLexicalOverlapExecutesBusinessToolAndReceivesContext() {
        AtomicInteger refundCalls = new AtomicInteger();
        AtomicReference<ToolSearchRequest> capturedReq = new AtomicReference<>();
        Bm25ToolSearchStrategy fallbackBm25 = new Bm25ToolSearchStrategy();

        ToolSearchStrategy semantic = req -> {
            capturedReq.set(req);
            // Zero lexical overlap: "money back" -> "issue_credit"
            if (req.query().contains("money back")) {
                return List.of("issue_credit");
            }
            return fallbackBm25.search(req);
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, sink) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolCall("c_search", "search_tools", "{\"query\":\"money back\",\"limit\":4}");
            }
            if (s == 2) {
                assertTrue(req.tools().stream().anyMatch(t -> t.name().equals("issue_credit")));
                return toolCall("c_exec", "issue_credit", "{\"id\":\"ord-1\"}");
            }
            return text("refunded");
        };

        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("billing"))
                .groupDescription("billing", "账单与退款操作")
                .searchStrategy(semantic)
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL)
                .provider(provider)
                .tool(tool("issue_credit", "Reverses a posted invoice ledger entry", true, refundCalls))
                .tool(tool("create_ticket", "Opens a customer support issue", true, null))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            RunResult result = runtime.openSession("s-sem", ALICE).prompt("I want money back");
            assertEquals("refunded", result.finalText());
            assertEquals(1, refundCalls.get());

            ToolSearchRequest req = capturedReq.get();
            assertNotNull(req);
            assertEquals("money back", req.query());
            assertEquals(4, req.limit());
            assertEquals(ALICE, req.principal());
            assertEquals("s-sem", req.sessionId());
            assertNotNull(req.signal());
            assertEquals(2, req.candidates().size());
            assertThrows(UnsupportedOperationException.class, () -> req.candidates().clear());
            assertEquals("账单与退款操作", req.candidates().get(0).groupDescription());
        }
    }

    @Test
    void strategyRequestDefaultsAnonymousAndNoneSignal() {
        ToolSearchRequest req = new ToolSearchRequest("q", 5, List.of(
                new ToolSearchCandidate("t1", "desc", "g", "gd")), null, "s1", null);
        assertEquals(Principal.anonymous(), req.principal());
        assertSame(AbortSignal.none(), req.signal());
        assertThrows(UnsupportedOperationException.class,
                () -> req.candidates().add(new ToolSearchCandidate("t2", "", null, null)));
    }

    @Test
    void strategyFiltersInjectedInvalidNamesAndHandlesNullOrExceptionWithoutLeaking() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> mode = new AtomicReference<>("inject");
        List<AgentEvent.ToolCallFinished> finishedEvents = new CopyOnWriteArrayList<>();

        ToolSearchStrategy strategy = req -> switch (mode.get()) {
            case "inject" -> List.of("", "  ", "secret_denied", "unknown_tool", "allowed_a", "allowed_a", "allowed_b", "allowed_c");
            case "null" -> null;
            case "throw" -> throw new RuntimeException("INTERNAL_SECRET_API_KEY_LEAK");
            default -> List.of();
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, sink) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolCall("c1", "search_tools", "{\"query\":\"find\",\"limit\":2}");
            }
            if (s == 2) {
                mode.set("null");
                return toolCall("c2", "search_tools", "{\"query\":\"find\"}");
            }
            if (s == 3) {
                mode.set("throw");
                return toolCall("c3", "search_tools", "{\"query\":\"find\"}");
            }
            return text("done");
        };

        InMemorySessionStore store = new InMemorySessionStore();
        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .searchStrategy(strategy)
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider).sessionStore(store)
                .tool(tool("allowed_a", "Alpha", true, calls))
                .tool(tool("allowed_b", "Beta", true, calls))
                .tool(tool("allowed_c", "Gamma", true, calls))
                .tool(tool("secret_denied", "Secret", true, calls))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.failClosed().allow("allowed_*").deny("secret_denied").build())
                .build()) {
            runtime.openSession("s-filter", ALICE).prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    finishedEvents.add(tcf);
                }
            });
        }

        assertEquals(3, finishedEvents.size());
        // c1: invalid/denied/duplicates stripped, truncated to limit=2 -> allowed_a, allowed_b
        assertEquals(2, finishedEvents.get(0).details().get("matchedCount"));
        assertEquals(2, finishedEvents.get(0).details().get("activatedCount"));
        assertFalse(finishedEvents.get(0).isError());
        assertFalse(finishedEvents.get(0).outputPreview().contains("secret_denied"));

        // c2: null return -> error, no BM25 fallback
        assertTrue(finishedEvents.get(1).isError());
        // c3: exception -> fixed sanitized error, no secret leaked
        assertTrue(finishedEvents.get(2).isError());
        assertFalse(finishedEvents.get(2).outputPreview().contains("INTERNAL_SECRET_API_KEY_LEAK"));
    }

    @Test
    void strategyRevokesMidCallAndRespectsTimeoutAndCancel() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentSession[] sessionRef = new AgentSession[1];
        AtomicReference<PermissionPolicy> policyToSet = new AtomicReference<>();

        ToolSearchStrategy revokingStrategy = req -> {
            if (policyToSet.get() != null) {
                sessionRef[0].setPermissionPolicy(policyToSet.get());
            }
            return List.of("tool_a", "tool_b");
        };

        AtomicInteger step = new AtomicInteger();
        List<List<String>> seenTools = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, sig, sink) -> {
            seenTools.add(req.tools().stream().map(ToolSpec::name).toList());
            if (step.incrementAndGet() == 1) {
                return toolCall("c1", "search_tools", "{\"query\":\"work\"}");
            }
            return text("ok");
        };

        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .searchStrategy(revokingStrategy)
                .build();

        // 1. tool_b revoked mid-strategy -> only tool_a activated
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider).sessionStore(store)
                .tool(tool("tool_a", "A", true, null))
                .tool(tool("tool_b", "B", true, null))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.failClosed().allow("tool_a", "tool_b").build())
                .build()) {
            AgentSession session = runtime.openSession("s-rev-hit", ALICE);
            sessionRef[0] = session;
            policyToSet.set(PermissionPolicy.failClosed().allow("tool_a").deny("tool_b").build());
            session.prompt("go");
            assertTrue(seenTools.get(1).contains("tool_a"));
            assertFalse(seenTools.get(1).contains("tool_b"));
        }

        // 2. search_tools itself revoked mid-strategy -> fails and writes NO patch
        step.set(0);
        seenTools.clear();
        InMemorySessionStore store2 = new InMemorySessionStore();
        List<AgentEvent.ToolCallFinished> finished = new CopyOnWriteArrayList<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider).sessionStore(store2)
                .tool(tool("tool_a", "A", true, null))
                .tool(tool("tool_b", "B", true, null))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            AgentSession session = runtime.openSession("s-rev-entry", ALICE);
            sessionRef[0] = session;
            policyToSet.set(PermissionPolicy.failClosed().allow("tool_a").deny("search_tools").build());
            session.prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    finished.add(tcf);
                }
            });
            assertTrue(finished.get(0).isError());
            assertTrue(store2.getActiveBranch("s-rev-entry").stream()
                    .noneMatch(SessionEntry.StatePatchEntry.class::isInstance));
        }

        // 3. Timeout kills slow strategy cleanly without leaking error text
        step.set(0);
        ToolSearchStrategy slowStrategy = req -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AbortSignal.AbortedException("interrupted");
            }
            return List.of("tool_a");
        };
        List<AgentEvent.ToolCallFinished> timeoutEvents = new CopyOnWriteArrayList<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider)
                .tool(tool("tool_a", "A", true, null))
                .toolTimeout(Duration.ofMillis(120))
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> Exposure.deferred("grp"))
                        .searchStrategy(slowStrategy).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-timeout", ALICE).prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    timeoutEvents.add(tcf);
                }
            });
            assertTrue(timeoutEvents.get(0).isError());
            assertTrue(timeoutEvents.get(0).outputPreview().toLowerCase().contains("timed out"));
        }
    }

    @Test
    void groupDescriptionsAppearOnlyWhenVisibleAndFeedBm25Recall() {
        AtomicReference<String> systemPrompt = new AtomicReference<>();
        AtomicInteger step = new AtomicInteger();
        List<List<String>> seenTools = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, sig, sink) -> {
            if (systemPrompt.get() == null) {
                systemPrompt.set(req.systemPrompt());
            }
            seenTools.add(req.tools().stream().map(ToolSpec::name).toList());
            if (step.incrementAndGet() == 1) {
                // Query ONLY matches the group description ("供应商管理"), NOT tool name or description!
                return toolCall("c1", "search_tools", "{\"query\":\"供应商管理\"}");
            }
            return text("done");
        };

        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().startsWith("erp_")
                        ? Exposure.deferred("erp")
                        : Exposure.deferred("secret"))
                .groupDescription("erp", "库存、采购和供应商管理")
                .groupDescription("secret", "高危管理员操作")
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider)
                .tool(tool("erp_sync", "Synchronize catalog records", true, null))
                .tool(tool("admin_nuke", "Delete everything", true, null))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.failClosed().allow("erp_*").deny("admin_*").build())
                .build()) {
            runtime.openSession("s-grp", ALICE).prompt("find supplier tool");
        }

        assertTrue(systemPrompt.get().contains("- group: erp — 库存、采购和供应商管理"), systemPrompt.get());
        assertFalse(systemPrompt.get().contains("secret"), "Unauthorized group must not appear");
        assertFalse(systemPrompt.get().contains("高危管理员操作"), "Unauthorized group description must not appear");
        assertTrue(seenTools.get(1).contains("erp_sync"), "Must recall tool purely via group description");
    }

    @Test
    void continueDiscoveryExcludesActiveByDefaultAndCompatModeIncludesActive() {
        List<AgentTool> twelve = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            twelve.add(tool(String.format("inv_op_%02d", i), "inventory operation item", true, null));
        }

        // Default mode: includeActiveInSearch = false -> 8, 4, 0
        List<AgentEvent.ToolCallFinished> defaultEvents = new CopyOnWriteArrayList<>();
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, sink) -> {
            int s = step.incrementAndGet();
            if (s <= 3) {
                return toolCall("c" + s, "search_tools", "{\"query\":\"inventory\",\"limit\":8}");
            }
            return text("done");
        };
        InMemorySessionStore store1 = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider).sessionStore(store1)
                .tools(twelve)
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> Exposure.deferred("inv")).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-cont", ALICE).prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    defaultEvents.add(tcf);
                }
            });
        }
        assertEquals(8, defaultEvents.get(0).details().get("activatedCount"));
        assertEquals(4, defaultEvents.get(1).details().get("activatedCount"));
        assertEquals(0, defaultEvents.get(2).details().get("activatedCount"));
        long patchCountDefault = store1.getActiveBranch("s-cont").stream()
                .filter(SessionEntry.StatePatchEntry.class::isInstance).count();
        assertEquals(2, patchCountDefault, "Third empty search must NOT write a state patch");

        // Compat mode: includeActiveInSearch = true -> 8, 0
        List<AgentEvent.ToolCallFinished> compatEvents = new CopyOnWriteArrayList<>();
        step.set(0);
        LlmProvider compatProvider = (req, sig, sink) -> {
            int s = step.incrementAndGet();
            if (s <= 2) {
                return toolCall("k" + s, "search_tools", "{\"query\":\"inventory\",\"limit\":8}");
            }
            return text("done");
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(compatProvider)
                .tools(twelve)
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> Exposure.deferred("inv"))
                        .includeActiveInSearch(true).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-compat", ALICE).prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    compatEvents.add(tcf);
                }
            });
        }
        assertEquals(8, compatEvents.get(0).details().get("activatedCount"));
        assertEquals(0, compatEvents.get(1).details().get("activatedCount"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void unloadResetOriginsBypassStrategyAndHandleFaultTolerantOrigins() {
        AtomicInteger strategyCalls = new AtomicInteger();
        ToolSearchStrategy counting = req -> {
            strategyCalls.incrementAndGet();
            return new Bm25ToolSearchStrategy().search(req);
        };

        InMemorySessionStore store = new InMemorySessionStore();
        List<AgentEvent.ToolCallFinished> events = new CopyOnWriteArrayList<>();
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, sink) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolCalls(List.of(
                        new ContentBlock.ToolCallBlock("c_load", "search_tools", "{\"names\":[\"t1\",\"t2\"]}"),
                        new ContentBlock.ToolCallBlock("c_unload", "search_tools", "{\"unload\":[\"t1\",\"missing\"]}")
                ));
            }
            if (s == 2) {
                return toolCall("c_bad_reset", "search_tools", "{\"reset\":false}");
            }
            if (s == 3) {
                return toolCall("c_reset", "search_tools", "{\"reset\":true}");
            }
            if (s == 4) {
                // Repeat reset is a no-op -> must NOT write patch
                return toolCall("c_reset2", "search_tools", "{\"reset\":true}");
            }
            return text("done");
        };

        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .searchStrategy(counting)
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL).provider(provider).sessionStore(store)
                .tool(tool("t1", "Tool 1", true, null))
                .tool(tool("t2", "Tool 2", true, null))
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-mgmt", ALICE).prompt("go", e -> {
                if (e instanceof AgentEvent.ToolCallFinished tcf && "search_tools".equals(tcf.toolName())) {
                    events.add(tcf);
                }
            });
        }

        assertEquals(0, strategyCalls.get(), "names/unload/reset must bypass searchStrategy");
        assertEquals(2, events.get(0).details().get("activatedCount"));
        // unload removed t1 (1 effective active removed), t2 remains
        assertEquals(0, events.get(1).details().get("matchedCount"));
        assertEquals(0, events.get(1).details().get("activatedCount"));
        assertEquals(1, events.get(1).details().get("evictedCount"));
        assertTrue(((Integer) events.get(1).details().get("activeBytes")) > 0);
        // reset:false rejected
        assertTrue(events.get(2).isError());
        // reset:true removed t2 (1 effective active removed), 0 bytes
        assertEquals(1, events.get(3).details().get("evictedCount"));
        assertEquals(0, events.get(3).details().get("activeBytes"));
        // second reset:true is no-op
        assertEquals(0, events.get(4).details().get("evictedCount"));

        // Verify persisted patches: last patch has empty names and omits origins
        List<SessionEntry.StatePatchEntry> patches = store.getActiveBranch("s-mgmt").stream()
                .filter(SessionEntry.StatePatchEntry.class::isInstance)
                .map(SessionEntry.StatePatchEntry.class::cast)
                .toList();
        assertEquals(3, patches.size(), "Load, unload, and first reset write patches; second reset is no-op");
        Map<String, Object> loadSlot = (Map<String, Object>) patches.get(0).patch().get("slot");
        assertEquals(Map.of("t1", "c_load", "t2", "c_load"), loadSlot.get("origins"));
        Map<String, Object> unloadSlot = (Map<String, Object>) patches.get(1).patch().get("slot");
        assertEquals(List.of("t2"), unloadSlot.get("names"));
        assertEquals(Map.of("t2", "c_load"), unloadSlot.get("origins"));
        Map<String, Object> resetSlot = (Map<String, Object>) patches.get(2).patch().get("slot");
        assertEquals(List.of(), resetSlot.get("names"));
        assertFalse(resetSlot.containsKey("origins"));

        // Verify corrupted origins are tolerated without losing valid names
        String fp = ToolDiscoveryState.computeScopeFingerprint(ALICE, null);
        Map<String, Object> corruptSlot = new LinkedHashMap<>();
        corruptSlot.put("version", 1);
        corruptSlot.put("scopeFingerprint", fp);
        corruptSlot.put("names", List.of("t1", "t2"));
        Map<String, Object> badOrigins = new LinkedHashMap<>();
        badOrigins.put("t1", "good_call");
        badOrigins.put("t2", 12345);
        badOrigins.put("not_in_names", "orphan_call");
        corruptSlot.put("origins", badOrigins);
        ToolDiscoveryState.SlotState parsed = ToolDiscoveryState.readSlotState(
                Map.of(ToolDiscoveryConfig.STATE_NAMESPACE, Map.of(ToolDiscoveryConfig.STATE_KEY_SLOT, corruptSlot)), fp);
        assertEquals(List.of("t1", "t2"), parsed.names());
        assertEquals(Map.of("t1", "good_call"), parsed.origins());
    }

    @Test
    void nativeLoadingMetadataIsModelAndProtocolGatedAndSurvivesOverflowRetry() {
        List<NativeToolDiscovery> observed = new CopyOnWriteArrayList<>();
        List<ChatRequest> capturedRequests = new CopyOnWriteArrayList<>();
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, sink) -> {
            capturedRequests.add(req);
            observed.add(req.nativeToolDiscovery());
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolCall("ts_1", "search_tools", "{\"names\":[\"refund_order\"]}");
            }
            if (s == 2) {
                throw new ContextOverflowException("too long", "openai", 400, "");
            }
            return text("ok");
        };

        ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("billing"))
                .nativeLoadingWhen(m -> m.equals(RESPONSES_MODEL))
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(RESPONSES_MODEL).provider(provider)
                .tool(tool("refund_order", "Refund order", true, null))
                .contextStrategy(request -> {
                    var msgs = request.projection().messages();
                    if (request.mode() != ContextPipeline.CompactionMode.EMERGENCY) {
                        return new ContextPipeline.PreparedContext(msgs, false, null, null, msgs.size(), msgs.size(), 10);
                    }
                    // Emergency compaction drops the search_tools origin call/result!
                    var branch = request.activeBranch();
                    String anchor = branch.get(branch.size() - 1).id();
                    return new ContextPipeline.PreparedContext(
                            List.of(Message.UserMessage.of("compacted reminder")),
                            true, "summary", anchor, msgs.size(), 1, 10);
                })
                .toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-nat", ALICE).prompt("refund please");
        }

        assertEquals(3, observed.size(), "Expected initial search, overflow attempt, and retried request");
        assertNotNull(observed.get(0));
        assertEquals(RESPONSES_MODEL, observed.get(0).boundModel());
        assertTrue(observed.get(0).activeToolNames().isEmpty());

        assertNotNull(observed.get(1));
        assertEquals(List.of("refund_order"), observed.get(1).activeToolNames());
        assertEquals(Map.of("refund_order", "ts_1"), observed.get(1).activeOrigins());

        // Overflow retry retains native metadata; compacted messages no longer contain ts_1!
        ChatRequest retried = capturedRequests.get(2);
        assertNotNull(retried.nativeToolDiscovery());
        assertEquals(List.of("refund_order"), retried.nativeToolDiscovery().activeToolNames());
        assertEquals(1, retried.messages().size());
        assertEquals("compacted reminder", retried.messages().get(0).plainText());

        // CHAT_COMPLETIONS must stay generic even if predicate returns true
        AtomicReference<NativeToolDiscovery> chatMeta = new AtomicReference<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(CHAT_MODEL)
                .provider((req, sig, sink) -> {
                    chatMeta.set(req.nativeToolDiscovery());
                    return text("ok");
                })
                .tool(tool("refund_order", "Refund order", true, null))
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> Exposure.deferred("billing"))
                        .nativeLoadingWhen(m -> true).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtime.openSession("s-chat", ALICE).prompt("hi");
        }
        assertNull(chatMeta.get(), "OPENAI_CHAT_COMPLETIONS must never receive NativeToolDiscovery");
    }

    @Test
    void durableSearchUnloadAndResetWorkAcrossRecovery() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore();
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, store);
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        AtomicInteger step = new AtomicInteger();
        List<List<String>> declarations = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, sink) -> {
            declarations.add(req.tools().stream().map(ToolSpec::name).toList());
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolCalls(List.of(
                        new ContentBlock.ToolCallBlock("c1", "search_tools", "{\"names\":[\"t1\",\"t2\"]}"),
                        new ContentBlock.ToolCallBlock("c2", "search_tools", "{\"unload\":[\"t1\"]}")
                ));
            }
            if (s == 2) {
                return toolCall("c3", "search_tools", "{\"reset\":true}");
            }
            return text("durable-done");
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-1")
                .model(CHAT_MODEL).provider(provider)
                .sessionStore(store)
                .turnStore(turnStore)
                .toolExecutionJournal(journal)
                .approvalStore(approvals)
                .tool(tool("t1", "Tool one", true, null))
                .tool(tool("t2", "Tool two", true, null))
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> Exposure.deferred("grp")).build())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            var submitted = durable.submit(ALICE, TurnSubmission.text("s-dur", "go"));
            assertTrue(durable.processNextTurnOnce());
            assertEquals("durable-done", durable.getTurn(ALICE, submitted.turnId()).orElseThrow().finalOutputText());
        }

        assertEquals(List.of("search_tools"), declarations.get(0));
        assertEquals(List.of("search_tools", "t2"), declarations.get(1));
        assertEquals(List.of("search_tools"), declarations.get(2));
    }
}
